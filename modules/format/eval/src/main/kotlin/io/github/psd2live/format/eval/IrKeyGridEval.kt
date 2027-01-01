/** KeyGrid evaluation helpers: axis bracketing, multilinear corner weights, and channel/form sampling. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.Rgb

/** Key-coincidence snap tolerance: a parameter value within this distance of a key snaps to it. */
public const val EPS_KEY: Float = 0.001f

/** Minimum resolvable span between two adjacent keys on an axis; narrower spans yield fraction 0. */
public const val EPS_SPAN: Float = 0.0015f

/**
 * One axis's bracket of a parameter value: the lower key [index] and the [fraction] toward `index + 1`
 * (0 when snapped onto a key).
 */
public data class AxisBracket(public val index: Int, public val fraction: Float)

/**
 * A grid cell selected by the current parameters, addressed by its stride-folded [linearIndex], with
 * its multilinear [weight].
 */
public data class WeightedCell(public val linearIndex: Int, public val weight: Float)

/** This grid's per-axis strides (axis 0 fastest varying, stride 1). */
public fun KeyGrid<*>.strides(): IntArray {
	val result = IntArray(axes.size)
	var stride = 1
	for (axisIndex in axes.indices) {
		result[axisIndex] = stride
		stride *= axes[axisIndex].keys.size
	}
	return result
}

/** Folds a per-axis key-index [coordinate] into this grid's stride-ordered linear cell index. */
public fun KeyGrid<*>.linearIndexOf(coordinate: Ints): Int {
	val s = strides()
	var linearIndex = 0
	val axisCount = minOf(coordinate.size, s.size)
	for (axisIndex in 0 until axisCount) {
		linearIndex += coordinate[axisIndex] * s[axisIndex]
	}
	return linearIndex
}

/** Folds a per-axis key-index [coordinate] into this grid's stride-ordered linear cell index. */
public fun KeyGrid<*>.linearIndexOf(coordinate: IntArray): Int {
	val s = strides()
	var linearIndex = 0
	val axisCount = minOf(coordinate.size, s.size)
	for (axisIndex in 0 until axisCount) {
		linearIndex += coordinate[axisIndex] * s[axisIndex]
	}
	return linearIndex
}

/**
 * Brackets [value] against an axis's sorted [keys]. Returns null when the value is out of range,
 * otherwise the lower key index and the blend fraction toward the next key.
 */
public fun bindBracket(keys: Floats, value: Float): AxisBracket? = bindBracket(keys.shared(), value)

/**
 * Brackets [value] against an axis's sorted [keys]. Returns null when the value is out of range,
 * otherwise the lower key index and the blend fraction toward the next key.
 */
public fun bindBracket(keys: FloatArray, value: Float): AxisBracket? {
	val keyCount = keys.size
	if (keyCount <= 1) {
		if (keyCount == 0) return AxisBracket(0, 0f)
		return if (value > keys[0] - EPS_KEY && value < keys[0] + EPS_KEY) AxisBracket(0, 0f) else null
	}
	if (value < keys[0] - EPS_KEY || value >= keys[keyCount - 1] + EPS_KEY) {
		return null
	}
	if (value < keys[0] + EPS_KEY) {
		return AxisBracket(0, 0f)
	}
	var hi = 1
	while (hi < keyCount && keys[hi] + EPS_KEY <= value) {
		hi++
	}
	if (value <= keys[hi] - EPS_KEY) {
		val span = keys[hi] - keys[hi - 1]
		val fraction = if (span >= EPS_SPAN) (value - keys[hi - 1]) / span else 0f
		return AxisBracket(hi - 1, fraction)
	}
	return AxisBracket(hi, 0f)
}

/**
 * The multilinear corner set for [grid] at [paramValue], or null when any controlling axis is out of
 * range. Each fractional axis doubles the corner list and folds a stride-based linear cell index.
 */
public fun gridCorners(grid: KeyGrid<*>, paramValue: (String) -> Float): List<WeightedCell>? {
	var corners = mutableListOf(WeightedCell(0, 1f))
	var stride = 1
	for (axis in grid.axes) {
		val bracket = bindBracket(axis.keys, paramValue(axis.parameter)) ?: return null
		if (bracket.fraction > 0f) {
			val next = ArrayList<WeightedCell>(corners.size * 2)
			for (corner in corners) {
				next.add(WeightedCell(corner.linearIndex + bracket.index * stride, corner.weight * (1f - bracket.fraction)))
				next.add(WeightedCell(corner.linearIndex + (bracket.index + 1) * stride, corner.weight * bracket.fraction))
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

/** Indexes [grid]'s cells by their stride-folded linear index. */
public fun <F> cellsByLinearIndex(grid: KeyGrid<F>): Map<Int, KeyCell<F>> {
	val byIndex = HashMap<Int, KeyCell<F>>(grid.cells.size)
	for (cell in grid.cells) {
		val index = grid.linearIndexOf(cell.coordinate)
		val previous = byIndex.put(index, cell)
		if (previous != null) {
			throw IllegalArgumentException("keyform grid has two cells at linear index $index")
		}
	}
	return byIndex
}

/** The blended value of a scalar channel at [paramValue], or [staticValue] when untracked or out of range. */
public fun Channels.scalarAt(
	channel: Channel,
	staticValue: Float,
	paramValue: (String) -> Float,
	override: ChannelValue? = null,
): Float = scalarOrNull(channel, paramValue, override) ?: staticValue

/** The blended value of a scalar channel at [paramValue], or null when untracked or out of range. */
public fun Channels.scalarOrNull(
	channel: Channel,
	paramValue: (String) -> Float,
	override: ChannelValue? = null,
): Float? {
	(override as? ChannelValue.Scalar)?.let { return it.value }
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

/** The blended value of a color channel at [paramValue], or [staticValue] when untracked or out of range. */
public fun Channels.colorAt(
	channel: Channel,
	staticValue: Rgb,
	paramValue: (String) -> Float,
	override: ChannelValue? = null,
): Rgb {
	(override as? ChannelValue.Color)?.let { return it.color }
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
	return if (contributed) Rgb(red, green, blue) else staticValue
}

/** The value of a flag channel at [paramValue] (snapped to the floor cell), or [staticValue] when untracked or out of range. */
public fun Channels.flagAt(
	channel: Channel,
	staticValue: Boolean,
	paramValue: (String) -> Float,
	override: ChannelValue? = null,
): Boolean {
	(override as? ChannelValue.Flag)?.let { return it.value }
	val grid = this[channel] ?: return staticValue
	val corners = gridCorners(grid, paramValue) ?: return staticValue
	val floorCorner = corners.firstOrNull() ?: return staticValue
	val cells = cellsByLinearIndex(grid)
	return (cells[floorCorner.linearIndex]?.form as? ChannelValue.Flag)?.value ?: staticValue
}

/** Whether [channel] has a track holding any cell value other than [identity]. */
public fun Channels.varies(channel: Channel, identity: ChannelValue): Boolean =
	this[channel]?.cells?.any { cell -> cell.form != identity } ?: false

/** Every axis of every channel track, in channel order. */
public fun Channels.allAxes(): List<KeyAxis> = values.flatMap { it.axes }

/**
 * [mesh]'s grid form at [defaultValue] as position deltas vs the rest mesh (the shared blend-shape
 * delta reference), or null when ungridded or the default pose is out of range.
 */
public fun meshGridDefaultDeltas(mesh: Mesh, defaultValue: (String) -> Float): FloatArray? {
	val grid = mesh.offsets ?: return null
	val defaultCorners = gridCorners(grid, defaultValue) ?: return null
	val deltas = FloatArray(grid.cells.firstOrNull()?.form?.deltas?.size ?: 0)
	val byLinearIndex = cellsByLinearIndex(grid)
	for (corner in defaultCorners) {
		val form = byLinearIndex[corner.linearIndex]?.form ?: continue
		val count = minOf(deltas.size, form.deltas.size)
		for (componentIndex in 0 until count) {
			deltas[componentIndex] += corner.weight * form.deltas[componentIndex]
		}
	}
	return deltas
}

/** The lattice control points grid-blended at [paramValue], or null when unkeyed or out of range. */
public fun warpControlPointsAt(grid: KeyGrid<LatticePoints>?, paramValue: (String) -> Float): FloatArray? {
	if (grid == null) return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val byLinearIndex = cellsByLinearIndex(grid)
	var blended: FloatArray? = null
	for (corner in corners) {
		val form = byLinearIndex[corner.linearIndex]?.form ?: continue
		val target = blended ?: FloatArray(form.points.size).also { blended = it }
		val count = minOf(target.size, form.points.size)
		for (componentIndex in 0 until count) {
			target[componentIndex] += corner.weight * form.points[componentIndex]
		}
	}
	return blended
}

/** The rotation pivot transform grid-blended at [paramValue], or null when unkeyed or out of range. */
public fun rotationFormAt(grid: KeyGrid<Pivot>?, paramValue: (String) -> Float): Pivot? {
	if (grid == null) return null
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
		originX += corner.weight * form.x
		originY += corner.weight * form.y
		angle += corner.weight * form.angle
		scale += corner.weight * form.scale
	}
	return if (resolvedAnyCell) Pivot(originX, originY, angle, scale) else null
}
