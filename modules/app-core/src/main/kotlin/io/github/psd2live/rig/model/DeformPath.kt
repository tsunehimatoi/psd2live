/**
 * Deform path and barycentric control point models bound to drawable mesh vertices.
 */
package io.github.psd2live.rig.model

data class DeformPath(
	val id: String,
	val drawableId: DrawableId,
	val points: List<DeformPathPoint>,
	val width: Float = DEFAULT_WIDTH,
	val hardness: Float = DEFAULT_HARDNESS,
	val closed: Boolean = false,
	val editLevel: Int = 2,
) {
	companion object {
		const val DEFAULT_WIDTH = 50f
		const val DEFAULT_HARDNESS = 50f
	}
	val safeWidth: Float get() = width.coerceAtLeast(0f)
	val safeHardness: Float get() = hardness.coerceIn(0f, 100f)

	init {
		require(id.isNotBlank())
		require(points.size in 2..128)
		require(width.isFinite())
		require(hardness.isFinite())
		require(width >= 0f)
		require(hardness in 0f..100f)
		require(editLevel in 2..3)
		require(!closed || points.size >= 3)
	}
}

data class DeformPathPoint(
	val a: Int, val b: Int, val c: Int,
	val wa: Float, val wb: Float, val wc: Float,
	val corner: Boolean = false,
) {
	init {
		require(listOf(wa, wb, wc).all(Float::isFinite))
		require(kotlin.math.abs(wa + wb + wc - 1f) < 0.001f)
	}

	fun position(vertices: FloatArray): Pair<Float, Float> {
		if (vertices.isEmpty()) return Pair(0f, 0f)
		val maxIndex = vertices.size / 2 - 1
		val safeA = a.coerceAtLeast(0).coerceAtMost(maxIndex)
		val safeB = b.coerceAtLeast(0).coerceAtMost(maxIndex)
		val safeC = c.coerceAtLeast(0).coerceAtMost(maxIndex)
		return Pair(
			vertices[safeA * 2] * wa + vertices[safeB * 2] * wb + vertices[safeC * 2] * wc,
			vertices[safeA * 2 + 1] * wa + vertices[safeB * 2 + 1] * wb + vertices[safeC * 2 + 1] * wc
		)
	}
}
