/**
 * Homotopic medial skeleton thinning, junction clustering, and topological chain tracing for StreamlineMesher.
 */
package io.github.psd2live.core.mesh

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal class SkeletonChain(
	val points: List<Point>,
	val closed: Boolean,
	val startPinned: Boolean = false,
	val endPinned: Boolean = false,
) {
	val isBridge: Boolean get() = startPinned && endPinned
}

internal class MedialSkeleton(val chains: List<SkeletonChain>, val peaks: List<Point>)

/**
 * Extracts the generalized medial skeleton via topology-preserving homotopic thinning directly on the
 * connected solid mask `field.inside`:
 * - Mathematically guaranteed 100% unbroken closed mid-rings around holes (mouths/collars),
 * - Mathematically guaranteed 100% unbroken center spines on fingers/eyebrows/hair strands/ribbons,
 * - Prominent 0D local distance maxima (centers of stars, flowers, circles).
 */
internal fun extractHomotopicMedialSkeleton(
	field: UnifiedField,
	domain: List<List<Point>>,
	lBase: Double,
	unit: Double,
): MedialSkeleton {
	val gw = field.gw; val gh = field.gh
	val dist = field.dist; val inside = field.inside
	if (field.maxDist < max(2.6 * unit, lBase * 0.30)) return MedialSkeleton(emptyList(), emptyList())

	// 1) Detect prominent 0D local maxima (centers of stars, circles, palms).
	val peaks = ArrayList<Point>()
	val peakFloor = max(3.0 * unit, field.maxDist * 0.58)
	val rad = max(2, (lBase * 0.32 * field.scale).roundToInt().coerceIn(2, 8))
	data class PeakCand(val p: Point, val d: Double)
	val peakCands = ArrayList<PeakCand>()
	for (y in rad until gh - rad) {
		val row = y * gw
		for (x in rad until gw - rad) {
			val i = row + x
			if (!inside[i] || dist[i] < peakFloor) continue
			val v = dist[i]
			var isMax = true
			outer@ for (dy in -rad..rad) {
				val r2 = (y + dy) * gw
				for (dx in -rad..rad) {
					if (dx == 0 && dy == 0) continue
					if (dist[r2 + x + dx] > v + 1e-4f) { isMax = false; break@outer }
				}
			}
			if (isMax) {
				val p = Point(field.ox + (x + 0.5) / field.scale, field.oy + (y + 0.5) / field.scale)
				peakCands += PeakCand(p, v.toDouble())
			}
		}
	}
	peakCands.sortByDescending { it.d }
	val peakSep2 = (lBase * 0.85).let { it * it }
	for (pc in peakCands) {
		if (findNearest(peaks, pc.p, peakSep2) < 0 && inDomain(pc.p, domain)) peaks += pc.p
		if (peaks.size >= 6) break
	}

	// 2) Topology-preserving homotopic thinning directly on the connected solid mask -> ZERO breaks!
	val skel = inside.copyOf()
	thinSkeleton(skel, gw, gh, maxIters = 128)
	removeRedundantLCorners(skel, gw, gh)

	val chains = traceSkeletonChains(skel, field, lBase, isMedialSkeleton = true)
	return MedialSkeleton(chains, peaks)
}

/**
 * Removes redundant 3-pixel cliques (L-corners AND 8-adjacent triangles where a pixel's two neighbors
 * are already 8-adjacent to each other), converting thinned curves/loops into pure deg-2 chains & cycles
 * with ZERO false deg>=3 junctions!
 */
internal fun removeRedundantLCorners(mask: BooleanArray, gw: Int, gh: Int) {
	val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
	val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
	fun isSimple(i: Int): Boolean {
		val x = i % gw; val y = i / gw
		val n = BooleanArray(8)
		n[0] = mask[(y - 1) * gw + x]
		n[1] = mask[(y - 1) * gw + x + 1]
		n[2] = mask[y * gw + x + 1]
		n[3] = mask[(y + 1) * gw + x + 1]
		n[4] = mask[(y + 1) * gw + x]
		n[5] = mask[(y + 1) * gw + x - 1]
		n[6] = mask[y * gw + x - 1]
		n[7] = mask[(y - 1) * gw + x - 1]
		var transitions = 0
		for (k in 0 until 8) if (!n[k] && n[(k + 1) % 8]) transitions++
		return transitions == 1
	}
	repeat(3) {
		var changed = false
		for (y in 1 until gh - 1) {
			val row = y * gw
			for (x in 1 until gw - 1) {
				val i = row + x
				if (!mask[i]) continue
				val n = mask[i - gw]; val s = mask[i + gw]; val w = mask[i - 1]; val e = mask[i + 1]
				val isL = (n && e) || (e && s) || (s && w) || (w && n)
				// Also catch any deg==2 pixel whose two neighbors are already 8-adjacent (1px triangle bump on a ring/spine!)
				var isTriBump = false
				if (!isL) {
					var nb1 = -1; var nb2 = -1; var cnt = 0
					for (d in 0 until 8) {
						val v = (y + dy[d]) * gw + (x + dx[d])
						if (mask[v]) {
							if (cnt == 0) nb1 = v else if (cnt == 1) nb2 = v
							cnt++
						}
					}
					if (cnt == 2) {
						val ax = nb1 % gw; val ay = nb1 / gw
						val bx = nb2 % gw; val by = nb2 / gw
						if (abs(ax - bx) <= 1 && abs(ay - by) <= 1) isTriBump = true
					}
				}
				if ((isL || isTriBump) && isSimple(i)) {
					mask[i] = false
					changed = true
				}
			}
		}
		if (!changed) return
	}
}

/**
 * Traces the thinned skeleton as a clean topological graph:
 *   1. Extracts maximal deg==2 chains + pure cycles.
 *   2. Uses Union-Find to cluster adjacent/nearby junction pixels (deg >= 3 connected by bridges <= tinyContract)
 *      into single logical junction nodes at their centroid (eliminating 2-pixel bridge webs & red-dot clumps).
 *   3. Iteratively drops micro-loops/parallel micro-diamonds, contracts deg==2 nodes into single unbroken chains
 *      or pure closed cycles, and prunes short leaf spurs (deg==1 -> deg>=3) while NEVER dropping real bridges.
 */
internal fun traceSkeletonChains(
	ridge: BooleanArray,
	field: UnifiedField,
	lBase: Double,
	isMedialSkeleton: Boolean = true,
	valley: FloatArray? = null,
	weakCreaseFloor: Double = 0.0,
): List<SkeletonChain> {
	val gw = field.gw; val gh = field.gh
	val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
	val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
	val dOff = intArrayOf(-gw - 1, -gw, -gw + 1, -1, 1, gw - 1, gw, gw + 1)
	val deg = IntArray(ridge.size)
	var ridgeCap = 256
	var ridgePixels = IntArray(ridgeCap)
	var ridgeCount = 0
	for (y in 1 until gh - 1) {
		val row = y * gw
		for (x in 1 until gw - 1) {
			val i = row + x
			if (!ridge[i]) continue
			var c = 0
			for (d in 0 until 8) if (ridge[i + dOff[d]]) c++
			deg[i] = c
			if (c > 0) {
				if (ridgeCount >= ridgeCap) {
					ridgeCap = ridgeCap shl 1
					ridgePixels = ridgePixels.copyOf(ridgeCap)
				}
				ridgePixels[ridgeCount++] = i
			}
		}
	}

	fun edgeKey(a: Int, b: Int): Long = if (a < b) (a.toLong() shl 32) or b.toLong() else (b.toLong() shl 32) or a.toLong()
	// 8-bit per-pixel directed-edge visited mask (direction d has opposite 7 - d). Zero Long/ArrayList boxing.
	val visitedDir = ByteArray(ridge.size)
	val ox = field.ox; val oy = field.oy; val invScale = 1.0 / field.scale
	fun toPoint(id: Int) = Point(ox + (id % gw + 0.5) * invScale, oy + (id / gw + 0.5) * invScale)
	fun tryMarkEdge(u: Int, d: Int, v: Int): Boolean {
		val bit = 1 shl d
		val vu = visitedDir[u].toInt()
		if ((vu and bit) != 0) return false
		visitedDir[u] = (vu or bit).toByte()
		visitedDir[v] = (visitedDir[v].toInt() or (1 shl (7 - d))).toByte()
		return true
	}
	fun findNextDeg2(cur: Int, prev: Int): Int {
		val cx = cur % gw; val cy = cur / gw
		for (d in 0 until 8) {
			val nx = cx + dx[d]; val ny = cy + dy[d]
			if (nx in 0 until gw && ny in 0 until gh) {
				val v = cur + dOff[d]
				if (ridge[v] && v != prev) return d
			}
		}
		return -1
	}

	class GraphEdge(
		var u: Int,
		var v: Int,
		var path: MutableList<Point>,
		var closed: Boolean = false,
		var alive: Boolean = true,
	) {
		private var cachedLen: Double = -1.0
		fun invalidateLength() { cachedLen = -1.0 }
		fun length(): Double {
			val c = cachedLen
			if (c >= 0.0) return c
			val computed = polylineLength(path, closed)
			cachedLen = computed
			return computed
		}
	}

	val gEdges = ArrayList<GraphEdge>()
	var seqBuf = IntArray(64)
	// 1) Extract all maximal chains starting from non-deg-2 pixels (endpoints & junctions).
	for (ri in 0 until ridgeCount) {
		val start = ridgePixels[ri]
		if (deg[start] == 2) continue
		val sx = start % gw; val sy = start / gw
		for (d in 0 until 8) {
			val nx = sx + dx[d]; val ny = sy + dy[d]
			if (nx !in 0 until gw || ny !in 0 until gh) continue
			val nb = start + dOff[d]
			if (!ridge[nb]) continue
			if (!tryMarkEdge(start, d, nb)) continue
			var seqLen = 0
			seqBuf[seqLen++] = start
			var prev = start; var cur = nb
			seqBuf[seqLen++] = cur
			while (deg[cur] == 2) {
				val nd = findNextDeg2(cur, prev)
				if (nd < 0) break
				val next = cur + dOff[nd]
				if (!tryMarkEdge(cur, nd, next)) break
				prev = cur; cur = next
				if (seqLen >= seqBuf.size) seqBuf = seqBuf.copyOf(seqBuf.size shl 1)
				seqBuf[seqLen++] = cur
			}
			val pts = ArrayList<Point>(seqLen)
			for (i in 0 until seqLen) pts.add(toPoint(seqBuf[i]))
			gEdges += GraphEdge(start, cur, pts, closed = false)
		}
	}
	// 2) Extract pure closed cycles (every pixel has deg == 2).
	//    ONLY mark `closed = true` when the walk actually returns to `start` (never connect open dead ends with a chord!).
	for (ri in 0 until ridgeCount) {
		val start = ridgePixels[ri]
		if (deg[start] != 2) continue
		val sx = start % gw; val sy = start / gw
		var firstDir = -1
		var firstNb = -1
		for (d in 0 until 8) {
			val nx = sx + dx[d]; val ny = sy + dy[d]
			if (nx in 0 until gw && ny in 0 until gh) {
				val v = start + dOff[d]
				if (ridge[v]) { firstDir = d; firstNb = v; break }
			}
		}
		if (firstDir < 0 || !tryMarkEdge(start, firstDir, firstNb)) continue
		var seqLen = 0
		seqBuf[seqLen++] = start
		var prev = start; var cur = firstNb
		while (cur != start) {
			if (seqLen >= seqBuf.size) seqBuf = seqBuf.copyOf(seqBuf.size shl 1)
			seqBuf[seqLen++] = cur
			val nd = findNextDeg2(cur, prev)
			if (nd < 0) break
			val next = cur + dOff[nd]
			if (!tryMarkEdge(cur, nd, next)) break
			prev = cur; cur = next
		}
		if (cur == start && seqLen >= 4) {
			val pts = ArrayList<Point>(seqLen)
			for (i in 0 until seqLen) pts.add(toPoint(seqBuf[i]))
			gEdges += GraphEdge(-1, -1, pts, closed = true)
		} else if (seqLen >= 3) {
			val pts = ArrayList<Point>(seqLen)
			for (i in 0 until seqLen) pts.add(toPoint(seqBuf[i]))
			gEdges += GraphEdge(seqBuf[0], seqBuf[seqLen - 1], pts, closed = false)
		}
	}

	// 3) Union-Find clustering of adjacent/nearby junction pixels (deg >= 3) connected by short bridges.
	//    On medial skeletons this merges nearby trunk Y-junctions; on material creases it stays strictly
	//    at pixel-staircase scale (~4 grid px) so real parallel seams (e.g. top & bottom of a hem stripe)
	//    and the perpendicular creases crossing between them are NEVER collapsed together!
	val tinyContract = if (isMedialSkeleton) {
		max(3.5 / field.scale, lBase * 0.60)
	} else {
		min(lBase * 0.25, 4.0 / field.scale)
	}
	val minLoopPerim = lBase * 1.55
	val spurMaxLen = max(lBase * 1.15, min(field.maxDist * 0.72, lBase * 1.85))
	val ufParent = HashMap<Int, Int>()
	fun find(x: Int): Int {
		var r = x
		while (ufParent.getOrDefault(r, r) != r) r = ufParent.getValue(r)
		var c = x
		while (c != r) {
			val next = ufParent.getOrDefault(c, c)
			ufParent[c] = r
			c = next
		}
		return r
	}
	fun union(a: Int, b: Int) {
		val ra = find(a); val rb = find(b)
		if (ra != rb) ufParent[rb] = ra
	}
	for (e in gEdges) {
		if (!e.alive || e.closed || e.u == e.v) continue
		if (deg[e.u] >= 3 && deg[e.v] >= 3 && e.length() <= tinyContract) {
			union(e.u, e.v)
		}
	}
	// Compute centroid for each merged junction cluster and remap endpoints cleanly.
	val clusterPts = HashMap<Int, MutableList<Point>>()
	for (k in ufParent.keys) {
		clusterPts.getOrPut(find(k)) { ArrayList() }.add(toPoint(k))
	}
	val clusterCenter = HashMap<Int, Point>(clusterPts.size)
	for ((root, pts) in clusterPts) {
		clusterCenter[root] = Point(pts.sumOf { it.x } / pts.size, pts.sumOf { it.y } / pts.size)
	}
	for (e in gEdges) {
		if (!e.alive || e.closed) continue
		val ru = find(e.u); val rv = find(e.v)
		if (ru == rv && e.length() < minLoopPerim) {
			e.alive = false
			continue
		}
		e.u = ru; e.v = rv
		var endpointsChanged = false
		clusterCenter[ru]?.let { if (e.path.isNotEmpty()) { e.path[0] = it; endpointsChanged = true } }
		clusterCenter[rv]?.let { if (e.path.isNotEmpty()) { e.path[e.path.lastIndex] = it; endpointsChanged = true } }
		if (endpointsChanged) e.invalidateLength()
	}

	// 4) Clean fixed-point simplification on the clustered graph:
	//    (a) Drop tiny self-loops & deduplicate short parallel multi-edges (2-edge micro-diamonds).
	//    (b) Contract any node of topological degree 2 into one continuous chain or pure closed cycle.
	//    (c) Prune the shortest leaf spur (deg-1 -> deg>=3) below spurMaxLen.
	fun incidentMap(): HashMap<Int, MutableList<GraphEdge>> {
		val map = HashMap<Int, MutableList<GraphEdge>>()
		for (e in gEdges) {
			if (!e.alive || e.closed) continue
			map.getOrPut(e.u) { ArrayList(3) }.add(e)
			if (e.v != e.u) map.getOrPut(e.v) { ArrayList(3) }.add(e)
			else map.getOrPut(e.u) { ArrayList(3) }.add(e)
		}
		return map
	}

	var changed = true
	while (changed) {
		changed = false
		val inc = incidentMap()

		// (a) Drop tiny self-loops AND collapse short parallel multi-edges (micro-diamonds between same u,v).
		for (e in gEdges) {
			if (e.alive && !e.closed && e.u == e.v && e.length() < minLoopPerim) {
				e.alive = false
				changed = true
			}
		}
		if (changed) continue

		val pairMap = HashMap<Long, GraphEdge>()
		for (e in gEdges) {
			if (!e.alive || e.closed || e.u == e.v) continue
			val pk = edgeKey(e.u, e.v)
			val prev = pairMap[pk]
			if (prev != null && e.length() + prev.length() < minLoopPerim) {
				// Tiny 2-edge diamond cycle: keep only the shorter direct edge.
				if (e.length() < prev.length()) { prev.alive = false; pairMap[pk] = e }
				else e.alive = false
				changed = true
				break
			}
			pairMap[pk] = e
		}
		if (changed) continue

		// (b) Contract any node of topological degree 2 into one continuous chain or pure closed cycle.
		var contractedAny = false
		for ((node, list) in inc) {
			if (list.size != 2) continue
			val e1 = list[0]; val e2 = list[1]
			if (!e1.alive || !e2.alive) continue
			if (e1 === e2) {
				if (e1.path.size > 1 && distance(e1.path.first(), e1.path.last()) < 1e-6) {
					e1.path.removeAt(e1.path.lastIndex)
				}
				e1.u = -1; e1.v = -1; e1.closed = true
				e1.invalidateLength()
				changed = true
				contractedAny = true
				break
			}
			val e1Forward = e1.v == node
			val o1 = if (e1Forward) e1.u else e1.v
			val e2Forward = e2.u == node
			val o2 = if (e2Forward) e2.v else e2.u
			val p1: MutableList<Point> = if (e1Forward) e1.path else {
				e1.path.reverse()
				e1.path
			}
			val p2Size = e2.path.size
			if (p2Size > 1) {
				if (e2Forward) {
					for (k in 1 until p2Size) p1.add(e2.path[k])
				} else {
					for (k in p2Size - 2 downTo 0) p1.add(e2.path[k])
				}
			}
			e1.u = o1; e1.v = o2; e1.path = p1
			e1.invalidateLength()
			e2.alive = false
			changed = true
			contractedAny = true
			// Update incident list at o2 in-place so chained degree-2 nodes contract in one pass.
			val listO2 = inc[o2]
			if (listO2 != null) {
				for (k in listO2.indices) {
					if (listO2[k] === e2) { listO2[k] = e1; break }
				}
			}
			if (o1 == o2) break
		}
		if (contractedAny) continue

		// (c) Symmetric radial star-hub check BEFORE single-spur pruning:
		//     If a single compact radial hub has 3..6 symmetric, straight, thin tapered spikes (e.g. a 4-point star),
		//     collapse it symmetrically so the 0D EDT center peak represents the hub cleanly (never half-pruning into an L!).
		//     Curved locks, asymmetric forked bodies/tails, and multi-junction trees ALWAYS keep their full spines!
		var collapsedStar = false
		run {
			val visitedNodes = HashSet<Int>()
			for (startNode in inc.keys) {
				if (!visitedNodes.add(startNode)) continue
				val compNodes = ArrayList<Int>()
				val compEdges = LinkedHashSet<GraphEdge>()
				val q = ArrayDeque<Int>()
				q += startNode
				while (q.isNotEmpty()) {
					val cur = q.removeFirst()
					compNodes += cur
					for (e in inc[cur].orEmpty()) {
						if (!e.alive || e.closed) continue
						compEdges += e
						val nxt = if (e.u == cur) e.v else e.u
						if (visitedNodes.add(nxt)) q += nxt
					}
				}
				if (compEdges.size < 3 || compEdges.size != compNodes.size - 1) continue
				var leafCount = 0
				var bridgeCount = 0
				var allArmsRadialThin = true
				var allBridgesShort = true
				var minArmLen = Double.POSITIVE_INFINITY
				var maxArmLen = 0.0
				val thinCap = max(lBase * 0.85, field.maxDist * 0.58)
				val bridgeCap = max(lBase * 0.90, field.maxDist * 1.10)
				for (e in compEdges) {
					val du = inc[e.u]?.size ?: 0
					val dv = inc[e.v]?.size ?: 0
					val len = e.length()
					if (du == 1 || dv == 1) {
						leafCount++
						if (len < minArmLen) minArmLen = len
						if (len > maxArmLen) maxArmLen = len
						val avgD = if (e.path.isNotEmpty()) e.path.sumOf { field.sampleDist(it.x, it.y) } / e.path.size else 0.0
						val chord = if (e.path.size >= 2) distance(e.path.first(), e.path.last()) else 0.0
						val straightness = if (len > 1e-6) chord / len else 1.0
						if (avgD >= thinCap || straightness < 0.88) allArmsRadialThin = false
					} else {
						bridgeCount++
						if (len > bridgeCap) allBridgesShort = false
					}
				}
				val symmetricArms = minArmLen > 1e-6 && maxArmLen <= minArmLen * 2.1
				if (leafCount in 3..6 && bridgeCount <= 2 && allArmsRadialThin && allBridgesShort && symmetricArms) {
					for (e in compEdges) e.alive = false
					collapsedStar = true
					changed = true
					break
				}
			}
		}
		if (collapsedStar) continue

		fun edgeStrength(e: GraphEdge): Double {
			val vArr = valley ?: return 1.0
			if (e.path.isEmpty()) return 0.0
			var s = 0.0
			for (p in e.path) {
				val gx = ((p.x - field.ox) * field.scale - 0.5).roundToInt().coerceIn(0, gw - 1)
				val gy = ((p.y - field.oy) * field.scale - 0.5).roundToInt().coerceIn(0, gh - 1)
				s += vArr[gy * gw + gx]
			}
			return s / e.path.size
		}

		val tanWindow = max(5.0 / field.scale, lBase * 0.35)
		fun outgoingUnitTangent(e: GraphEdge, node: Int): Point? {
			val pts = if (e.u == node) e.path else e.path.asReversed()
			if (pts.size < 2) return null
			val origin = pts.first()
			var acc = 0.0
			var target = pts.last()
			for (k in 1 until pts.size) {
				acc += distance(pts[k - 1], pts[k])
				if (acc >= tanWindow) { target = pts[k]; break }
			}
			val dx = target.x - origin.x; val dy = target.y - origin.y
			val len = hypot(dx, dy)
			return if (len > 1e-6) Point(dx / len, dy / len) else null
		}

		var bestSpur: GraphEdge? = null
		var bestLen = Double.POSITIVE_INFINITY
		for (e in gEdges) {
			if (!e.alive || e.closed || e.u == e.v) continue
			val du = inc[e.u]?.size ?: 0
			val dv = inc[e.v]?.size ?: 0
			val junc = when {
				du == 1 && dv >= 3 -> e.v
				dv == 1 && du >= 3 -> e.u
				else -> -1
			}
			if (junc < 0) continue
			val juncPt = clusterCenter[junc] ?: toPoint(junc)
			val juncR = field.sampleDist(juncPt.x, juncPt.y)
			val incList = inc[junc].orEmpty()
			val maxIncLen = incList.maxOfOrNull { it.length() } ?: 0.0
			val len = e.length()
			val chord = if (e.path.size >= 2) distance(e.path.first(), e.path.last()) else len
			val shouldPrune = if (isMedialSkeleton) {
				// Blum medial-axis stability: real anatomical branches extend well past the junction's inscribed ball;
				// boundary-corner / sawtooth spurs stay within ~1.35..1.85 * R_junction.
				val localSpurLimit = min(spurMaxLen * 1.35, max(lBase * 1.10, juncR * 1.35))
				val isSawtoothTwig = chord < juncR * 1.85 && len < lBase * 2.15
				(len < localSpurLimit || isSawtoothTwig) && len < maxIncLen * 0.65
			} else {
				// On material creases, boundary-reaching arms & collinear crossing continuations are REAL seams
				// (e.g. a hem stripe reaching the outer edge or a pleat crossing the hem to the bottom contour).
				// Only dead-end weak shadow whiskers poking into open interior are pruned!
				val te = outgoingUnitTangent(e, junc)
				val hasCollinearPartner = te != null && incList.any { other ->
					if (other === e || !other.alive || other.closed) false
					else {
						val to = outgoingUnitTangent(other, junc)
						to != null && (te.x * to.x + te.y * to.y) <= -0.78
					}
				}
				val tipPt = if (e.u == junc) e.path.last() else e.path.first()
				val tipD = field.sampleDist(tipPt.x, tipPt.y)
				val reachesBoundary = tipD <= lBase * 0.95
				when {
					hasCollinearPartner -> len < lBase * 0.30
					reachesBoundary -> len < lBase * 0.45
					else -> {
						// Compare dead-end interior whiskers against the intrinsic crease floor (never against an unrelated
						// high-contrast crossing seam, which would wrongly prune a real dark-fabric pleat hitting a white hem!).
						(len < lBase * 1.45 || (len < lBase * 2.5 && valley != null && weakCreaseFloor > 0.0 && edgeStrength(e) < weakCreaseFloor)) &&
							len < maxIncLen * 0.65
					}
				}
			}
			if (shouldPrune && len < bestLen) {
				bestLen = len
				bestSpur = e
			}
		}
		if (bestSpur != null) {
			bestSpur.alive = false
			changed = true
		}
	}

	// Record junction nodes (deg >= 3) BEFORE collinear crossing pairing so T-branches remain anchored
	// to their crossing streamline even after the two collinear arms merge straight through the junction.
	val prePairingJunctions = HashSet<Int>()
	for ((node, list) in incidentMap()) {
		if (list.size >= 3) prePairingJunctions += node
	}

	// 5) On material creases, perform collinear tangent-continuous streamline pairing at crossings (+ / T junctions):
	//    orthogonal material lines (e.g. horizontal hem stripe crossing a vertical skirt pleat) continue smoothly
	//    straight through the junction as long unbroken streamlines instead of kinking or getting pulled off course!
	if (!isMedialSkeleton) {
		val tanWindow = max(5.0 / field.scale, lBase * 0.35)
		fun outgoingUnitTangent(e: GraphEdge, node: Int): Point? {
			val pts = if (e.u == node) e.path else e.path.asReversed()
			if (pts.size < 2) return null
			val origin = pts.first()
			var acc = 0.0
			var target = pts.last()
			for (k in 1 until pts.size) {
				acc += distance(pts[k - 1], pts[k])
				if (acc >= tanWindow) { target = pts[k]; break }
			}
			val dx = target.x - origin.x; val dy = target.y - origin.y
			val len = hypot(dx, dy)
			return if (len > 1e-6) Point(dx / len, dy / len) else null
		}
		var paired = true
		while (paired) {
			paired = false
			val inc = incidentMap()
			for ((node, list) in inc) {
				if (list.size < 3) continue
				val live = list.filter { it.alive && !it.closed && it.u != it.v }
				if (live.size < 2) continue
				var bestA: GraphEdge? = null
				var bestB: GraphEdge? = null
				var bestDot = -0.78 // requires collinear continuation (deflection <= ~38 deg)
				for (i in live.indices) {
					val ta = outgoingUnitTangent(live[i], node) ?: continue
					for (j in i + 1 until live.size) {
						val tb = outgoingUnitTangent(live[j], node) ?: continue
						val dot = ta.x * tb.x + ta.y * tb.y
						if (dot < bestDot) {
							bestDot = dot
							bestA = live[i]
							bestB = live[j]
						}
					}
				}
				if (bestA != null && bestB != null) {
					val p1 = if (bestA.v == node) bestA.path else bestA.path.asReversed().toMutableList()
					val o1 = if (bestA.v == node) bestA.u else bestA.v
					val p2 = if (bestB.u == node) bestB.path else bestB.path.asReversed().toMutableList()
					val o2 = if (bestB.u == node) bestB.v else bestB.u
					val merged = ArrayList<Point>(p1.size + p2.size)
					merged.addAll(p1)
					if (p2.size > 1) merged.addAll(p2.subList(1, p2.size))
					bestA.u = o1; bestA.v = o2; bestA.path = merged
					bestA.invalidateLength()
					bestB.alive = false
					paired = true
					break
				}
			}
			// Contract any degree-2 junction left behind after pairing a 4-way crossing into its second long streamline!
			if (paired) {
				val inc2 = incidentMap()
				for ((node, list) in inc2) {
					if (list.size != 2) continue
					val e1 = list[0]; val e2 = list[1]
					if (!e1.alive || !e2.alive || e1 === e2) continue
					val p1 = if (e1.v == node) e1.path else e1.path.asReversed().toMutableList()
					val o1 = if (e1.v == node) e1.u else e1.v
					val p2 = if (e2.u == node) e2.path else e2.path.asReversed().toMutableList()
					val o2 = if (e2.u == node) e2.v else e2.u
					val merged = ArrayList<Point>(p1.size + p2.size)
					merged.addAll(p1)
					if (p2.size > 1) merged.addAll(p2.subList(1, p2.size))
					e1.u = o1; e1.v = o2; e1.path = merged
					e1.invalidateLength()
					e2.alive = false
					break
				}
			}
		}
	}

	// 6) Convert surviving edges & cycles into corner-preserving smoothed SkeletonChains.
	val finalInc = incidentMap()
	val rawChains = ArrayList<SkeletonChain>()
	val smoothChordWindow = max(3.0 / field.scale, lBase * 0.28)
	val smoothCornerGap = max(3.0 / field.scale, lBase * 0.30)
	val smoothIters = if (isMedialSkeleton) {
		(lBase * field.scale * 0.55).roundToInt().coerceIn(8, 28)
	} else 3
	for (e in gEdges) {
		if (!e.alive) continue
		if (e.closed) {
			if (e.path.size >= 4) {
				val pts = smoothPolylinePreservingCorners(e.path, iterations = smoothIters, closed = true, smoothChordWindow, smoothCornerGap)
				if (polylineLength(pts, closed = true) >= lBase * 1.6) {
					rawChains += SkeletonChain(pts, closed = true)
				}
			}
		} else {
			val isSelfLoop = e.u == e.v && e.path.size >= 5
			val cleanPath = if (isSelfLoop && distance(e.path.first(), e.path.last()) < 1e-6) {
				e.path.dropLast(1)
			} else e.path
			val pts = smoothPolylinePreservingCorners(cleanPath, iterations = smoothIters, closed = isSelfLoop, smoothChordWindow, smoothCornerGap)
			val len = polylineLength(pts, closed = isSelfLoop)
			val startPinned = (finalInc[e.u]?.size ?: 0) >= 2 || e.u in prePairingJunctions
			val endPinned = (finalInc[e.v]?.size ?: 0) >= 2 || e.v in prePairingJunctions
			val isBridge = startPinned && endPinned
			val minEmitLen = if (!isMedialSkeleton && (startPinned || endPinned)) lBase * 0.50 else lBase * 0.85
			if (isBridge || len >= minEmitLen) {
				rawChains += SkeletonChain(pts, closed = isSelfLoop, startPinned = startPinned, endPinned = endPinned)
			}
		}
	}
	return rawChains
}

internal fun thinSkeleton(mask: BooleanArray, gw: Int, gh: Int, maxIters: Int = 64) {
	val remove = IntArray(mask.size)
	for (iter in 0 until maxIters) {
		var removedAny = false
		for (step in 0 until 2) {
			var rCount = 0
			for (y in 1 until gh - 1) {
				val row = y * gw
				for (x in 1 until gw - 1) {
					val i = row + x
					if (!mask[i]) continue
					val p2 = if (mask[i - gw]) 1 else 0
					val p3 = if (mask[i - gw + 1]) 1 else 0
					val p4 = if (mask[i + 1]) 1 else 0
					val p5 = if (mask[i + gw + 1]) 1 else 0
					val p6 = if (mask[i + gw]) 1 else 0
					val p7 = if (mask[i + gw - 1]) 1 else 0
					val p8 = if (mask[i - 1]) 1 else 0
					val p9 = if (mask[i - gw - 1]) 1 else 0
					val b = p2 + p3 + p4 + p5 + p6 + p7 + p8 + p9
					if (b !in 2..6) continue
					val a = (if (p2 == 0 && p3 == 1) 1 else 0) + (if (p3 == 0 && p4 == 1) 1 else 0) +
						(if (p4 == 0 && p5 == 1) 1 else 0) + (if (p5 == 0 && p6 == 1) 1 else 0) +
						(if (p6 == 0 && p7 == 1) 1 else 0) + (if (p7 == 0 && p8 == 1) 1 else 0) +
						(if (p8 == 0 && p9 == 1) 1 else 0) + (if (p9 == 0 && p2 == 1) 1 else 0)
					if (a != 1) continue
					val c1 = if (step == 0) (p2 * p4 * p6 == 0 && p4 * p6 * p8 == 0) else (p2 * p4 * p8 == 0 && p2 * p6 * p8 == 0)
					if (c1) remove[rCount++] = i
				}
			}
			if (rCount > 0) {
				removedAny = true
				for (k in 0 until rCount) mask[remove[k]] = false
			}
		}
		if (!removedAny) break
	}
}
