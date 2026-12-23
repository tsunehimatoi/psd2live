package io.github.psd2live.format.eval

import io.github.psd2live.format.compile.GeometryEvaluator
import io.github.psd2live.format.compile.GeometrySession
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SurfaceSlice
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal const val PI_F: Float = 3.1415927f

private const val WARP_INVERSE_MAX_ITERATIONS: Int = 20
private const val WARP_INVERSE_JACOBIAN_STEP: Float = 1e-4f
private const val WARP_INVERSE_MAX_STEP: Float = 0.5f
private const val RIGID_INVERSE_MAX_ITERATIONS: Int = 24
private const val LATTICE_CENTRE: Float = 0.5f

private val REST_CORNERS: List<WeightedCell> = listOf(WeightedCell(0, 1f))

internal fun screenCompose(a: Float, b: Float): Float = a + b - a * b

internal fun Rgb.coerceToUnit(): Rgb = Rgb(red.coerceIn(0f, 1f), green.coerceIn(0f, 1f), blue.coerceIn(0f, 1f))

/** A rotation deformer's baked world affine: `x' = c15*y + c12*x + ox`, `y' = c13*y + c14*x + oy`. */
public class IrRotationXform(
	public val c12: Float,
	public val c13: Float,
	public val c14: Float,
	public val c15: Float,
	public val ox: Float,
	public val oy: Float,
) {
	public fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		out[outIndex] = c15 * y + c12 * x + ox
		out[outIndex + 1] = y * c13 + x * c14 + oy
	}
}

/** Builds an [IrRotationXform] from a rotation's world angle (degrees), scale, reflection flags, and origin. */
public fun rotationXform(
	angleDegrees: Float,
	scale: Float,
	flipX: Boolean,
	flipY: Boolean,
	ox: Float,
	oy: Float,
): IrRotationXform {
	val radians = angleDegrees * PI_F / 180f
	val sn = sin(radians.toDouble()).toFloat()
	val cs = cos(radians.toDouble()).toFloat()
	val fx = if (flipX) -1f else 1f
	val fy = if (flipY) -1f else 1f
	return IrRotationXform(
		c12 = cs * scale * fx,
		c13 = fy * cs * scale,
		c14 = fx * scale * sn,
		c15 = -sn * scale * fy,
		ox = ox,
		oy = oy,
	)
}

internal fun warpInGrid(
	cp: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	out: FloatArray,
	outIndex: Int,
): Boolean {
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
		out[outIndex] =
			cp[p10] * cellU * invCellV + cp[p00] * (1 - cellU) * invCellV + cp[p01] * (1 - cellU) * cellV + cp[p11] * cellU * cellV
		out[outIndex + 1] =
			invCellV * cp[p10 + 1] * cellU + cp[p00 + 1] * (1 - cellU) * invCellV + (1 - cellU) * cp[p01 + 1] * cellV + cellU * cp[p11 + 1] * cellV
	}
	return true
}

internal fun warpExtrap(cp: FloatArray, cols: Int, rows: Int, u: Float, v: Float, out: FloatArray, outIndex: Int) {
	val pointsPerRow = cols + 1
	val lastRowBase = rows * pointsPerRow
	val topLeftX = cp[0]
	val topLeftY = cp[1]
	val topRightX = cp[cols * 2]
	val topRightY = cp[cols * 2 + 1]
	val botLeftX = cp[lastRowBase * 2]
	val botLeftY = cp[lastRowBase * 2 + 1]
	val botRightX = cp[(cols + lastRowBase) * 2]
	val botRightY = cp[(cols + lastRowBase) * 2 + 1]
	val gridU = cols * u
	val gridV = rows * v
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
	var blendU = 0f
	var blendV = 0f
	var corner0x = 0f
	var corner0y = 0f
	var corner1x = 0f
	var corner1y = 0f
	var corner2x = 0f
	var corner2y = 0f
	var corner3x = 0f
	var corner3y = 0f
	if (u <= 0f) {
		blendU = (u + 2f) * 0.5f
		corner3x = originX - 2f * dUx
		corner3y = originY - 2f * dUy
		if (v <= 0f) {
			corner2x = topLeftX
			corner2y = topLeftY
			blendV = (v + 2f) * 0.5f
			corner1x = originX - 2f * dVx
			corner0x = corner3x - 2f * dVx
			corner1y = originY - 2f * dVy
			corner0y = corner3y - 2f * dVy
		} else if (v < 1f) {
			var loIdx = gridV.toInt()
			val edgeHi: Float
			val hiIdx: Int
			if (rows == loIdx) {
				loIdx = rows - 1
				hiIdx = rows
				edgeHi = rows.toFloat()
			} else {
				hiIdx = loIdx + 1
				edgeHi = (loIdx + 1).toFloat()
			}
			blendV = gridV - loIdx
			val edgeLo = loIdx.toFloat() / rows
			corner1x = cp[loIdx * pointsPerRow * 2]
			corner1y = cp[loIdx * pointsPerRow * 2 + 1]
			corner2x = cp[hiIdx * pointsPerRow * 2]
			corner2y = cp[hiIdx * pointsPerRow * 2 + 1]
			corner0x = edgeLo * dVx + corner3x
			corner0y = edgeLo * dVy + corner3y
			corner3x = (edgeHi / rows) * dVx + corner3x
			corner3y = (edgeHi / rows) * dVy + corner3y
		} else {
			corner1x = botLeftX
			corner1y = botLeftY
			blendV = (v - 1f) * 0.5f
			corner0x = corner3x + dVx
			corner0y = corner3y + dVy
			corner3x = 3f * dVx + corner3x
			corner2x = 3f * dVx + originX
			corner3y = 3f * dVy + corner3y
			corner2y = 3f * dVy + originY
		}
	} else if (u < 1f) {
		if (v <= 0f) {
			var loIdx = gridU.toInt()
			val edgeX: Float
			val edgeY: Float
			val edgeHi: Float
			if (cols == loIdx) {
				loIdx = cols - 1
				edgeX = topRightX
				edgeY = topRightY
				edgeHi = cols.toFloat()
			} else {
				edgeX = cp[(loIdx + 1) * 2]
				edgeY = cp[(loIdx + 1) * 2 + 1]
				edgeHi = (loIdx + 1).toFloat()
			}
			corner2y = edgeY
			blendV = (v + 2f) * 0.5f
			blendU = gridU - loIdx
			val edgeLo = loIdx.toFloat() / cols
			corner3x = cp[loIdx * 2]
			corner3y = cp[loIdx * 2 + 1]
			corner2x = edgeX
			corner0x = (edgeLo * dUx + originX) - 2f * dVx
			corner0y = (edgeLo * dUy + originY) - 2f * dVy
			corner1x = ((edgeHi / cols) * dUx + originX) - 2f * dVx
			corner1y = ((edgeHi / cols) * dUy + originY) - 2f * dVy
		} else if (v >= 1f) {
			var loIdx = gridU.toInt()
			val edgeHi: Float
			val hiIdx: Int
			if (cols == loIdx) {
				loIdx = cols - 1
				hiIdx = cols
				edgeHi = cols.toFloat()
			} else {
				hiIdx = loIdx + 1
				edgeHi = (loIdx + 1).toFloat()
			}
			blendV = (v - 1f) * 0.5f
			blendU = gridU - loIdx
			val edgeLo = loIdx.toFloat() / cols
			corner0x = cp[(loIdx + lastRowBase) * 2]
			corner0y = cp[(loIdx + lastRowBase) * 2 + 1]
			corner1x = cp[(lastRowBase + hiIdx) * 2]
			corner1y = cp[(lastRowBase + hiIdx) * 2 + 1]
			corner2x = (edgeHi / cols) * dUx + originX + 3f * dVx
			corner3x = edgeLo * dUx + originX + 3f * dVx
			corner3y = edgeLo * dUy + originY + 3f * dVy
			corner2y = (edgeHi / cols) * dUy + originY + 3f * dVy
		} else {
			out[outIndex] = originX + dUx * u + dVx * v
			out[outIndex + 1] = originY + dVy * v + dUy * u
			return
		}
	} else {
		blendU = (u - 1f) * 0.5f
		corner2x = 3f * dUx + originX
		corner2y = 3f * dUy + originY
		if (v <= 0f) {
			corner3x = topRightX
			corner3y = topRightY
			blendV = (v + 2f) * 0.5f
			corner0x = (originX + dUx) - 2f * dVx
			corner1x = corner2x - 2f * dVx
			corner1y = corner2y - 2f * dVy
			corner0y = (originY + dUy) - 2f * dVy
		} else if (v < 1f) {
			var loIdx = gridV.toInt()
			val edgeHi: Float
			val hiIdx: Int
			if (rows == loIdx) {
				loIdx = rows - 1
				hiIdx = rows
				edgeHi = rows.toFloat()
			} else {
				hiIdx = loIdx + 1
				edgeHi = (loIdx + 1).toFloat()
			}
			blendV = gridV - loIdx
			corner0x = cp[(loIdx * pointsPerRow + cols) * 2]
			corner0y = cp[(loIdx * pointsPerRow + cols) * 2 + 1]
			corner3x = cp[(hiIdx * pointsPerRow + cols) * 2]
			corner3y = cp[(hiIdx * pointsPerRow + cols) * 2 + 1]
			val edgeLo = loIdx.toFloat() / rows
			corner1x = edgeLo * dVx + corner2x
			corner1y = edgeLo * dVy + corner2y
			corner2x = (edgeHi / rows) * dVx + corner2x
			corner2y = (edgeHi / rows) * dVy + corner2y
		} else {
			corner0x = botRightX
			corner0y = botRightY
			blendV = (v - 1f) * 0.5f
			corner1x = corner2x + dVx
			corner1y = corner2y + dVy
			corner3x = originX + dUx + 3f * dVx
			corner2x = 3f * dVx + corner2x
			corner3y = originY + dUy + 3f * dVy
			corner2y = 3f * dVy + corner2y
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

/** Warp-transforms `(u, v)` through [cp] (in-grid or extrapolated outside `[0, 1)^2`). */
public fun warpApply(
	cp: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	out: FloatArray,
	outIndex: Int,
) {
	if (!warpInGrid(cp, cols, rows, bilinear, u, v, out, outIndex)) {
		warpExtrap(cp, cols, rows, u, v, out, outIndex)
	}
}

/** The squared convergence tolerance for the warp inverse, scaled to [cp]'s bounding extent. */
public fun warpInverseToleranceSquared(cp: FloatArray): Float {
	var minX = Float.MAX_VALUE
	var maxX = -Float.MAX_VALUE
	var minY = Float.MAX_VALUE
	var maxY = -Float.MAX_VALUE
	val pointCount = cp.size / 2
	for (pointIndex in 0 until pointCount) {
		val x = cp[pointIndex * 2]
		val y = cp[pointIndex * 2 + 1]
		minX = minOf(minX, x)
		maxX = maxOf(maxX, x)
		minY = minOf(minY, y)
		maxY = maxOf(maxY, y)
	}
	val span = max(maxX - minX, maxY - minY)
	val tolerance = max(1e-5f * span, 1e-6f)
	return tolerance * tolerance
}

/** Remaps one `(u, v)` point from [cpOld] to [cpNew] preserving its parent-space position. */
public fun warpRemapPoint(
	cpOld: FloatArray,
	cpNew: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	scratch: FloatArray = FloatArray(2),
	toleranceSquared: Float = warpInverseToleranceSquared(cpNew),
): Pair<Float, Float> {
	warpApply(cpOld, cols, rows, bilinear, u, v, scratch, 0)
	val targetX = scratch[0]
	val targetY = scratch[1]
	var currentU = u
	var currentV = v
	var bestU = currentU
	var bestV = currentV
	var bestErrorSquared = Float.MAX_VALUE
	val h = WARP_INVERSE_JACOBIAN_STEP
	for (iteration in 0 until RIGID_INVERSE_MAX_ITERATIONS) {
		warpApply(cpNew, cols, rows, bilinear, currentU, currentV, scratch, 0)
		val resX = scratch[0] - targetX
		val resY = scratch[1] - targetY
		val err = resX * resX + resY * resY
		if (err < bestErrorSquared) {
			bestErrorSquared = err
			bestU = currentU
			bestV = currentV
		}
		if (err <= toleranceSquared) break
		warpApply(cpNew, cols, rows, bilinear, currentU + h, currentV, scratch, 0)
		val dxDu = (scratch[0] - targetX - resX) / h
		val dyDu = (scratch[1] - targetY - resY) / h
		warpApply(cpNew, cols, rows, bilinear, currentU, currentV + h, scratch, 0)
		val dxDv = (scratch[0] - targetX - resX) / h
		val dyDv = (scratch[1] - targetY - resY) / h
		val det = dxDu * dyDv - dxDv * dyDu
		if (abs(det) < 1e-12f) break
		currentU += (-resX * dyDv + dxDv * resY) / det
		currentV += (-resY * dxDu + dyDu * resX) / det
	}
	return Pair(bestU, bestV)
}

/** Remaps interleaved `(u, v)` points from [cpOld] to [cpNew] preserving parent-space positions. */
public fun warpRemapPoints(
	cpOld: FloatArray,
	cpNew: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	points: FloatArray,
	scratch: FloatArray = FloatArray(2),
	toleranceSquared: Float = warpInverseToleranceSquared(cpNew),
): FloatArray {
	val out = FloatArray(points.size)
	for (i in points.indices step 2) {
		val (nu, nv) = warpRemapPoint(cpOld, cpNew, cols, rows, bilinear, points[i], points[i + 1], scratch, toleranceSquared)
		out[i] = nu
		out[i + 1] = nv
	}
	return out
}

/** A deformer's baked world transform and accumulated render channels. */
public sealed interface IrDeformerWorld {
	public val accY: Float
	public val accumulatedOpacity: Float
	public val accumulatedMultiplyColor: Rgb
	public val accumulatedScreenColor: Rgb
	public fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int)
}

/** A warp deformer's baked world lattice transform. */
public class IrWarpWorld(
	public val cp: FloatArray,
	public val cols: Int,
	public val rows: Int,
	public val bilinear: Boolean,
	override val accY: Float,
	override val accumulatedOpacity: Float = 1f,
	override val accumulatedMultiplyColor: Rgb = Rgb.White,
	override val accumulatedScreenColor: Rgb = Rgb.Black,
) : IrDeformerWorld {
	override fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		warpApply(cp, cols, rows, bilinear, x, y, out, outIndex)
	}
}

/** A rotation deformer's baked world affine transform. */
public class IrRotationWorld(
	public val xform: IrRotationXform,
	override val accY: Float,
	override val accumulatedOpacity: Float = 1f,
	override val accumulatedMultiplyColor: Rgb = Rgb.White,
	override val accumulatedScreenColor: Rgb = Rgb.Black,
) : IrDeformerWorld {
	override fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		xform.apply(x, y, out, outIndex)
	}
}

private class DeformerChannels(
	val opacity: Float,
	val multiplyColor: Rgb,
	val screenColor: Rgb,
)

private class DeformerBlendChannelDeltas(
	val opacity: Float,
	val multiplyColor: Rgb,
	val screenColor: Rgb,
)

private fun cascadeDeformerChannels(local: DeformerChannels, parent: IrDeformerWorld?): DeformerChannels {
	val clampedOpacity = local.opacity.coerceIn(0f, 1f)
	val clampedMultiply = local.multiplyColor.coerceToUnit()
	val clampedScreen = local.screenColor.coerceToUnit()
	val parentOpacity = parent?.accumulatedOpacity ?: 1f
	val parentMultiply = parent?.accumulatedMultiplyColor ?: Rgb.White
	val parentScreen = parent?.accumulatedScreenColor ?: Rgb.Black
	return DeformerChannels(
		opacity = (clampedOpacity * parentOpacity).coerceIn(0f, 1f),
		multiplyColor = Rgb(
			clampedMultiply.red * parentMultiply.red,
			clampedMultiply.green * parentMultiply.green,
			clampedMultiply.blue * parentMultiply.blue,
		).coerceToUnit(),
		screenColor = Rgb(
			screenCompose(clampedScreen.red, parentScreen.red),
			screenCompose(clampedScreen.green, parentScreen.green),
			screenCompose(clampedScreen.blue, parentScreen.blue),
		).coerceToUnit(),
	)
}

private fun withBlendChannelDeltas(local: DeformerChannels, deltas: DeformerBlendChannelDeltas?): DeformerChannels {
	if (deltas == null) {
		return DeformerChannels(local.opacity.coerceIn(0f, 1f), local.multiplyColor.coerceToUnit(), local.screenColor.coerceToUnit())
	}
	return DeformerChannels(
		(local.opacity + deltas.opacity).coerceIn(0f, 1f),
		Rgb(
			local.multiplyColor.red + deltas.multiplyColor.red,
			local.multiplyColor.green + deltas.multiplyColor.green,
			local.multiplyColor.blue + deltas.multiplyColor.blue,
		).coerceToUnit(),
		Rgb(
			local.screenColor.red + deltas.screenColor.red,
			local.screenColor.green + deltas.screenColor.green,
			local.screenColor.blue + deltas.screenColor.blue,
		).coerceToUnit(),
	)
}

internal class ActiveBlendKey(val keyIndex: Int, val weight: Float)

internal fun activeBlendKeys(binding: BlendBinding<*>, value: Float, limitMultiplier: Float): List<ActiveBlendKey> {
	if (limitMultiplier <= 0f) return emptyList()
	val keys = binding.keys
	if (keys.size < 2) return emptyList()
	var lowerKeyIndex = 0
	while (lowerKeyIndex + 1 < keys.size && keys[lowerKeyIndex + 1] <= value) {
		lowerKeyIndex++
	}
	val span = if (lowerKeyIndex + 1 < keys.size) keys[lowerKeyIndex + 1] - keys[lowerKeyIndex] else 0f
	val fraction = when {
		value <= keys[0] -> 0f
		lowerKeyIndex + 1 >= keys.size -> 0f
		span > 0f -> (value - keys[lowerKeyIndex]) / span
		else -> 0f
	}
	val active = ArrayList<ActiveBlendKey>(2)
	val lowerWeight = (1f - fraction) * limitMultiplier
	if (lowerKeyIndex != binding.neutralIndex && lowerWeight > 0f) {
		active.add(ActiveBlendKey(lowerKeyIndex, lowerWeight))
	}
	val upperWeight = fraction * limitMultiplier
	if (fraction > 0f && lowerKeyIndex + 1 != binding.neutralIndex && upperWeight > 0f) {
		active.add(ActiveBlendKey(lowerKeyIndex + 1, upperWeight))
	}
	return active
}

internal fun limitMultiplier(limits: List<BlendLimit>, paramValue: (String) -> Float): Float {
	var multiplier = 1f
	for (limit in limits) {
		val points = limit.points
		if (points.isEmpty()) continue
		val value = paramValue(limit.parameter)
		val capped = when {
			value <= points.first().value -> points.first().weight
			value >= points.last().value -> points.last().weight
			else -> {
				var lowerPointIndex = 0
				while (lowerPointIndex + 1 < points.size && points[lowerPointIndex + 1].value <= value) {
					lowerPointIndex++
				}
				val lower = points[lowerPointIndex]
				val upper = points[lowerPointIndex + 1]
				val span = upper.value - lower.value
				if (span > 0f) {
					val fraction = (value - lower.value) / span
					lower.weight + fraction * (upper.weight - lower.weight)
				} else {
					lower.weight
				}
			}
		}
		if (capped < multiplier) multiplier = capped
	}
	return multiplier
}

private fun <F> deformerBlendChannelDeltas(
	bindings: List<BlendBinding<F>>,
	channels: Channels,
	staticOpacity: Float,
	staticMultiply: Rgb,
	staticScreen: Rgb,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	channelsOf: (F) -> DeformerBlendChannelDeltas,
): DeformerBlendChannelDeltas? {
	if (bindings.isEmpty()) return null
	var opacity = 0f
	var multiplyRed = 0f
	var multiplyGreen = 0f
	var multiplyBlue = 0f
	var screenRed = 0f
	var screenGreen = 0f
	var screenBlue = 0f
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
			val c = channelsOf(form)
			contributed = true
			opacity += key.weight * (c.opacity - reference.opacity)
			multiplyRed += key.weight * (c.multiplyColor.red - reference.multiplyColor.red)
			multiplyGreen += key.weight * (c.multiplyColor.green - reference.multiplyColor.green)
			multiplyBlue += key.weight * (c.multiplyColor.blue - reference.multiplyColor.blue)
			screenRed += key.weight * (c.screenColor.red - reference.screenColor.red)
			screenGreen += key.weight * (c.screenColor.green - reference.screenColor.green)
			screenBlue += key.weight * (c.screenColor.blue - reference.screenColor.blue)
		}
	}
	return if (contributed) DeformerBlendChannelDeltas(opacity, Rgb(multiplyRed, multiplyGreen, multiplyBlue), Rgb(screenRed, screenGreen, screenBlue)) else null
}

private fun warpBlendDeltas(
	warp: Deformer.Warp,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
): FloatArray? {
	if (warp.shapes.isEmpty()) return null
	var deltas: FloatArray? = null
	var reference: FloatArray? = null
	for (binding in warp.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			if (reference == null) {
				reference = warpControlPointsAt(warp.lattice, defaultValue) ?: FloatArray(form.points.size)
			}
			val target = deltas ?: FloatArray(form.points.size).also { deltas = it }
			val count = minOf(target.size, form.points.size, reference.size)
			for (i in 0 until count) {
				target[i] += key.weight * (form.points[i] - reference[i])
			}
		}
	}
	return deltas
}

private class RotationBlendDeltas(val originX: Float, val originY: Float, val angle: Float, val scale: Float)

private fun rotationBlendDeltas(
	rotation: Deformer.Rotation,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
): RotationBlendDeltas? {
	if (rotation.shapes.isEmpty()) return null
	var originX = 0f
	var originY = 0f
	var angle = 0f
	var scale = 0f
	var contributed = false
	var reference: Pivot? = null
	for (binding in rotation.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			if (reference == null) {
				reference = rotationFormAt(rotation.pivot, defaultValue) ?: Pivot(0f, 0f, 0f, 1f)
			}
			originX += key.weight * (form.x - reference.x)
			originY += key.weight * (form.y - reference.y)
			angle += key.weight * (form.angle - reference.angle)
			scale += key.weight * (form.scale - reference.scale)
			contributed = true
		}
	}
	return if (contributed) RotationBlendDeltas(originX, originY, angle, scale) else null
}

internal fun normalizeParameterValue(param: Parameter, raw: Float): Float {
	val v = if (raw.isFinite()) raw else param.default
	val lo = minOf(param.min, param.max)
	val hi = maxOf(param.min, param.max)
	val span = hi - lo
	if (param.repeat && span > 0f && (v < lo || v >= hi)) {
		return ((v - lo).mod(span)) + lo
	}
	return v.coerceIn(lo, hi)
}

private fun normalizedParamLookup(ir: RigIR, parameters: Map<String, Float>): (String) -> Float {
	val byId = ir.parameters.associateBy { it.id }
	return { id ->
		val param = byId[id]
		if (param == null) {
			parameters[id]?.takeIf { it.isFinite() } ?: 0f
		} else {
			normalizeParameterValue(param, parameters[id] ?: param.default)
		}
	}
}

/** Builds every deformer's (and bone's) world transform top-down for [ir] at [parameters]. */
public fun buildDeformerWorlds(
	ir: RigIR,
	parameters: Map<String, Float> = emptyMap(),
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
): Map<String, IrDeformerWorld> {
	val defaults = ir.parameters.associate { it.id to it.default }
	return buildTransformWorlds(
		deformers = ir.deformers,
		bones = ir.bones,
		paramValue = normalizedParamLookup(ir, parameters),
		defaultValue = { defaults[it] ?: 0f },
		channelOverrides = channelOverrides,
	)
}

/** Builds every deformer's and bone's world transform top-down in one unified topological pass. */
public fun buildTransformWorlds(
	deformers: List<Deformer>,
	bones: List<Bone>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
): Map<String, IrDeformerWorld> {
	if (bones.isEmpty()) return buildDeformerWorlds(deformers, paramValue, defaultValue, channelOverrides)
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
				is Deformer.Warp -> buildWarpWorld(deformer, paramValue, defaultValue, parentWorld, channelOverrides)
				is Deformer.Rotation -> buildRotationWorld(deformer, paramValue, defaultValue, parentWorld, channelOverrides)
			}
			if (world != null) {
				worlds[deformer.id] = world
				built = true
			}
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
			if (world != null) {
				worlds[bone.id] = world
				built = true
			}
		}
		if (!built) break
		pendingDeformers = deferredDeformers
		pendingBones = deferredBones
	}
	return worlds
}

/** Builds a native [Bone]'s world transform given its [parentWorld]. */
public fun buildBoneWorld(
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
		originX = 0f
		originY = 0f
		scaleAccum = 0f
		angleAccum = 0f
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
		var dx = 0f; var dy = 0f; var da = 0f; var ds = 0f
		var ref: Pivot? = null
		for (binding in bone.shapes) {
			val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
			for (key in active) {
				val form = binding.shapes[key.keyIndex] ?: continue
				if (ref == null) ref = rotationFormAt(bone.pivot, defaultValue) ?: Pivot(bone.restX, bone.restY, 0f, 1f)
				dx += key.weight * (form.x - ref.x)
				dy += key.weight * (form.y - ref.y)
				da += key.weight * (form.angle - ref.angle)
				ds += key.weight * (form.scale - ref.scale)
			}
		}
		originX += dx; originY += dy; angleAccum += da; scaleAccum += ds
	}
	val angleDegrees = bone.restAngle + angleAccum
	val parentAccY = parentWorld?.accY ?: 1f
	val scale = parentAccY * scaleAccum
	val worldOriginX: Float
	val worldOriginY: Float
	val worldAngle: Float
	if (parentWorld == null) {
		worldOriginX = originX
		worldOriginY = originY
		worldAngle = angleDegrees
	} else {
		val disp = if (parentWorld is IrRotationWorld) -10f else -0.1f
		val scratch = FloatArray(2)
		parentWorld.apply(originX, originY, scratch, 0)
		val worldPosX = scratch[0]
		val worldPosY = scratch[1]
		var dx = 0f
		var dy = 0f
		var found = false
		val epsX = 4f * Math.ulp(worldPosX)
		val epsY = 4f * Math.ulp(worldPosY)
		var probeScale = 1f
		var iteration = 0
		while (iteration < 10) {
			parentWorld.apply(originX, originY + disp * probeScale, scratch, 0)
			dx = scratch[0] - worldPosX
			dy = scratch[1] - worldPosY
			if (abs(dx) > epsX || abs(dy) > epsY) {
				found = true
				break
			}
			parentWorld.apply(originX, originY - disp * probeScale, scratch, 0)
			dx = worldPosX - scratch[0]
			dy = worldPosY - scratch[1]
			if (abs(dx) > epsX || abs(dy) > epsY) {
				found = true
				break
			}
			probeScale *= 0.1f
			iteration++
		}
		var inherited = if (!found) {
			0f
		} else {
			atan2(disp.toDouble(), 0.0).toFloat() - atan2(dy.toDouble(), dx.toDouble()).toFloat()
		}
		while (inherited > PI_F) inherited -= 2f * PI_F
		while (inherited < -PI_F) inherited += 2f * PI_F
		worldOriginX = worldPosX
		worldOriginY = worldPosY
		worldAngle = angleDegrees - inherited * 180f / PI_F
	}
	return IrRotationWorld(
		rotationXform(worldAngle, scale, bone.flipX, bone.flipY, worldOriginX, worldOriginY),
		scale,
		parentWorld?.accumulatedOpacity ?: 1f,
		parentWorld?.accumulatedMultiplyColor ?: Rgb.White,
		parentWorld?.accumulatedScreenColor ?: Rgb.Black,
	)
}

internal class IrBoneSkinTransform(
	val a00: Float, val a01: Float, val a10: Float, val a11: Float, val tx: Float, val ty: Float,
	val rw: Float, val rz: Float, val dx: Float, val dy: Float, val scale: Float,
) {
	fun applyAffine(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		out[outIndex] = a00 * x + a01 * y + tx
		out[outIndex + 1] = a10 * x + a11 * y + ty
	}

	companion object {
		val Identity: IrBoneSkinTransform = IrBoneSkinTransform(1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

		fun fromWorldPair(bind: IrRotationXform, posed: IrRotationXform): IrBoneSkinTransform {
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
			val half = atan2(a10.toDouble(), a00.toDouble()) * 0.5
			val rw = cos(half).toFloat()
			val rz = sin(half).toFloat()
			val dx = 0.5f * (tx * rw + ty * rz)
			val dy = 0.5f * (ty * rw - tx * rz)
			return IrBoneSkinTransform(a00, a01, a10, a11, tx, ty, rw, rz, dx, dy, scale)
		}
	}
}

internal fun computeBoneSkinTransforms(
	deformers: List<Deformer>,
	bones: List<Bone>,
	posedWorlds: Map<String, IrDeformerWorld>,
	defaultValue: (String) -> Float,
): Map<String, IrBoneSkinTransform> {
	if (bones.isEmpty()) return emptyMap()
	val bindWorlds = buildTransformWorlds(deformers, bones, defaultValue, defaultValue)
	val skins = HashMap<String, IrBoneSkinTransform>(bones.size)
	for (bone in bones) {
		val posed = posedWorlds[bone.id] as? IrRotationWorld ?: continue
		val bind = bindWorlds[bone.id] as? IrRotationWorld ?: continue
		skins[bone.id] = IrBoneSkinTransform.fromWorldPair(bind.xform, posed.xform)
	}
	return skins
}

private class ResolvedIrInfluence(
	val influence: DeformInfluence,
	val effectiveIntensity: Float,
	val boneSkin: IrBoneSkinTransform?,
	val deformerWorld: IrDeformerWorld?,
	val localCorners: List<WeightedCell>?,
	val localBlendContributions: List<MeshBlendContribution>,
	val localBlendRefDeltas: FloatArray?,
)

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

private fun resolveIrInfluences(
	influences: List<DeformInfluence>,
	transformWorlds: Map<String, IrDeformerWorld>,
	boneSkins: Map<String, IrBoneSkinTransform>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
): List<ResolvedIrInfluence> {
	if (influences.isEmpty()) return emptyList()
	val resolved = ArrayList<ResolvedIrInfluence>(influences.size)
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
		val source = inf.source
		val boneSkin = (source as? InfluenceSource.Bone)?.let { boneSkins[it.boneId] }
		val deformerWorld = (source as? InfluenceSource.DeformerChain)?.deformerId?.let { transformWorlds[it] }
		if (source is InfluenceSource.Bone && boneSkin == null) continue
		if (source is InfluenceSource.DeformerChain && source.deformerId != null && deformerWorld == null) continue
		val localOffsets = inf.localOffsets
		val localCorners = localOffsets?.let { gridCorners(it, paramValue) }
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
			if (localBlends.isNotEmpty() && localOffsets != null) {
				val refCorners = gridCorners(localOffsets, defaultValue)
				if (refCorners != null) {
					val cells = cellsByLinearIndex(localOffsets)
					val size = localBlends[0].form.deltas.size
					val ref = FloatArray(size)
					for (c in refCorners) {
						val d = cells[c.linearIndex]?.form?.deltas ?: continue
						val n = minOf(size, d.size)
						for (k in 0 until n) ref[k] += c.weight * d[k]
					}
					localRef = ref
				}
			}
		}
		resolved.add(ResolvedIrInfluence(inf, phi, boneSkin, deformerWorld, localCorners, localBlends, localRef))
	}
	return resolved
}

/**
 * Evaluates a [DeformInfluence]'s effective intensity multiplier at [ir]'s default parameter pose
 * (`intensity * intensityChannels * intensityModulators`). Used by static-skinning export targets
 * so bone skin weights match the rest-pose evaluation semantics.
 */
public fun restInfluenceIntensity(ir: RigIR, influence: DeformInfluence): Float {
	val paramsById = ir.parameters.associateBy { it.id }
	val defaultValue: (String) -> Float = { id ->
		val p = paramsById[id]
		if (p != null) normalizeParameterValue(p, p.default) else 0f
	}
	var phi = influence.intensity
	for (track in influence.intensityChannels) phi *= trackScalarAt(track, 1f, defaultValue)
	for (mod in influence.intensityModulators) {
		val baseVal = mod.track?.let { trackScalarAt(it, mod.base, defaultValue) } ?: mod.base
		var eff = baseVal
		for (binding in mod.shapes) {
			val active = activeBlendKeys(binding, defaultValue(binding.parameter), limitMultiplier(binding.limits, defaultValue))
			for (key in active) {
				val target = binding.shapes[key.keyIndex] ?: continue
				eff += key.weight * (target - baseVal)
			}
		}
		phi *= eff.coerceIn(0f, 1f)
	}
	return phi
}

private fun applyIrInfluencesPreFlip(base: FloatArray, world: FloatArray, influences: List<ResolvedIrInfluence>) {
	if (influences.isEmpty()) return
	val vertexCount = world.size / 2
	var hasLbs = false
	var hasDqs = false
	for (res in influences) {
		when (res.influence.blendMode) {
			InfluenceBlendMode.SKIN_LBS -> hasLbs = true
			InfluenceBlendMode.SKIN_DQS -> hasDqs = true
			InfluenceBlendMode.WEIGHTED_SUM -> Unit
		}
	}
	if (hasDqs) applyIrBoneSkinDqs(world, vertexCount, influences)
	else if (hasLbs) applyIrBoneSkinLbs(world, vertexCount, influences)

	var deltaAccum: FloatArray? = null
	val scratch = FloatArray(2)
	for (res in influences) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.WEIGHTED_SUM) continue
		val phi = res.effectiveIntensity
		val sparse = inf.vertexIndices.shared()
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = inf.weights.shared()
		val restOverride = inf.sourceRestPositions?.shared()
		val localGrid = inf.localOffsets
		val localCells = localGrid?.let(::cellsByLinearIndex)
		val localCorners = res.localCorners
		val localBlends = res.localBlendContributions
		val localRef = res.localBlendRefDeltas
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
							val d = localCells[corner.linearIndex]?.form?.deltas ?: continue
							if (deltaIdx + 1 < d.size) {
								lx += corner.weight * d[deltaIdx]
								ly += corner.weight * d[deltaIdx + 1]
							}
						}
					}
					if (localBlends.isNotEmpty()) {
						val deltaIdx = i * 2
						for (contrib in localBlends) {
							val d = contrib.form.deltas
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

private fun applyIrBoneSkinLbs(world: FloatArray, vertexCount: Int, influences: List<ResolvedIrInfluence>) {
	val totalWeight = FloatArray(vertexCount)
	val accum = FloatArray(world.size)
	val scratch = FloatArray(2)
	for (res in influences) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.SKIN_LBS) continue
		val skin = res.boneSkin ?: continue
		val phi = res.effectiveIntensity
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

private fun applyIrBoneSkinDqs(world: FloatArray, vertexCount: Int, influences: List<ResolvedIrInfluence>) {
	val totalWeight = FloatArray(vertexCount)
	val rwAcc = FloatArray(vertexCount); val rzAcc = FloatArray(vertexCount)
	val dxAcc = FloatArray(vertexCount); val dyAcc = FloatArray(vertexCount)
	val scaleAcc = FloatArray(vertexCount)
	val refRw = FloatArray(vertexCount); val refRz = FloatArray(vertexCount)
	val hasRef = BooleanArray(vertexCount)
	for (res in influences) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.SKIN_DQS && inf.blendMode != InfluenceBlendMode.SKIN_LBS) continue
		val skin = res.boneSkin ?: continue
		val phi = res.effectiveIntensity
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
			rwAcc[v] += alpha * rw; rzAcc[v] += alpha * rz
			dxAcc[v] += alpha * dx; dyAcc[v] += alpha * dy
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

/** Builds every deformer's world transform top-down (parents first). */
public fun buildDeformerWorlds(
	deformers: List<Deformer>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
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
			if (!parentKnown) {
				deferred.add(deformer)
				continue
			}
			val parentWorld = parentId?.let { worlds[it] }
			val world = when (deformer) {
				is Deformer.Warp -> buildWarpWorld(deformer, paramValue, defaultValue, parentWorld, channelOverrides)
				is Deformer.Rotation -> buildRotationWorld(deformer, paramValue, defaultValue, parentWorld, channelOverrides)
			}
			if (world != null) {
				worlds[deformer.id] = world
				built = true
			}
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
	channelOverrides: Map<Pair<String, Channel>, ChannelValue>,
): IrDeformerWorld? {
	val grid = warp.lattice ?: return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val cells = cellsByLinearIndex(grid)
	val pointCount = (warp.rows + 1) * (warp.columns + 1)
	val cp = FloatArray(pointCount * 2)
	for (corner in corners) {
		val controlPoints = cells[corner.linearIndex]?.form?.points ?: continue
		val count = minOf(cp.size, controlPoints.size)
		for (coordIndex in 0 until count) {
			cp[coordIndex] += corner.weight * controlPoints[coordIndex]
		}
	}
	warpBlendDeltas(warp, paramValue, defaultValue)?.let { deltas ->
		val count = minOf(cp.size, deltas.size)
		for (coordIndex in 0 until count) {
			cp[coordIndex] += deltas[coordIndex]
		}
	}
	val overrideFor: (Channel) -> ChannelValue? =
		if (channelOverrides.isEmpty()) ({ null })
		else ({ channel -> channelOverrides[warp.id to channel] })
	val channels = cascadeDeformerChannels(
		withBlendChannelDeltas(
			DeformerChannels(
				warp.channels.scalarAt(Channel.OPACITY, warp.opacity, paramValue, overrideFor(Channel.OPACITY)),
				warp.channels.colorAt(Channel.MULTIPLY_COLOR, warp.multiply, paramValue, overrideFor(Channel.MULTIPLY_COLOR)),
				warp.channels.colorAt(Channel.SCREEN_COLOR, warp.screen, paramValue, overrideFor(Channel.SCREEN_COLOR)),
			),
			deformerBlendChannelDeltas(warp.shapes, warp.channels, warp.opacity, warp.multiply, warp.screen, paramValue, defaultValue) {
				DeformerBlendChannelDeltas(it.opacity, it.multiply, it.screen)
			},
		),
		parentWorld,
	)
	val parentAccY = parentWorld?.accY ?: 1f
	if (parentWorld != null) {
		for (pointIndex in 0 until pointCount) {
			parentWorld.apply(cp[pointIndex * 2], cp[pointIndex * 2 + 1], cp, pointIndex * 2)
		}
	}
	return IrWarpWorld(cp, warp.columns, warp.rows, warp.bilinear, parentAccY, channels.opacity, channels.multiplyColor, channels.screenColor)
}

/** Builds a rotation deformer's world transform given its [parentWorld]. */
public fun buildRotationWorld(
	rotation: Deformer.Rotation,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	parentWorld: IrDeformerWorld?,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
): IrDeformerWorld? {
	val grid = rotation.pivot ?: return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val cells = cellsByLinearIndex(grid)
	var originX = 0f
	var originY = 0f
	var scaleAccum = 0f
	var angleAccum = 0f
	for (corner in corners) {
		val form = cells[corner.linearIndex]?.form ?: continue
		originX += corner.weight * form.x
		originY += corner.weight * form.y
		scaleAccum += corner.weight * form.scale
		angleAccum += corner.weight * form.angle
	}
	val overrideFor: (Channel) -> ChannelValue? =
		if (channelOverrides.isEmpty()) ({ null })
		else ({ channel -> channelOverrides[rotation.id to channel] })
	val channels = cascadeDeformerChannels(
		withBlendChannelDeltas(
			DeformerChannels(
				rotation.channels.scalarAt(Channel.OPACITY, rotation.opacity, paramValue, overrideFor(Channel.OPACITY)),
				rotation.channels.colorAt(Channel.MULTIPLY_COLOR, rotation.multiply, paramValue, overrideFor(Channel.MULTIPLY_COLOR)),
				rotation.channels.colorAt(Channel.SCREEN_COLOR, rotation.screen, paramValue, overrideFor(Channel.SCREEN_COLOR)),
			),
			deformerBlendChannelDeltas(rotation.shapes, rotation.channels, rotation.opacity, rotation.multiply, rotation.screen, paramValue, defaultValue) {
				DeformerBlendChannelDeltas(it.opacity, it.multiply, it.screen)
			},
		),
		parentWorld,
	)
	rotationBlendDeltas(rotation, paramValue, defaultValue)?.let { deltas ->
		originX += deltas.originX
		originY += deltas.originY
		scaleAccum += deltas.scale
		angleAccum += deltas.angle
	}
	val flipX = rotation.channels.flagAt(Channel.FLIP_X, rotation.flipX, paramValue, overrideFor(Channel.FLIP_X))
	val flipY = rotation.channels.flagAt(Channel.FLIP_Y, rotation.flipY, paramValue, overrideFor(Channel.FLIP_Y))
	val angleDegrees = rotation.baseAngle + angleAccum
	val parentAccY = parentWorld?.accY ?: 1f
	val scale = parentAccY * scaleAccum
	val worldOriginX: Float
	val worldOriginY: Float
	val worldAngle: Float
	if (parentWorld == null) {
		worldOriginX = originX
		worldOriginY = originY
		worldAngle = angleDegrees
	} else {
		val disp = if (parentWorld is IrRotationWorld) -10f else -0.1f
		val scratch = FloatArray(2)
		parentWorld.apply(originX, originY, scratch, 0)
		val worldPosX = scratch[0]
		val worldPosY = scratch[1]
		var dx = 0f
		var dy = 0f
		var found = false
		val epsX = 4f * Math.ulp(worldPosX)
		val epsY = 4f * Math.ulp(worldPosY)
		var probeScale = 1f
		var iteration = 0
		while (iteration < 10) {
			parentWorld.apply(originX, originY + disp * probeScale, scratch, 0)
			dx = scratch[0] - worldPosX
			dy = scratch[1] - worldPosY
			if (abs(dx) > epsX || abs(dy) > epsY) {
				found = true
				break
			}
			parentWorld.apply(originX, originY - disp * probeScale, scratch, 0)
			dx = worldPosX - scratch[0]
			dy = worldPosY - scratch[1]
			if (abs(dx) > epsX || abs(dy) > epsY) {
				found = true
				break
			}
			probeScale *= 0.1f
			iteration++
		}
		var inherited = if (!found) {
			0f
		} else {
			atan2(disp.toDouble(), 0.0).toFloat() - atan2(dy.toDouble(), dx.toDouble()).toFloat()
		}
		while (inherited > PI_F) inherited -= 2f * PI_F
		while (inherited < -PI_F) inherited += 2f * PI_F
		worldOriginX = worldPosX
		worldOriginY = worldPosY
		worldAngle = angleDegrees - inherited * 180f / PI_F
	}
	return IrRotationWorld(
		rotationXform(worldAngle, scale, flipX, flipY, worldOriginX, worldOriginY),
		scale,
		channels.opacity,
		channels.multiplyColor,
		channels.screenColor,
	)
}

/** An isolated part's pose-blended composite channels. */
public class IrPartRenderState(
	public val opacity: Float,
	public val multiplyColor: Rgb,
	public val screenColor: Rgb,
)

/** Computed render state for one parameter pose in Y-down-negated world space (matching Cubism/editor). */
public class IrDeformedGeometry(
	public val worldPositions: Map<String, FloatArray>,
	public val drawOrder: Map<String, Float>,
	public val opacity: Map<String, Float>,
	public val multiplyColor: Map<String, Rgb> = emptyMap(),
	public val screenColor: Map<String, Rgb> = emptyMap(),
	public val partDrawOrders: Map<String, Float> = emptyMap(),
	public val partCompositeStates: Map<String, IrPartRenderState> = emptyMap(),
)

private class MeshBlendContribution(val form: MeshShape, val weight: Float)

private class MeshBlendState(
	val contributions: List<MeshBlendContribution>,
	val referenceDeltas: FloatArray?,
	val referenceDrawOrder: Float,
	val referenceOpacity: Float,
	val referenceMultiplyColor: Rgb = Rgb.White,
	val referenceScreenColor: Rgb = Rgb.Black,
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
		referenceMultiplyColor = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, defaultValue),
		referenceScreenColor = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, defaultValue),
	)
}

private fun partBlendDrawOrderDelta(part: Part, paramValue: (String) -> Float, defaultValue: (String) -> Float): Float? {
	if (part.shapes.isEmpty()) return null
	var delta = 0f
	var contributed = false
	var reference: Float? = null
	for (binding in part.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			if (reference == null) {
				reference = part.channels.scalarAt(Channel.DRAW_ORDER, part.drawOrder.toFloat(), defaultValue)
			}
			contributed = true
			delta += key.weight * (form.drawOrder - reference)
		}
	}
	return if (contributed) delta else null
}

private fun blendLocalFromCorners(grid: KeyGrid<MeshOffsets>?, base: FloatArray, corners: List<WeightedCell>): FloatArray {
	val cells = if (grid != null) cellsByLinearIndex(grid) else emptyMap()
	val out = base.copyOf()
	for (corner in corners) {
		val delta = cells[corner.linearIndex]?.form?.deltas ?: continue
		val count = minOf(out.size, delta.size)
		for (coordIndex in 0 until count) {
			out[coordIndex] += corner.weight * delta[coordIndex]
		}
	}
	return out
}

private fun sampleMeshLocal(grid: KeyGrid<MeshOffsets>, base: FloatArray, paramValue: (String) -> Float): FloatArray? {
	val corners = gridCorners(grid, paramValue) ?: return null
	return blendLocalFromCorners(grid, base, corners)
}

private fun deformMeshWorldFromCorners(
	grid: KeyGrid<MeshOffsets>?,
	base: FloatArray,
	corners: List<WeightedCell>,
	parent: IrDeformerWorld?,
	blend: MeshBlendState? = null,
	influences: List<ResolvedIrInfluence> = emptyList(),
): FloatArray {
	val local = blendLocalFromCorners(grid, base, corners)
	if (blend != null) {
		for (contribution in blend.contributions) {
			val deltas = contribution.form.deltas
			val count = minOf(local.size, deltas.size)
			for (componentIndex in 0 until count) {
				val reference = blend.referenceDeltas?.get(componentIndex) ?: 0f
				local[componentIndex] += contribution.weight * (deltas[componentIndex] - reference)
			}
		}
	}
	val world = FloatArray(local.size)
	val vertexCount = local.size / 2
	for (vertexIndex in 0 until vertexCount) {
		if (parent != null) {
			parent.apply(local[vertexIndex * 2], local[vertexIndex * 2 + 1], world, vertexIndex * 2)
		} else {
			world[vertexIndex * 2] = local[vertexIndex * 2]
			world[vertexIndex * 2 + 1] = local[vertexIndex * 2 + 1]
		}
	}
	if (influences.isNotEmpty()) {
		applyIrInfluencesPreFlip(base, world, influences)
	}
	for (vertexIndex in 0 until vertexCount) {
		world[vertexIndex * 2 + 1] = -world[vertexIndex * 2 + 1]
	}
	return world
}

/** CPU [RigIR] deformation evaluator matching the runtime and editor's keyform/deformer/influence math. */
public object IrDeformationEvaluator : GeometryEvaluator {
	override fun open(ir: RigIR): GeometrySession {
		val prepared = liftLegacyGlues(ir)
		return object : GeometrySession {
			override fun evaluate(parameters: Map<String, Float>): PoseGeometry {
				val geometry = evaluatePrepared(prepared, parameters, emptyMap())
				return PoseGeometry(
					positions = geometry.worldPositions.entries.associate { (id, points) ->
						id to FloatArray(points.size) { if (it % 2 == 0) points[it] else -points[it] }
					},
					opacity = geometry.opacity,
					drawOrder = geometry.drawOrder,
					multiplyColor = geometry.multiplyColor.mapValues { (_, c) -> floatArrayOf(c.red, c.green, c.blue) },
					screenColor = geometry.screenColor.mapValues { (_, c) -> floatArrayOf(c.red, c.green, c.blue) },
				)
			}

			override fun close() {}
		}
	}

	/** Evaluates [ir] at [parameters] (missing parameters fall back to their defaults) in world space (Y up). */
	public fun evaluate(
		ir: RigIR,
		parameters: Map<String, Float> = emptyMap(),
		channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
	): IrDeformedGeometry = evaluatePrepared(liftLegacyGlues(ir, channelOverrides), parameters, channelOverrides)

	private fun evaluatePrepared(
		ir: RigIR,
		parameters: Map<String, Float>,
		channelOverrides: Map<Pair<String, Channel>, ChannelValue>,
	): IrDeformedGeometry {
		val defaults = ir.parameters.associate { it.id to it.default }
		val paramValue = normalizedParamLookup(ir, parameters)
		val defaultValue: (String) -> Float = { defaults[it] ?: 0f }
		val overrides = channelOverrides.takeIf { it.isNotEmpty() }
		val deformerWorlds = buildTransformWorlds(ir.deformers, ir.bones, paramValue, defaultValue, channelOverrides)
		val boneSkins = computeBoneSkinTransforms(ir.deformers, ir.bones, deformerWorlds, defaultValue)

		val totalDrawables = ir.meshes.size + ir.surfaceSlices.size
		val worldPositions = HashMap<String, FloatArray>(totalDrawables)
		val drawOrders = HashMap<String, Float>(totalDrawables)
		val opacities = HashMap<String, Float>(totalDrawables)
		val multiplyColors = HashMap<String, Rgb>()
		val screenColors = HashMap<String, Rgb>()
		val hostParentWorlds = if (ir.surfaceSlices.isEmpty()) null else HashMap<String, IrDeformerWorld?>(ir.meshes.size)

		for (mesh in ir.meshes) {
			val base = mesh.geometry?.positions?.shared() ?: continue
			val grid = mesh.offsets
			val corners = (if (grid != null) gridCorners(grid, paramValue) else REST_CORNERS) ?: continue
			val parentWorld = mesh.parent?.let { deformerWorlds[it] }
			if (mesh.parent != null && parentWorld == null) continue
			hostParentWorlds?.put(mesh.id, parentWorld)

			val blend = meshBlendState(mesh, paramValue, defaultValue)
			val resolvedInfluences = resolveIrInfluences(mesh.influences, deformerWorlds, boneSkins, paramValue, defaultValue)
			var drawOrder = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, paramValue, overrides?.get(mesh.id to Channel.DRAW_ORDER))
			var opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, paramValue, overrides?.get(mesh.id to Channel.OPACITY))
			var multiplyColor = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, paramValue, overrides?.get(mesh.id to Channel.MULTIPLY_COLOR))
			var screenColor = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, paramValue, overrides?.get(mesh.id to Channel.SCREEN_COLOR))
			if (blend != null) {
				for (contribution in blend.contributions) {
					val form = contribution.form
					drawOrder += contribution.weight * (form.drawOrder - blend.referenceDrawOrder)
					opacity += contribution.weight * (form.opacity - blend.referenceOpacity)
					multiplyColor = Rgb(
						multiplyColor.red + contribution.weight * (form.multiply.red - blend.referenceMultiplyColor.red),
						multiplyColor.green + contribution.weight * (form.multiply.green - blend.referenceMultiplyColor.green),
						multiplyColor.blue + contribution.weight * (form.multiply.blue - blend.referenceMultiplyColor.blue),
					)
					screenColor = Rgb(
						screenColor.red + contribution.weight * (form.screen.red - blend.referenceScreenColor.red),
						screenColor.green + contribution.weight * (form.screen.green - blend.referenceScreenColor.green),
						screenColor.blue + contribution.weight * (form.screen.blue - blend.referenceScreenColor.blue),
					)
				}
			}
			opacity = opacity.coerceIn(0f, 1f)
			multiplyColor = multiplyColor.coerceToUnit()
			screenColor = screenColor.coerceToUnit()
			parentWorld?.let { world ->
				opacity = (opacity * world.accumulatedOpacity).coerceIn(0f, 1f)
				multiplyColor = Rgb(
					(multiplyColor.red * world.accumulatedMultiplyColor.red).coerceIn(0f, 1f),
					(multiplyColor.green * world.accumulatedMultiplyColor.green).coerceIn(0f, 1f),
					(multiplyColor.blue * world.accumulatedMultiplyColor.blue).coerceIn(0f, 1f),
				)
				screenColor = Rgb(
					screenCompose(screenColor.red, world.accumulatedScreenColor.red).coerceIn(0f, 1f),
					screenCompose(screenColor.green, world.accumulatedScreenColor.green).coerceIn(0f, 1f),
					screenCompose(screenColor.blue, world.accumulatedScreenColor.blue).coerceIn(0f, 1f),
				)
			}

			worldPositions[mesh.id] = deformMeshWorldFromCorners(grid, base, corners, parentWorld, blend, resolvedInfluences)
			drawOrders[mesh.id] = drawOrder
			opacities[mesh.id] = opacity
			if (multiplyColor != Rgb.White) multiplyColors[mesh.id] = multiplyColor
			if (screenColor != Rgb.Black) screenColors[mesh.id] = screenColor
		}

		for (slice in ir.surfaceSlices) {
			val hostVerts = worldPositions[slice.meshId] ?: continue
			var drawOrder = slice.channels.scalarAt(Channel.DRAW_ORDER, slice.drawOrder, paramValue, overrides?.get(slice.id to Channel.DRAW_ORDER))
			var opacity = slice.channels.scalarAt(Channel.OPACITY, slice.opacity, paramValue, overrides?.get(slice.id to Channel.OPACITY))
			var multiplyColor = slice.channels.colorAt(Channel.MULTIPLY_COLOR, slice.multiply, paramValue, overrides?.get(slice.id to Channel.MULTIPLY_COLOR))
			var screenColor = slice.channels.colorAt(Channel.SCREEN_COLOR, slice.screen, paramValue, overrides?.get(slice.id to Channel.SCREEN_COLOR))
			if (slice.shapes.isNotEmpty()) {
				val refOrder = slice.channels.scalarAt(Channel.DRAW_ORDER, slice.drawOrder, defaultValue)
				val refOpacity = slice.channels.scalarAt(Channel.OPACITY, slice.opacity, defaultValue)
				val refMul = slice.channels.colorAt(Channel.MULTIPLY_COLOR, slice.multiply, defaultValue)
				val refScr = slice.channels.colorAt(Channel.SCREEN_COLOR, slice.screen, defaultValue)
				for (binding in slice.shapes) {
					val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
					for (key in active) {
						val form = binding.shapes[key.keyIndex] ?: continue
						drawOrder += key.weight * (form.drawOrder - refOrder)
						opacity += key.weight * (form.opacity - refOpacity)
						multiplyColor = Rgb(
							multiplyColor.red + key.weight * (form.multiply.red - refMul.red),
							multiplyColor.green + key.weight * (form.multiply.green - refMul.green),
							multiplyColor.blue + key.weight * (form.multiply.blue - refMul.blue),
						)
						screenColor = Rgb(
							screenColor.red + key.weight * (form.screen.red - refScr.red),
							screenColor.green + key.weight * (form.screen.green - refScr.green),
							screenColor.blue + key.weight * (form.screen.blue - refScr.blue),
						)
					}
				}
			}
			opacity = opacity.coerceIn(0f, 1f)
			multiplyColor = multiplyColor.coerceToUnit()
			screenColor = screenColor.coerceToUnit()
			hostParentWorlds?.get(slice.meshId)?.let { world ->
				opacity = (opacity * world.accumulatedOpacity).coerceIn(0f, 1f)
				multiplyColor = Rgb(
					(multiplyColor.red * world.accumulatedMultiplyColor.red).coerceIn(0f, 1f),
					(multiplyColor.green * world.accumulatedMultiplyColor.green).coerceIn(0f, 1f),
					(multiplyColor.blue * world.accumulatedMultiplyColor.blue).coerceIn(0f, 1f),
				)
				screenColor = Rgb(
					screenCompose(screenColor.red, world.accumulatedScreenColor.red).coerceIn(0f, 1f),
					screenCompose(screenColor.green, world.accumulatedScreenColor.green).coerceIn(0f, 1f),
					screenCompose(screenColor.blue, world.accumulatedScreenColor.blue).coerceIn(0f, 1f),
				)
			}
			worldPositions[slice.id] = hostVerts
			drawOrders[slice.id] = drawOrder
			opacities[slice.id] = opacity
			if (multiplyColor != Rgb.White) multiplyColors[slice.id] = multiplyColor
			if (screenColor != Rgb.Black) screenColors[slice.id] = screenColor
		}

		val partDrawOrders = HashMap<String, Float>()
		val partCompositeStates = HashMap<String, IrPartRenderState>()
		val partsById = ir.parts.associateBy { it.id }

		fun blendGroupStates(group: RenderGroup) {
			val partId = group.part
			val part = partId?.let { partsById[it] }
			if (partId != null) {
				val tracked = group.channels.scalarOrNull(Channel.DRAW_ORDER, paramValue, overrides?.get(partId to Channel.DRAW_ORDER))
				val blendDelta = part?.let { partBlendDrawOrderDelta(it, paramValue, defaultValue) }
				if (tracked != null || blendDelta != null) {
					val baseOrder = tracked ?: part?.drawOrder?.toFloat() ?: RigIR.DEFAULT_DRAW_ORDER.toFloat()
					partDrawOrders[partId] = baseOrder + (blendDelta ?: 0f)
				}
			}
			val composite = group.composite
			if (partId != null && composite != null) {
				var opacity = group.channels.scalarAt(Channel.OPACITY, composite.opacity, paramValue, overrides?.get(partId to Channel.OPACITY))
				var multiply = group.channels.colorAt(Channel.MULTIPLY_COLOR, composite.multiply, paramValue, overrides?.get(partId to Channel.MULTIPLY_COLOR))
				var screen = group.channels.colorAt(Channel.SCREEN_COLOR, composite.screen, paramValue, overrides?.get(partId to Channel.SCREEN_COLOR))
				if (part != null && part.shapes.isNotEmpty()) {
					val refOpacity = group.channels.scalarAt(Channel.OPACITY, composite.opacity, defaultValue)
					val refMul = group.channels.colorAt(Channel.MULTIPLY_COLOR, composite.multiply, defaultValue)
					val refScr = group.channels.colorAt(Channel.SCREEN_COLOR, composite.screen, defaultValue)
					for (binding in part.shapes) {
						val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
						for (key in active) {
							val form = binding.shapes[key.keyIndex] ?: continue
							opacity += key.weight * (form.opacity - refOpacity)
							multiply = Rgb(
								multiply.red + key.weight * (form.multiply.red - refMul.red),
								multiply.green + key.weight * (form.multiply.green - refMul.green),
								multiply.blue + key.weight * (form.multiply.blue - refMul.blue),
							)
							screen = Rgb(
								screen.red + key.weight * (form.screen.red - refScr.red),
								screen.green + key.weight * (form.screen.green - refScr.green),
								screen.blue + key.weight * (form.screen.blue - refScr.blue),
							)
						}
					}
				}
				partCompositeStates[partId] = IrPartRenderState(
					opacity.coerceIn(0f, 1f),
					multiply.coerceToUnit(),
					screen.coerceToUnit(),
				)
			}
			for (child in group.children) {
				if (child is RenderGroup) blendGroupStates(child)
			}
		}
		blendGroupStates(ir.renderRoot)

		return IrDeformedGeometry(worldPositions, drawOrders, opacities, multiplyColors, screenColors, partDrawOrders, partCompositeStates)
	}
}

private const val LEGACY_LIFT_WEIGHT_EPS: Float = 1e-7f

private data class LegacyLiftTermKey(
	val originMesh: String,
	val originVertex: Int,
	val channelIds: List<Int>,
)

private data class LegacyLiftTermMeta(
	val weight: Float,
	val groupId: String?,
	val order: Int,
)

private data class LegacyLiftBucketKey(
	val originMesh: String,
	val channelIds: List<Int>,
	val groupId: String?,
	val order: Int,
)

private data class LegacyLiftVertexEntry(
	val targetVertex: Int,
	val originVertex: Int,
	val weight: Float,
)

/**
 * Lifts any legacy cross-mesh bindings (`ir.glues`) once at load/prepare time into per-mesh
 * independent [DeformInfluence] (`WEIGHTED_SUM`) entries via exact symbolic linear expansion.
 */
private fun liftLegacyGlues(
	ir: RigIR,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
): RigIR {
	if (ir.glues.isEmpty()) return ir
	val meshById = ir.meshes.associateBy { it.id }
	val dynamicChannels = ArrayList<KeyGrid<ChannelValue>>()
	val state = HashMap<String, HashMap<Int, MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta>>>()

	fun exprOf(meshId: String, vertex: Int): MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta> {
		val byVertex = state.getOrPut(meshId) { HashMap() }
		return byVertex.getOrPut(vertex) {
			LinkedHashMap<LegacyLiftTermKey, LegacyLiftTermMeta>().apply {
				put(LegacyLiftTermKey(meshId, vertex, emptyList()), LegacyLiftTermMeta(1f, null, -1))
			}
		}
	}

	fun mergeInto(
		target: MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta>,
		key: LegacyLiftTermKey,
		deltaWeight: Float,
		groupId: String?,
		order: Int,
	) {
		if (abs(deltaWeight) < LEGACY_LIFT_WEIGHT_EPS) return
		val prev = target[key]
		if (prev == null) {
			target[key] = LegacyLiftTermMeta(deltaWeight, groupId, order)
		} else {
			val nextWeight = prev.weight + deltaWeight
			if (abs(nextWeight) < LEGACY_LIFT_WEIGHT_EPS) {
				target.remove(key)
			} else {
				target[key] = LegacyLiftTermMeta(nextWeight, prev.groupId ?: groupId, if (prev.order >= 0) prev.order else order)
			}
		}
	}

	for ((glueIndex, glue) in ir.glues.withIndex()) {
		val meshA = meshById[glue.meshA] ?: continue
		val meshB = meshById[glue.meshB] ?: continue
		val vertCountA = (meshA.geometry?.positions?.size ?: 0) / 2
		val vertCountB = (meshB.geometry?.positions?.size ?: 0) / 2
		if (vertCountA == 0 || vertCountB == 0 || glue.pairs.isEmpty()) continue

		val groupId = glue.id?.takeIf { it.isNotEmpty() } ?: "Seam_${glue.meshA}_${glue.meshB}_$glueIndex"
		val override = channelOverrides.takeIf { it.isNotEmpty() }?.let {
			glue.id?.let { id -> it[id to Channel.GLUE_INTENSITY] }
				?: it["${glue.meshA}->${glue.meshB}" to Channel.GLUE_INTENSITY]
		} as? ChannelValue.Scalar
		val dynamicTrack = if (override != null) null else glue.channels[Channel.GLUE_INTENSITY]
		val dynamicChannelId = if (dynamicTrack != null) {
			dynamicChannels.add(dynamicTrack)
			dynamicChannels.lastIndex
		} else {
			-1
		}
		val staticIntensity = when {
			override != null -> override.value
			dynamicTrack == null -> glue.intensity
			else -> 1f
		}
		if (dynamicTrack == null && abs(staticIntensity) < LEGACY_LIFT_WEIGHT_EPS) continue

		for (pair in glue.pairs) {
			if (pair.a !in 0 until vertCountA || pair.b !in 0 until vertCountB) continue
			if (abs(pair.weightA) < LEGACY_LIFT_WEIGHT_EPS && abs(pair.weightB) < LEGACY_LIFT_WEIGHT_EPS) continue

			val snapA = exprOf(glue.meshA, pair.a).toMap()
			val snapB = exprOf(glue.meshB, pair.b).toMap()

			fun applyUpdate(
				targetMesh: String,
				targetVertex: Int,
				selfSnap: Map<LegacyLiftTermKey, LegacyLiftTermMeta>,
				otherSnap: Map<LegacyLiftTermKey, LegacyLiftTermMeta>,
				weight: Float,
			) {
				if (abs(weight) < LEGACY_LIFT_WEIGHT_EPS) return
				val next = LinkedHashMap<LegacyLiftTermKey, LegacyLiftTermMeta>()
				if (dynamicChannelId < 0) {
					val f = weight * staticIntensity
					val invF = 1f - f
					for ((k, meta) in selfSnap) {
						mergeInto(next, k, meta.weight * invF, meta.groupId, meta.order)
					}
					for ((k, meta) in otherSnap) {
						val g = meta.groupId ?: groupId
						val o = if (meta.order >= 0) meta.order else glueIndex
						mergeInto(next, k, meta.weight * f, g, o)
					}
				} else {
					for ((k, meta) in selfSnap) {
						mergeInto(next, k, meta.weight, meta.groupId, meta.order)
					}
					for ((k, meta) in otherSnap) {
						val nextCh = (k.channelIds + dynamicChannelId).sorted()
						val g = meta.groupId ?: groupId
						val o = if (meta.order >= 0) meta.order else glueIndex
						mergeInto(next, LegacyLiftTermKey(k.originMesh, k.originVertex, nextCh), meta.weight * weight, g, o)
					}
					for ((k, meta) in selfSnap) {
						val nextCh = (k.channelIds + dynamicChannelId).sorted()
						val g = meta.groupId ?: groupId
						val o = if (meta.order >= 0) meta.order else glueIndex
						mergeInto(next, LegacyLiftTermKey(k.originMesh, k.originVertex, nextCh), -meta.weight * weight, g, o)
					}
				}
				state.getOrPut(targetMesh) { HashMap() }[targetVertex] = next
			}

			applyUpdate(glue.meshA, pair.a, snapA, snapB, pair.weightA)
			applyUpdate(glue.meshB, pair.b, snapB, snapA, pair.weightB)
		}
	}

	if (state.isEmpty()) return ir.copy(glues = emptyList())

	val liftedMeshes = ir.meshes.map { mesh ->
		val byVertex = state[mesh.id] ?: return@map mesh
		val buckets = LinkedHashMap<LegacyLiftBucketKey, ArrayList<LegacyLiftVertexEntry>>()
		for (v in byVertex.keys.sorted()) {
			val terms = byVertex[v] ?: continue
			for ((key, meta) in terms) {
				if (key.originMesh == mesh.id && key.originVertex == v) continue
				if (abs(meta.weight) < LEGACY_LIFT_WEIGHT_EPS) continue
				val bucketKey = LegacyLiftBucketKey(
					originMesh = key.originMesh,
					channelIds = key.channelIds,
					groupId = meta.groupId,
					order = if (meta.order >= 0) meta.order else 0,
				)
				buckets.getOrPut(bucketKey) { ArrayList() }.add(LegacyLiftVertexEntry(v, key.originVertex, meta.weight))
			}
		}
		if (buckets.isEmpty()) return@map mesh

		val lifted = ArrayList<DeformInfluence>(buckets.size)
		for ((bucketKey, allEntries) in buckets) {
			val srcMesh = meshById[bucketKey.originMesh] ?: continue
			val srcBase = srcMesh.geometry?.positions?.shared() ?: continue
			val tracks = bucketKey.channelIds.map { dynamicChannels[it] }
			val layers = partitionUniqueLiftVertices(allEntries)
			for ((layerIdx, entries) in layers.withIndex()) {
				val count = entries.size
				val vertexIndices = IntArray(count)
				val weights = FloatArray(count)
				val restPositions = FloatArray(count * 2)
				val originVertices = IntArray(count)
				for (i in 0 until count) {
					val e = entries[i]
					vertexIndices[i] = e.targetVertex
					weights[i] = e.weight
					originVertices[i] = e.originVertex
					val srcIdx = e.originVertex * 2
					if (srcIdx + 1 < srcBase.size) {
						restPositions[i * 2] = srcBase[srcIdx]
						restPositions[i * 2 + 1] = srcBase[srcIdx + 1]
					}
				}
				val slicedOffsets = sliceLiftOffsets(srcMesh.offsets, originVertices)
				val slicedShapes = sliceLiftShapes(srcMesh.shapes, originVertices)
				val idSuffix = if (layerIdx == 0) "" else "_$layerIdx"
				val infId = bucketKey.groupId?.let { "${it}_${mesh.id}$idSuffix" }
				lifted.add(
					DeformInfluence(
						source = InfluenceSource.DeformerChain(srcMesh.parent),
						weights = Floats.wrap(weights),
						blendMode = InfluenceBlendMode.WEIGHTED_SUM,
						vertexIndices = Ints.wrap(vertexIndices),
						intensity = 1f,
						intensityChannels = tracks,
						sourceRestPositions = Floats.wrap(restPositions),
						localOffsets = slicedOffsets,
						localShapes = slicedShapes,
						id = infId,
						groupId = bucketKey.groupId,
						order = bucketKey.order,
					),
				)
			}
		}
		if (lifted.isEmpty()) mesh else mesh.copy(influences = mesh.influences + lifted)
	}
	return ir.copy(meshes = liftedMeshes, glues = emptyList())
}

private fun partitionUniqueLiftVertices(entries: List<LegacyLiftVertexEntry>): List<List<LegacyLiftVertexEntry>> {
	val layers = ArrayList<ArrayList<LegacyLiftVertexEntry>>()
	val seenPerLayer = ArrayList<HashSet<Int>>()
	for (entry in entries) {
		var placed = false
		for (i in layers.indices) {
			if (seenPerLayer[i].add(entry.targetVertex)) {
				layers[i].add(entry)
				placed = true
				break
			}
		}
		if (!placed) {
			layers.add(arrayListOf(entry))
			seenPerLayer.add(hashSetOf(entry.targetVertex))
		}
	}
	return layers
}

private fun sliceLiftOffsets(grid: KeyGrid<MeshOffsets>?, originVertices: IntArray): KeyGrid<MeshOffsets>? {
	if (grid == null || originVertices.isEmpty()) return null
	var anyNonZero = false
	val slicedCells = ArrayList<KeyCell<MeshOffsets>>(grid.cells.size)
	for (cell in grid.cells) {
		val srcDeltas = cell.form.deltas.shared()
		val out = FloatArray(originVertices.size * 2)
		for (i in originVertices.indices) {
			val srcIdx = originVertices[i] * 2
			if (srcIdx + 1 < srcDeltas.size) {
				val dx = srcDeltas[srcIdx]
				val dy = srcDeltas[srcIdx + 1]
				out[i * 2] = dx
				out[i * 2 + 1] = dy
				if (dx != 0f || dy != 0f) anyNonZero = true
			}
		}
		slicedCells.add(KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(out))))
	}
	return if (anyNonZero) KeyGrid(grid.axes, slicedCells) else null
}

private fun sliceLiftShapes(bindings: List<BlendBinding<MeshShape>>, originVertices: IntArray): List<BlendBinding<MeshShape>> {
	if (bindings.isEmpty() || originVertices.isEmpty()) return emptyList()
	val result = ArrayList<BlendBinding<MeshShape>>()
	for (binding in bindings) {
		var anyNonZero = false
		val slicedShapes = binding.shapes.map { shape ->
			if (shape == null) null
			else {
				val srcDeltas = shape.deltas.shared()
				val out = FloatArray(originVertices.size * 2)
				for (i in originVertices.indices) {
					val srcIdx = originVertices[i] * 2
					if (srcIdx + 1 < srcDeltas.size) {
						val dx = srcDeltas[srcIdx]
						val dy = srcDeltas[srcIdx + 1]
						out[i * 2] = dx
						out[i * 2 + 1] = dy
						if (dx != 0f || dy != 0f) anyNonZero = true
					}
				}
				shape.copy(deltas = Floats.wrap(out))
			}
		}
		if (anyNonZero) {
			result.add(binding.copy(shapes = slicedShapes))
		}
	}
	return result
}

/**
 * Maps between a mesh's local space and world space (`IrDeformedGeometry.worldPositions`, Y negated
 * relative to canvas) at one fixed pose.
 */
public class IrMeshSpaceMapping(private val parentWorld: IrDeformerWorld?) {
	public fun rotationFrame(originX: Float, originY: Float): IrMeshSpaceMapping {
		val reference = Deformer.Rotation(
			"__rotation_guide__", "", null, null, 0f,
			KeyGrid.single(Pivot(originX, originY, 0f, 1f)),
		)
		return IrMeshSpaceMapping(buildRotationWorld(reference, { 0f }, { 0f }, parentWorld, emptyMap()))
	}

	public fun localToWorld(local: FloatArray): FloatArray {
		val world = FloatArray(local.size)
		val vertexCount = local.size / 2
		for (vertexIndex in 0 until vertexCount) {
			if (parentWorld != null) {
				parentWorld.apply(local[vertexIndex * 2], local[vertexIndex * 2 + 1], world, vertexIndex * 2)
			} else {
				world[vertexIndex * 2] = local[vertexIndex * 2]
				world[vertexIndex * 2 + 1] = local[vertexIndex * 2 + 1]
			}
			world[vertexIndex * 2 + 1] = -world[vertexIndex * 2 + 1]
		}
		return world
	}

	public fun worldToLocal(world: FloatArray, seedLocal: FloatArray, indices: Set<Int>): FloatArray {
		val local = seedLocal.copyOf()
		val scratch = FloatArray(2)
		for (vertexIndex in indices) {
			val coordIndex = vertexIndex * 2
			if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
			val targetX = world[coordIndex]
			val targetY = -world[coordIndex + 1]
			when (parentWorld) {
				null -> {
					local[coordIndex] = targetX
					local[coordIndex + 1] = targetY
				}
				is IrRotationWorld -> invertRotation(parentWorld, targetX, targetY, local, coordIndex)
				is IrWarpWorld -> invertWarp(parentWorld, targetX, targetY, local, coordIndex, scratch)
			}
		}
		return local
	}

	public fun worldToLocalLinearized(world: FloatArray, seedLocal: FloatArray, worldRest: FloatArray, indices: Set<Int>): FloatArray =
		worldToLocalLinearized(world, seedLocal, worldRest, indices, null)

	public fun worldToLocalLinearized(
		world: FloatArray,
		seedLocal: FloatArray,
		worldRest: FloatArray,
		indices: Set<Int>,
		worldTolerance: Float?,
	): FloatArray {
		require(worldTolerance == null || worldTolerance.isFinite() && worldTolerance > 0f) { "Invalid inverse world tolerance" }
		val local = seedLocal.copyOf()
		when (parentWorld) {
			null -> {
				for (vertexIndex in indices) {
					val coordIndex = vertexIndex * 2
					if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
					local[coordIndex] = world[coordIndex]
					local[coordIndex + 1] = -world[coordIndex + 1]
				}
			}
			is IrRotationWorld -> {
				for (vertexIndex in indices) {
					val coordIndex = vertexIndex * 2
					if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
					invertRotation(parentWorld, world[coordIndex], -world[coordIndex + 1], local, coordIndex)
				}
			}
			is IrWarpWorld -> {
				val relativeTolerance = warpInverseToleranceSquared(parentWorld.cp)
				val toleranceSquared = worldTolerance?.let { minOf(relativeTolerance, it * it) } ?: relativeTolerance
				val scratch = FloatArray(2)
				for (vertexIndex in indices) {
					val coordIndex = vertexIndex * 2
					if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
					invertWarpUncapped(parentWorld, world[coordIndex], -world[coordIndex + 1], local, coordIndex, toleranceSquared, scratch)
				}
			}
		}
		return local
	}

	private fun invertRotation(rotation: IrRotationWorld, targetX: Float, targetY: Float, local: FloatArray, coordIndex: Int) {
		val xform = rotation.xform
		val determinant = xform.c12 * xform.c13 - xform.c15 * xform.c14
		if (abs(determinant) < 1e-12f) return
		val relativeX = targetX - xform.ox
		val relativeY = targetY - xform.oy
		local[coordIndex] = (relativeX * xform.c13 - xform.c15 * relativeY) / determinant
		local[coordIndex + 1] = (xform.c12 * relativeY - xform.c14 * relativeX) / determinant
	}

	private fun invertWarp(warp: IrWarpWorld, targetX: Float, targetY: Float, local: FloatArray, coordIndex: Int, scratch: FloatArray) {
		val toleranceSquared = warpInverseToleranceSquared(warp.cp)
		var currentU = local[coordIndex]
		var currentV = local[coordIndex + 1]
		var bestU = currentU
		var bestV = currentV
		var bestErrorSquared = Float.MAX_VALUE
		for (iteration in 0 until WARP_INVERSE_MAX_ITERATIONS) {
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV, scratch, 0)
			val residualX = scratch[0] - targetX
			val residualY = scratch[1] - targetY
			val errorSquared = residualX * residualX + residualY * residualY
			if (errorSquared < bestErrorSquared) {
				bestErrorSquared = errorSquared
				bestU = currentU
				bestV = currentV
			}
			if (errorSquared <= toleranceSquared) break
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU + WARP_INVERSE_JACOBIAN_STEP, currentV, scratch, 0)
			val dxDu = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDu = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV + WARP_INVERSE_JACOBIAN_STEP, scratch, 0)
			val dxDv = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDv = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			val determinant = dxDu * dyDv - dxDv * dyDu
			if (abs(determinant) < 1e-12f) break
			var stepU = (-residualX * dyDv + dxDv * residualY) / determinant
			var stepV = (-residualY * dxDu + dyDu * residualX) / determinant
			val stepLength = sqrt(stepU * stepU + stepV * stepV)
			if (stepLength > WARP_INVERSE_MAX_STEP) {
				val damping = WARP_INVERSE_MAX_STEP / stepLength
				stepU *= damping
				stepV *= damping
			}
			currentU += stepU
			currentV += stepV
		}
		local[coordIndex] = bestU
		local[coordIndex + 1] = bestV
	}

	private fun invertWarpUncapped(
		warp: IrWarpWorld,
		targetX: Float,
		targetY: Float,
		local: FloatArray,
		coordIndex: Int,
		toleranceSquared: Float,
		scratch: FloatArray,
	) {
		var currentU = local[coordIndex]
		var currentV = local[coordIndex + 1]
		var bestU = currentU
		var bestV = currentV
		var bestErrorSquared = Float.MAX_VALUE
		for (iteration in 0 until RIGID_INVERSE_MAX_ITERATIONS) {
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV, scratch, 0)
			val residualX = scratch[0] - targetX
			val residualY = scratch[1] - targetY
			val errorSquared = residualX * residualX + residualY * residualY
			if (errorSquared < bestErrorSquared) {
				bestErrorSquared = errorSquared
				bestU = currentU
				bestV = currentV
			}
			if (errorSquared <= toleranceSquared) break
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU + WARP_INVERSE_JACOBIAN_STEP, currentV, scratch, 0)
			val dxDu = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDu = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV + WARP_INVERSE_JACOBIAN_STEP, scratch, 0)
			val dxDv = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDv = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			val determinant = dxDu * dyDv - dxDv * dyDu
			if (abs(determinant) < 1e-12f) break
			currentU += (-residualX * dyDv + dxDv * residualY) / determinant
			currentV += (-resYTimesDx(residualY, dxDu, dyDu, residualX)) / determinant
		}
		local[coordIndex] = bestU
		local[coordIndex + 1] = bestV
	}

	private fun resYTimesDx(residualY: Float, dxDu: Float, dyDu: Float, residualX: Float): Float =
		residualY * dxDu - dyDu * residualX
}

/** Builds the local<->world mapping for [meshId] at [parameters], or null when missing or hidden. */
public fun meshSpaceMapping(ir: RigIR, parameters: Map<String, Float>, meshId: String): IrMeshSpaceMapping? {
	val mesh = ir.meshes.firstOrNull { it.id == meshId } ?: return null
	val parentId = mesh.parent ?: return IrMeshSpaceMapping(null)
	val defaults = ir.parameters.associate { it.id to it.default }
	val paramValue = normalizedParamLookup(ir, parameters)
	val parentWorld = buildTransformWorlds(ir.deformers, ir.bones, paramValue, { defaults[it] ?: 0f })[parentId] ?: return null
	return IrMeshSpaceMapping(parentWorld)
}

/** [meshId]'s blended local posed positions at [parameters], or null when missing or hidden. */
public fun meshLocalPosed(ir: RigIR, parameters: Map<String, Float>, meshId: String): FloatArray? {
	val mesh = ir.meshes.firstOrNull { it.id == meshId } ?: return null
	val geo = mesh.geometry ?: return null
	val grid = mesh.offsets ?: return geo.positions.toArray()
	return sampleMeshLocal(grid, geo.positions.shared(), normalizedParamLookup(ir, parameters))
}

private class DefaultPoseFallback(val hiddenIds: Set<String>, val clampedDefaults: Map<String, Float>)

private fun defaultPoseFallbackFor(ir: RigIR, defaultPose: IrDeformedGeometry): DefaultPoseFallback? {
	val hiddenAtDefault = ir.meshes
		.filter { it.geometry != null && defaultPose.worldPositions[it.id] == null }
		.map { it.id }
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
			val firstKey = axis.keys[0]
			val lastKey = axis.keys[axis.keys.size - 1]
			lowerByParameter[axis.parameter] = max(lowerByParameter[axis.parameter] ?: firstKey, firstKey)
			upperByParameter[axis.parameter] = min(upperByParameter[axis.parameter] ?: lastKey, lastKey)
		}
	}

	for (meshId in hiddenIds) {
		val mesh = meshById[meshId] ?: continue
		addAxes(mesh.offsets)
		var parentId = mesh.parent
		var chainSteps = 0
		while (parentId != null && chainSteps <= ir.deformers.size) {
			val deformer = deformerById[parentId] ?: break
			when (deformer) {
				is Deformer.Warp -> addAxes(deformer.lattice)
				is Deformer.Rotation -> addAxes(deformer.pivot)
			}
			deformer.channels.values.forEach(::addAxes)
			parentId = deformer.parent
			chainSteps++
		}
	}

	val defaultByParameter = ir.parameters.associate { it.id to it.default }
	return buildMap {
		for ((parameterId, lowerBound) in lowerByParameter) {
			val upperBound = upperByParameter[parameterId] ?: lowerBound
			val defaultValue = defaultByParameter[parameterId] ?: 0f
			put(parameterId, if (lowerBound <= upperBound) defaultValue.coerceIn(lowerBound, upperBound) else lowerBound)
		}
	}
}

/**
 * Rewrites each mesh's rest geometry to its default-pose canvas-space geometry (pre-Y-negation),
 * rebasing `offsets` and `shapes` so `base + delta` continues to reconstruct parent-space positions.
 */
public fun restMeshesToCanvasSpace(ir: RigIR, initialPoseOverrides: Map<String, Float> = emptyMap()): RigIR {
	val preGlue = ir.copy(
		glues = emptyList(),
		meshes = ir.meshes.map { if (it.influences.isEmpty()) it else it.copy(influences = emptyList()) },
	)
	val defaultPose = IrDeformationEvaluator.evaluate(preGlue, initialPoseOverrides)
	val fallback = defaultPoseFallbackFor(ir, defaultPose)
	val clampedPose = fallback?.let { rescue ->
		IrDeformationEvaluator.evaluate(preGlue, rescue.clampedDefaults + initialPoseOverrides)
	}

	val updatedMeshes = ir.meshes.map { mesh ->
		val geo = mesh.geometry ?: return@map mesh
		val worldPositions = defaultPose.worldPositions[mesh.id]
			?: clampedPose?.worldPositions?.get(mesh.id)
			?: return@map mesh
		if (worldPositions.size != geo.positions.size) return@map mesh
		val anyCellMismatches =
			(mesh.offsets?.cells?.any { it.form.deltas.size != geo.positions.size } ?: false) ||
				mesh.shapes.any { binding -> binding.shapes.any { shape -> shape != null && shape.deltas.size != geo.positions.size } }
		if (anyCellMismatches) return@map mesh

		val oldPositions = geo.positions.shared()
		val canvasBase = FloatArray(worldPositions.size) { i -> if (i % 2 == 1) -worldPositions[i] else worldPositions[i] }
		val rebasedOffsets = mesh.offsets?.let { grid ->
			KeyGrid(
				grid.axes,
				grid.cells.map { cell ->
					val oldDeltas = cell.form.deltas.shared()
					KeyCell(
						cell.coordinate,
						MeshOffsets(Floats.wrap(FloatArray(oldDeltas.size) { i -> (oldPositions[i] + oldDeltas[i]) - canvasBase[i] })),
					)
				},
			)
		}
		val rebasedShapes = if (mesh.offsets == null) mesh.shapes else mesh.shapes.map { binding ->
			binding.copy(
				shapes = binding.shapes.map { shape ->
					shape?.let { s ->
						val oldDeltas = s.deltas.shared()
						MeshShape(
							Floats.wrap(FloatArray(oldDeltas.size) { i -> (oldPositions[i] + oldDeltas[i]) - canvasBase[i] }),
							s.drawOrder,
							s.opacity,
							s.multiply,
							s.screen,
						)
					}
				},
			)
		}
		mesh.copy(
			geometry = MeshGeometry(Floats.wrap(canvasBase), geo.uvs, geo.indices),
			offsets = rebasedOffsets,
			shapes = rebasedShapes,
		)
	}
	return ir.copy(meshes = updatedMeshes)
}

/**
 * Inverts a mesh's canvas-space rest positions back through its parent-deformer chain at the same
 * pose [restMeshesToCanvasSpace] mapped it forward with.
 */
public fun canvasToParentSpaceFor(
	ir: RigIR,
	initialPoseOverrides: Map<String, Float> = emptyMap(),
): (String, FloatArray) -> FloatArray? {
	val preGlue = ir.copy(
		glues = emptyList(),
		meshes = ir.meshes.map { if (it.influences.isEmpty()) it else it.copy(influences = emptyList()) },
	)
	val defaultPose = IrDeformationEvaluator.evaluate(preGlue, initialPoseOverrides)
	val fallback = defaultPoseFallbackFor(ir, defaultPose)

	return { meshId, positions ->
		val pose = if (fallback != null && meshId in fallback.hiddenIds) {
			fallback.clampedDefaults + initialPoseOverrides
		} else {
			initialPoseOverrides
		}
		meshSpaceMapping(ir, pose, meshId)?.let { mapping ->
			val world = FloatArray(positions.size) { index -> if (index % 2 == 0) positions[index] else -positions[index] }
			val seed = FloatArray(positions.size) { LATTICE_CENTRE }
			mapping.worldToLocal(world, seed, (0 until positions.size / 2).toSet())
		}
	}
}
