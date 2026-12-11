package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.model.DeformPath
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.PathPoint
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TilePlacement
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Independent legacy outline transition, including the opening and its attached ribbons. */
class MouthOutlineLegacyCandidate {
    /** Unbound source vertices and their correspondence to the preceding scaffold. */
    data class NeutralOwner(
        val parent: String?,
        val mesh: MeshGeometry,
        val sourcePoints: FloatArray,
        val frame: ModifierSourceBounds,
        val aperture: ModifierSourceBounds,
        val texture: TextureFrame,
    ) {
        init {
            require(sourcePoints.size == mesh.positions.size && sourcePoints.all(Float::isFinite))
        }
    }

    data class TextureFrame(
        val placement: TilePlacement?,
        val width: Int,
        val height: Int,
        val offsetX: Float,
        val offsetY: Float,
        val scaleX: Float,
        val scaleY: Float,
    ) {
        fun bind(offsets: FloatArray): FloatArray = FloatArray(offsets.size).also { uvs ->
            for (index in offsets.indices step 2) {
                val x = (offsets[index] - offsetX) * scaleX
                val y = (offsets[index + 1] - offsetY) * scaleY
                val pixel = placement?.let { atlasPixel(it, x, y) }
                uvs[index] = (pixel?.first ?: x) / width
                uvs[index + 1] = (pixel?.second ?: y) / height
            }
        }

        private fun atlasPixel(placement: TilePlacement, layerX: Float, layerY: Float): Pair<Float, Float> {
            val radians = placement.rotation.toDouble() * PI / 180.0
            val cosine = cos(radians)
            val sine = sin(radians)
            val scaledX = layerX * placement.scaleX
            val scaledY = layerY * placement.scaleY
            return ((cosine * scaledX - sine * scaledY).toFloat() + placement.x) to
                ((sine * scaledX + cosine * scaledY).toFloat() + placement.y)
        }
    }

    fun changes(
        input: ModifierEvaluationInput,
        instance: RigModifierInstance,
        neutralOwners: Map<String, NeutralOwner>,
        checkpoint: () -> Unit = {},
        outline: ModifierAlgorithmContext = input.context,
        retainParentFrame: Boolean = false,
    ): ModifierModelChanges {
        val captured = MouthOutlineInputs.decode(outline)
        require(captured.targets.keys == neutralOwners.keys)
        require(captured.targets.values.all { it.fittedProvider == null && !it.headOnMesh }) {
            "Legacy outline owner requires a legacy mouth without mesh-local head motion"
        }
        if (captured.targets.isEmpty()) return ModifierModelChanges()
        val before = captured.targets.keys.associateWith { requireNotNull(input.mesh(it)) }
        val glues = input.glues
        val model = RigIR(input.canvas, input.parameters, parts = input.parts, deformers = input.deformers,
            meshes = before.values.toList(), glues = glues)
        val changes = MouthOutlineAlgorithm().changes(model, instance, outline, checkpoint)
        val live = model.copy(parts = emptyList(), deformers = emptyList(), glues = emptyList())
        val authoring = input.authoring
        val updates = mutableListOf<ModifierObjectUpdate<Mesh>>()
        val paths = mutableListOf<DeformPath>()
        for (actual in live.meshes) {
            checkpoint()
            val id = actual.id
            val target = captured.targets.getValue(id)
            if (!target.contourOwner || target.rasterColumns.isEmpty() || target.sides.isEmpty()) continue
            val topology = captured.topology(target, checkpoint)
            val contour = MouthContour.ownerContour(topology.positions, topology.triangles) ?: continue
            val source = captured.artwork.layerForTarget(id)
            val neutral = neutralOwners.getValue(id)
            require(actual.parent == neutral.parent) { "Outline owner frame changed: $id" }
            val unbound = MouthOutlineOwner.mesh(contour, target.frame, source.left, source.top,
                source.width.toFloat(), source.height.toFloat(), target::toCanvas)
            val transform = frameTransform(neutral, target, retainParentFrame)
            val points = if (neutral.parent == null) contour.positions else transform?.positions(unbound.positions.shared()) ?: unbound.positions.shared()
            val mesh = MeshGeometry(Floats.wrap(points), Floats.wrap(neutral.texture.bind(unbound.uvs.shared())), unbound.indices)
            val curve = captured.curve.points.map { it.x to it.y }
            val previousMotion = MouthOutlineMotion(neutral.aperture, curve, captured.tuning)
            val desiredMotion = MouthOutlineMotion(target.aperture, curve, captured.tuning)
            val previous = actual.copy(geometry = neutral.mesh, shapes = emptyList(),
                offsets = MouthOutlineLegacyOwner.grid(neutral.sourcePoints, neutral.frame, previousMotion, false, checkpoint))
            val grid = MouthOutlineLegacyOwner.grid(contour.positions, target.frame, desiredMotion, true, checkpoint)
            val desired = previous.copy(geometry = mesh, offsets = if (transform == null) grid else KeyGrid(grid.axes,
                grid.cells.map { KeyCell(it.coordinate, meshOffsets(transform.offsets(it.form.deltas.shared()))) }))
            val hasSidecars = authoring.paths.any { it.mesh == id } || authoring.vertexGroups.any { it.mesh == id } ||
                glues.any { it.meshA == id || it.meshB == id }
            val updated = MouthOutlineLegacyOwner.merge(live, actual, previous, desired, hasSidecars, checkpoint)
            val output = actual.copy(geometry = updated.geometry, offsets = updated.offsets)
            if (output != actual) updates += ModifierObjectUpdate(actual, output)
            val ownerMesh = requireNotNull(updated.geometry)
            paths += MouthOutlineOwner.paths(source.id, unbound).map { path ->
                val points = path.points.map { point ->
                    val bound = if (ownerMesh === mesh) point else {
                        val uv = mesh.uvs.shared()
                        fun at(axis: Int) = uv[point.a * 2 + axis] * point.wa +
                            uv[point.b * 2 + axis] * point.wb + uv[point.c * 2 + axis] * point.wc
                        BindingPaths.bind(ownerMesh.uvs.shared(), ownerMesh.indices.shared(), at(0), at(1), point.corner)
                    }
                    PathPoint(bound.a, bound.b, bound.c, bound.wa, bound.wb, bound.wc, bound.corner)
                }
                val pathId = if (id == target.canonical) path.id else instance.outputId("mouth-owner-path:$id:${path.id}")
                DeformPath(pathId, id, points, path.width, path.hardness, path.closed, path.editLevel)
            }.filter { path ->
                val existing = authoring.paths.singleOrNull { it.id == path.id }
                require(existing == null || existing.mesh == id) { "Outline owner path ID collides with another mesh: ${path.id}" }
                existing == null
            }
        }
        val owners = updates.associate { it.after.id to it.after }
        return changes.copy(
            meshes = ModifierObjectChanges(updated = updates),
            authoring = if (paths.isEmpty()) null else ModifierFieldChange(authoring, authoring.copy(paths = authoring.paths + paths)),
            rasters = changes.rasters.map { raster ->
                val id = raster.owner.id
                val owner = owners[id] ?: raster.owner
                val transform = frameTransform(neutralOwners.getValue(id), captured.targets.getValue(id), retainParentFrame)
                val ribbon = transform?.mesh(raster.mesh) ?: raster.mesh
                ModifierRasterOutput(owner, ribbon, raster.layer, raster.pixels, raster.paths, raster.uvSpace)
            },
        )
    }

    private fun frameTransform(neutral: NeutralOwner, target: MouthOutlineInputs.Target, retain: Boolean): FrameTransform? =
        if (retain && neutral.parent != null && neutral.frame != target.frame) FrameTransform(target.frame, neutral.frame) else null

    /** Affine change of normalization, with the preceding parent deformer left in place. */
    private class FrameTransform(from: ModifierSourceBounds, to: ModifierSourceBounds) {
        private val width = (to.right - to.left).coerceAtLeast(1e-4f)
        private val height = (to.bottom - to.top).coerceAtLeast(1e-4f)
        private val scaleX = (from.right - from.left).coerceAtLeast(1e-4f) / width
        private val scaleY = (from.bottom - from.top).coerceAtLeast(1e-4f) / height
        private val offsetX = (from.left - to.left) / width
        private val offsetY = (from.top - to.top) / height

        fun positions(values: FloatArray) = FloatArray(values.size) { i ->
            if (i % 2 == 0) values[i] * scaleX + offsetX else values[i] * scaleY + offsetY
        }

        fun offsets(values: FloatArray) = FloatArray(values.size) { i ->
            values[i] * if (i % 2 == 0) scaleX else scaleY
        }

        fun mesh(mesh: Mesh): Mesh {
            val geometry = requireNotNull(mesh.geometry)
            require(mesh.shapes.isEmpty()) { "Legacy outline ribbon cannot carry mesh-local blend shapes" }
            return mesh.copy(geometry = geometry.copy(positions = Floats.wrap(positions(geometry.positions.shared()))),
                offsets = mesh.offsets?.let { grid ->
                    grid.copy(cells = grid.cells.map { cell ->
                        cell.copy(form = cell.form.copy(deltas = Floats.wrap(offsets(cell.form.deltas.shared()))))
                    })
                })
        }
    }
}
