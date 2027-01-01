/** Applies captured automatic simulation vertex weights with spatial resampling and fallbacks. */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.simulation.VertexGroupKind
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.VertexGroup
import kotlinx.serialization.json.*

/** Captured automatic weights belong to the simulation; existing authored groups take precedence. */
object RigSimulationWeights {
    const val REST_POSITIONS_KEY = "rest_positions"

    fun apply(model: RigIR, config: JsonObject): RigIR {
        var result = model
        val simKind = config["kind"]?.jsonPrimitive?.contentOrNull?.lowercase()
        for (raw in config["automatic_weights"]?.jsonArray.orEmpty()) {
            val command = raw.jsonObject
            val target = command.getValue("target").jsonPrimitive.content.removePrefix("mesh:")
            require(command["op"]?.jsonPrimitive?.content == "vertex_group_put" &&
                config.getValue("targets").jsonArray.any { it.jsonPrimitive.content == target }) {
                "Automatic simulation weights must address the captured simulation meshes"
            }
            val name = command.getValue("name").jsonPrimitive.content
            if (result.authoring.vertexGroups.any { it.mesh == target && it.name == name }) continue
            require(command.getValue("target").jsonPrimitive.content.startsWith("mesh:")) { "Vertex groups belong to an ArtMesh" }
            val kindName = command.getValue("kind").jsonPrimitive.content
            if (kindName.lowercase() in VertexGroupKind.RETIRED) continue
            val mesh = requireNotNull(result.meshes.singleOrNull { it.id == target }?.geometry) { "Mesh not found: $target" }
            val vertexCount = mesh.positions.size / 2
            val kind = VertexGroupKind.parse(kindName)
            val stored = command.getValue("weights").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
            val weights = resolveWeights(stored, command[REST_POSITIONS_KEY]?.jsonArray, mesh, vertexCount, kind, simKind)
            val group = VertexGroup(name, target, kind.jsonName, Floats.of(weights))
            result = result.copy(authoring = result.authoring.copy(vertexGroups = result.authoring.vertexGroups + group))
        }
        return result
    }

    /** Normalized [0, 1] bounding-box vertex coordinates for spatial weight resampling across topology changes. */
    fun normalizedRestPositions(positions: FloatArray): FloatArray {
        val count = positions.size / 2
        if (count == 0) return FloatArray(0)
        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until count) {
            val x = positions[i * 2]; val y = positions[i * 2 + 1]
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
        }
        val spanX = (maxX - minX).coerceAtLeast(1e-4f)
        val spanY = (maxY - minY).coerceAtLeast(1e-4f)
        return FloatArray(count * 2) { i ->
            if (i % 2 == 0) ((positions[i] - minX) / spanX).coerceIn(0f, 1f)
            else ((positions[i] - minY) / spanY).coerceIn(0f, 1f)
        }
    }

    private fun resolveWeights(
        stored: FloatArray,
        restPositionsJson: JsonArray?,
        mesh: MeshGeometry,
        vertexCount: Int,
        kind: VertexGroupKind,
        simKind: String?,
    ): FloatArray {
        if (stored.size == vertexCount) return stored
        if (vertexCount == 0) return FloatArray(0)
        // Priority 1: Spatial resampling using captured normalized rest positions.
        if (restPositionsJson != null && restPositionsJson.size == stored.size * 2 && stored.isNotEmpty()) {
            val refPos = FloatArray(restPositionsJson.size) { restPositionsJson[it].jsonPrimitive.float }
            val curPos = normalizedRestPositions(mesh.positions.shared())
            return resampleSpatial(stored, refPos, curPos, vertexCount)
        }
        // Priority 2: Deterministic geometric fallback for legacy unseeded archives whose mesh drifted.
        return fallbackPresetWeights(mesh, vertexCount, kind, simKind)
    }

    private fun resampleSpatial(
        sourceWeights: FloatArray,
        sourcePositions: FloatArray,
        targetPositions: FloatArray,
        targetCount: Int,
    ): FloatArray {
        val srcCount = sourceWeights.size
        val out = FloatArray(targetCount)
        for (v in 0 until targetCount) {
            val tx = targetPositions[v * 2]
            val ty = targetPositions[v * 2 + 1]
            var d0 = Float.POSITIVE_INFINITY; var i0 = 0
            var d1 = Float.POSITIVE_INFINITY; var i1 = 0
            var d2 = Float.POSITIVE_INFINITY; var i2 = 0
            for (s in 0 until srcCount) {
                val dx = sourcePositions[s * 2] - tx
                val dy = sourcePositions[s * 2 + 1] - ty
                val d2sq = dx * dx + dy * dy
                if (d2sq < d0) {
                    d2 = d1; i2 = i1
                    d1 = d0; i1 = i0
                    d0 = d2sq; i0 = s
                } else if (d2sq < d1) {
                    d2 = d1; i2 = i1
                    d1 = d2sq; i1 = s
                } else if (d2sq < d2) {
                    d2 = d2sq; i2 = s
                }
            }
            out[v] = if (d0 <= 1e-10f || srcCount == 1) {
                sourceWeights[i0]
            } else {
                var wSum = 1f / d0
                var vSum = sourceWeights[i0] * wSum
                if (srcCount >= 2 && d1.isFinite()) {
                    val w = 1f / d1; wSum += w; vSum += sourceWeights[i1] * w
                }
                if (srcCount >= 3 && d2.isFinite()) {
                    val w = 1f / d2; wSum += w; vSum += sourceWeights[i2] * w
                }
                (vSum / wSum).coerceIn(0f, 1f)
            }
        }
        return out
    }

    private fun fallbackPresetWeights(
        mesh: MeshGeometry,
        vertexCount: Int,
        kind: VertexGroupKind,
        simKind: String?,
    ): FloatArray {
        val positions = mesh.positions.shared()
        val indices = mesh.indices.shared()
        val hair = simKind == "hair"
        // Compute normalized vertical parameter t in [0, 1] (0 = top/root, 1 = bottom/tip).
        val t = FloatArray(vertexCount)
        if (hair && indices.size >= 3) {
            val parent = IntArray(vertexCount) { it }
            fun root(v: Int): Int {
                var r = v
                while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }
                return r
            }
            for (i in 0 until indices.size / 3 * 3 step 3) {
                val a = indices[i]; val b = indices[i + 1]; val c = indices[i + 2]
                if (a in 0 until vertexCount && b in 0 until vertexCount && c in 0 until vertexCount) {
                    val ra = root(a)
                    parent[root(b)] = ra
                    parent[root(c)] = ra
                }
            }
            for (island in (0 until vertexCount).groupBy(::root).values) {
                val top = island.minOf { positions[it * 2 + 1] }
                val len = (island.maxOf { positions[it * 2 + 1] } - top).coerceAtLeast(1e-4f)
                for (v in island) t[v] = ((positions[v * 2 + 1] - top) / len).coerceIn(0f, 1f)
            }
        } else {
            var minY = Float.POSITIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for (v in 0 until vertexCount) {
                val y = positions[v * 2 + 1]
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            val len = (maxY - minY).coerceAtLeast(1e-4f)
            for (v in 0 until vertexCount) t[v] = ((positions[v * 2 + 1] - minY) / len).coerceIn(0f, 1f)
        }
        val (solid, fade) = if (hair) 0.10f to 0.16f else 0.08f to 0.22f
        return FloatArray(vertexCount) { v ->
            val loose = smoothstep(solid, solid + fade, t[v])
            when (kind) {
                VertexGroupKind.PIN -> (1f - loose).coerceIn(0f, 1f)
                VertexGroupKind.MASS -> (0.6f + 0.4f * loose).coerceIn(0f, 1f)
                VertexGroupKind.WIND -> loose.coerceIn(0f, 1f)
                else -> loose.coerceIn(0f, 1f)
            }
        }
    }

    private fun smoothstep(from: Float, to: Float, x: Float): Float {
        val u = ((x - from) / (to - from).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        return u * u * (3f - 2f * u)
    }
}
