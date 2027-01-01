/** Holds texture binding metadata and fits atlas-page-to-canvas affine transforms for drawables. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CImageIcon
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTexture2D
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Guid
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine

/** The texture web a synthesized drawable binds to when it has no existing source to clone. */
public class Cmo3DrawableTextureBinding(
	public val texture: GTexture2D,
	public val textureAtlasGuid: Guid,
	public val modelImageGuid: Guid?,
	public val inputImageLocalToCanvasTransform: CAffine,
	public val icon32: CImageIcon? = null,
	public val icon16: CImageIcon? = null,
)

internal fun fitAtlasPageToCanvasTransform(uvs: FloatArray, positions: FloatArray, pageWidth: Int, pageHeight: Int): CAffine {
	val vertexCount = minOf(uvs.size, positions.size) / 2
	if (vertexCount == 0) {
		return CAffine()
	}
	val pointCount = vertexCount.toDouble()
	var meanPageX = 0.0
	var meanPageY = 0.0
	val meanCanvas = DoubleArray(2)
	for (vertexIndex in 0 until vertexCount) {
		meanPageX += uvs[2 * vertexIndex].toDouble() * pageWidth
		meanPageY += uvs[2 * vertexIndex + 1].toDouble() * pageHeight
		for (axis in 0 until 2) {
			meanCanvas[axis] += positions[2 * vertexIndex + axis].toDouble()
		}
	}
	meanPageX /= pointCount
	meanPageY /= pointCount
	meanCanvas[0] /= pointCount
	meanCanvas[1] /= pointCount
	var pageXX = 0.0
	var pageXY = 0.0
	var pageYY = 0.0
	val canvasPageX = DoubleArray(2)
	val canvasPageY = DoubleArray(2)
	for (vertexIndex in 0 until vertexCount) {
		val pageX = uvs[2 * vertexIndex].toDouble() * pageWidth - meanPageX
		val pageY = uvs[2 * vertexIndex + 1].toDouble() * pageHeight - meanPageY
		pageXX += pageX * pageX
		pageXY += pageX * pageY
		pageYY += pageY * pageY
		for (axis in 0 until 2) {
			val canvas = positions[2 * vertexIndex + axis].toDouble() - meanCanvas[axis]
			canvasPageX[axis] += pageX * canvas
			canvasPageY[axis] += pageY * canvas
		}
	}
	val determinant = pageXX * pageYY - pageXY * pageXY
	val hasTwoAxisSpread = determinant > 1e-12 * pageXX * pageYY
	val linear = Array(2) { DoubleArray(2) }
	for (axis in 0 until 2) {
		if (hasTwoAxisSpread) {
			linear[axis][0] = (canvasPageX[axis] * pageYY - canvasPageY[axis] * pageXY) / determinant
			linear[axis][1] = (canvasPageY[axis] * pageXX - canvasPageX[axis] * pageXY) / determinant
			continue
		}
		if (pageXX >= pageYY && pageXX > 0.0) {
			linear[axis][0] = canvasPageX[axis] / pageXX
			linear[axis][1] = if (axis == 1) 1.0 else 0.0
		} else if (pageYY > 0.0) {
			linear[axis][0] = if (axis == 0) 1.0 else 0.0
			linear[axis][1] = canvasPageY[axis] / pageYY
		} else {
			linear[axis][0] = if (axis == 0) 1.0 else 0.0
			linear[axis][1] = if (axis == 0) 0.0 else 1.0
		}
	}
	if (kotlin.math.abs(linear[0][0] - 1.0) < 1e-3 &&
		kotlin.math.abs(linear[0][1]) < 1e-3 &&
		kotlin.math.abs(linear[1][0]) < 1e-3 &&
		kotlin.math.abs(linear[1][1] - 1.0) < 1e-3
	) {
		linear[0][0] = 1.0
		linear[0][1] = 0.0
		linear[1][0] = 0.0
		linear[1][1] = 1.0
	}
	val transform = CAffine()
	transform.m00 = linear[0][0].toFloat()
	transform.m01 = linear[0][1].toFloat()
	transform.m02 = (meanCanvas[0] - linear[0][0] * meanPageX - linear[0][1] * meanPageY).toFloat()
	transform.m10 = linear[1][0].toFloat()
	transform.m11 = linear[1][1].toFloat()
	transform.m12 = (meanCanvas[1] - linear[1][0] * meanPageX - linear[1][1] * meanPageY).toFloat()
	return transform
}
