/** Multilinear sampling helpers for geometry and channel keyform grids. */
package io.github.psd2live.rig.model

import io.github.psd2live.format.eval.EPS_KEY as IR_EPS_KEY
import io.github.psd2live.format.eval.EPS_SPAN as IR_EPS_SPAN
import io.github.psd2live.format.eval.bindBracket as irBindBracket

const val EPS_KEY: Float = IR_EPS_KEY

const val EPS_SPAN: Float = IR_EPS_SPAN

data class AxisBracket(val index: Int, val fraction: Float)

data class WeightedCell(val linearIndex: Int, val weight: Float)

fun bindBracket(keys: FloatArray, value: Float): AxisBracket? =
	irBindBracket(keys, value)?.let { AxisBracket(it.index, it.fraction) }

fun gridCorners(grid: KeyformGrid<*>, paramValue: (ParameterId) -> Float): List<WeightedCell>? {
	var corners = mutableListOf(WeightedCell(0, 1f))
	var stride = 1
	for (axis in grid.axes) {
		val bracket = bindBracket(axis.keys, paramValue(axis.parameterId)) ?: return null
		if (bracket.fraction > 0f) {
			val next = ArrayList<WeightedCell>(corners.size * 2)
			for (corner in corners) {
				next.add(
					WeightedCell(
						corner.linearIndex + bracket.index * stride,
						corner.weight * (1f - bracket.fraction),
					),
				)
				next.add(
					WeightedCell(
						corner.linearIndex + (bracket.index + 1) * stride,
						corner.weight * bracket.fraction,
					),
				)
			}
			corners = next
		} else {
			for (cornerIndex in corners.indices) {
				val corner = corners[cornerIndex]
				corners[cornerIndex] = WeightedCell(corner.linearIndex + bracket.index * stride, corner.weight)
			}
		}
		stride *= axis.keys.size
	}
	return corners
}

fun <TForm> cellsByLinearIndex(grid: KeyformGrid<TForm>): Map<Int, KeyformCell<TForm>> = grid.cellsByLinearIndex

fun meshGridDefaultDeltas(drawable: Drawable, defaultValue: (ParameterId) -> Float): FloatArray? {
	val grid = drawable.geometryGrid ?: return null
	val defaultCorners = gridCorners(grid, defaultValue) ?: return null
	val deltas = FloatArray(grid.cells.firstOrNull()?.form?.positionDeltas?.size ?: 0)
	val byLinearIndex = cellsByLinearIndex(grid)
	for (corner in defaultCorners) {
		val form = byLinearIndex[corner.linearIndex]?.form ?: continue
		for (componentIndex in deltas.indices) {
			deltas[componentIndex] += corner.weight * form.positionDeltas[componentIndex]
		}
	}
	return deltas
}

fun warpControlPointsAt(grid: KeyformGrid<WarpLatticeForm>?, paramValue: (ParameterId) -> Float): FloatArray? {
	if (grid == null) {
		return null
	}
	val corners = gridCorners(grid, paramValue) ?: return null
	val byLinearIndex = cellsByLinearIndex(grid)
	var blended: FloatArray? = null
	for (corner in corners) {
		val form = byLinearIndex[corner.linearIndex]?.form ?: continue
		val target = blended ?: FloatArray(form.controlPoints.size).also { blended = it }
		for (componentIndex in target.indices) {
			target[componentIndex] += corner.weight * form.controlPoints[componentIndex]
		}
	}
	return blended
}

fun rotationFormAt(grid: KeyformGrid<RotationPivotForm>?, paramValue: (ParameterId) -> Float): RotationPivotForm? {
	if (grid == null) {
		return null
	}
	val corners = gridCorners(grid, paramValue) ?: return null
	val byLinearIndex = cellsByLinearIndex(grid)
	var originX = 0f
	var originY = 0f
	var angle = 0f
	var scale = 0f
	var resolvedAnyCell = false
	for (corner in corners) {
		val form = byLinearIndex[corner.linearIndex]?.form ?: continue
		resolvedAnyCell = true
		originX += corner.weight * form.originX
		originY += corner.weight * form.originY
		angle += corner.weight * form.angle
		scale += corner.weight * form.scale
	}
	if (!resolvedAnyCell) {
		return null
	}
	return RotationPivotForm(originX, originY, angle, scale)
}

fun ChannelGrids.scalarAt(
	channel: FormChannel,
	staticValue: Float,
	paramValue: (ParameterId) -> Float,
	override: ChannelValue? = null,
): Float = scalarOrNull(channel, paramValue, override) ?: staticValue

fun ChannelGrids.colorAt(
	channel: FormChannel,
	staticValue: ColorRgb,
	paramValue: (ParameterId) -> Float,
	override: ChannelValue? = null,
): ColorRgb {
	(override as? ChannelValue.Color)?.let { pending -> return pending.color }
	val grid = this[channel] ?: return staticValue
	val corners = gridCorners(grid, paramValue) ?: return staticValue
	val cells = cellsByLinearIndex(grid)
	var red = 0f
	var green = 0f
	var blue = 0f
	var contributed = false
	for (corner in corners) {
		val color = (cells[corner.linearIndex]?.form as? ChannelValue.Color)?.color ?: continue
		contributed = true
		red += corner.weight * color.red
		green += corner.weight * color.green
		blue += corner.weight * color.blue
	}
	return if (contributed) ColorRgb(red, green, blue) else staticValue
}

fun ChannelGrids.flagAt(
	channel: FormChannel,
	staticValue: Boolean,
	paramValue: (ParameterId) -> Float,
	override: ChannelValue? = null,
): Boolean {
	(override as? ChannelValue.Flag)?.let { pending -> return pending.flag }
	val grid = this[channel] ?: return staticValue
	val corners = gridCorners(grid, paramValue) ?: return staticValue
	val floorCorner = corners.firstOrNull() ?: return staticValue
	val cells = cellsByLinearIndex(grid)
	return (cells[floorCorner.linearIndex]?.form as? ChannelValue.Flag)?.flag ?: staticValue
}

fun ChannelGrids.scalarOrNull(
	channel: FormChannel,
	paramValue: (ParameterId) -> Float,
	override: ChannelValue? = null,
): Float? {
	(override as? ChannelValue.Scalar)?.let { pending -> return pending.value }
	val grid = this[channel] ?: return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val cells = cellsByLinearIndex(grid)
	var total = 0f
	var contributed = false
	for (corner in corners) {
		val value = (cells[corner.linearIndex]?.form as? ChannelValue.Scalar)?.value ?: continue
		contributed = true
		total += corner.weight * value
	}
	return if (contributed) total else null
}

fun ChannelGrids.allAxes(): List<KeyformAxis> = gridsByChannel.values.flatMap { grid -> grid.axes }
