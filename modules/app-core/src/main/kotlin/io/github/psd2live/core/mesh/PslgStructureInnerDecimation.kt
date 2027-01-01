/** Internal line snapping, echo deduplication, validity filtering, and symmetric Kneedle decimation for PSLG. */
package io.github.psd2live.core.mesh

import java.util.PriorityQueue
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun finishInternalLines(
	candidates: List<PslgStrokeGeometry>,
	boundary: List<PslgLoopGeometry>,
	boundaryByIsland: Map<Int, List<PslgLoopGeometry>>,
	fgAreaPixels: Double,
	params: PslgParameters,
): PslgInternalLines {
	val lengthScale = sqrt(fgAreaPixels).coerceAtLeast(1e-9)
	val snapRadius = params.snapRadius * lengthScale
	val snapped = ArrayList<PslgStrokeGeometry>(candidates.size)
	for (candidate in candidates) {
		val loops = boundaryByIsland[candidate.island].orEmpty()
		val points = candidate.points.toMutableList()
		val closed = candidate.closed
		if (!closed && points.size >= 2) {
			snapEndpoint(points, fromStart = true, loops, snapRadius)?.let { target ->
				if (validSnapSegment(target, points[1], loops)) points[0] = target
			}
			snapEndpoint(points, fromStart = false, loops, snapRadius)?.let { target ->
				if (validSnapSegment(points[points.lastIndex - 1], target, loops)) points[points.lastIndex] = target
			}
		}
		val clean = if (closed) listOf(points) else splitByBoundary(points, loops)
		for (piece in clean) {
			if (piece.size < 2) continue
			if (closed && piece.size < 4) continue
			snapped += PslgStrokeGeometry(candidate.kind, candidate.island, piece, closed, candidate.energy)
		}
	}
	if (snapped.isEmpty()) return PslgInternalLines(emptyList(), emptyList())

	// Deduplicate echo ridges (e.g. double ink walls flanking an already-detected alpha groove).
	val echoRadius = 0.014 * lengthScale
	val echoRadius2 = echoRadius * echoRadius
	val prioritized = snapped.sortedWith(
		compareBy<PslgStrokeGeometry> { if (it.kind == PslgStrokeKind.AlphaGroove) 0 else 1 }
			.thenByDescending { it.energy }
			.thenBy { it.points.first().y }
			.thenBy { it.points.first().x },
	)
	val deduped = ArrayList<PslgStrokeGeometry>(prioritized.size)
	for (cand in prioritized) {
		if (cand.kind == PslgStrokeKind.ColorRidge && isParallelEcho(cand, deduped, echoRadius2)) continue
		deduped += cand
	}

	// Decimate inner lines with a shared symmetric Visvalingam-Whyatt queue and Kneedle auto budget.
	val decimated = decimateInnerLinesImpl(deduped, boundary, boundaryByIsland, params.innerFidelity, params.innerErrorCap, fgAreaPixels)

	// Final PSLG validity filter (stronger lines first).
	val ordered = decimated.sortedWith(
		compareByDescending<PslgStrokeGeometry> { it.energy }
			.thenBy { it.points.first().y }
			.thenBy { it.points.first().x },
	)
	val strokes = ArrayList<PslgStrokeGeometry>()
	val patches = ArrayList<PslgStrokeGeometry>()
	val acceptedSegments = ArrayList<Pair<Point, Point>>()
	// Cap cumulative ColorRidge length per island (<= 2.8 * sqrt(A_fg)) so ornate metallic glints
	// cannot flood a small accessory with hundreds of fragmented micro-strokes, while keeping all major folds/pleats.
	val maxColorLength = 2.8 * lengthScale
	val colorLengthByIsland = HashMap<Int, Double>()
	for (line in ordered) {
		if (!validAgainstBoundary(line, boundaryByIsland[line.island].orEmpty())) continue
		if (!validAgainstSegments(line, acceptedSegments)) continue
		if (line.kind == PslgStrokeKind.ColorRidge) {
			val len = polylineLength(line.points, line.closed)
			val cur = colorLengthByIsland[line.island] ?: 0.0
			if (cur > 0.0 && cur + len > maxColorLength) continue
			colorLengthByIsland[line.island] = cur + len
		}
		if (line.closed) patches += line else strokes += line
		val pts = line.points
		for (i in 0 until pts.size - 1) acceptedSegments += pts[i] to pts[i + 1]
		if (line.closed && pts.size > 2) acceptedSegments += pts.last() to pts.first()
	}
	return PslgInternalLines(strokes, patches)
}

private fun isParallelEcho(cand: PslgStrokeGeometry, accepted: List<PslgStrokeGeometry>, radius2: Double): Boolean {
	if (accepted.isEmpty()) return false
	val sameIsland = accepted.filter { it.island == cand.island }
	if (sameIsland.isEmpty()) return false
	val pts = cand.points
	var nearCount = 0
	for (p in pts) {
		var close = false
		for (other in sameIsland) {
			val oPts = other.points
			val segs = if (other.closed) oPts.size else oPts.size - 1
			for (i in 0 until segs) {
				if (distanceSquaredToSegment(p, oPts[i], oPts[(i + 1) % oPts.size]) <= radius2) {
					close = true; break
				}
			}
			if (close) break
		}
		if (close) nearCount++
	}
	return nearCount * 5 >= pts.size * 3
}

private fun validSnapSegment(a: Point, b: Point, loops: List<PslgLoopGeometry>): Boolean {
	if (a == b) return false
	if (crossesBoundary(a, b, loops)) return false
	val mid = Point((a.x + b.x) * 0.5, (a.y + b.y) * 0.5)
	return inDomain(mid, loops.map { it.points })
}

internal fun smoothChain(points: List<Point>, closed: Boolean, passes: Int): List<Point> {
	var current = points
	repeat(passes) {
		current = List(current.size) { i ->
			val endpoint = !closed && (i == 0 || i == current.lastIndex)
			if (endpoint) current[i] else {
				val a = current[(i - 1 + current.size) % current.size]
				val b = current[(i + 1) % current.size]
				Point(current[i].x * 0.5 + (a.x + b.x) * 0.25, current[i].y * 0.5 + (a.y + b.y) * 0.25)
			}
		}
	}
	return current
}

private fun snapEndpoint(
	points: List<Point>,
	fromStart: Boolean,
	loops: List<PslgLoopGeometry>,
	snapRadiusPx: Double,
): Point? {
	val endpoint = if (fromStart) points.first() else points.last()
	val ordered = if (fromStart) points else points.asReversed()
	val reach = (snapRadiusPx * 0.8).coerceAtLeast(1e-6)
	val tangentPoint = ordered.firstOrNull { distance(it, endpoint) >= reach } ?: ordered.last()
	var dx = endpoint.x - tangentPoint.x; var dy = endpoint.y - tangentPoint.y
	val norm = hypot(dx, dy)
	if (norm < 1e-9) return null
	dx /= norm; dy /= norm
	var best: Point? = null
	var bestScore = Double.POSITIVE_INFINITY
	val concaveReach = snapRadiusPx * 1.65
	for (loop in loops) {
		val pts = loop.points
		val m = pts.size
		for (i in 0 until m) {
			val candidate = pts[i]
			val d = distance(endpoint, candidate)
			if (d > concaveReach) continue
			val prev = pts[(i + m - 1) % m]
			val next = pts[(i + 1) % m]
			val turn = cross(prev, candidate, next)
			val isConcave = turn < 0.0
			if (!isConcave && d > snapRadiusPx) continue
			if (d > 1e-9) {
				val cone = dx * ((candidate.x - endpoint.x) / d) + dy * ((candidate.y - endpoint.y) / d)
				if (cone <= 0.5) continue
			}
			// Prefer concave notches (hair-fork valleys / braid pinches) with 2.5x affinity per Spec Section 4.3.
			val affinity = if (isConcave) 2.5 else 1.0
			val score = d / affinity
			if (score < bestScore) { bestScore = score; best = candidate }
		}
	}
	return best
}

private fun splitByBoundary(points: List<Point>, loops: List<PslgLoopGeometry>): List<List<Point>> {
	if (loops.isEmpty()) return listOf(points)
	val polyLoops = loops.map { it.points }
	val result = ArrayList<List<Point>>()
	var current = ArrayList<Point>()
	fun flush() { if (current.size >= 2) result += current; current = ArrayList() }
	for (i in 0 until points.size - 1) {
		val a = points[i]; val b = points[i + 1]
		val mid = Point((a.x + b.x) * 0.5, (a.y + b.y) * 0.5)
		val inside = inDomain(mid, polyLoops)
		val boundaryTouch = loops.any { loop -> distanceSquaredToLoop(a, loop.points) < 1e-12 || distanceSquaredToLoop(b, loop.points) < 1e-12 }
		if (inside && !crossesBoundary(a, b, loops) || (boundaryTouch && inside && !crossesBoundary(a, b, loops))) {
			if (current.isEmpty()) current += a
			if (current.last() != b) current += b
		} else flush()
	}
	flush()
	return result
}

private fun crossesBoundary(a: Point, b: Point, loops: List<PslgLoopGeometry>): Boolean {
	for (loop in loops) {
		val pts = loop.points
		for (i in pts.indices) {
			val c = pts[i]; val d = pts[(i + 1) % pts.size]
			if (a == c || a == d || b == c || b == d) continue
			if (segmentsProperlyIntersect(a, b, c, d)) return true
		}
	}
	return false
}

internal fun clipToDomain(points: List<Point>, closed: Boolean, loops: List<PslgLoopGeometry>): List<Pair<List<Point>, Boolean>> {
	if (loops.isEmpty()) return listOf(points to closed)
	val polygonLoops = loops.map { it.points }
	if (closed) {
		if (points.all { inDomain(it, polygonLoops) } &&
			points.indices.none { i ->
				val a = points[i]; val b = points[(i + 1) % points.size]
				!inDomain(Point((a.x + b.x) * 0.5, (a.y + b.y) * 0.5), polygonLoops)
			}) return listOf(points to true)
	}
	val result = ArrayList<Pair<List<Point>, Boolean>>()
	var current = ArrayList<Point>()
	fun flush() { if (current.size >= 2) result += current to false; current = ArrayList() }
	val segCount = if (closed) points.size else points.size - 1
	for (i in 0 until segCount) {
		val a = points[i]; val b = points[(i + 1) % points.size]
		val mid = Point((a.x + b.x) * 0.5, (a.y + b.y) * 0.5)
		if (inDomain(mid, polygonLoops)) {
			if (current.isEmpty()) current += a
			if (current.last() != b) current += b
		} else flush()
	}
	flush()
	return result
}

private fun validAgainstBoundary(line: PslgStrokeGeometry, islandBoundary: List<PslgLoopGeometry>): Boolean {
	if (islandBoundary.isEmpty()) return false
	val loops = islandBoundary.map { it.points }
	val points = line.points
	val segCount = if (line.closed) points.size else points.size - 1
	for (s in 0 until segCount) {
		val a = points[s]; val b = points[(s + 1) % points.size]
		if (a == b) return false
		val mid = Point((a.x + b.x) * 0.5, (a.y + b.y) * 0.5)
		if (!inDomain(mid, loops)) return false
		for (loop in islandBoundary) {
			val pts = loop.points
			for (i in pts.indices) {
				val c = pts[i]; val d = pts[(i + 1) % pts.size]
				if (a == c || a == d || b == c || b == d) {
					if (segmentsProperlyIntersect(a, b, c, d)) return false
					if (a == c && (pointOnSegment(d, a, b) && d != b || pointOnSegment(b, c, d) && b != d)) return false
					if (a == d && (pointOnSegment(c, a, b) && c != b || pointOnSegment(b, c, d) && b != c)) return false
					if (b == c && (pointOnSegment(d, a, b) && d != a || pointOnSegment(a, c, d) && a != d)) return false
					if (b == d && (pointOnSegment(c, a, b) && c != a || pointOnSegment(a, c, d) && a != c)) return false
					continue
				}
				if (segmentsProperlyIntersect(a, b, c, d)) return false
				if (pointOnSegment(c, a, b) || pointOnSegment(d, a, b)) return false
				if (pointOnSegment(a, c, d) || pointOnSegment(b, c, d)) return false
			}
		}
	}
	return true
}

private fun validAgainstSegments(line: PslgStrokeGeometry, accepted: List<Pair<Point, Point>>): Boolean {
	val points = line.points
	val segCount = if (line.closed) points.size else points.size - 1
	for (s in 0 until segCount) {
		val a = points[s]; val b = points[(s + 1) % points.size]
		if (a == b) return false
		for ((c, d) in accepted) {
			if (a == c || a == d || b == c || b == d) {
				if (segmentsProperlyIntersect(a, b, c, d)) return false
				continue
			}
			if (segmentsProperlyIntersect(a, b, c, d)) return false
			if (pointOnSegment(c, a, b) || pointOnSegment(d, a, b)) return false
			if (pointOnSegment(a, c, d) || pointOnSegment(b, c, d)) return false
		}
	}
	return true
}

private class InnerNode(
	val chain: Int,
	val pt: Point,
	var prev: Int,
	var next: Int,
	val pinned: Boolean,
	var alive: Boolean = true,
	var version: Int = 0,
)

private class InnerHeapItem(
	val cost: Double,
	val node: Int,
	val verPrev: Int,
	val verNode: Int,
	val verNext: Int,
	val sequence: Int,
)

internal fun decimateInnerLinesImpl(
	lines: List<PslgStrokeGeometry>,
	boundary: List<PslgLoopGeometry>,
	boundaryByIsland: Map<Int, List<PslgLoopGeometry>>,
	gamma: Double,
	errorCap: Double,
	fgArea: Double,
): List<PslgStrokeGeometry> {
	if (lines.isEmpty()) return emptyList()
	val nodes = ArrayList<InnerNode>()
	val chains = ArrayList<IntArray>(lines.size)
	for ((chainIndex, line) in lines.withIndex()) {
		val m = line.points.size
		val ids = IntArray(m)
		val base = nodes.size
		for (i in 0 until m) {
			val id = base + i
			ids[i] = id
			val prev = if (line.closed) base + (i + m - 1) % m else if (i == 0) -1 else id - 1
			val next = if (line.closed) base + (i + 1) % m else if (i == m - 1) -1 else id + 1
			val pinned = !line.closed && (i == 0 || i == m - 1)
			nodes += InnerNode(chainIndex, line.points[i], prev, next, pinned)
		}
		chains += ids
	}
	val chainAlive = IntArray(lines.size) { lines[it].points.size }
	val heap = PriorityQueue<InnerHeapItem>(compareBy<InnerHeapItem> { it.cost }.thenBy { it.sequence })
	var sequence = 0
	val denominator = fgArea.coerceAtLeast(1e-9)
	val cellSize = max(4.0, 0.04 * sqrt(denominator))
	val invCell = 1.0 / cellSize
	val edgeCells = HashMap<Long, ArrayList<Long>>()
	val boundaryCells = HashMap<Long, ArrayList<Int>>()
	val boundarySegments = ArrayList<Pair<Point, Point>>()
	val islandPolys = boundaryByIsland.mapValues { (_, list) -> list.map { it.points } }

	for (loop in boundary) {
		val pts = loop.points
		for (i in pts.indices) boundarySegments += pts[i] to pts[(i + 1) % pts.size]
	}
	fun addEdgeToCells(cells: HashMap<Long, ArrayList<Long>>, a: Point, b: Point, record: Long) {
		val x0 = floor(min(a.x, b.x) * invCell).toInt(); val x1 = floor(max(a.x, b.x) * invCell).toInt()
		val y0 = floor(min(a.y, b.y) * invCell).toInt(); val y1 = floor(max(a.y, b.y) * invCell).toInt()
		for (cy in y0..y1) for (cx in x0..x1) cells.getOrPut(cellKey(cx, cy)) { ArrayList(4) } += record
	}
	fun addInnerEdge(i: Int, j: Int) {
		if (i < 0 || j < 0) return
		addEdgeToCells(edgeCells, nodes[i].pt, nodes[j].pt, (i.toLong() shl 32) or (j.toLong() and 0xffffffffL))
	}
	for (idx in nodes.indices) if (nodes[idx].next >= 0) addInnerEdge(idx, nodes[idx].next)
	for ((idx, seg) in boundarySegments.withIndex()) {
		val x0 = floor(min(seg.first.x, seg.second.x) * invCell).toInt()
		val x1 = floor(max(seg.first.x, seg.second.x) * invCell).toInt()
		val y0 = floor(min(seg.first.y, seg.second.y) * invCell).toInt()
		val y1 = floor(max(seg.first.y, seg.second.y) * invCell).toInt()
		for (cy in y0..y1) for (cx in x0..x1) boundaryCells.getOrPut(cellKey(cx, cy)) { ArrayList(4) } += idx
	}

	fun conflictAgainstBoundary(a: Point, b: Point): Boolean {
		val x0 = floor(min(a.x, b.x) * invCell).toInt(); val x1 = floor(max(a.x, b.x) * invCell).toInt()
		val y0 = floor(min(a.y, b.y) * invCell).toInt(); val y1 = floor(max(a.y, b.y) * invCell).toInt()
		for (cy in y0..y1) for (cx in x0..x1) {
			val list = boundaryCells[cellKey(cx, cy)] ?: continue
			for (seg in list) {
				val s = boundarySegments[seg]
				if (segmentConflicts(a, b, s.first, s.second)) return true
			}
		}
		return false
	}

	fun conflictAgainstInner(a: Point, b: Point, removedNode: Int): Boolean {
		val x0 = floor(min(a.x, b.x) * invCell).toInt(); val x1 = floor(max(a.x, b.x) * invCell).toInt()
		val y0 = floor(min(a.y, b.y) * invCell).toInt(); val y1 = floor(max(a.y, b.y) * invCell).toInt()
		for (cy in y0..y1) for (cx in x0..x1) {
			val list = edgeCells[cellKey(cx, cy)] ?: continue
			for (record in list) {
				val idx = (record ushr 32).toInt()
				val j = record.toInt()
				if (idx == removedNode || j == removedNode) continue
				val node = nodes[idx]
				if (!node.alive || node.next != j) continue
				val other = nodes[j]
				if (!other.alive) continue
				if (segmentConflicts(a, b, node.pt, other.pt)) return true
			}
		}
		return false
	}

	fun push(nodeId: Int) {
		val node = nodes[nodeId]
		if (!node.alive || node.pinned) return
		val prevId = node.prev; val nextId = node.next
		if (prevId < 0 || nextId < 0) return
		val chain = node.chain
		if (!lines[chain].closed && chainAlive[chain] <= 2) return
		if (lines[chain].closed && chainAlive[chain] <= 3) return
		val prev = nodes[prevId]; val next = nodes[nextId]
		if (!prev.alive || !next.alive) return
		val cost = triArea(prev.pt, node.pt, next.pt) / denominator
		heap += InnerHeapItem(cost, nodeId, prev.version, node.version, next.version, sequence++)
	}
	for (i in nodes.indices) push(i)

	var aliveCount = nodes.size
	var cumError = 0.0
	val removedOrder = ArrayList<Int>()
	val history = ArrayList<PslgHistoryEntry>()
	history += PslgHistoryEntry(aliveCount, 0.0, 0)
	val lengthScale = sqrt(denominator)
	val totalStrokeLen = lines.sumOf { polylineLength(it.points, it.closed) }
	val pinnedCount = nodes.count { it.pinned }
	val nRef = max(pinnedCount + lines.size * 2, pinnedCount + (totalStrokeLen / (0.020 * lengthScale)).roundToInt())
	val eCap = errorCap / gamma.coerceAtLeast(0.2)
	var startErrorOffset = if (aliveCount <= nRef) 0.0 else -1.0

	while (heap.isNotEmpty()) {
		if (startErrorOffset >= 0.0 && (cumError - startErrorOffset) > eCap * 1.05 && history.size >= 3) break
		val item = heap.remove()
		val node = nodes[item.node]
		if (!node.alive || node.version != item.verNode || node.pinned) continue
		val prevId = node.prev; val nextId = node.next
		if (prevId < 0 || nextId < 0) continue
		val prev = nodes[prevId]; val next = nodes[nextId]
		if (!prev.alive || !next.alive || prev.version != item.verPrev || next.version != item.verNext) continue
		val chain = node.chain
		if (!lines[chain].closed && chainAlive[chain] <= 2) continue
		if (lines[chain].closed && chainAlive[chain] <= 3) continue
		val a = prev.pt; val b = next.pt
		if (a == b) continue
		val polys = islandPolys[lines[chain].island]
		if (polys != null && !inDomain(Point((a.x + b.x) * 0.5, (a.y + b.y) * 0.5), polys)) continue
		if (conflictAgainstBoundary(a, b)) continue
		if (conflictAgainstInner(a, b, item.node)) continue

		node.alive = false
		prev.next = nextId
		next.prev = prevId
		prev.version++
		next.version++
		addInnerEdge(prevId, nextId)
		chainAlive[chain]--
		aliveCount--
		cumError += item.cost
		if (startErrorOffset < 0.0 && aliveCount <= nRef) startErrorOffset = cumError
		removedOrder += item.node
		history += PslgHistoryEntry(aliveCount, cumError, removedOrder.size)
		push(prevId); push(nextId)
	}

	val chosenOps = selectKneedleOps(history, nRef, eCap, gamma, normalizeToCap = true)
	val removed = BooleanArray(nodes.size)
	for (i in 0 until chosenOps) removed[removedOrder[i]] = true
	val out = ArrayList<PslgStrokeGeometry>(lines.size)
	for ((chainIndex, line) in lines.withIndex()) {
		val alivePoints = ArrayList<Point>()
		for (id in chains[chainIndex]) if (!removed[id]) alivePoints += nodes[id].pt
		if (line.closed) {
			if (alivePoints.size >= 3) out += PslgStrokeGeometry(line.kind, line.island, alivePoints, true, line.energy)
		} else {
			if (alivePoints.size >= 2) out += PslgStrokeGeometry(line.kind, line.island, alivePoints, false, line.energy)
		}
	}
	return out
}
