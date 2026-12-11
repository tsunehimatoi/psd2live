package io.github.psd2live.rig.edit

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
