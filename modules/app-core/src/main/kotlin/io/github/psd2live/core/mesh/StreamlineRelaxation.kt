/**
 * Constraint-graph intersection insertion, crease-locked Laplacian relaxation, and manifold checks for StreamlineMesher.
 */
package io.github.psd2live.core.mesh

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt

internal fun relaxInteriorVertices(
	mesh: LocalMesh,
	boundaryCount: Int,
	lockedVerts: Set<Int>,
	fixedCount: Int,
	domain: List<List<Point>>,
	field: UnifiedField,
	lBase: Double,
	iterations: Int,
): List<Point> {
	val pts = mesh.points.toMutableList()
	val adj = Array(pts.size) { ArrayList<Int>(6) }
	for (t in mesh.triangles) {
		if (t.a >= boundaryCount) { adj[t.a] += t.b; adj[t.a] += t.c }
		if (t.b >= boundaryCount) { adj[t.b] += t.c; adj[t.b] += t.a }
		if (t.c >= boundaryCount) { adj[t.c] += t.a; adj[t.c] += t.b }
	}
	val uniqueAdj = Array(pts.size) { i -> if (i >= boundaryCount) adj[i].distinct() else emptyList() }
	repeat(iterations) {
		val next = pts.toMutableList()
		for (i in boundaryCount until pts.size) {
			if (i in lockedVerts) continue
			val nbs = uniqueAdj[i]
			if (nbs.isEmpty()) continue
			var sx = 0.0; var sy = 0.0
			for (nb in nbs) { sx += pts[nb].x; sy += pts[nb].y }
			val tx = sx / nbs.size; val ty = sy / nbs.size
			// Locked material crease vertices (including planar intersections on creases) stay 100% locked on artist ink;
			// skeleton vertices relax gently (0.16); free shell vertices relax smoothly (0.55).
			val alpha = if (i >= fixedCount) 0.55 else 0.16
			val cand = snap(Point(pts[i].x + (tx - pts[i].x) * alpha, pts[i].y + (ty - pts[i].y) * alpha))
			val minD = if (i >= fixedCount) lBase * 0.34 else field.sampleDist(pts[i].x, pts[i].y) * 0.55
			if (inDomain(cand, domain) && distanceToDomain(cand, domain) >= minD) {
				next[i] = cand
			}
		}
		for (i in boundaryCount until pts.size) pts[i] = next[i]
	}
	return pts
}

/** Drops interior vertices that belong to an extreme sliver triangle (compactness < 0.04) near a boundary. */
internal fun pruneSliverVertices(mesh: LocalMesh, boundaryCount: Int, domain: List<List<Point>>, lBase: Double): List<Point> {
	val bad = HashSet<Int>()
	for (t in mesh.triangles) {
		val pa = mesh.points[t.a]; val pb = mesh.points[t.b]; val pc = mesh.points[t.c]
		val area2 = abs(cross(pa, pb, pc))
		val perim = distance(pa, pb) + distance(pb, pc) + distance(pc, pa)
		val comp = if (perim > 1e-6) (2.0 * sqrt(3.0) * area2) / (perim * perim) else 0.0
		if (comp < 0.055) {
			// Mark any interior vertex of this sliver that sits too close to the boundary.
			for (v in intArrayOf(t.a, t.b, t.c)) {
				if (v >= boundaryCount && distanceToDomain(mesh.points[v], domain) < lBase * 0.42) {
					bad += v
				}
			}
		}
	}
	if (bad.isEmpty()) return mesh.points
	return mesh.points.filterIndexed { idx, _ -> idx !in bad }
}

internal fun crossesExistingConstraints(points: List<Point>, a: Int, b: Int, constraints: Set<Edge>): Boolean {
	val pa = points[a]; val pb = points[b]
	for (e in constraints) {
		if (e.low == a || e.low == b || e.high == a || e.high == b) continue
		if (segmentsProperlyIntersect(pa, pb, points[e.low], points[e.high])) return true
	}
	return false
}

/**
 * Inserts constrained segment `(a, b)` into the planar graph `constraints`, splitting any crossing
 * existing constraint edge at a shared planar intersection vertex (or snapping to a nearby endpoint)
 * so orthogonal structure lines (e.g. horizontal crown arch + vertical hair parting creases) form a
 * clean connected lattice with zero dropped segments and zero crossings.
 */
internal fun addConstraintWithIntersections(
	points: MutableList<Point>,
	addPoint: (Point) -> Int,
	a: Int,
	b: Int,
	domain: List<List<Point>>,
	constraints: MutableSet<Edge>,
	snapTol: Double,
	lockedVerts: MutableSet<Int>,
	depth: Int = 0,
): Boolean {
	if (a == b || depth > 5) return false
	val direct = edgeOf(a, b)
	if (direct in constraints) return true
	val pa = points[a]; val pb = points[b]
	if (segmentCrossesDomain(pa, pb, domain)) return false

	var bestEdge: Edge? = null
	var bestT = Double.POSITIVE_INFINITY
	var bestPt: Point? = null
	for (e in constraints) {
		if (e.low == a || e.low == b || e.high == a || e.high == b) continue
		val pc = points[e.low]; val pd = points[e.high]
		if (!segmentsProperlyIntersect(pa, pb, pc, pd)) continue
		val ix = segmentIntersectionPoint(pa, pb, pc, pd) ?: continue
		val abLen = distance(pa, pb).coerceAtLeast(1e-9)
		val t = distance(pa, ix) / abLen
		if (t < bestT) {
			bestT = t
			bestEdge = e
			bestPt = ix
		}
	}
	if (bestEdge == null || bestPt == null) {
		constraints += direct
		return true
	}
	val c = bestEdge.low; val d = bestEdge.high
	val pc = points[c]; val pd = points[d]
	val ix = snap(bestPt)
	val dc = distance(ix, pc); val dd = distance(ix, pd)
	val da = distance(ix, pa); val db = distance(ix, pb)
	// If intersection is very close to an endpoint of the existing edge, route through that endpoint!
	if (min(dc, dd) <= snapTol) {
		val k = if (dc <= dd) c else d
		if (k != a && k != b) {
			val l = addConstraintWithIntersections(points, addPoint, a, k, domain, constraints, snapTol, lockedVerts, depth + 1)
			val r = addConstraintWithIntersections(points, addPoint, k, b, domain, constraints, snapTol, lockedVerts, depth + 1)
			return l || r
		}
	}
	// If intersection is very close to an endpoint of the new segment, split the existing edge through it!
	if (min(da, db) <= snapTol) {
		val k = if (da <= db) a else b
		if (k != c && k != d && !segmentCrossesDomain(pc, points[k], domain) && !segmentCrossesDomain(points[k], pd, domain)) {
			constraints.remove(bestEdge)
			constraints += edgeOf(c, k)
			constraints += edgeOf(k, d)
			if (c in lockedVerts || d in lockedVerts) lockedVerts += k
			return addConstraintWithIntersections(points, addPoint, a, b, domain, constraints, snapTol, lockedVerts, depth + 1)
		}
	}
	if (!inDomain(ix, domain)) return false
	val mid = addPoint(ix)
	if (mid == a || mid == b || mid == c || mid == d) return false
	if (segmentCrossesDomain(pc, points[mid], domain) || segmentCrossesDomain(points[mid], pd, domain)) return false
	if (c in lockedVerts || d in lockedVerts || a in lockedVerts || b in lockedVerts) lockedVerts += mid
	constraints.remove(bestEdge)
	constraints += edgeOf(c, mid)
	constraints += edgeOf(mid, d)
	val l = addConstraintWithIntersections(points, addPoint, a, mid, domain, constraints, snapTol, lockedVerts, depth + 1)
	val r = addConstraintWithIntersections(points, addPoint, mid, b, domain, constraints, snapTol, lockedVerts, depth + 1)
	return l || r
}

/**
 * Finds the nearest vertex on a Stage 1 material crease edge running nearly parallel to unit tangent `(ux, uy)`
 * within squared distance `maxDist2`. Used so Stage 2 medial spines running parallel alongside a dark ink seam
 * snap cleanly onto the seam instead of bulging beside it in a D-loop, while transverse crossings stay untouched.
 */
internal fun findParallelCreaseVertex(
	points: List<Point>,
	p: Point,
	ux: Double,
	uy: Double,
	materialEdges: List<Edge>,
	maxDist2: Double,
	minCos: Double,
): Int {
	var bestDist2 = maxDist2
	var bestVert = -1
	for (e in materialEdges) {
		val a = points[e.low]; val b = points[e.high]
		val ex = b.x - a.x; val ey = b.y - a.y
		val eLen = hypot(ex, ey)
		if (eLen <= 1e-6) continue
		val cosAng = abs(ux * (ex / eLen) + uy * (ey / eLen))
		if (cosAng < minCos) continue
		val d2 = distanceSquaredToSegment(p, a, b)
		if (d2 < bestDist2) {
			bestDist2 = d2
			val da2 = distanceSquared(p, a)
			val db2 = distanceSquared(p, b)
			bestVert = if (da2 <= db2) e.low else e.high
		}
	}
	return bestVert
}

/**
 * Finds the cleanest boundary vertex to anchor an open material crease tip `endId` extending away from `prevId`,
 * preferring boundary vertices aligned with the crease's forward tangent rather than kinking sideways.
 */
internal fun findBoundaryAnchorAlongDir(
	points: List<Point>,
	boundaryCount: Int,
	endId: Int,
	prevId: Int,
	maxDist: Double,
): Int {
	val pe = points[endId]; val pp = points[prevId]
	val dx = pe.x - pp.x; val dy = pe.y - pp.y
	val len = hypot(dx, dy)
	val hasDir = len > 1e-6
	val ux = if (hasDir) dx / len else 0.0
	val uy = if (hasDir) dy / len else 0.0
	val maxDist2 = maxDist * maxDist
	var bestScore = Double.POSITIVE_INFINITY
	var bestIdx = -1
	for (i in 0 until boundaryCount) {
		val q = points[i]
		val vx = q.x - pe.x; val vy = q.y - pe.y
		val d2 = vx * vx + vy * vy
		if (d2 > maxDist2 || d2 < 1e-9) continue
		val d = sqrt(d2)
		val align = if (hasDir) (vx * ux + vy * uy) / d else 1.0
		if (hasDir && align < 0.35) continue
		val score = d * (1.35 - 0.55 * align)
		if (score < bestScore) {
			bestScore = score
			bestIdx = i
		}
	}
	return bestIdx
}

internal fun domainsIsolated(exposed: List<List<Point>>, others: List<List<List<Point>>>): Boolean {
	for (other in others) {
		for (a in exposed) for (b in other) if (loopsTouch(a, b)) return false
		if (exposed.isNotEmpty() && other.isNotEmpty()) {
			if (inDomain(exposed.first()[0], other) || inDomain(other.first()[0], exposed)) return false
		}
	}
	return true
}

internal fun isManifold(triangles: List<Triangle>, boundaries: List<IntArray>): Boolean {
	val uses = HashMap<Edge, Int>(triangles.size * 2)
	for (t in triangles) for (e in triangleEdges(t)) uses.merge(e, 1, Int::plus)
	val bEdges = HashSet<Edge>()
	for (ids in boundaries) for (k in ids.indices) bEdges += edgeOf(ids[k], ids[(k + 1) % ids.size])
	return uses.none { (edge, count) -> count != if (edge in bEdges) 1 else 2 }
}

internal fun splitBoundaryChords(mesh: LocalMesh, loopIds: List<IntArray>, constraints: Set<Edge>, boundarySet: Set<Int>): LocalMesh? {
	val bEdges = HashSet<Edge>()
	for (ids in loopIds) for (k in ids.indices) bEdges += edgeOf(ids[k], ids[(k + 1) % ids.size])
	val points = mesh.points.toMutableList()
	val added = ArrayList<Point>()
	val seen = HashSet<Edge>()
	for (t in mesh.triangles) for (e in triangleEdges(t)) {
		if (e in bEdges || e in constraints || !seen.add(e)) continue
		if (e.low in boundarySet && e.high in boundarySet) {
			val a = points[e.low]; val b = points[e.high]
			added += snap(Point(0.5 * (a.x + b.x), 0.5 * (a.y + b.y)))
		}
	}
	if (added.isEmpty()) return mesh
	points += added
	val retri = ConstrainedTriangulator.attempt(points, loopIds, constraints.toList()).mesh
	return if (retri != null) LocalMesh(retri.points.toList(), retri.triangles) else mesh
}
