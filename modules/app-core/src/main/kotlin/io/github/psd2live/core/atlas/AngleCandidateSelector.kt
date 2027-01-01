/** Selects deterministic candidate rotation angles using convex hulls and rotating calipers OBB. */
package io.github.psd2live.core.atlas

import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasRotationMode
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deterministic candidate rotation angle selector for the unified atlas packer:
 * - [AtlasRotationMode.NONE]: `[0f]`
 * - [AtlasRotationMode.ORTHOGONAL_90]: `[0f, 90f]` (lossless pixel copy / transpose)
 * - [AtlasRotationMode.FREE_ANGLE]: Andrew's Monotone Chain Convex Hull + O(H) Rotating Calipers OBB
 *   minimum-area angle $\theta_{\text{obb}}$, NEVER dropping exact lossless `0f` / `90f`.
 */
object AngleCandidateSelector {
	data class ObbResult(
		val angleDeg: Float,
		val width: Float,
		val height: Float,
		val area: Float,
	)

	/**
	 * Returns deterministic, deduplicated rotation angles in degrees to evaluate for an island whose
	 * support points (mesh vertices or opaque pixel corners) are [points] (`[x0, y0, x1, y1, ...]`).
	 */
	fun candidatesFor(
		mode: AtlasRotationMode,
		points: FloatArray,
		sourceWidth: Int,
		sourceHeight: Int,
		isRectangularFull: Boolean = false,
	): FloatArray = when (mode) {
		AtlasRotationMode.NONE -> floatArrayOf(0f)
		AtlasRotationMode.ORTHOGONAL_90 -> {
			if (sourceWidth == sourceHeight && isRectangularFull) floatArrayOf(0f)
			else floatArrayOf(0f, 90f)
		}
		AtlasRotationMode.FREE_ANGLE -> {
			val obb = minimumAreaObb(points)
			if (obb == null) {
				if (sourceWidth == sourceHeight && isRectangularFull) floatArrayOf(0f) else floatArrayOf(0f, 90f)
			} else {
				val theta = AtlasIslandPlacement.normalizeAngleDeg(obb.angleDeg)
				val theta90 = AtlasIslandPlacement.normalizeAngleDeg(theta + 90f)
				// Seed exact lossless 0° / 90° FIRST so near-axis OBB angles (< 1.5°) NEVER drop lossless orientations.
				val dedup = ArrayList<Float>(4)
				dedup += 0f
				if (!(sourceWidth == sourceHeight && isRectangularFull)) dedup += 90f
				if (dedup.none { angleClose(it, theta) }) dedup += theta
				if (dedup.none { angleClose(it, theta90) }) dedup += theta90
				val areas = FloatArray(dedup.size) { i -> rotatedArea(points, dedup[i]) }
				val order = IntArray(dedup.size) { it }
				// Small insertion sort (n <= 4): prefer smallest rotated AABB area, favoring lossless 0°/90° on ties.
				for (i in 1 until order.size) {
					val cur = order[i]
					val curArea = areas[cur]
					val curLossless = isLosslessAngle(dedup[cur])
					var j = i - 1
					while (j >= 0) {
						val prev = order[j]
						val prevArea = areas[prev]
						val prevLossless = isLosslessAngle(dedup[prev])
						val better = when {
							curLossless && !prevLossless -> curArea <= prevArea * 1.005f
							!curLossless && prevLossless -> curArea * 1.005f < prevArea
							else -> curArea < prevArea - 1e-3f
						}
						if (!better) break
						order[j + 1] = prev
						j--
					}
					order[j + 1] = cur
				}
				FloatArray(order.size) { i -> dedup[order[i]] }
			}
		}
	}

	/**
	 * Computes the minimum-area Oriented Bounding Box via Andrew's Monotone Chain Convex Hull + true O(H)
	 * Rotating Calipers (zero heap boxing).
	 */
	fun minimumAreaObb(points: FloatArray): ObbResult? {
		val n = points.size / 2
		if (n < 3) return null
		val hull = convexHull(points)
		val h = hull.size / 2
		if (h < 3) return null

		var bestArea = Float.POSITIVE_INFINITY
		var bestAngle = 0f
		var bestW = 0f
		var bestH = 0f

		var jRight = 1
		var jTop = 1
		var jLeft = 1

		for (i in 0 until h) {
			val nextI = if (i + 1 < h) i + 1 else 0
			val ex = (hull[nextI * 2] - hull[i * 2]).toDouble()
			val ey = (hull[nextI * 2 + 1] - hull[i * 2 + 1]).toDouble()
			val len2 = ex * ex + ey * ey
			if (len2 < 1e-8) continue
			val invLen = 1.0 / sqrt(len2)
			val ux = ex * invLen
			val uy = ey * invLen
			val vx = -uy
			val vy = ux

			if (i == 0) {
				jRight = nextI
				var steps = 0
				while (steps < h) {
					val cand = if (jRight + 1 < h) jRight + 1 else 0
					val curDot = hull[jRight * 2] * ux + hull[jRight * 2 + 1] * uy
					val candDot = hull[cand * 2] * ux + hull[cand * 2 + 1] * uy
					if (candDot > curDot + 1e-12) {
						jRight = cand
						steps++
					} else break
				}
				jTop = jRight
				steps = 0
				while (steps < h) {
					val cand = if (jTop + 1 < h) jTop + 1 else 0
					val curDot = hull[jTop * 2] * vx + hull[jTop * 2 + 1] * vy
					val candDot = hull[cand * 2] * vx + hull[cand * 2 + 1] * vy
					if (candDot > curDot + 1e-12) {
						jTop = cand
						steps++
					} else break
				}
				jLeft = jTop
				steps = 0
				while (steps < h) {
					val cand = if (jLeft + 1 < h) jLeft + 1 else 0
					val curDot = hull[jLeft * 2] * ux + hull[jLeft * 2 + 1] * uy
					val candDot = hull[cand * 2] * ux + hull[cand * 2 + 1] * uy
					if (candDot < curDot - 1e-12) {
						jLeft = cand
						steps++
					} else break
				}
			} else {
				var steps = 0
				while (steps < h) {
					val cand = if (jRight + 1 < h) jRight + 1 else 0
					val curDot = hull[jRight * 2] * ux + hull[jRight * 2 + 1] * uy
					val candDot = hull[cand * 2] * ux + hull[cand * 2 + 1] * uy
					if (candDot > curDot + 1e-12) {
						jRight = cand
						steps++
					} else break
				}
				steps = 0
				while (steps < h) {
					val cand = if (jTop + 1 < h) jTop + 1 else 0
					val curDot = hull[jTop * 2] * vx + hull[jTop * 2 + 1] * vy
					val candDot = hull[cand * 2] * vx + hull[cand * 2 + 1] * vy
					if (candDot > curDot + 1e-12) {
						jTop = cand
						steps++
					} else break
				}
				steps = 0
				while (steps < h) {
					val cand = if (jLeft + 1 < h) jLeft + 1 else 0
					val curDot = hull[jLeft * 2] * ux + hull[jLeft * 2 + 1] * uy
					val candDot = hull[cand * 2] * ux + hull[cand * 2 + 1] * uy
					if (candDot < curDot - 1e-12) {
						jLeft = cand
						steps++
					} else break
				}
			}

			val maxU = hull[jRight * 2] * ux + hull[jRight * 2 + 1] * uy
			val minU = hull[jLeft * 2] * ux + hull[jLeft * 2 + 1] * uy
			val maxV = hull[jTop * 2] * vx + hull[jTop * 2 + 1] * vy
			val minV = hull[i * 2] * vx + hull[i * 2 + 1] * vy
			val w = max(0.0, maxU - minU).toFloat()
			val ht = max(0.0, maxV - minV).toFloat()
			val area = w * ht
			if (area < bestArea) {
				bestArea = area
				// Rotating the shape by -atan2(ey, ex) aligns edge (ex, ey) horizontally along +X!
				bestAngle = (-Math.toDegrees(atan2(ey, ex))).toFloat()
				bestW = w
				bestH = ht
			}
		}
		if (!bestArea.isFinite()) return null
		return ObbResult(AtlasIslandPlacement.normalizeAngleDeg(bestAngle), bestW, bestH, bestArea)
	}

	/** Andrew's Monotone Chain 2D Convex Hull returning CCW hull vertices `[x0, y0, ...]` with zero boxed allocations. */
	fun convexHull(points: FloatArray): FloatArray {
		val count = points.size / 2
		if (count <= 1) return points.copyOf()
		val indices = IntArray(count) { it }
		sortIndicesByXY(indices, points, 0, count - 1)
		val xs = FloatArray(count)
		val ys = FloatArray(count)
		var unique = 0
		for (i in 0 until count) {
			val idx = indices[i]
			val x = points[idx * 2]
			val y = points[idx * 2 + 1]
			if (unique > 0 && abs(x - xs[unique - 1]) < 1e-5f && abs(y - ys[unique - 1]) < 1e-5f) continue
			xs[unique] = x
			ys[unique] = y
			unique++
		}
		if (unique <= 2) {
			return FloatArray(unique * 2).also { out ->
				for (i in 0 until unique) {
					out[i * 2] = xs[i]
					out[i * 2 + 1] = ys[i]
				}
			}
		}

		fun cross(o: Int, a: Int, b: Int): Double =
			(xs[a] - xs[o]).toDouble() * (ys[b] - ys[o]).toDouble() -
				(ys[a] - ys[o]).toDouble() * (xs[b] - xs[o]).toDouble()

		val hull = IntArray(unique * 2)
		var k = 0
		for (i in 0 until unique) {
			while (k >= 2 && cross(hull[k - 2], hull[k - 1], i) <= 0.0) k--
			hull[k++] = i
		}
		val lowerEnd = k + 1
		for (i in unique - 2 downTo 0) {
			while (k >= lowerEnd && cross(hull[k - 2], hull[k - 1], i) <= 0.0) k--
			hull[k++] = i
		}
		val hullLen = (k - 1).coerceAtLeast(1)
		return FloatArray(hullLen * 2).also { out ->
			for (i in 0 until hullLen) {
				out[i * 2] = xs[hull[i]]
				out[i * 2 + 1] = ys[hull[i]]
			}
		}
	}

	private fun sortIndicesByXY(indices: IntArray, points: FloatArray, low: Int, high: Int) {
		var lo = low
		var hi = high
		while (hi - lo > 16) {
			val mid = (lo + hi) ushr 1
			// Median-of-three pivot to avoid O(n^2) on sorted/reverse-sorted point arrays.
			if (comparePointIdx(points, indices[mid], indices[lo]) < 0) swap(indices, lo, mid)
			if (comparePointIdx(points, indices[hi], indices[lo]) < 0) swap(indices, lo, hi)
			if (comparePointIdx(points, indices[hi], indices[mid]) < 0) swap(indices, mid, hi)
			val pivot = indices[mid]
			var i = lo
			var j = hi
			while (true) {
				while (comparePointIdx(points, indices[i], pivot) < 0) i++
				while (comparePointIdx(points, indices[j], pivot) > 0) j--
				if (i >= j) break
				swap(indices, i, j)
				i++
				j--
			}
			// Recurse on smaller partition, tail-loop on larger partition to bound stack to O(log n).
			if (j - lo < hi - j) {
				sortIndicesByXY(indices, points, lo, j)
				lo = j + 1
			} else {
				sortIndicesByXY(indices, points, j + 1, hi)
				hi = j
			}
		}
		for (i in lo + 1..hi) {
			val key = indices[i]
			var j = i - 1
			while (j >= lo && comparePointIdx(points, indices[j], key) > 0) {
				indices[j + 1] = indices[j]
				j--
			}
			indices[j + 1] = key
		}
	}

	private fun comparePointIdx(points: FloatArray, a: Int, b: Int): Int {
		val ax = points[a * 2]
		val bx = points[b * 2]
		return when {
			ax < bx -> -1
			ax > bx -> 1
			else -> {
				val ay = points[a * 2 + 1]
				val by = points[b * 2 + 1]
				when {
					ay < by -> -1
					ay > by -> 1
					else -> 0
				}
			}
		}
	}

	private fun swap(a: IntArray, i: Int, j: Int) {
		val t = a[i]
		a[i] = a[j]
		a[j] = t
	}

	private fun rotatedArea(points: FloatArray, angleDeg: Float): Float {
		if (points.size < 2) return 0f
		val rad = Math.toRadians(angleDeg.toDouble())
		val c = cos(rad).toFloat()
		val s = sin(rad).toFloat()
		var minX = Float.POSITIVE_INFINITY
		var minY = Float.POSITIVE_INFINITY
		var maxX = Float.NEGATIVE_INFINITY
		var maxY = Float.NEGATIVE_INFINITY
		var i = 0
		while (i + 1 < points.size) {
			val x = points[i]
			val y = points[i + 1]
			val rx = x * c - y * s
			val ry = x * s + y * c
			minX = min(minX, rx); maxX = max(maxX, rx)
			minY = min(minY, ry); maxY = max(maxY, ry)
			i += 2
		}
		return (maxX - minX) * (maxY - minY)
	}

	private fun isLosslessAngle(angleDeg: Float): Boolean =
		angleDeg == 0f || angleDeg == 90f || angleDeg == -90f || angleDeg == 180f

	private fun angleClose(a: Float, b: Float): Boolean {
		var diff = abs(a - b) % 360f
		if (diff > 180f) diff = 360f - diff
		return diff < 1.5f
	}
}
