/** Linear interpolation and exact equality contracts for geometry and channel keyforms. */
package io.github.psd2live.rig.model

interface FormInterpolator<TForm> {
	fun interpolate(lower: TForm, upper: TForm, fraction: Float): TForm
	fun isExactlyEqual(left: TForm, right: TForm): Boolean
}

fun blendScalar(lower: Float, upper: Float, fraction: Float): Float = (1f - fraction) * lower + fraction * upper

fun blendComponents(lower: FloatArray, upper: FloatArray, fraction: Float): FloatArray {
	val length = minOf(lower.size, upper.size)
	val blended = FloatArray(length)
	for (componentIndex in 0 until length) {
		blended[componentIndex] = blendScalar(lower[componentIndex], upper[componentIndex], fraction)
	}
	return blended
}

object MeshDeltaInterpolator : FormInterpolator<MeshDeltaForm> {
	override fun interpolate(lower: MeshDeltaForm, upper: MeshDeltaForm, fraction: Float): MeshDeltaForm =
		MeshDeltaForm(blendComponents(lower.positionDeltas, upper.positionDeltas, fraction))

	override fun isExactlyEqual(left: MeshDeltaForm, right: MeshDeltaForm): Boolean =
		left.positionDeltas.contentEquals(right.positionDeltas)
}

object WarpLatticeInterpolator : FormInterpolator<WarpLatticeForm> {
	override fun interpolate(lower: WarpLatticeForm, upper: WarpLatticeForm, fraction: Float): WarpLatticeForm =
		WarpLatticeForm(blendComponents(lower.controlPoints, upper.controlPoints, fraction))

	override fun isExactlyEqual(left: WarpLatticeForm, right: WarpLatticeForm): Boolean =
		left.controlPoints.contentEquals(right.controlPoints)
}

object RotationPivotInterpolator : FormInterpolator<RotationPivotForm> {
	override fun interpolate(lower: RotationPivotForm, upper: RotationPivotForm, fraction: Float): RotationPivotForm =
		RotationPivotForm(
			originX = blendScalar(lower.originX, upper.originX, fraction),
			originY = blendScalar(lower.originY, upper.originY, fraction),
			angle = blendScalar(lower.angle, upper.angle, fraction),
			scale = blendScalar(lower.scale, upper.scale, fraction),
		)

	override fun isExactlyEqual(left: RotationPivotForm, right: RotationPivotForm): Boolean =
		left.originX == right.originX &&
			left.originY == right.originY &&
			left.angle == right.angle &&
			left.scale == right.scale
}

object ChannelValueInterpolator : FormInterpolator<ChannelValue> {
	override fun interpolate(lower: ChannelValue, upper: ChannelValue, fraction: Float): ChannelValue =
		when (lower) {
			is ChannelValue.Scalar -> {
				if (upper is ChannelValue.Scalar) {
					ChannelValue.Scalar(blendScalar(lower.value, upper.value, fraction))
				} else {
					lower
				}
			}

			is ChannelValue.Color -> {
				if (upper is ChannelValue.Color) {
					ChannelValue.Color(
						ColorRgb(
							blendScalar(lower.color.red, upper.color.red, fraction),
							blendScalar(lower.color.green, upper.color.green, fraction),
							blendScalar(lower.color.blue, upper.color.blue, fraction),
						),
					)
				} else {
					lower
				}
			}

			is ChannelValue.Flag -> lower
		}

	override fun isExactlyEqual(left: ChannelValue, right: ChannelValue): Boolean = left == right
}
