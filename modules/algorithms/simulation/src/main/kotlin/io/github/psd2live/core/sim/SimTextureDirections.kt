/**
 * Data model, topology hashing, JSON codec, and validation for painted cloth texture directions.
 */
package io.github.psd2live.core.sim

import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.math.abs
import kotlin.math.hypot

/** An unoriented line in the basis from the first triangle vertex to the other two. */
data class SimTriangleDirection(val triangle: Int, val u: Float, val v: Float) {
    init {
        require(triangle >= 0 && u.isFinite() && v.isFinite() && (u != 0f || v != 0f)) {
            "Texture direction needs a triangle and a finite nonzero axis"
        }
    }

    internal fun canonical(): SimTriangleDirection {
        val scale = maxOf(abs(u), abs(v))
        val x = u / scale
        val y = v / scale
        val sign = if (x < 0f || x == 0f && y < 0f) -1f else 1f
        return copy(u = if (x == 0f) 0f else sign * x, v = if (y == 0f) 0f else sign * y)
    }

    internal fun axis(rest: FloatArray, a: Int, b: Int, c: Int): Pair<Float, Float>? {
        val e1x = rest[2 * b].toDouble() - rest[2 * a]
        val e1y = rest[2 * b + 1].toDouble() - rest[2 * a + 1]
        val e2x = rest[2 * c].toDouble() - rest[2 * a]
        val e2y = rest[2 * c + 1].toDouble() - rest[2 * a + 1]
        val x = u * e1x + v * e2x
        val y = u * e1y + v * e2y
        val length = hypot(x, y)
        return if (length > 0.0 && length.isFinite()) (x / length).toFloat() to (y / length).toFloat() else null
    }
}

/** Empty triangle lists represent a clear in a patch and are omitted from saved settings. */
data class SimMeshTextureDirections(val mesh: String, val topology: String, val triangles: List<SimTriangleDirection>) {
    init {
        require(mesh.isNotBlank() && mesh.none(Char::isISOControl)) { "Texture directions require a mesh ID" }
        require(SimTextureDirections.isTopology(topology)) { "Unsupported texture direction topology: $topology" }
        require(triangles.size <= SimTextureDirections.MAX_TRIANGLES && triangles.map { it.triangle }.distinct().size == triangles.size) {
            "Texture directions require distinct triangles within the sample limit"
        }
    }
}

object SimTextureDirections {
    const val FIELD = "texture_directions"
    const val MAX_MESHES = 64
    const val MAX_TRIANGLES = 16384
    private val version1 = Regex("v1:[0-9a-f]{64}")

    internal fun isTopology(value: String): Boolean = version1.matches(value)

    /** Coordinates, UVs and atlas placement can change without altering vertex or triangle identity. */
    fun topology(mesh: MeshGeometry): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val word = ByteBuffer.allocate(Int.SIZE_BYTES)
        fun add(value: Int) {
            word.putInt(0, value)
            digest.update(word.array())
        }
        add(mesh.positions.size / 2)
        add(mesh.indices.size)
        mesh.indices.shared().forEach(::add)
        return "v1:" + HexFormat.of().formatHex(digest.digest())
    }

    internal fun decode(raw: JsonElement): List<SimMeshTextureDirections> {
        val entries = raw.jsonArray
        require(entries.size <= MAX_MESHES) { "Too many texture direction meshes" }
        var remaining = MAX_TRIANGLES
        return entries.map { value ->
            val entry = value.jsonObject
            val samples = entry.getValue("triangles").jsonArray
            require(samples.size <= remaining) { "Too many painted triangles" }
            remaining -= samples.size
            SimMeshTextureDirections(entry.getValue("mesh").jsonPrimitive.content, entry.getValue("topology").jsonPrimitive.content,
                samples.map { sample ->
                    val row = sample.jsonObject
                    SimTriangleDirection(row.getValue("triangle").jsonPrimitive.int, row.getValue("u").jsonPrimitive.float,
                        row.getValue("v").jsonPrimitive.float).canonical()
                }.sortedBy { it.triangle })
        }.also(::validateSize)
    }

    internal fun encode(fields: List<SimMeshTextureDirections>) = buildJsonArray {
        fields.sortedBy { it.mesh }.forEach { field ->
            addJsonObject {
                put("mesh", field.mesh)
                put("topology", field.topology)
                putJsonArray("triangles") {
                    field.triangles.sortedBy { it.triangle }.forEach { raw ->
                        val value = raw.canonical()
                        addJsonObject { put("triangle", value.triangle); put("u", value.u); put("v", value.v) }
                    }
                }
            }
        }
    }

    internal fun validateSize(fields: List<SimMeshTextureDirections>) {
        require(fields.size <= MAX_MESHES && fields.map { it.mesh }.distinct().size == fields.size &&
            fields.sumOf { it.triangles.size } <= MAX_TRIANGLES) { "Texture directions exceed the mesh or sample limit, or repeat a mesh" }
    }

    internal fun patch(saved: List<SimMeshTextureDirections>, raw: JsonElement?, targets: List<String>): List<SimMeshTextureDirections> {
        if (raw == null) return saved.filter { it.mesh in targets }
        val patches = decode(raw)
        if (patches.isEmpty()) return emptyList()
        require(patches.all { it.mesh in targets || it.triangles.isEmpty() }) { "Texture directions must address simulation target meshes" }
        val replaced = patches.mapTo(HashSet()) { it.mesh }
        return (saved.filter { it.mesh in targets && it.mesh !in replaced } + patches.filter { it.triangles.isNotEmpty() })
            .sortedBy { it.mesh }
    }

    /** Only supplied paint must match now. Older strokes may remain dormant after remeshing. */
    fun validatePaint(model: RigIR, edit: RigSimEdit, raw: JsonElement?) {
        if (raw == null) return
        for (field in decode(raw)) {
            if (field.triangles.isEmpty()) continue
            require(edit.kind == SimKind.CLOTH) { "Painting texture directions requires a cloth simulation" }
            val mesh = requireNotNull(model.meshes.firstOrNull { it.id == field.mesh }?.geometry) {
                "Texture direction mesh not found: ${field.mesh}"
            }
            require(field.mesh in edit.targets && matches(field, mesh)) {
                "Texture direction topology has changed for ${field.mesh}; capture the mesh again"
            }
        }
    }

    internal fun matches(field: SimMeshTextureDirections, mesh: MeshGeometry): Boolean =
        field.topology == topology(mesh) && field.triangles.all { it.triangle < mesh.indices.size / 3 }
}
