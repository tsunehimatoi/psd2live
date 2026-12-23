package io.github.psd2live.targets.cubism.internal

import io.github.psd2live.format.model.*
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal const val PI_F: Float = 3.1415927f
private const val LATTICE_CENTRE: Float = 0.5f
private const val WARP_INVERSE_MAX_ITERATIONS = 20
private const val WARP_INVERSE_JACOBIAN_STEP = 1e-4f
private const val WARP_INVERSE_MAX_STEP = 0.5f

internal data class AxisBracket(val index: Int, val fraction: Float)
internal data class WeightedCell(val linearIndex: Int, val weight: Float)

internal fun bindBracket(keys: FloatArray, value: Float): AxisBracket? {
	val keyCount = keys.size
	if (keyCount <= 1) {
		if (keyCount == 0) return AxisBracket(0, 0f)
		return if (value > keys[0] - EPS_KEY && value < keys[0] + EPS_KEY) AxisBracket(0, 0f) else null
	}
	if (value < keys[0] - EPS_KEY || value >= keys[keyCount - 1] + EPS_KEY) return null
	if (value < keys[0] + EPS_KEY) return AxisBracket(0, 0f)
	var hi = 1
	while (hi < keyCount && keys[hi] + EPS_KEY <= value) hi++
	if (value <= keys[hi] - EPS_KEY) {
		val span = keys[hi] - keys[hi - 1]
		val fraction = if (span >= EPS_SPAN) (value - keys[hi - 1]) / span else 0f
		return AxisBracket(hi - 1, fraction)
	}
	return AxisBracket(hi, 0f)
}

internal fun gridCorners(grid: KeyGrid<*>, paramValue: (String) -> Float): List<WeightedCell>? {
	var corners = mutableListOf(WeightedCell(0, 1f))
	var stride = 1
	for (axis in grid.axes) {
		val bracket = bindBracket(axis.keys.shared(), paramValue(axis.parameter)) ?: return null
		if (bracket.fraction > 0f) {
			val next = ArrayList<WeightedCell>(corners.size * 2)
			for (corner in corners) {
				next.add(WeightedCell(corner.linearIndex + bracket.index * stride, corner.weight * (1f - bracket.fraction)))
				next.add(WeightedCell(corner.linearIndex + (bracket.index + 1) * stride, corner.weight * bracket.fraction))
			}
			corners = next
		} else {
			for (i in corners.indices) {
				val corner = corners[i]
				corners[i] = WeightedCell(corner.linearIndex + bracket.index * stride, corner.weight)
			}
		}
		stride *= axis.keys.size
	}
	return corners
}

internal fun Channels.scalarOrNull(channel: Channel, paramValue: (String) -> Float): Float? {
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

internal fun Channels.scalarAt(channel: Channel, staticValue: Float, paramValue: (String) -> Float): Float =
	scalarOrNull(channel, paramValue) ?: staticValue

internal fun Channels.colorAt(channel: Channel, staticValue: Rgb, paramValue: (String) -> Float): Rgb {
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

internal fun Channels.flagAt(channel: Channel, staticValue: Boolean, paramValue: (String) -> Float): Boolean {
	val grid = this[channel] ?: return staticValue
	val corners = gridCorners(grid, paramValue) ?: return staticValue
	val floorCorner = corners.firstOrNull() ?: return staticValue
	val cells = cellsByLinearIndex(grid)
	return (cells[floorCorner.linearIndex]?.form as? ChannelValue.Flag)?.value ?: staticValue
}

internal fun meshGridDefaultDeltas(mesh: Mesh, defaultValue: (String) -> Float): FloatArray? {
	val grid = mesh.offsets ?: return null
	val defaultCorners = gridCorners(grid, defaultValue) ?: return null
	val deltas = FloatArray(grid.cells.firstOrNull()?.form?.deltas?.size ?: 0)
	val byLinearIndex = cellsByLinearIndex(grid)
	for (corner in defaultCorners) {
		val form = byLinearIndex[corner.linearIndex]?.form ?: continue
		val formDeltas = form.deltas.shared()
		for (i in deltas.indices) deltas[i] += corner.weight * formDeltas[i]
	}
	return deltas
}

internal fun warpControlPointsAt(grid: KeyGrid<LatticePoints>?, paramValue: (String) -> Float): FloatArray? {
	if (grid == null) return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val byLinearIndex = cellsByLinearIndex(grid)
	var blended: FloatArray? = null
	for (corner in corners) {
		val form = byLinearIndex[corner.linearIndex]?.form ?: continue
		val pts = form.points.shared()
		val target = blended ?: FloatArray(pts.size).also { blended = it }
		for (i in target.indices) target[i] += corner.weight * pts[i]
	}
	return blended
}

internal fun rotationFormAt(grid: KeyGrid<Pivot>?, paramValue: (String) -> Float): Pivot? {
	if (grid == null) return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val byLinearIndex = cellsByLinearIndex(grid)
	var x = 0f
	var y = 0f
	var angle = 0f
	var scale = 0f
	var resolved = false
	for (corner in corners) {
		val form = byLinearIndex[corner.linearIndex]?.form ?: continue
		resolved = true
		x += corner.weight * form.x
		y += corner.weight * form.y
		angle += corner.weight * form.angle
		scale += corner.weight * form.scale
	}
	return if (resolved) Pivot(x, y, angle, scale) else null
}

// --- Blend shapes ---

private class ActiveBlendKey(val keyIndex: Int, val weight: Float)

private fun activeBlendKeys(binding: BlendBinding<*>, value: Float, limitMultiplier: Float): List<ActiveBlendKey> {
	if (limitMultiplier <= 0f) return emptyList()
	val keys = binding.keys.shared()
	if (keys.size < 2) return emptyList()
	var lowerKeyIndex = 0
	while (lowerKeyIndex + 1 < keys.size && keys[lowerKeyIndex + 1] <= value) lowerKeyIndex++
	val span = if (lowerKeyIndex + 1 < keys.size) keys[lowerKeyIndex + 1] - keys[lowerKeyIndex] else 0f
	val fraction = when {
		value <= keys[0] -> 0f
		lowerKeyIndex + 1 >= keys.size -> 0f
		span > 0f -> (value - keys[lowerKeyIndex]) / span
		else -> 0f
	}
	val active = ArrayList<ActiveBlendKey>(2)
	val lowerWeight = (1f - fraction) * limitMultiplier
	if (lowerKeyIndex != binding.neutralIndex && lowerWeight > 0f) active.add(ActiveBlendKey(lowerKeyIndex, lowerWeight))
	val upperWeight = fraction * limitMultiplier
	if (fraction > 0f && lowerKeyIndex + 1 != binding.neutralIndex && upperWeight > 0f) active.add(ActiveBlendKey(lowerKeyIndex + 1, upperWeight))
	return active
}

private fun limitMultiplier(limits: List<BlendLimit>, paramValue: (String) -> Float): Float {
	var multiplier = 1f
	for (limit in limits) {
		val points = limit.points
		if (points.isEmpty()) continue
		val value = paramValue(limit.parameter)
		val capped = when {
			value <= points.first().value -> points.first().weight
			value >= points.last().value -> points.last().weight
			else -> {
				var lowerIdx = 0
				while (lowerIdx + 1 < points.size && points[lowerIdx + 1].value <= value) lowerIdx++
				val lower = points[lowerIdx]
				val upper = points[lowerIdx + 1]
				val span = upper.value - lower.value
				if (span > 0f) lower.weight + ((value - lower.value) / span) * (upper.weight - lower.weight) else lower.weight
			}
		}
		if (capped < multiplier) multiplier = capped
	}
	return multiplier
}

private class MeshBlendContribution(val form: MeshShape, val weight: Float)

private class MeshBlendState(
	val contributions: List<MeshBlendContribution>,
	val referenceDeltas: FloatArray?,
	val referenceDrawOrder: Float,
	val referenceOpacity: Float,
	val referenceMultiply: Rgb = Rgb.White,
	val referenceScreen: Rgb = Rgb.Black,
)

private fun meshBlendState(mesh: Mesh, paramValue: (String) -> Float, defaultValue: (String) -> Float): MeshBlendState? {
	if (mesh.shapes.isEmpty()) return null
	val contributions = ArrayList<MeshBlendContribution>()
	for (binding in mesh.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			contributions.add(MeshBlendContribution(form, key.weight))
		}
	}
	return MeshBlendState(
		contributions = contributions,
		referenceDeltas = meshGridDefaultDeltas(mesh, defaultValue),
		referenceDrawOrder = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, defaultValue),
		referenceOpacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, defaultValue),
		referenceMultiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, defaultValue),
		referenceScreen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, defaultValue),
	)
}

private fun warpBlendDeltas(warp: Deformer.Warp, paramValue: (String) -> Float, defaultValue: (String) -> Float): FloatArray? {
	if (warp.shapes.isEmpty()) return null
	var deltas: FloatArray? = null
	var reference: FloatArray? = null
	for (binding in warp.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			val pts = form.points.shared()
			if (reference == null) reference = warpControlPointsAt(warp.lattice, defaultValue) ?: FloatArray(pts.size)
			val target = deltas ?: FloatArray(pts.size).also { deltas = it }
			for (i in target.indices) target[i] += key.weight * (pts[i] - reference[i])
		}
	}
	return deltas
}

private class RotationBlendDeltas(val x: Float, val y: Float, val angle: Float, val scale: Float)

private fun rotationBlendDeltas(rotation: Deformer.Rotation, paramValue: (String) -> Float, defaultValue: (String) -> Float): RotationBlendDeltas? {
	if (rotation.shapes.isEmpty()) return null
	var x = 0f; var y = 0f; var angle = 0f; var scale = 0f
	var contributed = false
	var reference: Pivot? = null
	for (binding in rotation.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			if (reference == null) reference = rotationFormAt(rotation.pivot, defaultValue) ?: Pivot(0f, 0f, 0f, 1f)
			x += key.weight * (form.x - reference.x)
			y += key.weight * (form.y - reference.y)
			angle += key.weight * (form.angle - reference.angle)
			scale += key.weight * (form.scale - reference.scale)
			contributed = true
		}
	}
	return if (contributed) RotationBlendDeltas(x, y, angle, scale) else null
}

private class DeformerBlendChannelDeltas(val opacity: Float, val multiply: Rgb, val screen: Rgb)

private fun <S : Any> deformerBlendChannelDeltas(
	bindings: List<BlendBinding<S>>,
	channels: Channels,
	staticOpacity: Float,
	staticMultiply: Rgb,
	staticScreen: Rgb,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	channelsOf: (S) -> DeformerBlendChannelDeltas,
): DeformerBlendChannelDeltas? {
	if (bindings.isEmpty()) return null
	var opacity = 0f
	var mr = 0f; var mg = 0f; var mb = 0f
	var sr = 0f; var sg = 0f; var sb = 0f
	var contributed = false
	var reference: DeformerBlendChannelDeltas? = null
	for (binding in bindings) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			if (reference == null) {
				reference = DeformerBlendChannelDeltas(
					channels.scalarAt(Channel.OPACITY, staticOpacity, defaultValue),
					channels.colorAt(Channel.MULTIPLY_COLOR, staticMultiply, defaultValue),
					channels.colorAt(Channel.SCREEN_COLOR, staticScreen, defaultValue),
				)
			}
			val ch = channelsOf(form)
			contributed = true
			opacity += key.weight * (ch.opacity - reference.opacity)
			mr += key.weight * (ch.multiply.red - reference.multiply.red)
			mg += key.weight * (ch.multiply.green - reference.multiply.green)
			mb += key.weight * (ch.multiply.blue - reference.multiply.blue)
			sr += key.weight * (ch.screen.red - reference.screen.red)
			sg += key.weight * (ch.screen.green - reference.screen.green)
			sb += key.weight * (ch.screen.blue - reference.screen.blue)
		}
	}
	return if (!contributed) null else DeformerBlendChannelDeltas(opacity, Rgb(mr, mg, mb), Rgb(sr, sg, sb))
}

// --- Warp & rotation math ---

internal fun screenCompose(a: Float, b: Float): Float = a + b - a * b

internal class RotationXform(val c12: Float, val c13: Float, val c14: Float, val c15: Float, val ox: Float, val oy: Float) {
	fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		out[outIndex] = c15 * y + c12 * x + ox
		out[outIndex + 1] = y * c13 + x * c14 + oy
	}
}

internal fun rotationXform(angleDegrees: Float, scale: Float, flipX: Boolean, flipY: Boolean, ox: Float, oy: Float): RotationXform {
	val radians = angleDegrees * PI_F / 180f
	val sn = sin(radians.toDouble()).toFloat()
	val cs = cos(radians.toDouble()).toFloat()
	val fx = if (flipX) -1f else 1f
	val fy = if (flipY) -1f else 1f
	return RotationXform(cs * scale * fx, fy * cs * scale, fx * scale * sn, -sn * scale * fy, ox, oy)
}

internal fun warpInGrid(cp: FloatArray, cols: Int, rows: Int, bilinear: Boolean, u: Float, v: Float, out: FloatArray, outIndex: Int): Boolean {
	if (u < 0f || v < 0f || u >= 1f || v >= 1f) return false
	val pointsPerRow = cols + 1
	val gridU = cols * u
	val gridV = rows * v
	val cellU = gridU - gridU.toInt()
	val cellV = gridV - gridV.toInt()
	val cellIndex = gridV.toInt() * pointsPerRow + gridU.toInt()
	val p00 = cellIndex * 2
	val p10 = (cellIndex + 1) * 2
	val p01 = (cellIndex + pointsPerRow) * 2
	val p11 = (cellIndex + pointsPerRow + 1) * 2
	if (!bilinear) {
		if (cellU + cellV <= 1f) {
			out[outIndex] = cp[p10] * cellU + cp[p00] * (1 - cellU - cellV) + cp[p01] * cellV
			out[outIndex + 1] = (1 - cellU - cellV) * cp[p00 + 1] + cp[p10 + 1] * cellU + cp[p01 + 1] * cellV
		} else {
			val weight = (cellU - 1) + cellV
			out[outIndex] = cp[p01] * (1 - cellU) + cp[p11] * weight + cp[p10] * (1 - cellV)
			out[outIndex + 1] = weight * cp[p11 + 1] + (1 - cellU) * cp[p01 + 1] + (1 - cellV) * cp[p10 + 1]
		}
	} else {
		val invCellV = 1 - cellV
		out[outIndex] = cp[p10] * cellU * invCellV + cp[p00] * (1 - cellU) * invCellV + cp[p01] * (1 - cellU) * cellV + cp[p11] * cellU * cellV
		out[outIndex + 1] = invCellV * cp[p10 + 1] * cellU + cp[p00 + 1] * (1 - cellU) * invCellV + (1 - cellU) * cp[p01 + 1] * cellV + cellU * cp[p11 + 1] * cellV
	}
	return true
}

internal fun warpExtrap(cp: FloatArray, cols: Int, rows: Int, u: Float, v: Float, out: FloatArray, outIndex: Int) {
	val pointsPerRow = cols + 1
	val lastRowBase = rows * pointsPerRow
	val topLeftX = cp[0]; val topLeftY = cp[1]
	val topRightX = cp[cols * 2]; val topRightY = cp[cols * 2 + 1]
	val botLeftX = cp[lastRowBase * 2]; val botLeftY = cp[lastRowBase * 2 + 1]
	val botRightX = cp[(cols + lastRowBase) * 2]; val botRightY = cp[(cols + lastRowBase) * 2 + 1]
	val gridU = cols * u; val gridV = rows * v
	val dUx = ((botRightX - topLeftX) + (topRightX - botLeftX)) * 0.5f
	val dVx = ((botRightX - topLeftX) - (topRightX - botLeftX)) * 0.5f
	val dUy = ((botRightY - topLeftY) + (topRightY - botLeftY)) * 0.5f
	val dVy = ((botRightY - topLeftY) - (topRightY - botLeftY)) * 0.5f
	val originX = (topLeftX + topRightX + botLeftX + botRightX) * 0.25f - (botRightX - topLeftX) * 0.5f
	val originY = (topLeftY + topRightY + botLeftY + botRightY) * 0.25f - (botRightY - topLeftY) * 0.5f
	if (u <= -2f || u >= 3f || v <= -2f || v >= 3f) {
		out[outIndex] = dUx * u + originX + dVx * v
		out[outIndex + 1] = dVy * v + dUy * u + originY
		return
	}
	var blendU = 0f; var blendV = 0f
	var corner0x = 0f; var corner0y = 0f; var corner1x = 0f; var corner1y = 0f
	var corner2x = 0f; var corner2y = 0f; var corner3x = 0f; var corner3y = 0f
	if (u <= 0f) {
		blendU = (u + 2f) * 0.5f; corner3x = originX - 2f * dUx; corner3y = originY - 2f * dUy
		if (v <= 0f) {
			corner2x = topLeftX; corner2y = topLeftY; blendV = (v + 2f) * 0.5f
			corner1x = originX - 2f * dVx; corner0x = corner3x - 2f * dVx
			corner1y = originY - 2f * dVy; corner0y = corner3y - 2f * dVy
		} else if (v < 1f) {
			var loIdx = gridV.toInt(); val edgeHi: Float; val hiIdx: Int
			if (rows == loIdx) { loIdx = rows - 1; hiIdx = rows; edgeHi = rows.toFloat() } else { hiIdx = loIdx + 1; edgeHi = (loIdx + 1).toFloat() }
			blendV = gridV - loIdx; val edgeLo = loIdx.toFloat() / rows
			corner1x = cp[loIdx * pointsPerRow * 2]; corner1y = cp[loIdx * pointsPerRow * 2 + 1]
			corner2x = cp[hiIdx * pointsPerRow * 2]; corner2y = cp[hiIdx * pointsPerRow * 2 + 1]
			corner0x = edgeLo * dVx + corner3x; corner0y = edgeLo * dVy + corner3y
			corner3x = (edgeHi / rows) * dVx + corner3x; corner3y = (edgeHi / rows) * dVy + corner3y
		} else {
			corner1x = botLeftX; corner1y = botLeftY; blendV = (v - 1f) * 0.5f
			corner0x = corner3x + dVx; corner0y = corner3y + dVy
			corner3x = 3f * dVx + corner3x; corner2x = 3f * dVx + originX
			corner3y = 3f * dVy + corner3y; corner2y = 3f * dVy + originY
		}
	} else if (u < 1f) {
		if (v <= 0f) {
			var loIdx = gridU.toInt(); val edgeX: Float; val edgeY: Float; val edgeHi: Float
			if (cols == loIdx) { loIdx = cols - 1; edgeX = topRightX; edgeY = topRightY; edgeHi = cols.toFloat() }
			else { edgeX = cp[(loIdx + 1) * 2]; edgeY = cp[(loIdx + 1) * 2 + 1]; edgeHi = (loIdx + 1).toFloat() }
			corner2y = edgeY; blendV = (v + 2f) * 0.5f; blendU = gridU - loIdx; val edgeLo = loIdx.toFloat() / cols
			corner3x = cp[loIdx * 2]; corner3y = cp[loIdx * 2 + 1]; corner2x = edgeX
			corner0x = (edgeLo * dUx + originX) - 2f * dVx; corner0y = (edgeLo * dUy + originY) - 2f * dVy
			corner1x = ((edgeHi / cols) * dUx + originX) - 2f * dVx; corner1y = ((edgeHi / cols) * dUy + originY) - 2f * dVy
		} else if (v >= 1f) {
			var loIdx = gridU.toInt(); val edgeHi: Float; val hiIdx: Int
			if (cols == loIdx) { loIdx = cols - 1; hiIdx = cols; edgeHi = cols.toFloat() } else { hiIdx = loIdx + 1; edgeHi = (loIdx + 1).toFloat() }
			blendV = (v - 1f) * 0.5f; blendU = gridU - loIdx; val edgeLo = loIdx.toFloat() / cols
			corner0x = cp[(loIdx + lastRowBase) * 2]; corner0y = cp[(loIdx + lastRowBase) * 2 + 1]
			corner1x = cp[(lastRowBase + hiIdx) * 2]; corner1y = cp[(lastRowBase + hiIdx) * 2 + 1]
			corner2x = (edgeHi / cols) * dUx + originX + 3f * dVx; corner3x = edgeLo * dUx + originX + 3f * dVx
			corner3y = edgeLo * dUy + originY + 3f * dVy; corner2y = (edgeHi / cols) * dUy + originY + 3f * dVy
		} else {
			out[outIndex] = originX + dUx * u + dVx * v; out[outIndex + 1] = originY + dVy * v + dUy * u; return
		}
	} else {
		blendU = (u - 1f) * 0.5f; corner2x = 3f * dUx + originX; corner2y = 3f * dUy + originY
		if (v <= 0f) {
			corner3x = topRightX; corner3y = topRightY; blendV = (v + 2f) * 0.5f
			corner0x = (originX + dUx) - 2f * dVx; corner1x = corner2x - 2f * dVx
			corner1y = corner2y - 2f * dVy; corner0y = (originY + dUy) - 2f * dVy
		} else if (v < 1f) {
			var loIdx = gridV.toInt(); val edgeHi: Float; val hiIdx: Int
			if (rows == loIdx) { loIdx = rows - 1; hiIdx = rows; edgeHi = rows.toFloat() } else { hiIdx = loIdx + 1; edgeHi = (loIdx + 1).toFloat() }
			blendV = gridV - loIdx
			corner0x = cp[(loIdx * pointsPerRow + cols) * 2]; corner0y = cp[(loIdx * pointsPerRow + cols) * 2 + 1]
			corner3x = cp[(hiIdx * pointsPerRow + cols) * 2]; corner3y = cp[(hiIdx * pointsPerRow + cols) * 2 + 1]
			val edgeLo = loIdx.toFloat() / rows
			corner1x = edgeLo * dVx + corner2x; corner1y = edgeLo * dVy + corner2y
			corner2x = (edgeHi / rows) * dVx + corner2x; corner2y = (edgeHi / rows) * dVy + corner2y
		} else {
			corner0x = botRightX; corner0y = botRightY; blendV = (v - 1f) * 0.5f
			corner1x = corner2x + dVx; corner1y = corner2y + dVy
			corner3x = originX + dUx + 3f * dVx; corner2x = 3f * dVx + corner2x
			corner3y = originY + dUy + 3f * dVy; corner2y = 3f * dVy + corner2y
		}
	}
	if (blendU + blendV <= 1f) {
		out[outIndex] = (corner1x - corner0x) * blendU + corner0x + (corner3x - corner0x) * blendV
		out[outIndex + 1] = (corner1y - corner0y) * blendU + corner0y + (corner3y - corner0y) * blendV
	} else {
		out[outIndex] = (corner3x - corner2x) * (1f - blendU) + corner2x + (corner1x - corner2x) * (1f - blendV)
		out[outIndex + 1] = (1f - blendU) * (corner3y - corner2y) + corner2y + (1f - blendV) * (corner1y - corner2y)
	}
}

internal fun warpApply(cp: FloatArray, cols: Int, rows: Int, bilinear: Boolean, u: Float, v: Float, out: FloatArray, outIndex: Int) {
	if (!warpInGrid(cp, cols, rows, bilinear, u, v, out, outIndex)) warpExtrap(cp, cols, rows, u, v, out, outIndex)
}

// --- Deformer world cascade ---

internal sealed interface IrDeformerWorld {
	val accY: Float
	val accumulatedOpacity: Float
	val accumulatedMultiplyColor: Rgb
	val accumulatedScreenColor: Rgb
	fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int)
}

private class DeformerChannels(val opacity: Float, val multiply: Rgb, val screen: Rgb)

private fun cascadeDeformerChannels(local: DeformerChannels, parent: IrDeformerWorld?): DeformerChannels {
	val po = parent?.accumulatedOpacity ?: 1f
	val pm = parent?.accumulatedMultiplyColor ?: Rgb.White
	val ps = parent?.accumulatedScreenColor ?: Rgb.Black
	return DeformerChannels(
		opacity = (local.opacity * po).coerceIn(0f, 1f),
		multiply = Rgb(
			(local.multiply.red * pm.red).coerceIn(0f, 1f),
			(local.multiply.green * pm.green).coerceIn(0f, 1f),
			(local.multiply.blue * pm.blue).coerceIn(0f, 1f),
		),
		screen = Rgb(
			screenCompose(local.screen.red, ps.red).coerceIn(0f, 1f),
			screenCompose(local.screen.green, ps.green).coerceIn(0f, 1f),
			screenCompose(local.screen.blue, ps.blue).coerceIn(0f, 1f),
		),
	)
}

private fun withBlendChannelDeltas(local: DeformerChannels, deltas: DeformerBlendChannelDeltas?): DeformerChannels {
	if (deltas == null) return local
	return DeformerChannels(
		(local.opacity + deltas.opacity).coerceIn(0f, 1f),
		Rgb(local.multiply.red + deltas.multiply.red, local.multiply.green + deltas.multiply.green, local.multiply.blue + deltas.multiply.blue).coerceToUnit(),
		Rgb(local.screen.red + deltas.screen.red, local.screen.green + deltas.screen.green, local.screen.blue + deltas.screen.blue).coerceToUnit(),
	)
}

internal class IrWarpWorld(
	val cp: FloatArray,
	val cols: Int,
	val rows: Int,
	val bilinear: Boolean,
	override val accY: Float,
	override val accumulatedOpacity: Float = 1f,
	override val accumulatedMultiplyColor: Rgb = Rgb.White,
	override val accumulatedScreenColor: Rgb = Rgb.Black,
) : IrDeformerWorld {
	override fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) = warpApply(cp, cols, rows, bilinear, x, y, out, outIndex)
}

internal class IrRotationWorld(
	val xform: RotationXform,
	override val accY: Float,
	override val accumulatedOpacity: Float = 1f,
	override val accumulatedMultiplyColor: Rgb = Rgb.White,
	override val accumulatedScreenColor: Rgb = Rgb.Black,
) : IrDeformerWorld {
	override fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) = xform.apply(x, y, out, outIndex)
}

internal fun buildDeformerWorlds(
	deformers: List<Deformer>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
): Map<String, IrDeformerWorld> {
	val worlds = HashMap<String, IrDeformerWorld>(deformers.size)
	val ids = deformers.mapTo(HashSet()) { it.id }
	var pending = deformers
	var passes = 0
	while (pending.isNotEmpty() && passes <= deformers.size + 2) {
		passes++
		val deferred = ArrayList<Deformer>()
		var built = false
		for (deformer in pending) {
			val parentId = deformer.parent
			val parentKnown = parentId == null || parentId !in ids || parentId in worlds
			if (!parentKnown) { deferred.add(deformer); continue }
			val parentWorld = parentId?.let { worlds[it] }
			val world = when (deformer) {
				is Deformer.Warp -> buildWarpWorld(deformer, paramValue, defaultValue, parentWorld)
				is Deformer.Rotation -> buildRotationWorld(deformer, paramValue, defaultValue, parentWorld)
			}
			if (world != null) { worlds[deformer.id] = world; built = true }
		}
		if (!built) break
		pending = deferred
	}
	return worlds
}

private fun buildWarpWorld(
	warp: Deformer.Warp,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	parentWorld: IrDeformerWorld?,
): IrDeformerWorld? {
	val grid = warp.lattice ?: return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val cells = cellsByLinearIndex(grid)
	val pointCount = (warp.rows + 1) * (warp.columns + 1)
	val cp = FloatArray(pointCount * 2)
	for (corner in corners) {
		val controlPoints = cells[corner.linearIndex]?.form?.points?.shared() ?: continue
		val count = minOf(cp.size, controlPoints.size)
		for (i in 0 until count) cp[i] += corner.weight * controlPoints[i]
	}
	warpBlendDeltas(warp, paramValue, defaultValue)?.let { deltas ->
		val count = minOf(cp.size, deltas.size)
		for (i in 0 until count) cp[i] += deltas[i]
	}
	val channels = cascadeDeformerChannels(
		withBlendChannelDeltas(
			DeformerChannels(
				warp.channels.scalarAt(Channel.OPACITY, warp.opacity, paramValue),
				warp.channels.colorAt(Channel.MULTIPLY_COLOR, warp.multiply, paramValue),
				warp.channels.colorAt(Channel.SCREEN_COLOR, warp.screen, paramValue),
			),
			deformerBlendChannelDeltas(warp.shapes, warp.channels, warp.opacity, warp.multiply, warp.screen, paramValue, defaultValue) {
				DeformerBlendChannelDeltas(it.opacity, it.multiply, it.screen)
			},
		),
		parentWorld,
	)
	val parentAccY = parentWorld?.accY ?: 1f
	if (parentWorld != null) {
		for (p in 0 until pointCount) parentWorld.apply(cp[p * 2], cp[p * 2 + 1], cp, p * 2)
	}
	return IrWarpWorld(cp, warp.columns, warp.rows, warp.bilinear, parentAccY, channels.opacity, channels.multiply, channels.screen)
}

private fun buildRotationWorld(
	rotation: Deformer.Rotation,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	parentWorld: IrDeformerWorld?,
): IrDeformerWorld? {
	val grid = rotation.pivot ?: return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val cells = cellsByLinearIndex(grid)
	var originX = 0f; var originY = 0f; var scaleAccum = 0f; var angleAccum = 0f
	for (corner in corners) {
		val form = cells[corner.linearIndex]?.form ?: continue
		originX += corner.weight * form.x
		originY += corner.weight * form.y
		scaleAccum += corner.weight * form.scale
		angleAccum += corner.weight * form.angle
	}
	val channels = cascadeDeformerChannels(
		withBlendChannelDeltas(
			DeformerChannels(
				rotation.channels.scalarAt(Channel.OPACITY, rotation.opacity, paramValue),
				rotation.channels.colorAt(Channel.MULTIPLY_COLOR, rotation.multiply, paramValue),
				rotation.channels.colorAt(Channel.SCREEN_COLOR, rotation.screen, paramValue),
			),
			deformerBlendChannelDeltas(rotation.shapes, rotation.channels, rotation.opacity, rotation.multiply, rotation.screen, paramValue, defaultValue) {
				DeformerBlendChannelDeltas(it.opacity, it.multiply, it.screen)
			},
		),
		parentWorld,
	)
	rotationBlendDeltas(rotation, paramValue, defaultValue)?.let { deltas ->
		originX += deltas.x; originY += deltas.y; scaleAccum += deltas.scale; angleAccum += deltas.angle
	}
	val flipX = rotation.channels.flagAt(Channel.FLIP_X, rotation.flipX, paramValue)
	val flipY = rotation.channels.flagAt(Channel.FLIP_Y, rotation.flipY, paramValue)
	val angleDegrees = rotation.baseAngle + angleAccum
	val parentAccY = parentWorld?.accY ?: 1f
	val scale = parentAccY * scaleAccum
	val worldOriginX: Float; val worldOriginY: Float; val worldAngle: Float
	if (parentWorld == null) {
		worldOriginX = originX; worldOriginY = originY; worldAngle = angleDegrees
	} else {
		val disp = if (parentWorld is IrRotationWorld) -10f else -0.1f
		val scratch = FloatArray(2)
		parentWorld.apply(originX, originY, scratch, 0)
		val worldPosX = scratch[0]; val worldPosY = scratch[1]
		var dx = 0f; var dy = 0f; var found = false; var probeScale = 1f; var iter = 0
		val epsX = 4f * Math.ulp(worldPosX); val epsY = 4f * Math.ulp(worldPosY)
		while (iter < 10) {
			parentWorld.apply(originX, originY + disp * probeScale, scratch, 0)
			dx = scratch[0] - worldPosX; dy = scratch[1] - worldPosY
			if (abs(dx) > epsX || abs(dy) > epsY) { found = true; break }
			parentWorld.apply(originX, originY - disp * probeScale, scratch, 0)
			dx = worldPosX - scratch[0]; dy = worldPosY - scratch[1]
			if (abs(dx) > epsX || abs(dy) > epsY) { found = true; break }
			probeScale *= 0.1f; iter++
		}
		var inherited = if (!found) {
			0f
		} else {
			atan2(disp.toDouble(), 0.0).toFloat() - atan2(dy.toDouble(), dx.toDouble()).toFloat()
		}
		while (inherited > PI_F) inherited -= 2f * PI_F
		while (inherited < -PI_F) inherited += 2f * PI_F
		worldOriginX = worldPosX; worldOriginY = worldPosY; worldAngle = angleDegrees - inherited * 180f / PI_F
	}
	return IrRotationWorld(rotationXform(worldAngle, scale, flipX, flipY, worldOriginX, worldOriginY), scale, channels.opacity, channels.multiply, channels.screen)
}

internal fun normalizeParameterValue(parameter: Parameter, value: Float): Float {
	val lo = min(parameter.min, parameter.max)
	val hi = max(parameter.min, parameter.max)
	val span = hi - lo
	if (span <= 0f) return lo
	val finite = if (value.isFinite()) value else parameter.default
	if (!parameter.repeat) return finite.coerceIn(lo, hi)
	if (finite in lo..hi) return finite
	val offset = finite - lo
	val wrapped = offset - floor(offset / span) * span
	return (lo + wrapped).coerceIn(lo, hi)
}

internal class BoneSkinTransform(
	val a00: Float,
	val a01: Float,
	val a10: Float,
	val a11: Float,
	val tx: Float,
	val ty: Float,
	val rw: Float,
	val rz: Float,
	val dx: Float,
	val dy: Float,
	val scale: Float,
) {
	fun applyAffine(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		out[outIndex] = a00 * x + a01 * y + tx
		out[outIndex + 1] = a10 * x + a11 * y + ty
	}

	companion object {
		val Identity: BoneSkinTransform = BoneSkinTransform(
			1f, 0f, 0f, 1f, 0f, 0f,
			1f, 0f, 0f, 0f, 1f,
		)

		fun fromWorldPair(bind: RotationXform, posed: RotationXform): BoneSkinTransform {
			val det = bind.c12 * bind.c13 - bind.c15 * bind.c14
			if (abs(det) < 1e-12f) return Identity
			val invDet = 1f / det
			val inv00 = bind.c13 * invDet
			val inv01 = -bind.c15 * invDet
			val inv10 = -bind.c14 * invDet
			val inv11 = bind.c12 * invDet
			val invTx = -(inv00 * bind.ox + inv01 * bind.oy)
			val invTy = -(inv10 * bind.ox + inv11 * bind.oy)

			val a00 = posed.c12 * inv00 + posed.c15 * inv10
			val a01 = posed.c12 * inv01 + posed.c15 * inv11
			val a10 = posed.c14 * inv00 + posed.c13 * inv10
			val a11 = posed.c14 * inv01 + posed.c13 * inv11
			val tx = posed.c12 * invTx + posed.c15 * invTy + posed.ox
			val ty = posed.c14 * invTx + posed.c13 * invTy + posed.oy

			val scale = hypot(a00.toDouble(), a10.toDouble()).toFloat().let { if (it > 1e-8f) it else 1f }
			val angle = atan2(a10.toDouble(), a00.toDouble())
			val half = angle * 0.5
			val rw = cos(half).toFloat()
			val rz = sin(half).toFloat()
			val dx = 0.5f * (tx * rw + ty * rz)
			val dy = 0.5f * (ty * rw - tx * rz)
			return BoneSkinTransform(a00, a01, a10, a11, tx, ty, rw, rz, dx, dy, scale)
		}
	}
}

internal fun buildTransformWorlds(
	deformers: List<Deformer>,
	bones: List<Bone>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
): Map<String, IrDeformerWorld> {
	if (bones.isEmpty()) return buildDeformerWorlds(deformers, paramValue, defaultValue)
	val total = deformers.size + bones.size
	val worlds = HashMap<String, IrDeformerWorld>(total)
	val knownIds = HashSet<String>(total)
	for (d in deformers) knownIds.add(d.id)
	for (b in bones) knownIds.add(b.id)
	var pendingDeformers = deformers
	var pendingBones = bones
	var passes = 0
	while ((pendingDeformers.isNotEmpty() || pendingBones.isNotEmpty()) && passes <= total + 2) {
		passes++
		val deferredDeformers = ArrayList<Deformer>()
		val deferredBones = ArrayList<Bone>()
		var built = false
		for (deformer in pendingDeformers) {
			val parentId = deformer.parent
			if (parentId != null && parentId in knownIds && parentId !in worlds) {
				deferredDeformers.add(deformer)
				continue
			}
			val parentWorld = parentId?.let { worlds[it] }
			val world = when (deformer) {
				is Deformer.Warp -> buildWarpWorld(deformer, paramValue, defaultValue, parentWorld)
				is Deformer.Rotation -> buildRotationWorld(deformer, paramValue, defaultValue, parentWorld)
			}
			if (world != null) { worlds[deformer.id] = world; built = true }
		}
		for (bone in pendingBones) {
			if (!bone.enabled) continue
			val parentId = bone.parent
			if (parentId != null && parentId in knownIds && parentId !in worlds) {
				deferredBones.add(bone)
				continue
			}
			val parentWorld = parentId?.let { worlds[it] }
			val world = buildBoneWorld(bone, paramValue, defaultValue, parentWorld)
			if (world != null) { worlds[bone.id] = world; built = true }
		}
		if (!built) break
		pendingDeformers = deferredDeformers
		pendingBones = deferredBones
	}
	return worlds
}

private fun buildBoneWorld(
	bone: Bone,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	parentWorld: IrDeformerWorld?,
): IrRotationWorld? {
	var originX: Float
	var originY: Float
	var scaleAccum: Float
	var angleAccum: Float
	val grid = bone.pivot
	if (grid != null) {
		val corners = gridCorners(grid, paramValue) ?: return null
		val cells = cellsByLinearIndex(grid)
		originX = 0f; originY = 0f; scaleAccum = 0f; angleAccum = 0f
		for (corner in corners) {
			val form = cells[corner.linearIndex]?.form ?: continue
			originX += corner.weight * form.x
			originY += corner.weight * form.y
			scaleAccum += corner.weight * form.scale
			angleAccum += corner.weight * form.angle
		}
	} else {
		originX = bone.restX
		originY = bone.restY
		scaleAccum = 1f
		angleAccum = 0f
	}
	if (bone.shapes.isNotEmpty()) {
		var ref: Pivot? = null
		for (binding in bone.shapes) {
			val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
			for (key in active) {
				val form = binding.shapes[key.keyIndex] ?: continue
				if (ref == null) ref = rotationFormAt(bone.pivot, defaultValue) ?: Pivot(bone.restX, bone.restY, 0f, 1f)
				originX += key.weight * (form.x - ref.x)
				originY += key.weight * (form.y - ref.y)
				angleAccum += key.weight * (form.angle - ref.angle)
				scaleAccum += key.weight * (form.scale - ref.scale)
			}
		}
	}
	val angleDegrees = bone.restAngle + angleAccum
	val parentAccY = parentWorld?.accY ?: 1f
	val scale = parentAccY * scaleAccum
	val worldOriginX: Float; val worldOriginY: Float; val worldAngle: Float
	if (parentWorld == null) {
		worldOriginX = originX; worldOriginY = originY; worldAngle = angleDegrees
	} else {
		val disp = if (parentWorld is IrRotationWorld) -10f else -0.1f
		val scratch = FloatArray(2)
		parentWorld.apply(originX, originY, scratch, 0)
		val worldPosX = scratch[0]; val worldPosY = scratch[1]
		var dx = 0f; var dy = 0f; var found = false; var probeScale = 1f; var iter = 0
		val epsX = 4f * Math.ulp(worldPosX); val epsY = 4f * Math.ulp(worldPosY)
		while (iter < 10) {
			parentWorld.apply(originX, originY + disp * probeScale, scratch, 0)
			dx = scratch[0] - worldPosX; dy = scratch[1] - worldPosY
			if (abs(dx) > epsX || abs(dy) > epsY) { found = true; break }
			parentWorld.apply(originX, originY - disp * probeScale, scratch, 0)
			dx = worldPosX - scratch[0]; dy = worldPosY - scratch[1]
			if (abs(dx) > epsX || abs(dy) > epsY) { found = true; break }
			probeScale *= 0.1f; iter++
		}
		var inherited = if (!found) {
			0f
		} else {
			atan2(disp.toDouble(), 0.0).toFloat() - atan2(dy.toDouble(), dx.toDouble()).toFloat()
		}
		while (inherited > PI_F) inherited -= 2f * PI_F
		while (inherited < -PI_F) inherited += 2f * PI_F
		worldOriginX = worldPosX; worldOriginY = worldPosY; worldAngle = angleDegrees - inherited * 180f / PI_F
	}
	return IrRotationWorld(
		rotationXform(worldAngle, scale, bone.flipX, bone.flipY, worldOriginX, worldOriginY),
		scale,
		parentWorld?.accumulatedOpacity ?: 1f,
		parentWorld?.accumulatedMultiplyColor ?: Rgb.White,
		parentWorld?.accumulatedScreenColor ?: Rgb.Black,
	)
}

internal fun computeBoneSkinTransforms(
	deformers: List<Deformer>,
	bones: List<Bone>,
	posedWorlds: Map<String, IrDeformerWorld>,
	defaultValue: (String) -> Float,
): Map<String, BoneSkinTransform> {
	if (bones.isEmpty()) return emptyMap()
	val bindWorlds = buildTransformWorlds(deformers, bones, defaultValue, defaultValue)
	val skins = HashMap<String, BoneSkinTransform>(bones.size)
	for (bone in bones) {
		val posed = posedWorlds[bone.id] as? IrRotationWorld ?: continue
		val bind = bindWorlds[bone.id] as? IrRotationWorld ?: continue
		skins[bone.id] = BoneSkinTransform.fromWorldPair(bind.xform, posed.xform)
	}
	return skins
}

private fun trackScalarAt(grid: KeyGrid<ChannelValue>, fallback: Float, paramValue: (String) -> Float): Float {
	val corners = gridCorners(grid, paramValue) ?: return fallback
	val cells = cellsByLinearIndex(grid)
	var sum = 0f
	var hit = false
	for (corner in corners) {
		val scalar = cells[corner.linearIndex]?.form as? ChannelValue.Scalar ?: continue
		sum += corner.weight * scalar.value
		hit = true
	}
	return if (hit) sum else fallback
}

private class ResolvedIrInfluence(
	val influence: DeformInfluence,
	val phi: Float,
	val boneSkin: BoneSkinTransform?,
	val deformerWorld: IrDeformerWorld?,
	val localCorners: List<WeightedCell>?,
	val localBlends: List<MeshBlendContribution>,
	val localBlendRef: FloatArray?,
)

private fun resolveIrInfluences(
	influences: List<DeformInfluence>,
	transformWorlds: Map<String, IrDeformerWorld>,
	boneSkins: Map<String, BoneSkinTransform>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
): List<ResolvedIrInfluence> {
	if (influences.isEmpty()) return emptyList()
	val out = ArrayList<ResolvedIrInfluence>(influences.size)
	for (inf in influences) {
		var phi = inf.intensity
		for (track in inf.intensityChannels) phi *= trackScalarAt(track, 1f, paramValue)
		for (mod in inf.intensityModulators) {
			val baseVal = mod.track?.let { trackScalarAt(it, mod.base, paramValue) } ?: mod.base
			val refVal = mod.track?.let { trackScalarAt(it, mod.base, defaultValue) } ?: mod.base
			var eff = baseVal
			for (binding in mod.shapes) {
				val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
				for (key in active) {
					val target = binding.shapes[key.keyIndex] ?: continue
					eff += key.weight * (target - refVal)
				}
			}
			phi *= eff.coerceIn(0f, 1f)
		}
		if (phi == 0f) continue
		val src = inf.source
		val boneSkin = (src as? InfluenceSource.Bone)?.let { boneSkins[it.boneId] }
		val deformerWorld = (src as? InfluenceSource.DeformerChain)?.deformerId?.let { transformWorlds[it] }
		if (src is InfluenceSource.Bone && boneSkin == null) continue
		if (src is InfluenceSource.DeformerChain && src.deformerId != null && deformerWorld == null) continue
		val localOffsetsGrid = inf.localOffsets
		val localCorners = localOffsetsGrid?.let { gridCorners(it, paramValue) }
		val localBlends = ArrayList<MeshBlendContribution>()
		var localRef: FloatArray? = null
		if (inf.localShapes.isNotEmpty()) {
			for (binding in inf.localShapes) {
				val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
				for (key in active) {
					val form = binding.shapes[key.keyIndex] ?: continue
					localBlends.add(MeshBlendContribution(form, key.weight))
				}
			}
			if (localBlends.isNotEmpty() && localOffsetsGrid != null) {
				val refCorners = gridCorners(localOffsetsGrid, defaultValue)
				if (refCorners != null) {
					val cells = cellsByLinearIndex(localOffsetsGrid)
					val size = localBlends[0].form.deltas.size
					val ref = FloatArray(size)
					for (c in refCorners) {
						val d = cells[c.linearIndex]?.form?.deltas?.shared() ?: continue
						val n = minOf(size, d.size)
						for (k in 0 until n) ref[k] += c.weight * d[k]
					}
					localRef = ref
				}
			}
		}
		out.add(ResolvedIrInfluence(inf, phi, boneSkin, deformerWorld, localCorners, localBlends, localRef))
	}
	return out
}

internal fun applyIrInfluencesPreFlip(
	base: FloatArray,
	world: FloatArray,
	influences: List<DeformInfluence>,
	transformWorlds: Map<String, IrDeformerWorld>,
	boneSkins: Map<String, BoneSkinTransform>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
) {
	val resolved = resolveIrInfluences(influences, transformWorlds, boneSkins, paramValue, defaultValue)
	if (resolved.isEmpty()) return
	val vertexCount = world.size / 2

	var hasLbs = false
	var hasDqs = false
	for (res in resolved) {
		when (res.influence.blendMode) {
			InfluenceBlendMode.SKIN_LBS -> hasLbs = true
			InfluenceBlendMode.SKIN_DQS -> hasDqs = true
			InfluenceBlendMode.WEIGHTED_SUM -> Unit
		}
	}
	if (hasDqs) {
		applyIrBoneSkinDqs(world, vertexCount, resolved)
	} else if (hasLbs) {
		applyIrBoneSkinLbs(world, vertexCount, resolved)
	}

	var deltaAccum: FloatArray? = null
	val scratch = FloatArray(2)
	for (res in resolved) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.WEIGHTED_SUM) continue
		val phi = res.phi
		val sparse = inf.vertexIndices.shared()
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = inf.weights.shared()
		val restOverride = inf.sourceRestPositions?.shared()
		val localCells = inf.localOffsets?.let(::cellsByLinearIndex)
		val localCorners = res.localCorners
		val localBlends = res.localBlends
		val localRef = res.localBlendRef
		val acc = deltaAccum ?: FloatArray(world.size).also { deltaAccum = it }

		for (i in 0 until count) {
			if (i >= weights.size) break
			val alpha = weights[i] * phi
			if (alpha == 0f) continue
			val v = if (isSparse) sparse[i] else i
			if (v < 0 || v >= vertexCount) continue
			val vx = v * 2
			val selfX = world[vx]
			val selfY = world[vx + 1]
			val fx: Float
			val fy: Float
			when (inf.source) {
				is InfluenceSource.Bone -> {
					val skin = res.boneSkin ?: continue
					skin.applyAffine(selfX, selfY, scratch, 0)
					fx = scratch[0]; fy = scratch[1]
				}
				is InfluenceSource.DeformerChain -> {
					val srcIdx = if (restOverride != null) i * 2 else vx
					var lx = if (restOverride != null && srcIdx + 1 < restOverride.size) restOverride[srcIdx] else base[vx]
					var ly = if (restOverride != null && srcIdx + 1 < restOverride.size) restOverride[srcIdx + 1] else base[vx + 1]
					if (localCells != null && localCorners != null) {
						val deltaIdx = i * 2
						for (corner in localCorners) {
							val d = localCells[corner.linearIndex]?.form?.deltas?.shared() ?: continue
							if (deltaIdx + 1 < d.size) {
								lx += corner.weight * d[deltaIdx]
								ly += corner.weight * d[deltaIdx + 1]
							}
						}
					}
					if (localBlends.isNotEmpty()) {
						val deltaIdx = i * 2
						for (contrib in localBlends) {
							val d = contrib.form.deltas.shared()
							if (deltaIdx + 1 < d.size) {
								val refX = if (localRef != null && deltaIdx < localRef.size) localRef[deltaIdx] else 0f
								val refY = if (localRef != null && deltaIdx + 1 < localRef.size) localRef[deltaIdx + 1] else 0f
								lx += contrib.weight * (d[deltaIdx] - refX)
								ly += contrib.weight * (d[deltaIdx + 1] - refY)
							}
						}
					}
					val deformerWorld = res.deformerWorld
					if (deformerWorld != null) {
						deformerWorld.apply(lx, ly, scratch, 0)
						fx = scratch[0]; fy = scratch[1]
					} else {
						fx = lx; fy = ly
					}
				}
			}
			acc[vx] += alpha * (fx - selfX)
			acc[vx + 1] += alpha * (fy - selfY)
		}
	}
	deltaAccum?.let { acc ->
		for (i in world.indices) world[i] += acc[i]
	}
}

private fun applyIrBoneSkinLbs(world: FloatArray, vertexCount: Int, resolved: List<ResolvedIrInfluence>) {
	val totalWeight = FloatArray(vertexCount)
	val accum = FloatArray(world.size)
	val scratch = FloatArray(2)
	for (res in resolved) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.SKIN_LBS) continue
		val skin = res.boneSkin ?: continue
		val phi = res.phi
		val sparse = inf.vertexIndices.shared()
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = inf.weights.shared()
		for (i in 0 until count) {
			if (i >= weights.size) break
			val alpha = weights[i] * phi
			if (alpha == 0f) continue
			val v = if (isSparse) sparse[i] else i
			if (v < 0 || v >= vertexCount) continue
			val vx = v * 2
			skin.applyAffine(world[vx], world[vx + 1], scratch, 0)
			accum[vx] += alpha * scratch[0]
			accum[vx + 1] += alpha * scratch[1]
			totalWeight[v] += alpha
		}
	}
	for (v in 0 until vertexCount) {
		val w = totalWeight[v]
		if (w == 0f) continue
		val rem = 1f - w
		val vx = v * 2
		world[vx] = rem * world[vx] + accum[vx]
		world[vx + 1] = rem * world[vx + 1] + accum[vx + 1]
	}
}

private fun applyIrBoneSkinDqs(world: FloatArray, vertexCount: Int, resolved: List<ResolvedIrInfluence>) {
	val totalWeight = FloatArray(vertexCount)
	val rwAcc = FloatArray(vertexCount)
	val rzAcc = FloatArray(vertexCount)
	val dxAcc = FloatArray(vertexCount)
	val dyAcc = FloatArray(vertexCount)
	val scaleAcc = FloatArray(vertexCount)
	val refRw = FloatArray(vertexCount)
	val refRz = FloatArray(vertexCount)
	val hasRef = BooleanArray(vertexCount)
	for (res in resolved) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.SKIN_DQS && inf.blendMode != InfluenceBlendMode.SKIN_LBS) continue
		val skin = res.boneSkin ?: continue
		val phi = res.phi
		val sparse = inf.vertexIndices.shared()
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = inf.weights.shared()
		for (i in 0 until count) {
			if (i >= weights.size) break
			val alpha = weights[i] * phi
			if (alpha == 0f) continue
			val v = if (isSparse) sparse[i] else i
			if (v < 0 || v >= vertexCount) continue
			var rw = skin.rw; var rz = skin.rz; var dx = skin.dx; var dy = skin.dy
			if (!hasRef[v]) {
				refRw[v] = rw; refRz[v] = rz; hasRef[v] = true
			} else if (rw * refRw[v] + rz * refRz[v] < 0f) {
				rw = -rw; rz = -rz; dx = -dx; dy = -dy
			}
			rwAcc[v] += alpha * rw
			rzAcc[v] += alpha * rz
			dxAcc[v] += alpha * dx
			dyAcc[v] += alpha * dy
			scaleAcc[v] += alpha * skin.scale
			totalWeight[v] += alpha
		}
	}
	for (v in 0 until vertexCount) {
		val wSum = totalWeight[v]
		if (wSum == 0f) continue
		var rw = rwAcc[v]; var rz = rzAcc[v]; var dx = dxAcc[v]; var dy = dyAcc[v]; var scale = scaleAcc[v]
		val rem = 1f - wSum
		if (rem > 1e-6f) {
			val sign = if (refRw[v] < 0f) -1f else 1f
			rw += rem * sign
			scale += rem
		} else if (wSum > 1f) {
			scale /= wSum
		}
		val norm = sqrt(rw * rw + rz * rz)
		if (norm < 1e-8f) continue
		val invNorm = 1f / norm
		rw *= invNorm; rz *= invNorm; dx *= invNorm; dy *= invNorm
		val cosA = rw * rw - rz * rz
		val sinA = 2f * rw * rz
		val tx = 2f * (dx * rw - dy * rz)
		val ty = 2f * (dy * rw + dx * rz)
		val vx = v * 2
		val px = world[vx]; val py = world[vx + 1]
		world[vx] = scale * (cosA * px - sinA * py) + tx
		world[vx + 1] = scale * (sinA * px + cosA * py) + ty
	}
}

// --- CPU Evaluation & Mesh Space Mapping ---

internal class IrDeformedGeometry(
	val worldPositions: Map<String, FloatArray>,
	val drawOrder: Map<String, Float>,
	val opacity: Map<String, Float>,
)

private val REST_CORNERS: List<WeightedCell> = listOf(WeightedCell(0, 1f))

internal object IrDeformationEvaluator {
	fun evaluate(ir: RigIR, parameters: Map<String, Float> = emptyMap()): IrDeformedGeometry {
		val paramsById = ir.parameters.associateBy { it.id }
		val defaults = ir.parameters.associate { it.id to it.default }
		val paramValue: (String) -> Float = { id ->
			val raw = parameters[id] ?: defaults[id] ?: 0f
			val def = paramsById[id]
			if (def != null) normalizeParameterValue(def, raw) else raw
		}
		val defaultValue: (String) -> Float = { defaults[it] ?: 0f }
		val transformWorlds = buildTransformWorlds(ir.deformers, ir.bones, paramValue, defaultValue)
		val boneSkins = computeBoneSkinTransforms(ir.deformers, ir.bones, transformWorlds, defaultValue)
		val worldPositions = HashMap<String, FloatArray>(ir.meshes.size + ir.surfaceSlices.size)
		val drawOrders = HashMap<String, Float>(ir.meshes.size + ir.surfaceSlices.size)
		val opacities = HashMap<String, Float>(ir.meshes.size + ir.surfaceSlices.size)
		for (mesh in ir.meshes) {
			val base = mesh.geometry?.positions?.shared() ?: continue
			val grid = mesh.offsets
			val corners = if (grid != null) gridCorners(grid, paramValue) else REST_CORNERS
			if (corners == null) continue
			val parentId = mesh.parent
			val parentWorld = parentId?.let { transformWorlds[it] }
			if (parentId != null && parentWorld == null) continue
			val blend = meshBlendState(mesh, paramValue, defaultValue)

			var drawOrder = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, paramValue)
			var opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, paramValue)
			if (blend != null) {
				for (contribution in blend.contributions) {
					drawOrder += contribution.weight * (contribution.form.drawOrder - blend.referenceDrawOrder)
					opacity += contribution.weight * (contribution.form.opacity - blend.referenceOpacity)
				}
			}
			opacity = opacity.coerceIn(0f, 1f)
			parentWorld?.let { opacity = (opacity * it.accumulatedOpacity).coerceIn(0f, 1f) }

			val cells = if (grid != null) cellsByLinearIndex(grid) else emptyMap()
			val local = base.copyOf()
			for (corner in corners) {
				val delta = cells[corner.linearIndex]?.form?.deltas?.shared() ?: continue
				val count = minOf(local.size, delta.size)
				for (i in 0 until count) local[i] += corner.weight * delta[i]
			}
			if (blend != null) {
				for (contribution in blend.contributions) {
					val deltas = contribution.form.deltas.shared()
					val count = minOf(local.size, deltas.size)
					for (i in 0 until count) {
						val ref = blend.referenceDeltas?.get(i) ?: 0f
						local[i] += contribution.weight * (deltas[i] - ref)
					}
				}
			}
			val world = FloatArray(local.size)
			val vertexCount = local.size / 2
			for (v in 0 until vertexCount) {
				if (parentWorld != null) parentWorld.apply(local[v * 2], local[v * 2 + 1], world, v * 2)
				else { world[v * 2] = local[v * 2]; world[v * 2 + 1] = local[v * 2 + 1] }
			}
			if (mesh.influences.isNotEmpty()) {
				applyIrInfluencesPreFlip(base, world, mesh.influences, transformWorlds, boneSkins, paramValue, defaultValue)
			}
			for (v in 0 until vertexCount) world[v * 2 + 1] = -world[v * 2 + 1]
			worldPositions[mesh.id] = world
			drawOrders[mesh.id] = drawOrder
			opacities[mesh.id] = opacity
		}
		for (glue in ir.glues) {
			val vertsA = worldPositions[glue.meshA] ?: continue
			val vertsB = worldPositions[glue.meshB] ?: continue
			val intensity = glue.channels.scalarAt(Channel.GLUE_INTENSITY, glue.intensity, paramValue)
			for (pair in glue.pairs) {
				val idxA = pair.a * 2; val idxB = pair.b * 2
				if (idxA + 1 >= vertsA.size || idxB + 1 >= vertsB.size) continue
				val ax = vertsA[idxA]; val ay = vertsA[idxA + 1]
				val bx = vertsB[idxB]; val by = vertsB[idxB + 1]
				vertsA[idxA] = (bx - ax) * pair.weightA * intensity + ax
				vertsA[idxA + 1] = (by - ay) * pair.weightA * intensity + ay
				vertsB[idxB] = (ax - bx) * pair.weightB * intensity + bx
				vertsB[idxB + 1] = (ay - by) * pair.weightB * intensity + by
			}
		}
		for (slice in ir.surfaceSlices) {
			val hostVerts = worldPositions[slice.meshId] ?: continue
			val hostMesh = ir.meshes.firstOrNull { it.id == slice.meshId }
			val hostParentWorld = hostMesh?.parent?.let { transformWorlds[it] }
			var drawOrder = slice.channels.scalarAt(Channel.DRAW_ORDER, slice.drawOrder, paramValue)
			var opacity = slice.channels.scalarAt(Channel.OPACITY, slice.opacity, paramValue)
			if (slice.shapes.isNotEmpty()) {
				val refDrawOrder = slice.channels.scalarAt(Channel.DRAW_ORDER, slice.drawOrder, defaultValue)
				val refOpacity = slice.channels.scalarAt(Channel.OPACITY, slice.opacity, defaultValue)
				for (binding in slice.shapes) {
					val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
					for (key in active) {
						val form = binding.shapes[key.keyIndex] ?: continue
						drawOrder += key.weight * (form.drawOrder - refDrawOrder)
						opacity += key.weight * (form.opacity - refOpacity)
					}
				}
			}
			opacity = opacity.coerceIn(0f, 1f)
			hostParentWorld?.let { opacity = (opacity * it.accumulatedOpacity).coerceIn(0f, 1f) }
			worldPositions[slice.id] = hostVerts
			drawOrders[slice.id] = drawOrder
			opacities[slice.id] = opacity
		}
		return IrDeformedGeometry(worldPositions, drawOrders, opacities)
	}
}

internal class IrMeshSpaceMapping(private val parentWorld: IrDeformerWorld?) {
	fun worldToLocal(world: FloatArray, seedLocal: FloatArray, indices: Set<Int>): FloatArray {
		val local = seedLocal.copyOf()
		val scratch = FloatArray(2)
		for (vertexIndex in indices) {
			val c = vertexIndex * 2
			if (c + 1 >= world.size || c + 1 >= local.size) continue
			val targetX = world[c]
			val targetY = -world[c + 1]
			when (parentWorld) {
				null -> { local[c] = targetX; local[c + 1] = targetY }
				is IrRotationWorld -> invertRotation(parentWorld, targetX, targetY, local, c)
				is IrWarpWorld -> invertWarp(parentWorld, targetX, targetY, local, c, scratch)
			}
		}
		return local
	}

	private fun invertRotation(rotation: IrRotationWorld, targetX: Float, targetY: Float, local: FloatArray, c: Int) {
		val xform = rotation.xform
		val det = xform.c12 * xform.c13 - xform.c15 * xform.c14
		if (abs(det) < 1e-12f) return
		val rx = targetX - xform.ox
		val ry = targetY - xform.oy
		local[c] = (rx * xform.c13 - xform.c15 * ry) / det
		local[c + 1] = (xform.c12 * ry - xform.c14 * rx) / det
	}

	private fun invertWarp(warp: IrWarpWorld, targetX: Float, targetY: Float, local: FloatArray, c: Int, scratch: FloatArray) {
		val tolSq = warpInverseToleranceSquared(warp.cp)
		var u = local[c]; var v = local[c + 1]
		var bestU = u; var bestV = v; var bestErrSq = Float.MAX_VALUE
		for (iter in 0 until WARP_INVERSE_MAX_ITERATIONS) {
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, u, v, scratch, 0)
			val rx = scratch[0] - targetX; val ry = scratch[1] - targetY
			val errSq = rx * rx + ry * ry
			if (errSq < bestErrSq) { bestErrSq = errSq; bestU = u; bestV = v }
			if (errSq <= tolSq) break
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, u + WARP_INVERSE_JACOBIAN_STEP, v, scratch, 0)
			val dxDu = (scratch[0] - (rx + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDu = (scratch[1] - (ry + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, u, v + WARP_INVERSE_JACOBIAN_STEP, scratch, 0)
			val dxDv = (scratch[0] - (rx + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDv = (scratch[1] - (ry + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			val det = dxDu * dyDv - dxDv * dyDu
			if (abs(det) < 1e-12f) break
			var stepU = (-rx * dyDv + dxDv * ry) / det
			var stepV = (-ry * dxDu + dyDu * rx) / det
			val stepLen = sqrt(stepU * stepU + stepV * stepV)
			if (stepLen > WARP_INVERSE_MAX_STEP) {
				val damping = WARP_INVERSE_MAX_STEP / stepLen
				stepU *= damping; stepV *= damping
			}
			u += stepU; v += stepV
		}
		local[c] = bestU; local[c + 1] = bestV
	}
}

internal fun warpInverseToleranceSquared(cp: FloatArray): Float {
	var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
	var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
	val pointCount = cp.size / 2
	for (i in 0 until pointCount) {
		val x = cp[i * 2]; val y = cp[i * 2 + 1]
		minX = minOf(minX, x); maxX = maxOf(maxX, x)
		minY = minOf(minY, y); maxY = maxOf(maxY, y)
	}
	val span = max(maxX - minX, maxY - minY)
	val tol = max(1e-5f * span, 1e-6f)
	return tol * tol
}

internal fun meshSpaceMapping(ir: RigIR, parameters: Map<String, Float>, meshId: String): IrMeshSpaceMapping? {
	val mesh = ir.meshes.firstOrNull { it.id == meshId } ?: return null
	val parentId = mesh.parent ?: return IrMeshSpaceMapping(null)
	val paramsById = ir.parameters.associateBy { it.id }
	val defaults = ir.parameters.associate { it.id to it.default }
	val paramValue: (String) -> Float = { id ->
		val raw = parameters[id] ?: defaults[id] ?: 0f
		val def = paramsById[id]
		if (def != null) normalizeParameterValue(def, raw) else raw
	}
	val parentWorld = buildTransformWorlds(ir.deformers, ir.bones, paramValue) { defaults[it] ?: 0f }[parentId] ?: return null
	return IrMeshSpaceMapping(parentWorld)
}

private class DefaultPoseFallback(val hiddenIds: Set<String>, val clampedDefaults: Map<String, Float>)

private fun defaultPoseFallbackFor(ir: RigIR, defaultPose: IrDeformedGeometry): DefaultPoseFallback? {
	val hiddenAtDefault = ir.meshes.filter { it.geometry != null && defaultPose.worldPositions[it.id] == null }.map { it.id }
	if (hiddenAtDefault.isEmpty()) return null
	return DefaultPoseFallback(hiddenAtDefault.toSet(), clampedDefaultsFor(ir, hiddenAtDefault))
}

private fun clampedDefaultsFor(ir: RigIR, hiddenIds: List<String>): Map<String, Float> {
	val meshById = ir.meshes.associateBy { it.id }
	val deformerById = ir.deformers.associateBy { it.id }
	val lowerByParameter = HashMap<String, Float>()
	val upperByParameter = HashMap<String, Float>()
	fun addAxes(grid: KeyGrid<*>?) {
		for (axis in grid?.axes.orEmpty()) {
			if (axis.keys.isEmpty()) continue
			val first = axis.keys[0]; val last = axis.keys[axis.keys.size - 1]
			lowerByParameter[axis.parameter] = max(lowerByParameter[axis.parameter] ?: first, first)
			upperByParameter[axis.parameter] = min(upperByParameter[axis.parameter] ?: last, last)
		}
	}
	for (meshId in hiddenIds) {
		val mesh = meshById[meshId] ?: continue
		addAxes(mesh.offsets)
		var parentId = mesh.parent
		var steps = 0
		while (parentId != null && steps <= ir.deformers.size) {
			val deformer = deformerById[parentId] ?: break
			when (deformer) {
				is Deformer.Warp -> addAxes(deformer.lattice)
				is Deformer.Rotation -> addAxes(deformer.pivot)
			}
			deformer.channels.values.forEach(::addAxes)
			parentId = deformer.parent
			steps++
		}
	}
	val defaultByParam = ir.parameters.associate { it.id to it.default }
	return buildMap {
		for ((param, lower) in lowerByParameter) {
			val upper = upperByParameter[param] ?: lower
			val def = defaultByParam[param] ?: 0f
			put(param, if (lower <= upper) def.coerceIn(lower, upper) else lower)
		}
	}
}

public fun restMeshesToCanvasSpace(ir: RigIR, initialPoseOverrides: Map<String, Float> = emptyMap()): RigIR {
	val preGlue = ir.copy(glues = emptyList(), meshes = ir.meshes.map { if (it.influences.isEmpty()) it else it.copy(influences = emptyList()) })
	val defaultPose = IrDeformationEvaluator.evaluate(preGlue, initialPoseOverrides)
	val fallback = defaultPoseFallbackFor(ir, defaultPose)
	val clampedPose = fallback?.let { IrDeformationEvaluator.evaluate(preGlue, it.clampedDefaults + initialPoseOverrides) }

	val meshes = ir.meshes.map { mesh ->
		val geometry = mesh.geometry ?: return@map mesh
		val basePositions = geometry.positions.shared()
		val worldPositions = defaultPose.worldPositions[mesh.id] ?: clampedPose?.worldPositions?.get(mesh.id) ?: return@map mesh
		if (worldPositions.size != basePositions.size) return@map mesh
		val anyMismatch = (mesh.offsets?.cells?.any { it.form.deltas.size != basePositions.size } ?: false) ||
			mesh.shapes.any { binding -> binding.shapes.any { it != null && it.deltas.size != basePositions.size } }
		if (anyMismatch) return@map mesh

		val canvasBase = FloatArray(worldPositions.size) { i -> if (i % 2 == 1) -worldPositions[i] else worldPositions[i] }
		val rebasedOffsets = mesh.offsets?.let { grid ->
			KeyGrid(
				grid.axes,
				grid.cells.map { cell ->
					val oldDeltas = cell.form.deltas.shared()
					KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(FloatArray(oldDeltas.size) { i ->
						(basePositions[i] + oldDeltas[i]) - canvasBase[i]
					})))
				},
			)
		}
		val rebasedShapes = if (mesh.offsets == null) mesh.shapes else mesh.shapes.map { binding ->
			binding.copy(
				shapes = binding.shapes.map { form ->
					form?.let { s ->
						val oldDeltas = s.deltas.shared()
						MeshShape(
							Floats.wrap(FloatArray(oldDeltas.size) { i -> (basePositions[i] + oldDeltas[i]) - canvasBase[i] }),
							s.drawOrder, s.opacity, s.multiply, s.screen,
						)
					}
				},
			)
		}
		mesh.copy(
			geometry = MeshGeometry(Floats.wrap(canvasBase), geometry.uvs, geometry.indices),
			offsets = rebasedOffsets,
			shapes = rebasedShapes,
		)
	}
	return ir.copy(meshes = meshes)
}

public fun canvasToParentSpaceFor(ir: RigIR, initialPoseOverrides: Map<String, Float> = emptyMap()): (String, FloatArray) -> FloatArray? {
	val preGlue = ir.copy(glues = emptyList(), meshes = ir.meshes.map { if (it.influences.isEmpty()) it else it.copy(influences = emptyList()) })
	val defaultPose = IrDeformationEvaluator.evaluate(preGlue, initialPoseOverrides)
	val fallback = defaultPoseFallbackFor(ir, defaultPose)
	return { meshId, positions ->
		val pose = if (fallback != null && meshId in fallback.hiddenIds) fallback.clampedDefaults + initialPoseOverrides else initialPoseOverrides
		meshSpaceMapping(ir, pose, meshId)?.let { mapping ->
			val world = FloatArray(positions.size) { i -> if (i % 2 == 0) positions[i] else -positions[i] }
			val seed = FloatArray(positions.size) { LATTICE_CENTRE }
			mapping.worldToLocal(world, seed, positions.indices.step(2).map { it / 2 }.toSet())
		}
	}
}
