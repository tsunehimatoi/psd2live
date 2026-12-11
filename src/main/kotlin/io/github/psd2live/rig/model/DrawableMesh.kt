package io.github.psd2live.rig.model

class DrawableMesh(
	val positions: FloatArray,
	val uvs: FloatArray,
	val indices: IntArray,
) {
	val vertexCount: Int get() = positions.size / 2
	val triangleCount: Int get() = indices.size / 3
}

private val BIRTH_QUAD_INDICES = intArrayOf(0, 1, 2, 0, 2, 3)

fun DrawableMesh.isUntouchedBirthQuad(
	artUvs: FloatArray,
	tileWidth: Int,
	tileHeight: Int,
	layerLeft: Float,
	layerTop: Float,
	tolerance: Float = 0.1f,
): Boolean {
	if (vertexCount != 4 || artUvs.size != 8 || !indices.contentEquals(BIRTH_QUAD_INDICES)) {
		return false
	}
	val left = positions[0]
	val top = positions[1]
	val right = positions[2]
	val bottom = positions[5]
	val axisAligned =
		near(positions[3], top, tolerance) &&
			near(positions[4], right, tolerance) &&
			near(positions[6], left, tolerance) &&
			near(positions[7], bottom, tolerance)
	if (!axisAligned || right <= left || bottom <= top) {
		return false
	}
	for (corner in 0 until 4) {
		val texelX = artUvs[corner * 2] * tileWidth + layerLeft
		val texelY = artUvs[corner * 2 + 1] * tileHeight + layerTop
		if (!near(texelX, positions[corner * 2], tolerance) || !near(texelY, positions[corner * 2 + 1], tolerance)) {
			return false
		}
	}
	return true
}

private fun near(first: Float, second: Float, tolerance: Float): Boolean = kotlin.math.abs(first - second) <= tolerance
