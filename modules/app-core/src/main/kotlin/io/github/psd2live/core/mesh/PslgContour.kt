/** Zero-clipping Marching Squares contour extraction, polyline resampling, and bounds clipping for PSLG. */
package io.github.psd2live.core.mesh

import io.github.psd2live.codec.art.AlphaContour
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal fun polylineLength(points: List<Point>, closed: Boolean): Double {
	var sum = 0.0
	val count = if (closed) points.size else points.size - 1
	for (i in 0 until count) sum += distance(points[i], points[(i + 1) % points.size])
	return sum
}

internal fun resamplePolyline(points: List<Point>, closed: Boolean, spacing: Double): List<Point> {
	if (points.size < 2) return points
	val total = polylineLength(points, closed)
	if (total <= 1e-9) return points
	val step = spacing.coerceAtLeast(1e-6)
	val count = if (closed) max(3, (total / step).roundToInt()) else max(1, (total / step).roundToInt())
	val samples = if (closed) count else count + 1
	val out = ArrayList<Point>(samples)
	var segment = 0
	var cumulative = 0.0
	val totalSegments = if (closed) points.size else points.size - 1
	for (k in 0 until samples) {
		val target = total * k / count
		if (closed && k == 0) { out += snap(points[0]); continue }
		while (segment < totalSegments - 1) {
			val segLen = distance(points[segment], points[(segment + 1) % points.size])
			if (cumulative + segLen >= target) break
			cumulative += segLen
			segment++
		}
		val a = points[segment]; val b = points[(segment + 1) % points.size]
		val len = distance(a, b).coerceAtLeast(1e-12)
		val t = ((target - cumulative) / len).coerceIn(0.0, 1.0)
		out += snap(Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
	}
	return out
}

/** Compact integer-indexed contour graph for Marching Squares (kept small so HotSpot C2 compiles every hot loop). */
private class MarchingGraph {
	var vCap = 256
	var vKey = LongArray(vCap)
	var vX = DoubleArray(vCap)
	var vY = DoubleArray(vCap)
	var vHead = IntArray(vCap) { -1 }
	var vCount = 0
	val keyToId = HashMap<Long, Int>(256)

	var eCap = 512
	var eTo = IntArray(eCap)
	var eNext = IntArray(eCap)
	var eCount = 0

	fun crossing(ax: Double, ay: Double, av: Double, bx: Double, by: Double, bv: Double, level: Double): Int {
		val denom = bv - av
		val t = if (abs(denom) < 1e-15) 0.5 else ((level - av) / denom).coerceIn(0.0, 1.0)
		val x = ax + (bx - ax) * t; val y = ay + (by - ay) * t
		val qx = (x * 1e5).roundToInt().toLong()
		val qy = (y * 1e5).roundToInt().toLong()
		val key = (qx shl 32) xor (qy and 0xffffffffL)
		val existing = keyToId[key]
		if (existing != null) return existing
		val id = vCount++
		if (id >= vCap) {
			vCap = vCap shl 1
			vKey = vKey.copyOf(vCap)
			vX = vX.copyOf(vCap)
			vY = vY.copyOf(vCap)
			val oldLen = vHead.size
			vHead = vHead.copyOf(vCap)
			java.util.Arrays.fill(vHead, oldLen, vCap, -1)
		}
		vKey[id] = key; vX[id] = x; vY[id] = y
		keyToId[key] = id
		return id
	}

	fun link(a: Int, b: Int) {
		if (a == b) return
		var e = vHead[a]
		while (e != -1) {
			if (eTo[e] == b) return
			e = eNext[e]
		}
		if (eCount + 2 > eCap) {
			eCap = eCap shl 1
			eTo = eTo.copyOf(eCap)
			eNext = eNext.copyOf(eCap)
		}
		val e0 = eCount++
		eTo[e0] = b; eNext[e0] = vHead[a]; vHead[a] = e0
		val e1 = eCount++
		eTo[e1] = a; eNext[e1] = vHead[b]; vHead[b] = e1
	}

	fun emitCell(bits: Int, x0: Double, y0: Double, v00: Double, v10: Double, v11: Double, v01: Double, level: Double) {
		val x1 = x0 + 1.0; val y1 = y0 + 1.0
		var bottom = -1; var right = -1; var top = -1; var left = -1
		fun edgeBottom(): Int { if (bottom == -1) bottom = crossing(x0, y0, v00, x1, y0, v10, level); return bottom }
		fun edgeRight(): Int { if (right == -1) right = crossing(x1, y0, v10, x1, y1, v11, level); return right }
		fun edgeTop(): Int { if (top == -1) top = crossing(x0, y1, v01, x1, y1, v11, level); return top }
		fun edgeLeft(): Int { if (left == -1) left = crossing(x0, y0, v00, x0, y1, v01, level); return left }
		when (bits) {
			1 -> link(edgeLeft(), edgeBottom())
			2 -> link(edgeBottom(), edgeRight())
			3 -> link(edgeLeft(), edgeRight())
			4 -> link(edgeRight(), edgeTop())
			5 -> if ((v00 + v10 + v11 + v01) * 0.25 > level) {
				link(edgeLeft(), edgeTop()); link(edgeBottom(), edgeRight())
			} else {
				link(edgeLeft(), edgeBottom()); link(edgeRight(), edgeTop())
			}
			6 -> link(edgeBottom(), edgeTop())
			7 -> link(edgeTop(), edgeLeft())
			8 -> link(edgeTop(), edgeLeft())
			9 -> link(edgeBottom(), edgeTop())
			10 -> if ((v00 + v10 + v11 + v01) * 0.25 > level) {
				link(edgeLeft(), edgeBottom()); link(edgeRight(), edgeTop())
			} else {
				link(edgeLeft(), edgeTop()); link(edgeBottom(), edgeRight())
			}
			11 -> link(edgeRight(), edgeTop())
			12 -> link(edgeLeft(), edgeRight())
			13 -> link(edgeBottom(), edgeRight())
			14 -> link(edgeLeft(), edgeBottom())
		}
	}

	fun traceLoops(): ArrayList<List<Point>> {
		if (vCount == 0 || eCount == 0) return ArrayList(0)
		for (v in 0 until vCount) {
			var prev = -1; var cur = vHead[v]
			while (cur != -1) {
				val nxt = eNext[cur]; eNext[cur] = prev; prev = cur; cur = nxt
			}
			vHead[v] = prev
		}
		val sortedIds = Array(vCount) { it }
		sortedIds.sortWith { a, b -> vKey[a].compareTo(vKey[b]) }
		val usedUndirected = BooleanArray(eCount ushr 1)
		val loops = ArrayList<List<Point>>()
		for (start in sortedIds) {
			var edgeIdx = vHead[start]
			while (edgeIdx != -1) {
				val undir = edgeIdx ushr 1
				if (!usedUndirected[undir]) {
					usedUndirected[undir] = true
					val ring = ArrayList<Point>(32)
					ring += Point(vX[start], vY[start])
					var previous = start; var current = eTo[edgeIdx]
					while (current != start) {
						ring += Point(vX[current], vY[current])
						var step = -1; var ce = vHead[current]
						while (ce != -1) {
							val cand = eTo[ce]; val cu = ce ushr 1
							if (cand != previous && !usedUndirected[cu]) {
								usedUndirected[cu] = true; step = cand; break
							}
							ce = eNext[ce]
						}
						if (step == -1) break
						previous = current; current = step
					}
					if (ring.size >= 3) loops += ring
				}
				edgeIdx = eNext[edgeIdx]
			}
		}
		return loops
	}
}

private fun buildMarchingField(roiW: Int, roiH: Int, mask: BooleanArray, alpha: DoubleArray?, alpha8: ByteArray, level: Double): DoubleArray {
	val eps = max(1e-5, level * 1e-4)
	val levelPlus = level + eps
	val levelMinus = level - eps
	val n = roiW * roiH
	val base = DoubleArray(n)
	if (alpha != null) {
		for (i in 0 until n) {
			val a = alpha[i]
			base[i] = if (mask[i]) { if (a > levelPlus) a else levelPlus } else { if (a < levelMinus) a else levelMinus }
		}
	} else {
		val lut = PslgExtraction.ALPHA_LUT
		for (i in 0 until n) {
			val a = lut[alpha8[i].toInt() and 0xff]
			base[i] = if (mask[i]) { if (a > levelPlus) a else levelPlus } else { if (a < levelMinus) a else levelMinus }
		}
	}
	// A tiny 1-pixel [0.085, 0.83, 0.085] separable kernel (~0.45px sigma) wraps hard 1->0 pixel-square
	// corners without inflating feathered silhouettes or blurring across resolutions.
	return smooth3x3InPlace(base, roiW, roiH)
}

private fun scanMarchingCells(field: DoubleArray, roiW: Int, roiH: Int, roiX: Int, roiY: Int, level: Double, graph: MarchingGraph) {
	val roiHMinus1 = roiH - 1
	for (cy in -1 until roiH) {
		val y0 = roiY + cy + 0.5
		val y0In = cy >= 0
		val y1In = cy < roiHMinus1
		val row0 = cy * roiW
		val row1 = row0 + roiW
		var v00 = 0.0; var v01 = 0.0
		var b00 = 0; var b01 = 0
		if (y0In && y1In) {
			// Fast interior row scan (99.8% of rows): no row bounds checks.
			for (cx in -1 until roiW) {
				val cx1 = cx + 1
				val v10 = if (cx1 < roiW) field[row0 + cx1] else 0.0
				val v11 = if (cx1 < roiW) field[row1 + cx1] else 0.0
				val b10 = if (v10 > level) 2 else 0
				val b11 = if (v11 > level) 4 else 0
				val bits = b00 or b10 or b11 or b01
				if (bits != 0 && bits != 15) {
					graph.emitCell(bits, roiX + cx + 0.5, y0, v00, v10, v11, v01, level)
				}
				v00 = v10; v01 = v11
				b00 = b10 ushr 1; b01 = b11 shl 1
			}
		} else {
			for (cx in -1 until roiW) {
				val cx1 = cx + 1
				val x1In = cx1 < roiW
				val v10 = if (y0In && x1In) field[row0 + cx1] else 0.0
				val v11 = if (y1In && x1In) field[row1 + cx1] else 0.0
				val b10 = if (v10 > level) 2 else 0
				val b11 = if (v11 > level) 4 else 0
				val bits = b00 or b10 or b11 or b01
				if (bits != 0 && bits != 15) {
					graph.emitCell(bits, roiX + cx + 0.5, y0, v00, v10, v11, v01, level)
				}
				v00 = v10; v01 = v11
				b00 = b10 ushr 1; b01 = b11 shl 1
			}
		}
	}
}

/** Zero-clipping Marching Squares over the active ROI at α = level (Spec Section 3.2). */
internal fun marchingRings(
	roiW: Int,
	roiH: Int,
	roiX: Int,
	roiY: Int,
	mask: BooleanArray,
	alpha: DoubleArray?,
	alpha8: ByteArray,
	level: Double,
): List<Pair<List<Point>, Boolean>> {
	val field = buildMarchingField(roiW, roiH, mask, alpha, alpha8, level)
	val graph = MarchingGraph()
	scanMarchingCells(field, roiW, roiH, roiX, roiY, level, graph)
	val loops = graph.traceLoops()
	if (loops.isEmpty()) return emptyList()

	val loopCount = loops.size
	val lMinX = DoubleArray(loopCount)
	val lMaxX = DoubleArray(loopCount)
	val lMinY = DoubleArray(loopCount)
	val lMaxY = DoubleArray(loopCount)
	for (i in 0 until loopCount) {
		var x0 = Double.POSITIVE_INFINITY; var x1 = Double.NEGATIVE_INFINITY
		var y0 = Double.POSITIVE_INFINITY; var y1 = Double.NEGATIVE_INFINITY
		for (p in loops[i]) {
			if (p.x < x0) x0 = p.x; if (p.x > x1) x1 = p.x
			if (p.y < y0) y0 = p.y; if (p.y > y1) y1 = p.y
		}
		lMinX[i] = x0; lMaxX[i] = x1; lMinY[i] = y0; lMaxY[i] = y1
	}

	val result = ArrayList<Pair<List<Point>, Boolean>>(loopCount)
	for (i in 0 until loopCount) {
		val loop = loops[i]
		if (loop.size < 3) continue
		val probe = loop[0]
		val px = probe.x; val py = probe.y
		var depth = 0
		for (j in 0 until loopCount) {
			if (j == i) continue
			if (px < lMinX[j] || px > lMaxX[j] || py < lMinY[j] || py > lMaxY[j]) continue
			if (pointInPolygon(probe, loops[j])) depth++
		}
		val outer = depth % 2 == 0
		val area = signedAreaTwice(loop)
		if (abs(area) < 1e-9) continue
		val oriented = if ((area > 0.0) == outer) loop else loop.asReversed()
		result += oriented to outer
	}
	return result
}

private fun smooth3x3InPlace(source: DoubleArray, w: Int, h: Int): DoubleArray {
	val kSide = 0.085
	val kMid = 1.0 - 2.0 * kSide
	val temp = DoubleArray(source.size)
	val wMinus1 = w - 1
	for (y in 0 until h) {
		val row = y * w
		if (w == 1) {
			temp[row] = source[row] * kMid
		} else {
			temp[row] = source[row] * kMid + source[row + 1] * kSide
			for (x in 1 until wMinus1) {
				val i = row + x
				temp[i] = source[i - 1] * kSide + source[i] * kMid + source[i + 1] * kSide
			}
			val last = row + wMinus1
			temp[last] = source[last - 1] * kSide + source[last] * kMid
		}
	}
	val hMinus1 = h - 1
	for (y in 0 until h) {
		val row = y * w
		val hasUp = y > 0
		val hasDown = y < hMinus1
		val upRow = row - w
		val downRow = row + w
		if (hasUp && hasDown) {
			for (x in 0 until w) {
				source[row + x] = temp[upRow + x] * kSide + temp[row + x] * kMid + temp[downRow + x] * kSide
			}
		} else {
			for (x in 0 until w) {
				val up = if (hasUp) temp[upRow + x] else 0.0
				val down = if (hasDown) temp[downRow + x] else 0.0
				source[row + x] = up * kSide + temp[row + x] * kMid + down * kSide
			}
		}
	}
	return source
}

internal fun clipToBounds(points: List<Point>, width: Double, height: Double): List<Point> {
	if (points.isEmpty()) return points
	if (points.all { it.x in 0.0..width && it.y in 0.0..height }) return points
	var polygon = points
	fun clipEdge(input: List<Point>, inside: (Point) -> Boolean, intersect: (Point, Point) -> Point): List<Point> {
		val out = ArrayList<Point>(input.size + 2)
		for (i in input.indices) {
			val a = input[i]; val b = input[(i + 1) % input.size]
			val aIn = inside(a); val bIn = inside(b)
			if (aIn && bIn) out += b
			else if (aIn) out += intersect(a, b)
			else if (bIn) { out += intersect(a, b); out += b }
		}
		return out
	}
	fun atX(a: Point, b: Point, x: Double): Point {
		val t = ((x - a.x) / (b.x - a.x)).coerceIn(0.0, 1.0)
		return Point(x, a.y + (b.y - a.y) * t)
	}
	fun atY(a: Point, b: Point, y: Double): Point {
		val t = ((y - a.y) / (b.y - a.y)).coerceIn(0.0, 1.0)
		return Point(a.x + (b.x - a.x) * t, y)
	}
	polygon = clipEdge(polygon, { it.x >= 0.0 }) { a, b -> atX(a, b, 0.0) }
	polygon = clipEdge(polygon, { it.x <= width }) { a, b -> atX(a, b, width) }
	polygon = clipEdge(polygon, { it.y >= 0.0 }) { a, b -> atY(a, b, 0.0) }
	polygon = clipEdge(polygon, { it.y <= height }) { a, b -> atY(a, b, height) }
	val dedup = ArrayList<Point>(polygon.size)
	for (p in polygon) if (dedup.isEmpty() || distance(dedup.last(), p) > 1e-6) dedup += p
	if (dedup.size > 1 && distance(dedup.first(), dedup.last()) <= 1e-6) dedup.removeAt(dedup.lastIndex)
	return dedup
}

internal fun pointsOf(contour: AlphaContour, offsetX: Double, offsetY: Double): List<Point> {
	val p = contour.points
	return List(p.size / 2) { Point(offsetX + p[it * 2].toDouble(), offsetY + p[it * 2 + 1].toDouble()) }
}

internal fun splitTouchingLoop(loop: List<Point>): List<List<Point>> {
	val seen = HashMap<Point, Int>()
	for ((index, point) in loop.withIndex()) {
		val previous = seen.put(point, index) ?: continue
		return splitTouchingLoop(loop.subList(previous, index)) +
			splitTouchingLoop(loop.take(previous) + loop.drop(index))
	}
	return listOf(loop)
}
