/** Supporting skeleton types for IK settings, targets, bone attachments, and spatial weight maps. */
package io.github.psd2live.document

import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.VertexGroup
import kotlinx.serialization.json.*

data class SkeletonIkSettings(
    val chainLength: Int = 3,
    val iterations: Int = 32,
    val tolerancePx: Float = 0.05f,
    val bendDirection: Int = 0,
) {
    init {
        require(chainLength in 1..32 && iterations in 1..256)
        require(tolerancePx.isFinite() && tolerancePx in 0.001f..10f && bendDirection in -1..1)
    }

    fun toJson() = buildJsonObject {
        put("chainLength", chainLength)
        put("iterations", iterations)
        put("tolerancePx", tolerancePx)
        put("bendDirection", bendDirection)
    }

    companion object {
        fun fromJson(o: JsonObject) = SkeletonIkSettings(
            o["chainLength"]?.jsonPrimitive?.int ?: 3,
            o["iterations"]?.jsonPrimitive?.int ?: 32,
            o["tolerancePx"]?.jsonPrimitive?.float ?: 0.05f,
            o["bendDirection"]?.jsonPrimitive?.int ?: 0,
        )
    }
}

data class SkeletonIkTarget(val x: Float, val y: Float, val enabled: Boolean = true) {
    init { require(x.isFinite() && y.isFinite()) }
    fun toJson() = buildJsonObject { put("x", x); put("y", y); put("enabled", enabled) }

    companion object {
        fun fromJson(o: JsonObject) = SkeletonIkTarget(
            o.getValue("x").jsonPrimitive.float,
            o.getValue("y").jsonPrimitive.float,
            o["enabled"]?.jsonPrimitive?.boolean ?: true,
        )
    }
}

/** The coordinate space of roots without a skeletal parent. Absent in legacy documents. */
sealed interface BoneAttachment {
    data object CanvasAnchor : BoneAttachment
    data class DeformerAnchor(val id: String) : BoneAttachment { init { require(id.isNotBlank()) } }
    data class SemanticSlot(val slot: String = "body.torso") : BoneAttachment {
        init { require(slot in setOf("body.torso", "body.legs", "head.pivot")) }
    }

    fun toJson(): JsonObject = buildJsonObject {
        when (this@BoneAttachment) {
            CanvasAnchor -> put("kind", "canvas")
            is DeformerAnchor -> { put("kind", "deformer"); put("id", id) }
            is SemanticSlot -> { put("kind", "slot"); put("slot", slot) }
        }
    }

    companion object {
        fun fromJson(json: JsonObject?): BoneAttachment = when (json?.get("kind")?.jsonPrimitive?.content) {
            null -> SemanticSlot()
            "canvas" -> CanvasAnchor
            "deformer" -> DeformerAnchor(json.getValue("id").jsonPrimitive.content)
            "slot" -> SemanticSlot(json.getValue("slot").jsonPrimitive.content)
            else -> error("Unknown skeleton attachment: $json")
        }
    }
}

/** Authored samples in rest canvas space. Triangles interpolate new/refined vertices without index assumptions. */
@ConsistentCopyVisibility
data class SkeletonWeightMap private constructor(
    val positions: List<Float>,
    val triangles: List<Int>,
    val drawableId: String,
    val groups: List<VertexGroup>,
    private val legacyRows: List<Map<String, Float>>?,
) {
    val weights: List<Map<String, Float>> by lazy {
        legacyRows ?: List(positions.size / 2) { i ->
            buildMap { for (group in groups) if (group.weights[i] > 0f) put(group.name, group.weights[i]) }
        }
    }

    init {
        require(positions.size % 2 == 0 && positions.all(Float::isFinite) && weights.size * 2 == positions.size)
        require(triangles.size % 3 == 0 && triangles.all { it in weights.indices })
        require(weights.all { row -> row.all { (id, w) -> id.isNotBlank() && w.isFinite() && w >= 0f } })
    }

    private val lookup by lazy { weights.indices.associateBy { positions[it * 2] to positions[it * 2 + 1] } }

    private val barycentric by lazy {
        FloatArray(triangles.size / 3 * 7).also { result ->
            for (i in triangles.indices step 3) {
                val a = 2 * triangles[i]
                val b = 2 * triangles[i + 1]
                val c = 2 * triangles[i + 2]
                val j = i / 3 * 7
                result[j] = positions[c]
                result[j + 1] = positions[c + 1]
                result[j + 2] = positions[b + 1] - positions[c + 1]
                result[j + 3] = positions[c] - positions[b]
                result[j + 4] = positions[c + 1] - positions[a + 1]
                result[j + 5] = positions[a] - positions[c]
                result[j + 6] = result[j + 2] * result[j + 5] + result[j + 3] * (positions[a + 1] - positions[c + 1])
            }
        }
    }

    fun sample(x: Float, y: Float): Map<String, Float>? {
        lookup[x to y]?.let { return weights[it] }
        val coefficients = barycentric
        for (j in coefficients.indices step 7) {
            val det = coefficients[j + 6]
            if (kotlin.math.abs(det) < 1e-8f) continue
            val dx = x - coefficients[j]
            val dy = y - coefficients[j + 1]
            val u = (coefficients[j + 2] * dx + coefficients[j + 3] * dy) / det
            val v = (coefficients[j + 4] * dx + coefficients[j + 5] * dy) / det
            val w = 1f - u - v
            if (minOf(u, v, w) < -0.0001f) continue
            val i = j / 7 * 3
            val a = triangles[i]
            val b = triangles[i + 1]
            val c = triangles[i + 2]
            val result = mutableMapOf<String, Float>()
            for ((vertex, factor) in listOf(a to u, b to v, c to w)) for ((id, value) in weights[vertex])
                result[id] = (result[id] ?: 0f) + value * factor.coerceAtLeast(0f)
            return result
        }
        return null
    }

    fun remapBones(mapping: Map<String, String?>): SkeletonWeightMap = withRows(weights.map { row ->
        val next = mutableMapOf<String, Float>()
        for ((id, w) in row) {
            val target = if (mapping.containsKey(id)) mapping[id] else id
            if (target != null) next[target] = (next[target] ?: 0f) + w
        }
        next.toMap()
    })

    fun withPositions(points: List<Float>) = copy(positions = points)

    fun withRows(rows: List<Map<String, Float>>) = fromRows(
        drawableId,
        positions,
        triangles,
        rows.map { row -> row.filterValues { it != 0f }.toSortedMap() },
    )

    fun forDrawable(id: String): SkeletonWeightMap {
        return if (id == drawableId) this else copy(drawableId = id, groups = groups.map { it.copy(mesh = id) })
    }

    /** Spatially resamples these authored bone weights onto a rebuilt mesh's rest canvas [targetPositions] and [targetTriangles]. */
    fun resampleTo(targetPositions: FloatArray, targetTriangles: IntArray): SkeletonWeightMap {
        val targetCount = targetPositions.size / 2
        if (targetCount == 0) return fromRows(drawableId, emptyList(), emptyList(), emptyList())
        val oldCount = positions.size / 2
        val newRows = List(targetCount) { v ->
            val x = targetPositions[v * 2]
            val y = targetPositions[v * 2 + 1]
            sample(x, y)?.mapValues { (_, w) -> w.coerceIn(0f, 1f) }?.filterValues { it > 1e-5f }?.toSortedMap()
                ?: if (oldCount == 0) emptyMap() else {
                    var bestIdx = 0
                    var bestDist2 = Float.POSITIVE_INFINITY
                    for (i in 0 until oldCount) {
                        val dx = positions[i * 2] - x
                        val dy = positions[i * 2 + 1] - y
                        val d2 = dx * dx + dy * dy
                        if (d2 < bestDist2) {
                            bestDist2 = d2
                            bestIdx = i
                        }
                    }
                    weights[bestIdx].mapValues { (_, w) -> w.coerceIn(0f, 1f) }.filterValues { it > 1e-5f }.toSortedMap()
                }
        }
        return fromRows(drawableId, targetPositions.toList(), targetTriangles.toList(), newRows)
    }

    fun toJson() = buildJsonObject {
        putJsonArray("positions") { positions.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("triangles") { triangles.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("weights") { weights.forEach { row -> add(buildJsonObject { row.forEach { (id, value) -> put(id, value) } }) } }
    }

    companion object {
        fun fromBoneGroups(positions: List<Float>, triangles: List<Int>, id: String, groups: List<VertexGroup>): SkeletonWeightMap {
            require(groups.all { it.mesh == id && it.kind == "bone" && it.weights.size * 2 == positions.size })
            require(groups.distinctBy { it.name }.size == groups.size)
            return SkeletonWeightMap(positions, triangles, id, groups.filter { group -> (0 until group.weights.size).any { group.weights[it] > 0f } }.sortedBy { it.name }, null)
        }

        private fun fromRows(id: String, positions: List<Float>, triangles: List<Int>, rows: List<Map<String, Float>>): SkeletonWeightMap {
            require(rows.size * 2 == positions.size)
            val names = rows.flatMapTo(linkedSetOf()) { it.keys }
            if (rows.any { row -> row.keys.toList() != row.keys.sorted() || row.any { (name, weight) -> weight !in 0f..1f || weight == 0f || name.any(Char::isISOControl) } })
                return SkeletonWeightMap(positions, triangles, id, emptyList(), rows)
            val groups = names.map { name -> VertexGroup(name, id, "bone", Floats.wrap(FloatArray(rows.size) { rows[it][name] ?: 0f })) }
            return fromBoneGroups(positions, triangles, id, groups)
        }

        fun fromJson(id: String, o: JsonObject) = fromRows(
            id,
            o.getValue("positions").jsonArray.map { it.jsonPrimitive.float },
            o.getValue("triangles").jsonArray.map { it.jsonPrimitive.int },
            o.getValue("weights").jsonArray.map { row -> row.jsonObject.mapValues { it.value.jsonPrimitive.float } },
        )
    }
}
