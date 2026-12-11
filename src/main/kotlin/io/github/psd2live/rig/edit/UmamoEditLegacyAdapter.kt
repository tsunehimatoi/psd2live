package io.github.psd2live.rig.edit

import io.github.psd2live.format.eval.VertexSource as IrVertexSource
import org.umamo.edit.VertexSource as UmamoVertexSource

/**
 * Temporary Phase 2B adapter converting `io.github.psd2live.rig.edit.VertexSource` to
 * `org.umamo.edit.VertexSource` for `:algorithms:binding.GeometryResidual` until Phase 2C merges.
 */
fun VertexSource.toUmamo(): UmamoVertexSource = when (this) {
	is VertexSource.FromOld -> UmamoVertexSource.FromOld(oldIndex)
	is VertexSource.AverageOf -> UmamoVertexSource.AverageOf(oldIndices)
	is VertexSource.LerpOf -> UmamoVertexSource.LerpOf(oldA, oldB, t)
	is VertexSource.BarycentricOf -> UmamoVertexSource.BarycentricOf(oldA, oldB, oldC, wa, wb, wc)
	is VertexSource.WeightedOf -> UmamoVertexSource.WeightedOf(indices, weights)
}

fun VertexSource.toIr(): IrVertexSource = when (this) {
	is VertexSource.FromOld -> IrVertexSource.FromOld(oldIndex)
	is VertexSource.AverageOf -> IrVertexSource.AverageOf(oldIndices)
	is VertexSource.LerpOf -> IrVertexSource.LerpOf(oldA, oldB, t)
	is VertexSource.BarycentricOf -> IrVertexSource.BarycentricOf(oldA, oldB, oldC, wa, wb, wc)
	is VertexSource.WeightedOf -> IrVertexSource.WeightedOf(indices, weights)
}
