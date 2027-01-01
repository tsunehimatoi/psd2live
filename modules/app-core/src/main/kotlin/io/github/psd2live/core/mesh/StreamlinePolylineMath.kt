/**
 * Polyline corner detection, resampling, offsetting, bounds, and spatial lookup helpers for StreamlineMesher.
 */
package io.github.psd2live.core.mesh

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun segmentIntersectionPoint(a: Point, b: Point, c: Point, d: Point): Point? {
	val rX = b.x - a.x; val rY = b.y - a.y
	val sX = d.x - c.x; val sY = d.y - c.y
	val denom = rX * sY - rY * sX
	if (abs(denom) <= 1e-9) return null
	val t = ((c.x - a.x) * sY - (c.y - a.y) * sX) / denom
	if (t <= 1e-4 || t >= 1.0 - 1e-4) return null
	return Point(a.x + t * rX, a.y + t * rY)
}

internal fun smoothResampledMedialChain(
	pts: List<Point>,
	closed: Boolean,
	pinStart: Boolean,
	pinEnd: Boolean,
	field: UnifiedField,
	domain: List<List<Point>>,
	iterations: Int,
): List<Point> {
	if (pts.size < 3 || iterations <= 0) return pts
	var cur = pts.toMutableList()
	repeat(iterations) {
		val next = cur.toMutableList()
		val n = cur.size
		for (i in 0 until n) {
			if (!closed && ((i == 0 && (pinStart || true)) || (i == n - 1 && (pinEnd || true)))) continue
			val prev = cur[(i - 1 + n) % n]
			val p = cur[i]
			val nxt = cur[(i + 1) % n]
			val cand = snap(Point(0.25 * prev.x + 0.5 * p.x + 0.25 * nxt.x, 0.25 * prev.y + 0.5 * p.y + 0.25 * nxt.y))
			val oldD = field.sampleDist(p.x, p.y)
			if (inDomain(cand, domain) && field.sampleDist(cand.x, cand.y) >= oldD * 0.65) {
				next[i] = cand
			}
		}
		cur = next
	}
	return cur
}

/**
 * Detects sharp corners on a closed or open polyline using a chord window + non-maximum suppression,
 * matching the outer contour's corner preservation so interior material seams (pockets, collars, L-seams)
 * keep crisp vertices right on their corners instead of cutting across them.
 */
internal fun detectPolylineCorners(
	pts: List<Point>,
	closed: Boolean,
	chordWindow: Double,
	minCornerGap: Double,
	minTurnDeg: Double = 42.0,
): List<Int> {
	val n = pts.size
	if (n < 4) return emptyList()
	val segCount = if (closed) n else n - 1
	val cumArc = DoubleArray(segCount + 1)
	for (i in 0 until segCount) cumArc[i + 1] = cumArc[i] + distance(pts[i], pts[(i + 1) % n])
	val totalLen = cumArc[segCount]
	if (totalLen < chordWindow * 1.5) return emptyList()

	val cosLimit = cos(Math.toRadians(minTurnDeg))
	val raw = ArrayList<Pair<Int, Double>>()
	val startI = if (closed) 0 else 1
	val endI = if (closed) n - 1 else n - 2
	for (i in startI..endI) {
		val curr = pts[i]
		var prevIdx = i
		var accBack = 0.0
		while (accBack < chordWindow) {
			val nxt = if (closed) (prevIdx - 1 + n) % n else prevIdx - 1
			if (!closed && nxt < 0) break
			if (nxt == i) break
			accBack += distance(pts[nxt], pts[prevIdx])
			prevIdx = nxt
		}
		var nextIdx = i
		var accFwd = 0.0
		while (accFwd < chordWindow) {
			val nxt = if (closed) (nextIdx + 1) % n else nextIdx + 1
			if (!closed && nxt >= n) break
			if (nxt == i) break
			accFwd += distance(pts[nextIdx], pts[nxt])
			nextIdx = nxt
		}
		if (accBack < chordWindow * 0.45 || accFwd < chordWindow * 0.45) continue
		val prev = pts[prevIdx]; val next = pts[nextIdx]
		val ax = curr.x - prev.x; val ay = curr.y - prev.y
		val bx = next.x - curr.x; val by = next.y - curr.y
		val la = hypot(ax, ay); val lb = hypot(bx, by)
		if (la > 1e-6 && lb > 1e-6) {
			val dot = (ax * bx + ay * by) / (la * lb)
			if (dot < cosLimit) raw += i to dot
		}
	}
	if (raw.isEmpty()) return emptyList()
	val picked = ArrayList<Int>()
	for ((idx, _) in raw.sortedBy { it.second }) {
		if (!closed && (cumArc[idx] < minCornerGap * 0.7 || totalLen - cumArc[idx] < minCornerGap * 0.7)) continue
		val tooClose = picked.any { p ->
			val dArc = abs(cumArc[idx] - cumArc[p])
			val distArc = if (closed) min(dArc, totalLen - dArc) else dArc
			distArc < minCornerGap
		}
		if (!tooClose) picked += idx
	}
	picked.sort()
	return picked
}

/** Smooths spans between sharp corners while keeping detected corners pinned in place. */
internal fun smoothPolylinePreservingCorners(
	pts: List<Point>,
	iterations: Int,
	closed: Boolean,
	chordWindow: Double,
	minCornerGap: Double,
): List<Point> {
	if (pts.size <= 3) return pts
	val pinned = detectPolylineCorners(pts, closed, chordWindow, minCornerGap, minTurnDeg = 42.0).toHashSet()
	if (pinned.isEmpty()) return smoothPolyline(pts, iterations, closed)
	var cur = pts
	repeat(iterations) {
		val n = cur.size
		cur = List(n) { i ->
			if ((!closed && (i == 0 || i == n - 1)) || i in pinned) cur[i]
			else {
				val p = cur[(i - 1 + n) % n]; val c = cur[i]; val q = cur[(i + 1) % n]
				Point(0.25 * p.x + 0.5 * c.x + 0.25 * q.x, 0.25 * p.y + 0.5 * c.y + 0.25 * q.y)
			}
		}
	}
	return cur
}

/**
 * Resamples a material-crease or skeleton polyline while strictly preserving sharp corners (e.g. 90-degree
 * pocket corners, collar V-tips) and subdividing curved spans whose chord sag exceeds tolerance.
 */
internal fun resampleStructurePolyline(
	pts: List<Point>,
	step: Double,
	closed: Boolean,
	unit: Double,
	minTurnDeg: Double = 40.0,
): List<Point> {
	if (closed) {
		if (pts.size < 3) return pts.map(::snap)
	} else {
		if (pts.size < 2) return pts.map(::snap)
	}
	val chordWindow = max(2.6 * unit, step * 0.28)
	val minCornerGap = max(2.4 * unit, step * 0.30)
	val corners = detectPolylineCorners(pts, closed, chordWindow, minCornerGap, minTurnDeg = minTurnDeg)
	val sagTol = max(1.2 * unit, step * 0.065)
	val minEmit = max(2.0 * unit, step * 0.26)

	val anchors: List<Int> = if (closed) {
		if (corners.isEmpty()) listOf(0) else corners
	} else {
		buildList {
			add(0)
			corners.forEach { if (it in 1 until pts.lastIndex) add(it) }
			add(pts.lastIndex)
		}
	}

	val out = ArrayList<Point>()
	fun emitSpan(chain: List<Point>, startArc: Double, endArc: Double, depth: Int) {
		val a = snap(pointAtArcLength(chain, startArc))
		val b = snap(pointAtArcLength(chain, endArc))
		if (depth < 2 && endArc - startArc > minEmit * 1.8) {
			val midArc = 0.5 * (startArc + endArc)
			val mp = pointAtArcLength(chain, midArc)
			if (sqrt(distanceSquaredToSegment(mp, a, b)) > sagTol) {
				emitSpan(chain, startArc, midArc, depth + 1)
				emitSpan(chain, midArc, endArc, depth + 1)
				return
			}
		}
		if (out.isEmpty() || distance(out.last(), a) > minEmit) out += a
	}

	val spanCount = if (closed) anchors.size else anchors.size - 1
	for (k in 0 until spanCount) {
		val start = anchors[k]
		val end = anchors[(k + 1) % anchors.size]
		val chain = ArrayList<Point>()
		var idx = start
		chain += pts[idx]
		if (closed) {
			do {
				idx = (idx + 1) % pts.size
				chain += pts[idx]
			} while (idx != end)
		} else {
			while (idx < end) {
				idx++
				chain += pts[idx]
			}
		}
		// Always pin the exact anchor corner itself (never dropped by minEmit unless virtually identical).
		val anchorPt = snap(chain.first())
		if (out.isEmpty() || distance(out.last(), anchorPt) > 0.5 * unit) out += anchorPt
		val len = polylineLength(chain, closed = false)
		val segs = max(1, (len / step).roundToInt())
		for (s in 0 until segs) {
			val s0 = len * s / segs
			val s1 = len * (s + 1) / segs
			if (s == 0) {
				// Anchor already emitted; only check sag on first segment.
				if (s1 - s0 > minEmit * 1.8) {
					val a = anchorPt
					val b = snap(pointAtArcLength(chain, s1))
					val mid = pointAtArcLength(chain, 0.5 * (s0 + s1))
					if (sqrt(distanceSquaredToSegment(mid, a, b)) > sagTol) {
						val mp = snap(mid)
						if (distance(out.last(), mp) > minEmit) out += mp
					}
				}
			} else {
				emitSpan(chain, s0, s1, depth = 0)
			}
		}
	}
	if (!closed) {
		val lastPt = snap(pts.last())
		if (out.isEmpty() || distance(out.last(), lastPt) > 0.5 * unit) out += lastPt
	} else if (out.size >= 3 && distance(out.first(), out.last()) < 0.5 * unit) {
		out.removeAt(out.lastIndex)
	}
	return out
}

internal fun smoothPolyline(pts: List<Point>, iterations: Int, closed: Boolean): List<Point> {
	if (pts.size <= 2) return pts
	var cur = pts
	repeat(iterations) {
		val n = cur.size
		cur = List(n) { i ->
			if (!closed && (i == 0 || i == n - 1)) cur[i]
			else {
				val p = cur[(i - 1 + n) % n]; val c = cur[i]; val q = cur[(i + 1) % n]
				Point(0.25 * p.x + 0.5 * c.x + 0.25 * q.x, 0.25 * p.y + 0.5 * c.y + 0.25 * q.y)
			}
		}
	}
	return cur
}

internal fun resampleLoopClean(
	loop: List<Point>,
	step: Double,
	sharpAngleDeg: Double,
	unit: Double,
	isOuter: Boolean = true,
	outwardMargin: Double = 0.0,
): List<Point> {
	if (loop.size < 4) return loop.map(::snap)
	val n = loop.size
	val cumArc = DoubleArray(n + 1)
	for (i in 0 until n) cumArc[i + 1] = cumArc[i] + distance(loop[i], loop[(i + 1) % n])
	val totalPerim = cumArc[n]
	if (totalPerim < 1e-6) return loop.map(::snap)

	// Detect genuine macro corners over a chord window (prevents 1-2px staircase noise from locking hundreds of micro-vertices!),
	// capped by the loop's minor span so genuinely thin ribbons (e.g. 2px brows/lashes) keep their real corners.
	var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
	var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
	for (p in loop) {
		if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
		if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
	}
	val minorSpan = min(maxX - minX, maxY - minY)
	val spanCap = max(0.5, minorSpan * 0.45)
	val chordWindow = min(max(2.8 * unit, step * 0.24), spanCap)
	val cosFeature = cos(Math.toRadians(sharpAngleDeg.coerceIn(15.0, 120.0)))
	val rawCorners = ArrayList<Pair<Int, Double>>()
	for (i in 0 until n) {
		val curr = loop[i]
		var prevIdx = (i - 1 + n) % n
		var accBack = distance(loop[prevIdx], curr)
		while (accBack < chordWindow && prevIdx != i) {
			val nxt = (prevIdx - 1 + n) % n
			if (nxt == i) break
			accBack += distance(loop[nxt], loop[prevIdx])
			prevIdx = nxt
		}
		var nextIdx = (i + 1) % n
		var accFwd = distance(curr, loop[nextIdx])
		while (accFwd < chordWindow && nextIdx != i) {
			val nxt = (nextIdx + 1) % n
			if (nxt == i) break
			accFwd += distance(loop[nextIdx], loop[nxt])
			nextIdx = nxt
		}
		val prev = loop[prevIdx]; val next = loop[nextIdx]
		val ax = curr.x - prev.x; val ay = curr.y - prev.y
		val bx = next.x - curr.x; val by = next.y - curr.y
		val la = hypot(ax, ay); val lb = hypot(bx, by)
		if (la > 1e-6 && lb > 1e-6) {
			val dot = (ax * bx + ay * by) / (la * lb)
			if (dot < cosFeature) rawCorners += i to dot
		}
	}
	// Non-maximum suppression on corners within chordWindow so each real hair tip / valley gets ONE crisp anchor.
	val corners = ArrayList<Int>()
	if (rawCorners.isNotEmpty()) {
		val sortedBySharp = rawCorners.sortedBy { it.second }
		val minCornerGap = min(max(2.6 * unit, step * 0.30), spanCap)
		val picked = ArrayList<Int>()
		for ((idx, _) in sortedBySharp) {
			val tooClose = picked.any { p ->
				val dArc = abs(cumArc[idx] - cumArc[p])
				min(dArc, totalPerim - dArc) < minCornerGap
			}
			if (!tooClose) picked += idx
		}
		picked.sort()
		corners.addAll(picked)
	}
	val anchors = if (corners.isEmpty()) listOf(0) else corners
	val areaSign = if (signedAreaTwice(loop) >= 0.0) 1.0 else -1.0
	// Outward tolerance scaled to outerMargin + local step so genuine tips never clip while curves stay clean and even.
	val outwardClipTol = max(1.1 * unit, min(step * 0.085, max(outwardMargin * 0.90, 1.5 * unit)))
	val sagTol = max(1.4 * unit, step * 0.075)
	val minEmitEdge = min(max(2.2 * unit, step * 0.28), spanCap)
	val out = ArrayList<Point>()
	fun emitSafeSpan(chain: List<Point>, startArc: Double, endArc: Double, depth: Int) {
		val a = snap(pointAtArcLength(chain, startArc))
		val b = snap(pointAtArcLength(chain, endArc))
		if (depth < 3 && endArc - startArc > minEmitEdge * 1.45) {
			val nrm = edgeNormal(a, b, areaSign) // points inward for outer loop
			val outDir = if (isOuter) -1.0 else 1.0
			var acc = 0.0
			var worstArc = -1.0
			var worstOut = outwardClipTol
			for (i in 0 until chain.size - 1) {
				val p0 = chain[i]; val p1 = chain[i + 1]
				val segLen = distance(p0, p1)
				val vArc = acc
				if (vArc > startArc + minEmitEdge * 0.5 && vArc < endArc - minEmitEdge * 0.5) {
					val signedOut = ((p0.x - a.x) * nrm.x + (p0.y - a.y) * nrm.y) * outDir
					if (signedOut > worstOut) {
						worstOut = signedOut
						worstArc = vArc
					}
				}
				acc += segLen
			}
			if (worstArc > startArc && worstArc < endArc) {
				emitSafeSpan(chain, startArc, worstArc, depth + 1)
				emitSafeSpan(chain, worstArc, endArc, depth + 1)
				return
			}
		}
		if (out.isEmpty() || distance(out.last(), a) > minEmitEdge) out += a
		val midArc = pointAtArcLength(chain, 0.5 * (startArc + endArc))
		if (endArc - startArc > minEmitEdge * 1.8 && sqrt(distanceSquaredToSegment(midArc, a, b)) > sagTol) {
			val mp = snap(midArc)
			if (distance(out.last(), mp) > minEmitEdge) out += mp
		}
	}
	for (k in anchors.indices) {
		val start = anchors[k]; val end = anchors[(k + 1) % anchors.size]
		val chain = ArrayList<Point>()
		var idx = start; chain += loop[idx]
		do { idx = (idx + 1) % loop.size; chain += loop[idx] } while (idx != end)
		val len = polylineLength(chain, closed = false)
		val segs = max(1, (len / step).roundToInt())
		for (s in 0 until segs) {
			emitSafeSpan(chain, len * s / segs, len * (s + 1) / segs, depth = 0)
		}
	}
	if (out.size >= 3 && distance(out.first(), out.last()) < minEmitEdge) out.removeAt(out.lastIndex)
	return if (out.size >= 3 && !hasSelfIntersection(out) && abs(signedAreaTwice(out)) > 1e-4) out else subdivideEdges(loop, step * 1.35)
}

internal fun pointAtArcLength(chain: List<Point>, target: Double): Point {
	var acc = 0.0
	for (i in 0 until chain.size - 1) {
		val a = chain[i]; val b = chain[i + 1]
		val d = distance(a, b)
		if (d < 1e-9) continue
		if (acc + d >= target || i == chain.size - 2) {
			val t = ((target - acc) / d).coerceIn(0.0, 1.0)
			return Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
		}
		acc += d
	}
	return chain.last()
}

internal fun distanceToDomain(p: Point, domain: List<List<Point>>): Double {
	var best2 = Double.POSITIVE_INFINITY
	for (lp in domain) { val d2 = distanceSquaredToLoop(p, lp); if (d2 < best2) best2 = d2 }
	return sqrt(best2)
}

internal fun segmentCrossesDomain(a: Point, b: Point, domain: List<List<Point>>): Boolean {
	val mid = Point(0.5 * (a.x + b.x), 0.5 * (a.y + b.y))
	if (!inDomain(mid, domain)) return true
	for (lp in domain) for (i in lp.indices) {
		if (segmentsProperlyIntersect(a, b, lp[i], lp[(i + 1) % lp.size])) return true
	}
	return false
}

internal fun principalAxisAngle(loop: List<Point>): Double {
	var cx = 0.0; var cy = 0.0
	for (p in loop) { cx += p.x; cy += p.y }
	cx /= loop.size; cy /= loop.size
	var sxx = 0.0; var sxy = 0.0; var syy = 0.0
	for (p in loop) {
		val dx = p.x - cx; val dy = p.y - cy
		sxx += dx * dx; sxy += dx * dy; syy += dy * dy
	}
	return 0.5 * atan2(2.0 * sxy, sxx - syy)
}

internal fun findNearestExcluding(points: List<Point>, p: Point, maxDist2: Double, startIdx: Int = 0, excludeIdx: Int = -1): Int {
	var best = -1; var best2 = maxDist2
	for (i in startIdx until points.size) {
		if (i == excludeIdx) continue
		val dx = points[i].x - p.x; val dy = points[i].y - p.y
		val d2 = dx * dx + dy * dy
		if (d2 < best2) { best2 = d2; best = i }
	}
	return best
}

internal fun findNearest(points: List<Point>, p: Point, maxDist2: Double, startIdx: Int = 0): Int {
	var best = -1; var best2 = maxDist2
	for (i in startIdx until points.size) {
		val dx = points[i].x - p.x; val dy = points[i].y - p.y
		val d2 = dx * dx + dy * dy
		if (d2 < best2) { best2 = d2; best = i }
	}
	return best
}

internal data class StreamlineBounds(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double) {
	val w: Double get() = maxX - minX
	val h: Double get() = maxY - minY
}

internal fun loopBounds(loop: List<Point>): StreamlineBounds {
	var minX = Double.POSITIVE_INFINITY; var minY = Double.POSITIVE_INFINITY
	var maxX = Double.NEGATIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
	for (p in loop) {
		if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
		if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
	}
	return StreamlineBounds(minX, minY, maxX, maxY)
}

internal fun subdivideEdges(loop: List<Point>, maxEdge: Double): List<Point> {
	if (loop.size < 3 || maxEdge <= 0.0) return loop.map(::snap)
	val out = ArrayList<Point>(loop.size)
	for (i in loop.indices) {
		val a = loop[i]; val b = loop[(i + 1) % loop.size]
		out += snap(a)
		val d = distance(a, b)
		if (d > maxEdge) {
			val parts = ceil(d / maxEdge).toInt()
			for (k in 1 until parts) {
				val t = k.toDouble() / parts
				out += snap(Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
			}
		}
	}
	return out
}

internal fun resampleInterleavedPreservingCorners(loop: List<Point>, spacing: Double, sharpAngleDeg: Double): List<Point> {
	val clean = resampleLoopClean(loop, spacing, sharpAngleDeg, 1.0)
	val out = ArrayList<Point>(clean.size * 2)
	for (i in clean.indices) {
		val a = clean[i]; val b = clean[(i + 1) % clean.size]
		out += a
		out += snap(Point(0.5 * (a.x + b.x), 0.5 * (a.y + b.y)))
	}
	return out
}

internal fun offsetLoop(loop: List<Point>, distance: Double, barriers: List<List<Point>>): List<Point> {
	val n = loop.size
	if (n < 3) return loop
	val areaSign = if (signedAreaTwice(loop) >= 0.0) 1.0 else -1.0
	val out = ArrayList<Point>(n)
	for (i in 0 until n) {
		val prev = loop[(i - 1 + n) % n]; val curr = loop[i]; val next = loop[(i + 1) % n]
		val n1 = edgeNormal(prev, curr, areaSign); val n2 = edgeNormal(curr, next, areaSign)
		var bx = n1.x + n2.x; var by = n1.y + n2.y
		val blen = hypot(bx, by)
		val miter = if (blen > 1e-6) {
			bx /= blen; by /= blen
			min(2.0, 1.0 / (bx * n1.x + by * n1.y).coerceAtLeast(0.45))
		} else { bx = n1.x; by = n1.y; 1.0 }
		out += snap(Point(curr.x + bx * distance * miter, curr.y + by * distance * miter))
	}
	return if (!hasSelfIntersection(out) && abs(signedAreaTwice(out)) > 1e-4) out else loop
}

internal fun edgeNormal(a: Point, b: Point, areaSign: Double): Point {
	val dx = b.x - a.x; val dy = b.y - a.y
	val len = hypot(dx, dy).coerceAtLeast(1e-9)
	return Point(-dy / len * areaSign, dx / len * areaSign)
}

internal fun findNearestInRange(points: List<Point>, target: Point, maxDist2: Double, startIdx: Int, endIdx: Int): Int {
	var best = -1
	var bestD2 = maxDist2
	val hi = min(endIdx, points.size)
	for (i in startIdx until hi) {
		val d2 = distanceSquared(points[i], target)
		if (d2 < bestD2) { bestD2 = d2; best = i }
	}
	return best
}
