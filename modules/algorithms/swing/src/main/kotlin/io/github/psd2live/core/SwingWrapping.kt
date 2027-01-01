/**
 * Wraps target meshes in tight Warp lattices for swing deformations.
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.swing.*
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

/** Pure mesh wrapping shared by editor commands and the standalone algorithm. */
object SwingWrapping {
    data class Wrapped(val model: RigIR, val commands: List<JsonObject>, val targets: List<String>)

    /** [model] with [edit]'s mesh targets wrapped, the wrap commands, and the targets as Warps. */
    fun wrap(model: RigIR, edit: RigSwingEdit): Wrapped {
        val deformerTargets = mutableListOf<String>()
        val meshes = mutableListOf<Mesh>()
        for (target in edit.targets) {
            when (model.deformers.firstOrNull { it.id == target }) {
                is Deformer.Warp -> deformerTargets += target
                is Deformer.Rotation -> error("Swing needs a Warp or a mesh, not rotation $target")
                null -> meshes += requireNotNull(model.meshes.firstOrNull { it.id == target }) { "Swing target not found: $target" }
            }
        }
        var current = model
        val commands = mutableListOf<JsonObject>()
        val created = mutableListOf<String>()
        for ((_, group) in meshes.groupBy { it.parent }) {
            val points = group.flatMap { d ->
                val mesh = requireNotNull(d.geometry) { "Mesh ${d.id} has no geometry" }
                val base = mesh.positions.shared()
                listOf(base) + d.offsets?.cells.orEmpty().map { cell ->
                    val deltas = cell.form.deltas.shared()
                    FloatArray(base.size) { base[it] + deltas[it] }
                }
            }
            val bounds = bounds(points)
            val tall = bounds[3] >= bounds[2]
            var id = "Warp_Swing_${edit.id}"
            var n = 2
            while (current.deformers.any { it.id == id }) id = "Warp_Swing_${edit.id}_${n++}"
            val command = buildJsonObject {
                put("op", "canvas_create_warp"); put("id", id); put("name", edit.name)
                put("rows", if (tall) 6 else 3); put("columns", if (tall) 3 else 6)
                put("add_to", "parent_of_selected")
                putJsonArray("meshes") { group.forEach { add(it.id) } }
                // Explicit bounds keep the lattice tight on the art, so its top edge is the art's top.
                putJsonObject("bounds") {
                    put("x", bounds[0] - bounds[2] * 0.05f); put("y", bounds[1] - bounds[3] * 0.05f)
                    put("w", bounds[2] * 1.1f); put("h", bounds[3] * 1.1f)
                }
            }
            current = createWarp(current, command)
            commands += command
            created += id
        }
        return Wrapped(current, commands, (deformerTargets + created).distinct())
    }

    private fun createWarp(model: RigIR, edit: JsonObject): RigIR {
        val id = edit.getValue("id").jsonPrimitive.content
        require(model.deformers.none { it.id == id })
        val ids = edit.getValue("meshes").jsonArray.map { it.jsonPrimitive.content }.toSet()
        val meshes = model.meshes.filter { it.id in ids }
        require(meshes.size == ids.size && meshes.isNotEmpty() && meshes.all { it.geometry != null })
        require(meshes.map { it.parent }.distinct().size == 1)
        val parent = meshes.first().parent
        val partId = parent?.let { p -> model.deformers.firstOrNull { it.id == p }?.part }
            ?: partIdOfMesh(model, meshes.first().id)
        require(partId == null || model.parts.any { it.id == partId })
        val rows = edit.getValue("rows").jsonPrimitive.int
        val cols = edit.getValue("columns").jsonPrimitive.int
        val box = edit.getValue("bounds").jsonObject
        val x = box.getValue("x").jsonPrimitive.float
        val y = box.getValue("y").jsonPrimitive.float
        val w = box.getValue("w").jsonPrimitive.float
        val h = box.getValue("h").jsonPrimitive.float
        require(listOf(x, y, w, h).all(Float::isFinite) && w > 1e-6f && h > 1e-6f)
        val points = (0..rows).flatMap { r -> (0..cols).flatMap { c -> listOf(x + c * w / cols, y + r * h / rows) } }.toFloatArray()
        val warp = Deformer.Warp(id, edit.getValue("name").jsonPrimitive.content, parent, partId, rows, cols, true, KeyGrid.single(LatticePoints(Floats.wrap(points))))
        return model.copy(
            deformers = model.deformers + warp,
            meshes = model.meshes.map { m ->
                if (m.id !in ids) m else {
                    val geo = m.geometry!!
                    val base = geo.positions.shared()
                    m.copy(
                        parent = warp.id,
                        geometry = MeshGeometry(
                            Floats.wrap(FloatArray(base.size) { j -> if (j % 2 == 0) (base[j] - x) / w else (base[j] - y) / h }),
                            geo.uvs,
                            geo.indices,
                        ),
                        offsets = m.offsets?.let { grid ->
                            KeyGrid(
                                grid.axes,
                                grid.cells.map { cell ->
                                    val deltas = cell.form.deltas.shared()
                                    KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(FloatArray(deltas.size) { j -> deltas[j] / if (j % 2 == 0) w else h })))
                                },
                            )
                        },
                        shapes = m.shapes.map { binding ->
                            binding.copy(
                                shapes = binding.shapes.map { form ->
                                    form?.let {
                                        val deltas = it.deltas.shared()
                                        MeshShape(
                                            Floats.wrap(FloatArray(deltas.size) { j -> deltas[j] / if (j % 2 == 0) w else h }),
                                            it.drawOrder, it.opacity, it.multiply, it.screen,
                                        )
                                    }
                                },
                            )
                        },
                    )
                }
            },
        ).withDerivedRenderRoot()
    }

    private fun partIdOfMesh(model: RigIR, meshId: String): String? {
        val partById = model.parts.associateBy { it.id }
        fun walk(children: List<ChildRef>, parent: String?): String? {
            for (child in children) {
                when (child) {
                    is ChildRef.MeshRef -> if (child.id == meshId) return parent
                    is ChildRef.PartRef -> partById[child.id]?.let { walk(it.children, child.id) }?.let { return it }
                }
            }
            return null
        }
        return walk(model.rootChildren, null)
    }

    private fun bounds(arrays: List<FloatArray>): FloatArray {
        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
        arrays.forEach { points ->
            require(points.size % 2 == 0 && points.all(Float::isFinite))
            for (i in points.indices step 2) {
                minX = minOf(minX, points[i]); maxX = maxOf(maxX, points[i])
                minY = minOf(minY, points[i + 1]); maxY = maxOf(maxY, points[i + 1])
            }
        }
        require(minX.isFinite() && minY.isFinite())
        return floatArrayOf(minX, minY, (maxX - minX).coerceAtLeast(1e-6f), (maxY - minY).coerceAtLeast(1e-6f))
    }
}
