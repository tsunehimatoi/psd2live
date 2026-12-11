package io.github.psd2live.rig.model

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

data class AtlasPlacement(
	val pageIndex: Int,
	val positionX: Float,
	val positionY: Float,
	val scaleX: Float,
	val scaleY: Float,
	val rotationDegrees: Float,
)

data class DrawableLayerBinding(
	val layerKey: String,
	val placement: AtlasPlacement?,
	val pageWidth: Int,
	val pageHeight: Int,
)

fun inversePlacementAffine(placement: AtlasPlacement): FloatArray? {
	if (placement.scaleX == 0f || placement.scaleY == 0f) {
		return null
	}
	val radians = placement.rotationDegrees.toDouble() * PI / 180.0
	val cosine = cos(radians)
	val sine = sin(radians)
	val m00 = (cosine / placement.scaleX).toFloat()
	val m01 = (sine / placement.scaleX).toFloat()
	val m10 = (-sine / placement.scaleY).toFloat()
	val m11 = (cosine / placement.scaleY).toFloat()
	return floatArrayOf(
		m00,
		m01,
		-(m00 * placement.positionX + m01 * placement.positionY),
		m10,
		m11,
		-(m10 * placement.positionX + m11 * placement.positionY),
	)
}

fun placementAffine(placement: AtlasPlacement): FloatArray {
	val radians = placement.rotationDegrees.toDouble() * PI / 180.0
	val cosine = cos(radians)
	val sine = sin(radians)
	return floatArrayOf(
		(cosine * placement.scaleX).toFloat(),
		(-sine * placement.scaleY).toFloat(),
		placement.positionX,
		(sine * placement.scaleX).toFloat(),
		(cosine * placement.scaleY).toFloat(),
		placement.positionY,
	)
}

fun composeAffine(outer: FloatArray, inner: FloatArray): FloatArray =
	floatArrayOf(
		outer[0] * inner[0] + outer[1] * inner[3],
		outer[0] * inner[1] + outer[1] * inner[4],
		outer[0] * inner[2] + outer[1] * inner[5] + outer[2],
		outer[3] * inner[0] + outer[4] * inner[3],
		outer[3] * inner[1] + outer[4] * inner[4],
		outer[3] * inner[2] + outer[4] * inner[5] + outer[5],
	)

fun atlasPixelOf(placement: AtlasPlacement, layerX: Float, layerY: Float): FloatArray {
	val radians = placement.rotationDegrees.toDouble() * PI / 180.0
	val cosine = cos(radians)
	val sine = sin(radians)
	val scaledX = layerX * placement.scaleX
	val scaledY = layerY * placement.scaleY
	return floatArrayOf(
		(cosine * scaledX - sine * scaledY).toFloat() + placement.positionX,
		(sine * scaledX + cosine * scaledY).toFloat() + placement.positionY,
	)
}

fun layerPixelOf(placement: AtlasPlacement, atlasX: Float, atlasY: Float): FloatArray? {
	val inverse = inversePlacementAffine(placement) ?: return null
	return floatArrayOf(
		inverse[0] * atlasX + inverse[1] * atlasY + inverse[2],
		inverse[3] * atlasX + inverse[4] * atlasY + inverse[5],
	)
}

fun layerUvAffineOf(binding: DrawableLayerBinding, layerWidth: Int, layerHeight: Int): FloatArray? {
	val placement = binding.placement ?: return identityUvAffine()
	if (layerWidth <= 0 || layerHeight <= 0) {
		return null
	}
	val inverse = inversePlacementAffine(placement) ?: return null
	return floatArrayOf(
		inverse[0] * binding.pageWidth / layerWidth,
		inverse[1] * binding.pageHeight / layerWidth,
		inverse[2] / layerWidth,
		inverse[3] * binding.pageWidth / layerHeight,
		inverse[4] * binding.pageHeight / layerHeight,
		inverse[5] / layerHeight,
	)
}

fun identityUvAffine(): FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)

fun invertUvAffine(affine: FloatArray): FloatArray? {
	if (affine.size < 6) {
		return null
	}
	val determinant = affine[0] * affine[4] - affine[1] * affine[3]
	if (determinant == 0f) {
		return null
	}
	val m00 = affine[4] / determinant
	val m01 = -affine[1] / determinant
	val m10 = -affine[3] / determinant
	val m11 = affine[0] / determinant
	return floatArrayOf(
		m00,
		m01,
		-(m00 * affine[2] + m01 * affine[5]),
		m10,
		m11,
		-(m10 * affine[2] + m11 * affine[5]),
	)
}

fun applyUvAffine(uvs: FloatArray, affine: FloatArray): FloatArray {
	val mapped = FloatArray(uvs.size)
	var componentIndex = 0
	while (componentIndex + 1 < uvs.size) {
		val u = uvs[componentIndex]
		val v = uvs[componentIndex + 1]
		mapped[componentIndex] = affine[0] * u + affine[1] * v + affine[2]
		mapped[componentIndex + 1] = affine[3] * u + affine[4] * v + affine[5]
		componentIndex += 2
	}
	return mapped
}

fun layerUvsFromAtlasUvs(
	atlasUvs: FloatArray,
	binding: DrawableLayerBinding,
	layerWidth: Int,
	layerHeight: Int,
): FloatArray? {
	val affine = layerUvAffineOf(binding, layerWidth, layerHeight) ?: return null
	return applyUvAffine(atlasUvs, affine)
}
