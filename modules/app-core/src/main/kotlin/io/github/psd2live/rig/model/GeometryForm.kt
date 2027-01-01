/** Geometry keyform payload types for mesh deltas, warp lattices, and rotation pivots. */
package io.github.psd2live.rig.model

class MeshDeltaForm(val positionDeltas: FloatArray)

class WarpLatticeForm(val controlPoints: FloatArray)

class RotationPivotForm(
	val originX: Float,
	val originY: Float,
	val angle: Float,
	val scale: Float,
)
