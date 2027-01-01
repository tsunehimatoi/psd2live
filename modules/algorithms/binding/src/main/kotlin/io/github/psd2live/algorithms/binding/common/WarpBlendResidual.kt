/** Reuses mesh morph transport to merge residual blend shapes for warp deformer lattices. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.eval.warpControlPointsAt
import io.github.psd2live.format.model.*

/** Reuse the mesh morph transport for a Warp's control-point inventory in its parent's coordinate space. */
object WarpBlendResidual {
    fun warp(current: RigIR, previous: RigIR, desired: RigIR, actual: Deformer.Warp, before: Deformer.Warp,
             next: Deformer.Warp, result: Deformer.Warp, scratch: String, checkpoint: () -> Unit): List<BlendBinding<LatticeShape>> {
        if (actual.shapes.isEmpty() && before.shapes.isEmpty() && next.shapes.isEmpty()) return emptyList()
        fun synthetic(model: RigIR, warp: Deformer.Warp): RigIR {
            require(model.meshes.none { it.id == scratch }) { "Generated Warp morph scratch ID collision" }
            val defaults = model.parameters.associate { it.id to it.default }
            val points = requireNotNull(warpControlPointsAt(warp.lattice) { defaults[it] ?: 0f })
            fun deltas(values: FloatArray): Floats {
                require(values.size == points.size) { "A generated Warp morph has stale lattice dimensions" }
                return Floats.wrap(FloatArray(values.size) { values[it] - points[it] })
            }
            val mesh = Mesh(scratch, warp.name, warp.parent, ColorBlend.NORMAL, AlphaBlend.OVER, emptyList(), false,
                MeshGeometry(Floats.wrap(points), Floats.wrap(FloatArray(points.size)), Ints.Empty),
                offsets = warp.lattice?.let { grid -> KeyGrid(grid.axes, grid.cells.map { KeyCell(it.coordinate, MeshOffsets(deltas(it.form.points.shared()))) }) },
                channels = warp.channels, opacity = warp.opacity, multiply = warp.multiply, screen = warp.screen,
                shapes = warp.shapes.map { binding -> BlendBinding(binding.parameter, binding.keys, binding.neutralIndex, binding.shapes.map { form -> form?.let {
                    MeshShape(deltas(it.points.shared()), RigIR.DEFAULT_DRAW_ORDER.toFloat(), opacity = it.opacity, multiply = it.multiply, screen = it.screen)
                } }, binding.limits) })
            return model.copy(meshes = model.meshes + mesh)
        }
        val authored = synthetic(current, actual)
        val completed = synthetic(current, result)
        val old = synthetic(previous, before); val following = synthetic(desired, next)
        val points = requireNotNull(completed.meshes.last().geometry).positions.shared()
        val sources = List(points.size / 2) { VertexSource.FromOld(it) }
        return MeshBlendResidual.merge(authored, completed, old, following, scratch, sources, sources, checkpoint).map { binding ->
            BlendBinding(binding.parameter, binding.keys, binding.neutralIndex, binding.shapes.map { form -> form?.let {
                val formDeltas = it.deltas.shared()
                LatticeShape(Floats.wrap(FloatArray(points.size) { i -> points[i] + formDeltas[i] }), it.opacity, it.multiply, it.screen)
            } }, binding.limits)
        }
    }
}
