/** Warp and rotation deformer transform wrappers delegating math kernels to `:format-eval`. */
package io.github.psd2live.rig.eval

import io.github.psd2live.format.eval.DEFORM_PI_F
import io.github.psd2live.format.eval.warpApply as kernelWarpApply
import io.github.psd2live.format.eval.warpExtrap as kernelWarpExtrap
import io.github.psd2live.format.eval.warpInGrid as kernelWarpInGrid
import io.github.psd2live.format.eval.warpRemapPoint as kernelWarpRemapPoint
import io.github.psd2live.format.eval.warpRemapPoints as kernelWarpRemapPoints
import kotlin.math.cos
import kotlin.math.sin

const val PI_F: Float = DEFORM_PI_F

fun warpInGrid(
	cp: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	out: FloatArray,
	outIndex: Int,
): Boolean = kernelWarpInGrid(cp, cols, rows, bilinear, u, v, out, outIndex)

fun warpExtrap(cp: FloatArray, cols: Int, rows: Int, u: Float, v: Float, out: FloatArray, outIndex: Int) =
	kernelWarpExtrap(cp, cols, rows, u, v, out, outIndex)

fun warpApply(
	cp: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	out: FloatArray,
	outIndex: Int,
) = kernelWarpApply(cp, cols, rows, bilinear, u, v, out, outIndex)

/**
 * A rotation deformer's baked world affine: `x' = c15*y + c12*x + ox`, `y' = c13*y + c14*x + oy`.
 */
class RotationXform(
	val c12: Float,
	val c13: Float,
	val c14: Float,
	val c15: Float,
	val ox: Float,
	val oy: Float,
) {
	fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		out[outIndex] = c15 * y + c12 * x + ox
		out[outIndex + 1] = y * c13 + x * c14 + oy
	}
}

fun rotationXform(
	angleDegrees: Float,
	scale: Float,
	flipX: Boolean,
	flipY: Boolean,
	ox: Float,
	oy: Float,
): RotationXform {
	val radians = angleDegrees * PI_F / 180f
	val sn = sin(radians.toDouble()).toFloat()
	val cs = cos(radians.toDouble()).toFloat()
	val fx = if (flipX) -1f else 1f
	val fy = if (flipY) -1f else 1f
	return RotationXform(
		c12 = cs * scale * fx,
		c13 = fy * cs * scale,
		c14 = fx * scale * sn,
		c15 = -sn * scale * fy,
		ox = ox,
		oy = oy,
	)
}

fun warpRemapPoint(
	cpOld: FloatArray,
	cpNew: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	scratch: FloatArray = FloatArray(2),
	toleranceSquared: Float = warpInverseToleranceSquared(cpNew),
): Pair<Float, Float> = kernelWarpRemapPoint(cpOld, cpNew, cols, rows, bilinear, u, v, scratch, toleranceSquared)

fun warpRemapPoints(
	cpOld: FloatArray,
	cpNew: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	points: FloatArray,
	scratch: FloatArray = FloatArray(2),
	toleranceSquared: Float = warpInverseToleranceSquared(cpNew),
): FloatArray = kernelWarpRemapPoints(cpOld, cpNew, cols, rows, bilinear, points, scratch, toleranceSquared)
