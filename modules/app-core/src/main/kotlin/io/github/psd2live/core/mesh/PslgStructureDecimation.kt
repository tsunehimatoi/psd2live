/** Global zero-clipping outer loop decimation, Kneedle elbow selection, and shared PSLG geometry guards. */
package io.github.psd2live.core.mesh

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val PSLG_CROSS_EPS = 1e-10

private class OuterNode(
	val loopId: Int,
	var pt: Point,
	var prev: Int,
	var next: Int,
	var pinned: Boolean,
	var alive: Boolean = true,
	var version: Int = 0,
)

private enum class OuterOpType { CONCAVE_SKIP, CONVEX_MERGE }

private class OuterHeapItem(
	val cost: Double,
	val type: OuterOpType,
	val curr: Int,
	val next: Int,
	val vStar: Point?,
	val verA: Int,
	val verB: Int,
	val sequence: Int,
)

private class OuterAppliedOp(val type: OuterOpType, val curr: Int, val next: Int, val vStar: Point?)
internal class PslgHistoryEntry(val alive: Int, val error: Double, val ops: Int)

internal fun cellKey(cx: Int, cy: Int): Long = (cx.toLong() shl 32) or (cy.toLong() and 0xffffffffL)

/**
 * Global outer-budget decimation across all outer islands and inner lakes simultaneously
 * (Spec Sections 5.1 & 5.3) with O(1)-amortized spatial grid collision guards.
 */
internal fun decimateOuterLoopsGlobalImpl(
	loops: List<PslgLoopGeometry>,
	pinnedPerLoop: List<BooleanArray>,
	fgArea: Double,
	gamma: Double,
	errorCap: Double,
	fixedLoops: List<List<Point>>,
	reefPoints: List<Point>,
	exactMode: Boolean = false,
	exactTolerance: Double = 1.0,
): List<PslgLoopGeometry> {
	if (loops.isEmpty()) return emptyList()
	val totalNodes = loops.sumOf { it.points.size }
	if (totalNodes <= 3) return loops

	val nodes = ArrayList<OuterNode>(totalNodes)
	val loopStarts = IntArray(loops.size)
	val loopSizes = IntArray(loops.size)
	val loopAlive = IntArray(loops.size)
	for ((loopId, loop) in loops.withIndex()) {
		val pts = loop.points
		val m = pts.size
		val base = nodes.size
		loopStarts[loopId] = base
		loopSizes[loopId] = m
		loopAlive[loopId] = m
		val pinArr = pinnedPerLoop.getOrNull(loopId)
		for (i in 0 until m) {
			nodes += OuterNode(
				loopId = loopId,
				pt = pts[i],
				prev = base + (i + m - 1) % m,
				next = base + (i + 1) % m,
				pinned = pinArr?.getOrElse(i) { false } ?: false,
			)
		}
	}

	val denominator = fgArea.coerceAtLeast(1e-9)
	val lengthScale = sqrt(denominator)
	val cellSize = max(4.0, 0.04 * lengthScale)
	val invCell = 1.0 / cellSize

	fun cx(x: Double) = floor(x * invCell).toInt()
	fun cy(y: Double) = floor(y * invCell).toInt()

	val vertCells = HashMap<Long, ArrayList<Int>>()
	val edgeCells = HashMap<Long, ArrayList<Long>>()
	val fixedEdgeCells = HashMap<Long, ArrayList<Int>>()
	val fixedVertCells = HashMap<Long, ArrayList<Point>>()
	val reefCells = HashMap<Long, ArrayList<Point>>()
	val fixedSegments = ArrayList<Pair<Point, Point>>()

	fun indexVertex(id: Int) {
		val p = nodes[id].pt
		vertCells.getOrPut(cellKey(cx(p.x), cy(p.y))) { ArrayList(4) } += id
	}
	fun indexEdge(u: Int, v: Int) {
		val a = nodes[u].pt; val b = nodes[v].pt
		val rec = (u.toLong() shl 32) or (v.toLong() and 0xffffffffL)
		val x0 = cx(min(a.x, b.x)); val x1 = cx(max(a.x, b.x))
		val y0 = cy(min(a.y, b.y)); val y1 = cy(max(a.y, b.y))
		for (y in y0..y1) for (x in x0..x1) edgeCells.getOrPut(cellKey(x, y)) { ArrayList(4) } += rec
	}
	for (i in nodes.indices) {
		indexVertex(i)
		indexEdge(i, nodes[i].next)
	}
	for (fl in fixedLoops) {
		for (i in fl.indices) {
			val a = fl[i]; val b = fl[(i + 1) % fl.size]
			fixedVertCells.getOrPut(cellKey(cx(a.x), cy(a.y))) { ArrayList(4) } += a
			val segId = fixedSegments.size
			fixedSegments += a to b
			val x0 = cx(min(a.x, b.x)); val x1 = cx(max(a.x, b.x))
			val y0 = cy(min(a.y, b.y)); val y1 = cy(max(a.y, b.y))
			for (y in y0..y1) for (x in x0..x1) fixedEdgeCells.getOrPut(cellKey(x, y)) { ArrayList(4) } += segId
		}
	}
	for (r in reefPoints) {
		reefCells.getOrPut(cellKey(cx(r.x), cy(r.y))) { ArrayList(2) } += r
	}

	fun triangleBlocked(a: Point, b: Point, c: Point, loopId: Int, ex0: Int, ex1: Int, ex2: Int, ex3: Int): Boolean {
		val x0 = cx(min(a.x, min(b.x, c.x))); val x1 = cx(max(a.x, max(b.x, c.x)))
		val y0 = cy(min(a.y, min(b.y, c.y))); val y1 = cy(max(a.y, max(b.y, c.y)))
		for (y in y0..y1) for (x in x0..x1) {
			val key = cellKey(x, y)
			vertCells[key]?.let { list ->
				for (id in list) {
					if (id == ex0 || id == ex1 || id == ex2 || id == ex3) continue
					val nd = nodes[id]
					if (!nd.alive) continue
					if (nd.loopId == loopId) {
						if (pointInTri(nd.pt, a, b, c)) return true
					} else {
						if (pointInTriStrict(nd.pt, a, b, c)) return true
					}
				}
			}
			fixedVertCells[key]?.let { list ->
				for (q in list) if (pointInTriStrict(q, a, b, c)) return true
			}
			reefCells[key]?.let { list ->
				for (r in list) if (pointInTriStrict(r, a, b, c)) return true
			}
		}
		return false
	}

	fun segmentBlocked(
		a: Point, b: Point,
		skipU0: Int, skipV0: Int,
		skipU1: Int, skipV1: Int,
		skipU2: Int, skipV2: Int,
	): Boolean {
		val x0 = cx(min(a.x, b.x)); val x1 = cx(max(a.x, b.x))
		val y0 = cy(min(a.y, b.y)); val y1 = cy(max(a.y, b.y))
		for (y in y0..y1) for (x in x0..x1) {
			val key = cellKey(x, y)
			fixedEdgeCells[key]?.let { list ->
				for (sid in list) {
					val seg = fixedSegments[sid]
					if (exactMode) {
						if (segmentsProperlyIntersect(a, b, seg.first, seg.second)) return true
					} else if (segmentConflicts(a, b, seg.first, seg.second)) return true
				}
			}
			edgeCells[key]?.let { list ->
				for (rec in list) {
					val u = (rec ushr 32).toInt()
					val v = rec.toInt()
					if ((u == skipU0 && v == skipV0) || (u == skipU1 && v == skipV1) || (u == skipU2 && v == skipV2)) continue
					val nu = nodes[u]
					if (!nu.alive || nu.next != v) continue
					val nv = nodes[v]
					if (!nv.alive) continue
					if (segmentConflicts(a, b, nu.pt, nv.pt)) return true
				}
			}
		}
		return false
	}

	val heap = PriorityQueue<OuterHeapItem>(compareBy<OuterHeapItem> { it.cost }.thenBy { it.sequence })
	var sequence = 0
	val miterMaxDist = 0.15 * lengthScale

	fun evaluateAndPush(i: Int) {
		val node = nodes[i]
		if (!node.alive || loopAlive[node.loopId] <= 3) return
		val prev = nodes[node.prev].pt; val curr = node.pt; val next = nodes[node.next].pt
		val turn = cross(prev, curr, next)
		// Operator A: Concave or collinear vertex skip (0 clipping).
		if (!node.pinned && turn <= PSLG_CROSS_EPS) {
			val cost = triArea(prev, curr, next) / denominator
			heap += OuterHeapItem(cost, OuterOpType.CONCAVE_SKIP, i, -1, null, node.version, 0, sequence++)
		}
		// Operator B: Convex edge miter merge (0 clipping).
		// Block merging across sharp concave valleys (turn > ~8.5 deg concave) so jagged noise teeth
		// cannot be extrapolated into outward spikes before Operator A flattens their valleys.
		if (!node.pinned) {
			val nextIdx = node.next
			val nextNode = nodes[nextIdx]
			val next2Idx = nextNode.next
			if (next2Idx != node.prev && !nextNode.pinned) {
				val prevIdx = node.prev
				val prev2Idx = nodes[prevIdx].prev
				val next3Idx = nodes[next2Idx].next
				val p0 = nodes[prevIdx].pt; val p1 = curr; val p2 = nextNode.pt; val p3 = nodes[next2Idx].pt
				val turnNext = cross(p1, p2, p3)
				if (turn > PSLG_CROSS_EPS && turnNext > PSLG_CROSS_EPS &&
					!isSharpConcave(nodes[prev2Idx].pt, p0, p1) &&
					!isSharpConcave(p2, p3, nodes[next3Idx].pt)
				) {
					miterIntersection(p0, p1, p2, p3, miterMaxDist)?.let { vStar ->
						val c = triArea(p1, vStar, p2) / denominator
						if (c.isFinite()) {
							heap += OuterHeapItem(c, OuterOpType.CONVEX_MERGE, i, nextIdx, vStar, node.version, nextNode.version, sequence++)
						}
					}
				}
			}
		}
	}

	for (i in nodes.indices) evaluateAndPush(i)

	var aliveCount = nodes.size
	var cumError = 0.0
	val ops = ArrayList<OuterAppliedOp>()
	val history = ArrayList<PslgHistoryEntry>()
	history += PslgHistoryEntry(aliveCount, 0.0, 0)

	val totalPerimeter = loops.sumOf { polylineLength(it.points, true) }
	val nRef = max(loops.size * 4, (totalPerimeter / (0.030 * lengthScale)).roundToInt())
	val effectiveGamma = gamma.coerceAtLeast(0.2)
	val eCap = errorCap / effectiveGamma
	var startErrorOffset = if (aliveCount <= nRef) 0.0 else -1.0
	val tol2 = exactTolerance * exactTolerance

	while (heap.isNotEmpty()) {
		val item = heap.remove()
		if (!exactMode && startErrorOffset >= 0.0 && (cumError - startErrorOffset) > eCap * 1.05 && history.size >= 3) break
		if (item.type == OuterOpType.CONCAVE_SKIP) {
			val curr = item.curr
			val node = nodes[curr]
			if (!node.alive || node.version != item.verA || loopAlive[node.loopId] <= 3) continue
			val prev = node.prev; val next = node.next
			val a = nodes[prev].pt; val b = node.pt; val c = nodes[next].pt
			val turn = cross(a, b, c)
			if (turn > PSLG_CROSS_EPS) continue
			if (exactMode && distanceSquaredToSegment(b, a, c) > tol2) continue
			if (abs(turn) > 1e-9 && triangleBlocked(a, b, c, node.loopId, prev, curr, next, -1)) continue
			if (segmentBlocked(a, c, prev, curr, curr, next, -1, -1)) continue

			node.alive = false
			nodes[prev].next = next
			nodes[next].prev = prev
			nodes[prev].version++
			nodes[next].version++
			indexEdge(prev, next)
			loopAlive[node.loopId]--
			aliveCount--
			cumError += item.cost
			if (startErrorOffset < 0.0 && aliveCount <= nRef) startErrorOffset = cumError
			ops += OuterAppliedOp(OuterOpType.CONCAVE_SKIP, curr, -1, null)
			history += PslgHistoryEntry(aliveCount, cumError, ops.size)
			val prev2 = nodes[prev].prev
			evaluateAndPush(nodes[prev2].prev); evaluateAndPush(prev2); evaluateAndPush(prev); evaluateAndPush(next)
		} else {
			val curr = item.curr; val next = item.next
			val currNode = nodes[curr]; val nextNode = nodes[next]
			if (!currNode.alive || !nextNode.alive || currNode.next != next ||
				currNode.version != item.verA || nextNode.version != item.verB ||
				loopAlive[currNode.loopId] <= 3) continue
			val prev = currNode.prev; val next2 = nextNode.next
			if (prev == next2) continue
			val vStar = item.vStar ?: continue
			val a = currNode.pt; val b = nextNode.pt
			if (exactMode) {
				if (distanceSquaredToSegment(vStar, a, b) > tol2) continue
				if (distanceSquaredToSegment(a, nodes[prev].pt, vStar) > tol2) continue
				if (distanceSquaredToSegment(b, vStar, nodes[next2].pt) > tol2) continue
			}
			if (triangleBlocked(a, vStar, b, currNode.loopId, curr, next, prev, next2)) continue
			if (segmentBlocked(nodes[prev].pt, vStar, prev, curr, curr, next, next, next2)) continue
			if (segmentBlocked(vStar, nodes[next2].pt, prev, curr, curr, next, next, next2)) continue

			currNode.pt = vStar
			nextNode.alive = false
			currNode.next = next2
			nodes[next2].prev = curr
			currNode.version++
			nodes[prev].version++
			nodes[next2].version++
			indexVertex(curr)
			indexEdge(prev, curr)
			indexEdge(curr, next2)
			loopAlive[currNode.loopId]--
			aliveCount--
			cumError += item.cost
			if (startErrorOffset < 0.0 && aliveCount <= nRef) startErrorOffset = cumError
			ops += OuterAppliedOp(OuterOpType.CONVEX_MERGE, curr, next, vStar)
			history += PslgHistoryEntry(aliveCount, cumError, ops.size)
			val prev2 = nodes[prev].prev
			evaluateAndPush(nodes[prev2].prev); evaluateAndPush(prev2); evaluateAndPush(prev); evaluateAndPush(curr); evaluateAndPush(next2)
		}
	}

	val chosenOps = if (exactMode) {
		history.last().ops
	} else {
		selectKneedleOps(history, nRef, eCap, gamma, normalizeToCap = true)
	}

	// Replay chosenOps on fresh nodes.
	val finalNodes = ArrayList<OuterNode>(totalNodes)
	for ((loopId, loop) in loops.withIndex()) {
		val pts = loop.points
		val m = pts.size
		val base = finalNodes.size
		for (i in 0 until m) {
			finalNodes += OuterNode(loopId, pts[i], base + (i + m - 1) % m, base + (i + 1) % m, false)
		}
	}
	for (i in 0 until chosenOps) {
		val op = ops[i]
		if (op.type == OuterOpType.CONCAVE_SKIP) {
			val node = finalNodes[op.curr]
			if (!node.alive) continue
			node.alive = false
			finalNodes[node.prev].next = node.next
			finalNodes[node.next].prev = node.prev
		} else {
			val currNode = finalNodes[op.curr]; val nextNode = finalNodes[op.next]
			if (!currNode.alive || !nextNode.alive) continue
			currNode.pt = op.vStar ?: currNode.pt
			nextNode.alive = false
			currNode.next = nextNode.next
			finalNodes[nextNode.next].prev = op.curr
		}
	}

	val out = ArrayList<PslgLoopGeometry>(loops.size)
	for ((loopId, loop) in loops.withIndex()) {
		val base = loopStarts[loopId]
		val m = loopSizes[loopId]
		var start = base
		while (start < base + m && !finalNodes[start].alive) start++
		if (start >= base + m) continue
		val pts = ArrayList<Point>()
		var cur = start
		do {
			pts += snap(finalNodes[cur].pt)
			cur = finalNodes[cur].next
		} while (cur != start && pts.size <= m)
		if (pts.size >= 3) out += PslgLoopGeometry(loop.kind, loop.island, pts)
	}
	if (exactMode) return out
	return flattenNearStraightEdges(out, fixedLoops, reefPoints, lengthScale)
}

/**
 * Zero-clipping near-collinear cleanup pass (Axiom 3: pure-line degeneration):
 * Collapses residual < 3.5 deg bends on straight edges using only outward-preserving
 * Operators A & B so noisy straight edges degenerate cleanly to their 2 corner endpoints
 * without touching real curves (whose turns are >= 6-10 deg) or clipping foreground pixels.
 */
private fun flattenNearStraightEdges(
	loops: List<PslgLoopGeometry>,
	fixedLoops: List<List<Point>>,
	reefPoints: List<Point>,
	lengthScale: Double,
): List<PslgLoopGeometry> {
	val cosFlat = cos(Math.toRadians(3.5))
	val maxSagitta = 0.010 * lengthScale
	val working = loops.map { it.points.toMutableList() }

	fun safeTriangle(a: Point, b: Point, c: Point, loopIdx: Int, ex0: Int, ex1: Int, ex2: Int, ex3: Int): Boolean {
		for (li in working.indices) {
			val pts = working[li]
			for (i in pts.indices) {
				if (li == loopIdx && (i == ex0 || i == ex1 || i == ex2 || i == ex3)) continue
				if (li == loopIdx) {
					if (pointInTri(pts[i], a, b, c)) return false
				} else {
					if (pointInTriStrict(pts[i], a, b, c)) return false
				}
			}
		}
		for (fl in fixedLoops) for (q in fl) if (pointInTriStrict(q, a, b, c)) return false
		for (r in reefPoints) if (pointInTriStrict(r, a, b, c)) return false
		return true
	}

	fun safeSegment(a: Point, b: Point, loopIdx: Int, skipStart: Int, skipEnd: Int): Boolean {
		for (li in working.indices) {
			val pts = working[li]
			val m = pts.size
			for (i in 0 until m) {
				if (li == loopIdx) {
					var cur = skipStart
					var skip = false
					while (cur != skipEnd) {
						if (i == cur) { skip = true; break }
						cur = (cur + 1) % m
					}
					if (skip) continue
				}
				if (segmentConflicts(a, b, pts[i], pts[(i + 1) % m])) return false
			}
		}
		for (fl in fixedLoops) for (i in fl.indices) {
			if (segmentConflicts(a, b, fl[i], fl[(i + 1) % fl.size])) return false
		}
		return true
	}

	fun isNearlyStraight(a: Point, b: Point, c: Point): Boolean {
		val v1x = b.x - a.x; val v1y = b.y - a.y
		val v2x = c.x - b.x; val v2y = c.y - b.y
		val l1 = hypot(v1x, v1y); val l2 = hypot(v2x, v2y)
		if (l1 < 1e-12 || l2 < 1e-12) return true
		return (v1x * v2x + v1y * v2y) / (l1 * l2) >= cosFlat
	}

	var changed = true
	while (changed) {
		changed = false
		for (li in working.indices) {
			val pts = working[li]
			var i = 0
			while (i < pts.size && pts.size > 3) {
				val m = pts.size
				val prev = (i + m - 1) % m
				val next = (i + 1) % m
				val a = pts[prev]; val b = pts[i]; val c = pts[next]
				if (!isNearlyStraight(a, b, c)) { i++; continue }
				val turn = cross(a, b, c)
				if (turn <= PSLG_CROSS_EPS) {
					val sag = abs(turn) / distance(a, c).coerceAtLeast(1e-12)
					if (sag <= maxSagitta && safeTriangle(a, b, c, li, prev, i, next, -1) &&
						safeSegment(a, c, li, prev, next)
					) {
						pts.removeAt(i)
						changed = true
						continue
					}
				} else if (m > 3) {
					val next2 = (i + 2) % m
					val prev2 = (i + m - 2) % m
					val d = pts[next2]
					// Try merging (i, next) or (prev, i) via outward Operator B when i is nearly straight
					// and its neighbor is convex (slides the corner by <= maxSagitta, eliminating the last
					// tiny convex bump along a straight edge with 0 clipping).
					var merged = false
					if (cross(b, c, d) > PSLG_CROSS_EPS) {
						val vStar = miterIntersection(a, b, c, d, maxSagitta, minCosTurnSum = -0.95)
						if (vStar != null && safeTriangle(b, vStar, c, li, prev, i, next, next2) &&
							safeSegment(a, vStar, li, prev, next2) && safeSegment(vStar, d, li, prev, next2)
						) {
							pts[i] = snap(vStar)
							pts.removeAt(next)
							changed = true
							merged = true
						}
					}
					if (!merged && cross(pts[prev2], a, b) > PSLG_CROSS_EPS) {
						val vStar = miterIntersection(pts[prev2], a, b, c, maxSagitta, minCosTurnSum = -0.95)
						if (vStar != null && safeTriangle(a, vStar, b, li, prev2, prev, i, next) &&
							safeSegment(pts[prev2], vStar, li, prev2, next) && safeSegment(vStar, c, li, prev2, next)
						) {
							pts[prev] = snap(vStar)
							pts.removeAt(i)
							changed = true
							merged = true
						}
					}
					if (merged) continue
				}
				i++
			}
		}
	}
	return loops.indices.map { PslgLoopGeometry(loops[it].kind, loops[it].island, working[it]) }
}

private fun isSharpConcave(a: Point, b: Point, c: Point): Boolean {
	val cr = cross(a, b, c)
	if (cr >= 0.0) return false
	val len1 = distance(a, b); val len2 = distance(b, c)
	if (len1 < 1e-12 || len2 < 1e-12) return false
	return cr < -0.15 * len1 * len2
}

/**
 * Resolution-invariant Kneedle elbow selection (Spec Section 5.3):
 * Anchors the transition band at the dimensionless vertex count nRef and picks the elbow
 * maximizing nHat - gamma^1.5 * eHat.
 */
internal fun selectKneedleOps(
	history: List<PslgHistoryEntry>,
	nRef: Int,
	eCap: Double,
	gamma: Double,
	normalizeToCap: Boolean,
): Int {
	if (history.size <= 1) return 0
	var startIdx = 0
	while (startIdx + 1 < history.size && history[startIdx].alive > nRef) startIdx++
	val eStart = history[startIdx].error
	var endIdx = startIdx
	while (endIdx + 1 < history.size && (history[endIdx + 1].error - eStart) <= eCap + 1e-15) endIdx++

	val nStart = history[startIdx].alive.toDouble()
	val nEnd = history[endIdx].alive.toDouble()
	if (nStart - nEnd < 1.0) return history[endIdx].ops

	val actualSpan = history[endIdx].error - eStart
	val eSpan = (if (normalizeToCap) max(eCap, actualSpan) else actualSpan).coerceAtLeast(1e-12)
	val penalty = gamma.coerceAtLeast(0.2).pow(1.5)

	var bestIdx = startIdx
	var bestScore = Double.NEGATIVE_INFINITY
	for (idx in startIdx..endIdx) {
		val entry = history[idx]
		val nHat = (nStart - entry.alive) / (nStart - nEnd)
		val eHat = (entry.error - eStart) / eSpan
		val score = nHat - penalty * eHat
		if (score > bestScore) { bestScore = score; bestIdx = idx }
	}
	return history[bestIdx].ops
}

private fun miterIntersection(
	p0: Point, p1: Point, p2: Point, p3: Point,
	maxDist: Double,
	minCosTurnSum: Double = 0.0,
): Point? {
	val d1x = p1.x - p0.x; val d1y = p1.y - p0.y
	val d2x = p2.x - p3.x; val d2y = p2.y - p3.y
	val len1 = hypot(d1x, d1y); val len2 = hypot(d2x, d2y)
	if (len1 < 1e-12 || len2 < 1e-12) return null
	// Forbid acute spike creation: exterior turn sum between (p0->p1) and (p2->p3) must satisfy cos >= minCosTurnSum.
	// Note d2 points from p3 to p2 (opposite of outgoing p2->p3), so cos(turnSum) = -(d1·d2)/(|d1||d2|).
	val cosTurnSum = -(d1x * d2x + d1y * d2y) / (len1 * len2)
	if (cosTurnSum < minCosTurnSum) return null
	val denom = d1x * d2y - d1y * d2x
	if (abs(denom) < 1e-12) return null
	val dx = p2.x - p1.x; val dy = p2.y - p1.y
	val t = (dx * d2y - dy * d2x) / denom
	val s = (dx * d1y - dy * d1x) / denom
	if (t < -1e-9 || s < -1e-9) return null
	val point = Point(p1.x + max(0.0, t) * d1x, p1.y + max(0.0, t) * d1y)
	// Bound perpendicular protrusion above chord (p1, p2) so long near-flat edges merge freely
	// while sharp corners cannot shoot outward spikes.
	val chord = distance(p1, p2).coerceAtLeast(1e-12)
	val height = abs(cross(p1, p2, point)) / chord
	if (height > maxDist || height > chord) return null
	return point
}

private fun pointInTri(p: Point, a: Point, b: Point, c: Point): Boolean {
	val c1 = cross(a, b, p); val c2 = cross(b, c, p); val c3 = cross(c, a, p)
	val eps = 1e-7
	val hasNeg = c1 < -eps || c2 < -eps || c3 < -eps
	val hasPos = c1 > eps || c2 > eps || c3 > eps
	return !(hasNeg && hasPos)
}

private fun pointInTriStrict(p: Point, a: Point, b: Point, c: Point): Boolean {
	val c1 = cross(a, b, p); val c2 = cross(b, c, p); val c3 = cross(c, a, p)
	val eps = 1e-7
	val hasNeg = c1 < -eps || c2 < -eps || c3 < -eps
	val hasPos = c1 > eps || c2 > eps || c3 > eps
	return !(hasNeg && hasPos) && abs(c1) > eps && abs(c2) > eps && abs(c3) > eps
}

internal fun triArea(a: Point, b: Point, c: Point) = 0.5 * abs(cross(a, b, c))

internal fun segmentConflicts(a: Point, b: Point, c: Point, d: Point): Boolean {
	if ((a == c && b == d) || (a == d && b == c)) return true
	if (segmentsProperlyIntersect(a, b, c, d)) return true
	if (pointOnSegment(c, a, b) && c != a && c != b) return true
	if (pointOnSegment(d, a, b) && d != a && d != b) return true
	if (pointOnSegment(a, c, d) && a != c && a != d) return true
	if (pointOnSegment(b, c, d) && b != c && b != d) return true
	return false
}
