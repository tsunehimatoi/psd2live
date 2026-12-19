package io.github.psd2live.core.mesh

import io.github.psd2live.codec.art.AlphaContour
import io.github.psd2live.codec.art.BinaryAlphaMask
import io.github.psd2live.core.MeshWrap
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class PslgLoopKind { OuterIsland, InnerLake, MaterialPatch }
internal enum class PslgStrokeKind { AlphaGroove, ColorRidge }

internal class PslgClosedLoop(
	val kind: PslgLoopKind,
	val vertices: IntArray,
	val isSharp: BooleanArray,
)

internal class PslgOpenStroke(
	val kind: PslgStrokeKind,
	val vertices: IntArray,
)

/** Planar straight-line graph of one layer: closed silhouette loops and semantic internal lines. */
internal class PslgGraph(
	/** Coordinates in the normalized working space [0, 1]^2; multiply by [scale] for working pixels. */
	val positions: List<Point>,
	val loops: List<PslgClosedLoop>,
	val strokes: List<PslgOpenStroke>,
	val scale: Double,
)

/**
 * Dimensionless hyper-parameters (ArtMesh Structural PSLG Specification v1.0, Section 7.1).
 * Every threshold and scale is a dimensionless ratio of opacity mass, foreground area, or Oklab contrast.
 */
internal data class PslgParameters(
	val islandMassRatio: Double = 0.0035,
	val lakeVolumeRatio: Double = 0.0020,
	val noiseFloor: Double = 0.008,
	val featherFoot: Double = 0.015,
	val solidAlpha: Double = 0.15,
	val grooveSigma: Double = 0.004,
	val strokeThreshold: Double = 0.45,
	val snapRadius: Double = 0.035,
	val outerFidelity: Double = 1.0,
	val innerFidelity: Double = 1.0,
	val outerErrorCap: Double = 0.025,
	val innerErrorCap: Double = 0.040,
	val sharpAngleDegrees: Double = 38.0,
	val bilateralSpatial: Double = 0.005,
	val bilateralRange: Double = 0.04,
	val lightnessWeight: Double = 1.5,
	/** Perceptual Oklab contrast floors so flat-painted regions and micro-glints stay clean (Axiom 4). */
	val colorNoiseFloor: Double = 0.042,
	val colorRidgeFloor: Double = 0.028,
	val colorNormFloor: Double = 0.018,
)

/** A closed boundary loop in working pixel coordinates after extraction/decimation. */
internal class PslgLoopGeometry(
	val kind: PslgLoopKind,
	val island: Int,
	val points: List<Point>,
)

internal class PslgStrokeGeometry(
	val kind: PslgStrokeKind,
	val island: Int,
	val points: List<Point>,
	val closed: Boolean,
	val energy: Double,
)

internal class PslgInternalLines(
	val strokes: List<PslgStrokeGeometry>,
	val patches: List<PslgStrokeGeometry>,
)

internal class PslgExtraction private constructor(
	val width: Int,
	val height: Int,
	val scale: Double,
	val roiX: Int,
	val roiY: Int,
	val roiW: Int,
	val roiH: Int,
	val rgba: ByteArray,
	/** Alpha values inside the active ROI (size roiW * roiH). */
	val alpha: DoubleArray,
	/** Solid domain mask inside the active ROI (size roiW * roiH). */
	val solidDomain: BooleanArray,
	val fgAreaPixels: Double,
	val rawLoops: List<PslgLoopGeometry>,
	val reefCentroids: List<Point>,
	val coverAllAlpha: Boolean,
) {
	private class RawSkeletonCache(val kind: PslgStrokeKind, val chains: List<PslgSkeleton.Chain>)

	private var fieldsCache: PslgFields.Result? = null
	private var fieldsCacheParams: PslgParameters? = null
	private var skeletonCache: List<RawSkeletonCache>? = null
	private var skeletonCacheParams: PslgParameters? = null

	private fun fields(params: PslgParameters): PslgFields.Result {
		val cached = fieldsCache
		if (cached != null && fieldsCacheParams == params) return cached
		return PslgFields.compute(this, params).also { fieldsCache = it; fieldsCacheParams = params }
	}

	private fun skeletons(params: PslgParameters): List<RawSkeletonCache> {
		val cached = skeletonCache
		if (cached != null && skeletonCacheParams == params) return cached
		val computed = fields(params)
		val list = ArrayList<RawSkeletonCache>(2)
		computed.groove?.let { list += RawSkeletonCache(PslgStrokeKind.AlphaGroove, PslgSkeleton.extractChains(it, fgAreaPixels, params)) }
		computed.color?.let { list += RawSkeletonCache(PslgStrokeKind.ColorRidge, PslgSkeleton.extractChains(it, fgAreaPixels, params)) }
		skeletonCache = list
		skeletonCacheParams = params
		return list
	}

	internal fun fieldsForTests(params: PslgParameters) = fields(params)

	/**
	 * Stage 3.1: Decimate all outer island and inner lake loops together in one global min-heap
	 * with zero-clipping collapse operators and resolution-invariant Kneedle auto-budgeting.
	 */
	fun decimateBoundaryLoops(
		params: PslgParameters,
		gamma: Double = params.outerFidelity,
		exactTolerance: Double = 1.0,
	): List<PslgLoopGeometry> {
		if (rawLoops.isEmpty()) return emptyList()
		val fixed = ArrayList<PslgLoopGeometry>()
		val toDecimate = ArrayList<PslgLoopGeometry>()
		for (loop in rawLoops) {
			if (coverAllAlpha && loop.kind == PslgLoopKind.InnerLake) fixed += loop else toDecimate += loop
		}
		if (toDecimate.isEmpty()) return fixed
		val decimated = decimateOuterLoopsGlobal(
			loops = toDecimate,
			pinnedPerLoop = toDecimate.map { BooleanArray(it.points.size) },
			fgArea = fgAreaPixels,
			gamma = gamma,
			errorCap = params.outerErrorCap,
			fixedLoops = fixed.map { it.points },
			reefPoints = reefCentroids,
			exactMode = coverAllAlpha,
			exactTolerance = exactTolerance,
		)
		val combined = ArrayList<PslgLoopGeometry>(decimated.size + fixed.size)
		combined += decimated
		combined += fixed
		val islands = combined.map { it.island }.distinct().sorted()
		val ordered = ArrayList<PslgLoopGeometry>(combined.size)
		for (island in islands) {
			for (loop in combined) if (loop.island == island && loop.kind == PslgLoopKind.OuterIsland) ordered += loop
			for (loop in combined) if (loop.island == island && loop.kind == PslgLoopKind.InnerLake) ordered += loop
		}
		return ordered
	}

	/** Stage 2 + 3.2: Extract, T-snap, deduplicate and Kneedle-decimate internal strokes and material patches. */
	fun extractInternalLines(boundaryLoops: List<PslgLoopGeometry>, params: PslgParameters): PslgInternalLines {
		if (solidDomain.none { it }) return PslgInternalLines(emptyList(), emptyList())
		val boundary = boundaryLoops.filter { it.kind != PslgLoopKind.MaterialPatch }
		if (boundary.isEmpty()) return PslgInternalLines(emptyList(), emptyList())

		val lengthScale = sqrt(fgAreaPixels).coerceAtLeast(1e-9)
		val minimumLength = 0.05 * lengthScale
		val sampleStep = 0.008 * lengthScale
		val boundaryByIsland = boundary.groupBy { it.island }
		val outerLoops = boundary.filter { it.kind == PslgLoopKind.OuterIsland }

		val candidates = ArrayList<PslgStrokeGeometry>()
		for (group in skeletons(params)) {
			for (chain in group.chains) {
				if (chain.energy < 1e-9) continue
				val rawPoints = chain.points
				val probe = rawPoints[rawPoints.size / 2]
				var owner = outerLoops.firstOrNull { pointInPolygon(probe, it.points) }
				if (owner == null) {
					owner = outerLoops.firstOrNull { loop -> rawPoints.any { pointInPolygon(it, loop.points) } }
				}
				if (owner == null) continue
				val loops = boundaryByIsland[owner.island].orEmpty()
				val clipped = clipToDomain(rawPoints, chain.closed, loops)
				for (piece in clipped) {
					val pts = piece.first; val closed = piece.second
					if (closed && pts.size < 4) continue
					if (!closed && pts.size < 2) continue
					val pieceLen = polylineLength(pts, closed)
					if (pieceLen < minimumLength) continue
					val sampled = smoothChain(resamplePolyline(pts, closed, sampleStep), closed, 3)
					if ((closed && sampled.size < 4) || (!closed && sampled.size < 2)) continue
					candidates += PslgStrokeGeometry(group.kind, owner.island, sampled, closed, chain.energy)
				}
			}
		}
		if (candidates.isEmpty()) return PslgInternalLines(emptyList(), emptyList())
		return finishInternalLines(candidates, boundary, boundaryByIsland, params)
	}

	private fun finishInternalLines(
		candidates: List<PslgStrokeGeometry>,
		boundary: List<PslgLoopGeometry>,
		boundaryByIsland: Map<Int, List<PslgLoopGeometry>>,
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
		val decimated = decimateInnerLines(deduped, boundary, boundaryByIsland, params.innerFidelity, params.innerErrorCap, fgAreaPixels)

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

	private fun smoothChain(points: List<Point>, closed: Boolean, passes: Int): List<Point> {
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

	private fun clipToDomain(points: List<Point>, closed: Boolean, loops: List<PslgLoopGeometry>): List<Pair<List<Point>, Boolean>> {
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

	companion object {
		private const val CROSS_EPS = 1e-10

		/**
		 * Stage 1: Persistent homology Max-Tree (islands & saddle cutting) + Min-Tree (lakes vs sponge pores)
		 * + zero-clipping contour extraction inside the tight active ROI.
		 */
		fun extract(
			width: Int,
			height: Int,
			rgba: ByteArray,
			alphaThreshold: Int,
			coverAllAlpha: Boolean,
			wrapRadius: Double,
			params: PslgParameters = PslgParameters(),
		): PslgExtraction? {
			if (width <= 0 || height <= 0 || rgba.size.toLong() < width.toLong() * height * 4) return null

			var minX = width; var maxX = -1; var minY = height; var maxY = -1
			var totalMass = 0.0
			for (y in 0 until height) {
				val row = y * width
				for (x in 0 until width) {
					val a8 = rgba[(row + x) * 4 + 3].toInt() and 0xff
					if (a8 > 0) {
						totalMass += a8 / 255.0
						if (x < minX) minX = x
						if (x > maxX) maxX = x
						if (y < minY) minY = y
						if (y > maxY) maxY = y
					}
				}
			}
			if (maxX < minX || totalMass <= 1e-9) return null

			val pad = max(2, ceil(wrapRadius).toInt() + 2)
			val roiX = max(0, minX - pad)
			val roiY = max(0, minY - pad)
			val roiMaxX = min(width - 1, maxX + pad)
			val roiMaxY = min(height - 1, maxY + pad)
			val roiW = roiMaxX - roiX + 1
			val roiH = roiMaxY - roiY + 1
			val roiN = roiW * roiH

			val roiAlpha8 = IntArray(roiN)
			val roiAlpha = DoubleArray(roiN)
			for (ly in 0 until roiH) {
				val gRow = (roiY + ly) * width
				val rRow = ly * roiW
				for (lx in 0 until roiW) {
					val a8 = rgba[(gRow + roiX + lx) * 4 + 3].toInt() and 0xff
					roiAlpha8[rRow + lx] = a8
					roiAlpha[rRow + lx] = a8 / 255.0
				}
			}

			val foot = if (coverAllAlpha) 0.5 / 255.0 else max(params.featherFoot, alphaThreshold / 255.0)
			val foot8 = if (coverAllAlpha) 0 else floor(foot * 255.0 + 1e-9).toInt()
			val noiseFloor = if (coverAllAlpha) 0.0 else min(params.noiseFloor, foot * 0.5)
			val noiseFloor8 = if (coverAllAlpha) 0 else floor(noiseFloor * 255.0 + 1e-9).toInt()

			val workAlpha = roiAlpha.copyOf()
			val workAlpha8 = roiAlpha8.copyOf()
			if (wrapRadius > 0.0) {
				val mask = BinaryAlphaMask(roiW, roiH)
				var any = false
				for (ly in 0 until roiH) {
					val rRow = ly * roiW
					for (lx in 0 until roiW) {
						if (if (coverAllAlpha) roiAlpha8[rRow + lx] > 0 else roiAlpha[rRow + lx] > foot) {
							mask.add(lx, ly); any = true
						}
					}
				}
				if (!any) return null
				MeshWrap.close(mask, wrapRadius)
				val closedLevel = min(1.0, foot + 1.0 / 255.0)
				val closedLevel8 = min(255, foot8 + 1)
				for (ly in 0 until roiH) {
					val rRow = ly * roiW
					for (lx in 0 until roiW) {
						val idx = rRow + lx
						if (mask.isOpaque(lx, ly) && workAlpha[idx] <= foot) {
							workAlpha[idx] = closedLevel
							workAlpha8[idx] = max(workAlpha8[idx], closedLevel8)
						}
					}
				}
			}

			val finalMask = BooleanArray(roiN)
			val reefs = ArrayList<Point>()

			if (coverAllAlpha) {
				var any = false
				for (i in 0 until roiN) if (workAlpha8[i] > 0) { finalMask[i] = true; any = true }
				if (!any) return null
			} else {
				// ---- 3.1.1: Najman-Couprie 8-connected Max-Tree (O(N) 256-bucket counting sort) ----
				val counts = IntArray(256)
				var activeTotal = 0
				for (i in 0 until roiN) {
					val a8 = workAlpha8[i]
					if (a8 > noiseFloor8) { counts[a8]++; activeTotal++ }
				}
				if (activeTotal == 0) return null

				val offsets = IntArray(257)
				for (a8 in 255 downTo 0) offsets[a8] = offsets[a8 + 1] + counts[a8]
				// Bucket a8 occupies [offsets[a8 + 1] .. offsets[a8]).
				val writePos = IntArray(256) { offsets[it + 1] }
				val sorted = IntArray(activeTotal)
				for (i in 0 until roiN) {
					val a8 = workAlpha8[i]
					if (a8 > noiseFloor8) sorted[writePos[a8]++] = i
				}

				val parent = IntArray(roiN) { -1 }
				val compArea = IntArray(roiN)
				val compVol = DoubleArray(roiN)
				val compLevel = DoubleArray(roiN)

				fun find(x0: Int): Int {
					var x = x0
					while (parent[x] != x) x = parent[x]
					var cur = x0
					while (cur != x) {
						val next = parent[cur]
						parent[cur] = x
						cur = next
					}
					return x
				}

				fun flushVol(root: Int, level: Double) {
					val diff = compLevel[root] - level
					if (diff > 0.0) {
						compVol[root] += compArea[root] * diff
						compLevel[root] = level
					}
				}

				val dx8 = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
				val dy8 = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
				val islandThreshold = params.islandMassRatio * totalMass

				for (a8 in 255 downTo noiseFloor8 + 1) {
					val start = offsets[a8 + 1]
					val end = offsets[a8]
					if (start == end) continue
					val currAlpha = a8 / 255.0
					for (pos in start until end) {
						val p = sorted[pos]
						parent[p] = p
						compArea[p] = 1
						compVol[p] = 0.0
						compLevel[p] = currAlpha
						val px = p % roiW; val py = p / roiW
						var rp = p
						for (k in 0 until 8) {
							val nx = px + dx8[k]; val ny = py + dy8[k]
							if (nx !in 0 until roiW || ny !in 0 until roiH) continue
							val q = ny * roiW + nx
							if (parent[q] < 0) continue
							val rq = find(q)
							if (rp == rq) continue
							flushVol(rp, currAlpha)
							flushVol(rq, currAlpha)
							// Saddle-cut rule (Spec 3.1.1): two valid islands meeting below featherFoot stay separate.
							if (currAlpha < foot && compVol[rp] >= islandThreshold && compVol[rq] >= islandThreshold) {
								continue
							}
							if (compArea[rp] < compArea[rq]) {
								parent[rp] = rq
								compArea[rq] += compArea[rp]
								compVol[rq] += compVol[rp]
								compLevel[rq] = currAlpha
								rp = rq
							} else {
								parent[rq] = rp
								compArea[rp] += compArea[rq]
								compVol[rp] += compVol[rq]
								compLevel[rp] = currAlpha
							}
						}
					}
				}

				// Flush all surviving roots down to noiseFloor and select valid islands vs offshore reefs.
				val survivingRoot = BooleanArray(roiN)
				val reefSumX = DoubleArray(roiN)
				val reefSumY = DoubleArray(roiN)
				val reefCount = IntArray(roiN)
				var anySurviving = false
				var bestRoot = -1
				var bestVol = -1.0
				for (i in 0 until roiN) {
					if (parent[i] == i) {
						flushVol(i, noiseFloor)
						if (compVol[i] > bestVol) { bestVol = compVol[i]; bestRoot = i }
						if (compVol[i] >= islandThreshold) {
							survivingRoot[i] = true
							anySurviving = true
						}
					}
				}
				if (!anySurviving) {
					if (bestRoot >= 0 && bestVol > 0.0) survivingRoot[bestRoot] = true else return null
				}

				var anyFoot = false
				for (i in 0 until roiN) {
					if (parent[i] < 0) continue
					val r = find(i)
					if (survivingRoot[r]) {
						if (workAlpha[i] > foot) { finalMask[i] = true; anyFoot = true }
					} else if (workAlpha[i] > foot) {
						reefSumX[r] += roiX + (i % roiW) + 0.5
						reefSumY[r] += roiY + (i / roiW) + 0.5
						reefCount[r]++
					}
				}
				if (!anyFoot) return null
				val reefTrackFloor = islandThreshold * 0.1
				for (i in 0 until roiN) {
					if (parent[i] == i && !survivingRoot[i] && reefCount[i] > 0 && compVol[i] >= reefTrackFloor) {
						reefs += Point(reefSumX[i] / reefCount[i], reefSumY[i] / reefCount[i])
					}
				}

				// ---- 3.1.3: 4-connected dual Min-Tree for internal lakes vs sponge micropores ----
				filterHolesMinTree(roiW, roiH, finalMask, workAlpha, workAlpha8, foot, foot8, totalMass, params.lakeVolumeRatio)
			}

			// ---- 3.2: Zero-clipping contour extraction (unblurred Marching Squares or exact pixel corners) ----
			val rawRings = ArrayList<Pair<List<Point>, Boolean>>()
			if (coverAllAlpha) {
				val finalBinary = BinaryAlphaMask(roiW, roiH)
				for (ly in 0 until roiH) {
					val rRow = ly * roiW
					for (lx in 0 until roiW) if (finalMask[rRow + lx]) finalBinary.add(lx, ly)
				}
				for (contour in finalBinary.contours()) {
					val pts = pointsOf(contour, roiX.toDouble(), roiY.toDouble())
					if (pts.size < 3) continue
					for (part in splitTouchingLoop(pts)) {
						if (part.size < 3) continue
						val area = signedAreaTwice(part)
						if (abs(area) < 1e-9) continue
						rawRings += part to (area > 0.0)
					}
				}
			} else {
				for ((ring, outer) in marchingRings(roiW, roiH, roiX, roiY, finalMask, workAlpha, foot)) {
					val clipped = clipToBounds(ring, width.toDouble(), height.toDouble())
					if (clipped.size >= 3) rawRings += clipped to outer
				}
				// Drop sub-pixel marching-squares / border-clipping dust so Max-Tree & Min-Tree filters are preserved.
				val totalOuterArea = rawRings.filter { it.second }.sumOf { abs(signedAreaTwice(it.first)) * 0.5 }
				val minOuterArea = max(2.0, totalOuterArea * params.islandMassRatio * 0.25)
				val minLakeArea = max(2.0, totalOuterArea * params.lakeVolumeRatio * 0.25)
				rawRings.removeAll { (pts, isOuter) ->
					val a = abs(signedAreaTwice(pts)) * 0.5
					a < if (isOuter) minOuterArea else minLakeArea
				}
			}
			if (rawRings.none { it.second }) return null

			// Assign inner lakes to their tightest enclosing outer island and compute net foreground area A_fg.
			var islandIndex = 0
			val outerIslands = HashMap<Int, Int>()
			val rawLoops = ArrayList<PslgLoopGeometry>()
			for ((i, ring) in rawRings.withIndex()) {
				if (ring.second) {
					outerIslands[i] = islandIndex
					rawLoops += PslgLoopGeometry(PslgLoopKind.OuterIsland, islandIndex, ring.first)
					islandIndex++
				}
			}
			for ((i, ring) in rawRings.withIndex()) {
				if (ring.second) continue
				val probe = ring.first.first()
				var owner = -1
				var ownerArea = Double.POSITIVE_INFINITY
				for ((j, outer) in rawRings.withIndex()) {
					if (!outer.second) continue
					if (pointInPolygon(probe, outer.first)) {
						val area = abs(signedAreaTwice(outer.first))
						if (area < ownerArea) { ownerArea = area; owner = outerIslands[j]!! }
					}
				}
				if (owner >= 0) rawLoops += PslgLoopGeometry(PslgLoopKind.InnerLake, owner, ring.first)
			}
			val ordered = ArrayList<PslgLoopGeometry>(rawLoops.size)
			for (island in 0 until islandIndex) {
				for (l in rawLoops) if (l.island == island && l.kind == PslgLoopKind.OuterIsland) ordered += l
				for (l in rawLoops) if (l.island == island && l.kind == PslgLoopKind.InnerLake) ordered += l
			}
			if (ordered.isEmpty()) return null

			var fgArea = 0.0
			for (loop in ordered) {
				val area = signedAreaTwice(loop.points) * 0.5
				fgArea += if (loop.kind == PslgLoopKind.OuterIsland) abs(area) else -abs(area)
			}
			fgArea = fgArea.coerceAtLeast(1.0)
			val solidAlpha = max(params.solidAlpha, foot)
			val solid = BooleanArray(roiN) { finalMask[it] && roiAlpha[it] > solidAlpha }
			return PslgExtraction(
				width = width,
				height = height,
				scale = max(width, height).toDouble(),
				roiX = roiX,
				roiY = roiY,
				roiW = roiW,
				roiH = roiH,
				rgba = rgba,
				alpha = roiAlpha,
				solidDomain = solid,
				fgAreaPixels = fgArea,
				rawLoops = ordered,
				reefCentroids = reefs,
				coverAllAlpha = coverAllAlpha,
			)
		}

		/**
		 * Exact 4-connected dual Min-Tree over (1 - alpha) (ascending alpha sweep) to compute each internal
		 * cavity's persistent hole volume integral ∫[α_min .. α_rim] Area(h_α) dα / M_total (Spec Section 3.1.3).
		 */
		private fun filterHolesMinTree(
			w: Int,
			h: Int,
			finalMask: BooleanArray,
			alpha: DoubleArray,
			alpha8: IntArray,
			foot: Double,
			foot8: Int,
			totalMass: Double,
			lakeVolumeRatio: Double,
		) {
			val n = w * h
			val compOf = IntArray(n) { -1 }
			val stack = IntArray(n)
			val compPixels = ArrayList<IntArray>()
			val compTouchesBorder = ArrayList<Boolean>()
			val compMinAlpha = ArrayList<Double>()
			val hx = intArrayOf(1, -1, 0, 0)
			val hy = intArrayOf(0, 0, 1, -1)

			// 1) Identify 4-connected complement components of finalMask using one shared stack.
			for (start in 0 until n) {
				if (finalMask[start] || compOf[start] >= 0) continue
				val id = compPixels.size
				var top = 0
				stack[top++] = start
				compOf[start] = id
				val list = ArrayList<Int>()
				var touchesBorder = false
				var minA = 1.0
				while (top > 0) {
					val p = stack[--top]
					list += p
					val px = p % w; val py = p / w
					if (px == 0 || py == 0 || px == w - 1 || py == h - 1) touchesBorder = true
					val a = alpha[p]
					if (a < minA) minA = a
					for (k in 0..3) {
						val nx = px + hx[k]; val ny = py + hy[k]
						if (nx !in 0 until w || ny !in 0 until h) continue
						val q = ny * w + nx
						if (!finalMask[q] && compOf[q] < 0) {
							compOf[q] = id
							stack[top++] = q
						}
					}
				}
				compPixels += list.toIntArray()
				compTouchesBorder += touchesBorder
				compMinAlpha += minA
			}
			val holeCount = compPixels.size
			if (holeCount == 0 || compTouchesBorder.all { it }) return

			// 2) Ascending 256-bucket Min-Tree over all ROI pixels.
			val counts = IntArray(256)
			val level8 = IntArray(n) { i -> if (finalMask[i]) alpha8[i] else min(alpha8[i], foot8) }
			for (i in 0 until n) counts[level8[i]]++
			val offsets = IntArray(257)
			for (a8 in 0..255) offsets[a8 + 1] = offsets[a8] + counts[a8]
			val writePos = IntArray(256) { offsets[it] }
			val sorted = IntArray(n)
			for (i in 0 until n) sorted[writePos[level8[i]]++] = i

			val parent = IntArray(n) { -1 }
			val area = IntArray(n)
			val volume = DoubleArray(n)
			val lastLevel = DoubleArray(n)
			val touchesSea = BooleanArray(n)
			val repHole = IntArray(n) { -1 }
			val holePersistentVol = DoubleArray(holeCount)
			val holeSettled = BooleanArray(holeCount)

			fun find(x0: Int): Int {
				var x = x0
				while (parent[x] != x) x = parent[x]
				var cur = x0
				while (cur != x) {
					val next = parent[cur]
					parent[cur] = x
					cur = next
				}
				return x
			}

			fun flush(root: Int, curr: Double) {
				val diff = curr - lastLevel[root]
				if (diff > 0.0) {
					volume[root] += area[root] * diff
					lastLevel[root] = curr
				}
			}

			for (a8 in 0..255) {
				val start = offsets[a8]
				val end = offsets[a8 + 1]
				if (start == end) continue
				val currAlpha = a8 / 255.0
				for (pos in start until end) {
					val p = sorted[pos]
					parent[p] = p
					area[p] = 1
					volume[p] = 0.0
					lastLevel[p] = currAlpha
					val cid = compOf[p]
					val px = p % w; val py = p / w
					val border = px == 0 || py == 0 || px == w - 1 || py == h - 1
					touchesSea[p] = border || (cid >= 0 && compTouchesBorder[cid])
					repHole[p] = if (cid >= 0 && !compTouchesBorder[cid]) cid else -1

					var rp = p
					for (k in 0..3) {
						val nx = px + hx[k]; val ny = py + hy[k]
						if (nx !in 0 until w || ny !in 0 until h) continue
						val q = ny * w + nx
						if (parent[q] < 0) continue
						val rq = find(q)
						if (rp == rq) continue
						flush(rp, currAlpha)
						flush(rq, currAlpha)

						val seaP = touchesSea[rp]; val seaQ = touchesSea[rq]
						if (seaP != seaQ) {
							val seaRoot = if (seaP) rp else rq
							val holeRoot = if (seaP) rq else rp
							val hid = repHole[holeRoot]
							if (hid >= 0 && !holeSettled[hid]) {
								holePersistentVol[hid] = volume[holeRoot]
								holeSettled[hid] = true
							}
							parent[holeRoot] = seaRoot
							area[seaRoot] += area[holeRoot]
							touchesSea[seaRoot] = true
							rp = seaRoot
						} else if (seaP) {
							if (area[rp] < area[rq]) {
								parent[rp] = rq; area[rq] += area[rp]; rp = rq
							} else {
								parent[rq] = rp; area[rp] += area[rq]
							}
						} else {
							// Two interior cavities meet at an internal saddle (Elder Rule: deeper/larger absorbs).
							val keepP = when {
								repHole[rp] >= 0 && repHole[rq] < 0 -> true
								repHole[rp] < 0 && repHole[rq] >= 0 -> false
								else -> volume[rp] >= volume[rq]
							}
							val big = if (keepP) rp else rq
							val small = if (keepP) rq else rp
							val smallHid = repHole[small]
							if (smallHid >= 0 && smallHid != repHole[big] && !holeSettled[smallHid]) {
								holePersistentVol[smallHid] = volume[small]
								holeSettled[smallHid] = true
							}
							parent[small] = big
							area[big] += area[small]
							volume[big] += volume[small]
							lastLevel[big] = currAlpha
							rp = big
						}
					}
				}
			}

			val lakeThreshold = lakeVolumeRatio * totalMass
			for (hid in 0 until holeCount) {
				if (compTouchesBorder[hid]) continue
				val keep = compMinAlpha[hid] < foot && holePersistentVol[hid] >= lakeThreshold
				if (!keep) {
					for (p in compPixels[hid]) finalMask[p] = true
				}
			}
		}

		private fun polylineLength(points: List<Point>, closed: Boolean): Double {
			var sum = 0.0
			val count = if (closed) points.size else points.size - 1
			for (i in 0 until count) sum += distance(points[i], points[(i + 1) % points.size])
			return sum
		}

		private fun resamplePolyline(points: List<Point>, closed: Boolean, spacing: Double): List<Point> {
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

		/** Zero-clipping Marching Squares over the active ROI at α = level (Spec Section 3.2). */
		private fun marchingRings(
			roiW: Int,
			roiH: Int,
			roiX: Int,
			roiY: Int,
			mask: BooleanArray,
			alpha: DoubleArray,
			level: Double,
		): List<Pair<List<Point>, Boolean>> {
			val eps = max(1e-5, level * 1e-4)
			val base = DoubleArray(roiW * roiH) { i ->
				if (mask[i]) max(alpha[i], level + eps) else min(alpha[i], level - eps)
			}
			// A tiny 1-pixel [0.085, 0.83, 0.085] separable kernel (~0.45px sigma) wraps hard 1->0 pixel-square
			// corners without inflating feathered silhouettes or blurring across resolutions.
			val field = smooth3x3(base, roiW, roiH)
			fun value(ix: Int, iy: Int): Double =
				if (ix < 0 || ix >= roiW || iy < 0 || iy >= roiH) 0.0 else field[iy * roiW + ix]

			val quantum = 1e5
			fun keyOf(x: Double, y: Double): Long {
				val qx = (x * quantum).roundToInt().toLong()
				val qy = (y * quantum).roundToInt().toLong()
				return (qx shl 32) xor (qy and 0xffffffffL)
			}
			val points = HashMap<Long, Point>()
			val adjacency = HashMap<Long, MutableList<Long>>()
			fun crossing(ax: Double, ay: Double, av: Double, bx: Double, by: Double, bv: Double): Long {
				val denom = bv - av
				val t = if (abs(denom) < 1e-15) 0.5 else ((level - av) / denom).coerceIn(0.0, 1.0)
				val x = ax + (bx - ax) * t; val y = ay + (by - ay) * t
				val key = keyOf(x, y)
				points.putIfAbsent(key, Point(x, y))
				return key
			}
			fun link(a: Long, b: Long) {
				if (a == b) return
				adjacency.getOrPut(a) { ArrayList(2) } += b
				adjacency.getOrPut(b) { ArrayList(2) } += a
			}

			for (cy in -1 until roiH) {
				val y0 = roiY + cy + 0.5
				val y1 = y0 + 1.0
				for (cx in -1 until roiW) {
					val v00 = value(cx, cy); val v10 = value(cx + 1, cy)
					val v11 = value(cx + 1, cy + 1); val v01 = value(cx, cy + 1)
					val bits = (if (v00 > level) 1 else 0) or (if (v10 > level) 2 else 0) or
						(if (v11 > level) 4 else 0) or (if (v01 > level) 8 else 0)
					if (bits == 0 || bits == 15) continue
					val x0 = roiX + cx + 0.5
					val x1 = x0 + 1.0
					var bottom = -1L; var right = -1L; var top = -1L; var left = -1L
					fun edgeBottom(): Long { if (bottom == -1L) bottom = crossing(x0, y0, v00, x1, y0, v10); return bottom }
					fun edgeRight(): Long { if (right == -1L) right = crossing(x1, y0, v10, x1, y1, v11); return right }
					fun edgeTop(): Long { if (top == -1L) top = crossing(x0, y1, v01, x1, y1, v11); return top }
					fun edgeLeft(): Long { if (left == -1L) left = crossing(x0, y0, v00, x0, y1, v01); return left }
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
			}

			val loops = ArrayList<List<Point>>()
			val usedEdges = HashSet<Pair<Long, Long>>(adjacency.size * 2)
			fun edgeKey(a: Long, b: Long): Pair<Long, Long> = if (a < b) a to b else b to a
			for (start in adjacency.keys.sorted()) {
				for (next in adjacency[start].orEmpty()) {
					if (!usedEdges.add(edgeKey(start, next))) continue
					val ring = ArrayList<Point>()
					ring += points.getValue(start)
					var previous = start; var current = next
					while (current != start) {
						ring += points.getValue(current)
						val candidates = adjacency[current] ?: break
						var step: Long? = null
						for (candidate in candidates) {
							if (candidate != previous && usedEdges.add(edgeKey(current, candidate))) {
								step = candidate; break
							}
						}
						if (step == null) break
						previous = current; current = step
					}
					if (ring.size >= 3) loops += ring
				}
			}
			if (loops.isEmpty()) return emptyList()

			val result = ArrayList<Pair<List<Point>, Boolean>>(loops.size)
			for (i in loops.indices) {
				val loop = loops[i]
				if (loop.size < 3) continue
				val probe = loop[0]
				var depth = 0
				for (j in loops.indices) {
					if (j == i) continue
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

		private fun smooth3x3(source: DoubleArray, w: Int, h: Int): DoubleArray {
			val kSide = 0.085
			val kMid = 1.0 - 2.0 * kSide
			val temp = DoubleArray(source.size)
			for (y in 0 until h) {
				val row = y * w
				for (x in 0 until w) {
					val left = if (x > 0) source[row + x - 1] else 0.0
					val right = if (x + 1 < w) source[row + x + 1] else 0.0
					temp[row + x] = left * kSide + source[row + x] * kMid + right * kSide
				}
			}
			val out = DoubleArray(source.size)
			for (y in 0 until h) {
				val row = y * w
				for (x in 0 until w) {
					val up = if (y > 0) temp[row - w + x] else 0.0
					val down = if (y + 1 < h) temp[row + w + x] else 0.0
					out[row + x] = up * kSide + temp[row + x] * kMid + down * kSide
				}
			}
			return out
		}

		private fun clipToBounds(points: List<Point>, width: Double, height: Double): List<Point> {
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

		private fun pointsOf(contour: AlphaContour, offsetX: Double, offsetY: Double): List<Point> {
			val p = contour.points
			return List(p.size / 2) { Point(offsetX + p[it * 2].toDouble(), offsetY + p[it * 2 + 1].toDouble()) }
		}

		private fun splitTouchingLoop(loop: List<Point>): List<List<Point>> {
			val seen = HashMap<Point, Int>()
			for ((index, point) in loop.withIndex()) {
				val previous = seen.put(point, index) ?: continue
				return splitTouchingLoop(loop.subList(previous, index)) +
					splitTouchingLoop(loop.take(previous) + loop.drop(index))
			}
			return listOf(loop)
		}

		// ---- Stage 3.1: Global zero-clipping outer loop decimation with spatial grid guards -----

		private class Node(
			val loopId: Int,
			var pt: Point,
			var prev: Int,
			var next: Int,
			var pinned: Boolean,
			var alive: Boolean = true,
			var version: Int = 0,
		)

		private enum class OpType { CONCAVE_SKIP, CONVEX_MERGE }

		private class HeapItem(
			val cost: Double,
			val type: OpType,
			val curr: Int,
			val next: Int,
			val vStar: Point?,
			val verA: Int,
			val verB: Int,
			val sequence: Int,
		)

		private class AppliedOp(val type: OpType, val curr: Int, val next: Int, val vStar: Point?)
		private class HistoryEntry(val alive: Int, val error: Double, val ops: Int)

		private fun cellKey(cx: Int, cy: Int): Long = (cx.toLong() shl 32) or (cy.toLong() and 0xffffffffL)

		/** Single-loop convenience wrapper preserved for direct unit tests. */
		fun decimateOuterLoop(
			raw: List<Point>,
			pinned: BooleanArray,
			fgArea: Double,
			gamma: Double,
			errorCap: Double,
			fixedLoops: List<List<Point>>,
			reefPoints: List<Point>,
			exactMode: Boolean = false,
			exactTolerance: Double = 1.0,
		): List<Point> {
			if (raw.size <= 3) return raw.toList()
			val out = decimateOuterLoopsGlobal(
				loops = listOf(PslgLoopGeometry(PslgLoopKind.OuterIsland, 0, raw)),
				pinnedPerLoop = listOf(pinned),
				fgArea = fgArea,
				gamma = gamma,
				errorCap = errorCap,
				fixedLoops = fixedLoops,
				reefPoints = reefPoints,
				exactMode = exactMode,
				exactTolerance = exactTolerance,
			)
			return out.firstOrNull()?.points ?: raw.toList()
		}

		/**
		 * Global outer-budget decimation across all outer islands and inner lakes simultaneously
		 * (Spec Sections 5.1 & 5.3) with O(1)-amortized spatial grid collision guards.
		 */
		fun decimateOuterLoopsGlobal(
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

			val nodes = ArrayList<Node>(totalNodes)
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
					nodes += Node(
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

			val heap = PriorityQueue<HeapItem>(compareBy<HeapItem> { it.cost }.thenBy { it.sequence })
			var sequence = 0
			val miterMaxDist = 0.15 * lengthScale

			fun evaluateAndPush(i: Int) {
				val node = nodes[i]
				if (!node.alive || loopAlive[node.loopId] <= 3) return
				val prev = nodes[node.prev].pt; val curr = node.pt; val next = nodes[node.next].pt
				val turn = cross(prev, curr, next)
				// Operator A: Concave or collinear vertex skip (0 clipping).
				if (!node.pinned && turn <= CROSS_EPS) {
					val cost = triArea(prev, curr, next) / denominator
					heap += HeapItem(cost, OpType.CONCAVE_SKIP, i, -1, null, node.version, 0, sequence++)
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
						if (turn > CROSS_EPS && turnNext > CROSS_EPS &&
							!isSharpConcave(nodes[prev2Idx].pt, p0, p1) &&
							!isSharpConcave(p2, p3, nodes[next3Idx].pt)
						) {
							miterIntersection(p0, p1, p2, p3, miterMaxDist)?.let { vStar ->
								val c = triArea(p1, vStar, p2) / denominator
								if (c.isFinite()) {
									heap += HeapItem(c, OpType.CONVEX_MERGE, i, nextIdx, vStar, node.version, nextNode.version, sequence++)
								}
							}
						}
					}
				}
			}

			for (i in nodes.indices) evaluateAndPush(i)

			var aliveCount = nodes.size
			var cumError = 0.0
			val ops = ArrayList<AppliedOp>()
			val history = ArrayList<HistoryEntry>()
			history += HistoryEntry(aliveCount, 0.0, 0)

			val totalPerimeter = loops.sumOf { polylineLength(it.points, true) }
			val nRef = max(loops.size * 4, (totalPerimeter / (0.030 * lengthScale)).roundToInt())
			val effectiveGamma = gamma.coerceAtLeast(0.2)
			val eCap = errorCap / effectiveGamma
			var startErrorOffset = if (aliveCount <= nRef) 0.0 else -1.0
			val tol2 = exactTolerance * exactTolerance

			while (heap.isNotEmpty()) {
				val item = heap.remove()
				if (!exactMode && startErrorOffset >= 0.0 && (cumError - startErrorOffset) > eCap * 1.05 && history.size >= 3) break
				if (item.type == OpType.CONCAVE_SKIP) {
					val curr = item.curr
					val node = nodes[curr]
					if (!node.alive || node.version != item.verA || loopAlive[node.loopId] <= 3) continue
					val prev = node.prev; val next = node.next
					val a = nodes[prev].pt; val b = node.pt; val c = nodes[next].pt
					val turn = cross(a, b, c)
					if (turn > CROSS_EPS) continue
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
					ops += AppliedOp(OpType.CONCAVE_SKIP, curr, -1, null)
					history += HistoryEntry(aliveCount, cumError, ops.size)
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
					ops += AppliedOp(OpType.CONVEX_MERGE, curr, next, vStar)
					history += HistoryEntry(aliveCount, cumError, ops.size)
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
			val finalNodes = ArrayList<Node>(totalNodes)
			for ((loopId, loop) in loops.withIndex()) {
				val pts = loop.points
				val m = pts.size
				val base = finalNodes.size
				for (i in 0 until m) {
					finalNodes += Node(loopId, pts[i], base + (i + m - 1) % m, base + (i + 1) % m, false)
				}
			}
			for (i in 0 until chosenOps) {
				val op = ops[i]
				if (op.type == OpType.CONCAVE_SKIP) {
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
						if (turn <= CROSS_EPS) {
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
							if (cross(b, c, d) > CROSS_EPS) {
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
							if (!merged && cross(pts[prev2], a, b) > CROSS_EPS) {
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
		private fun selectKneedleOps(
			history: List<HistoryEntry>,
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

		private fun triArea(a: Point, b: Point, c: Point) = 0.5 * abs(cross(a, b, c))

		// ---- Stage 3.2: Symmetric inner line decimation + global Kneedle budget ----------------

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

		fun decimateInnerLines(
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
			val history = ArrayList<HistoryEntry>()
			history += HistoryEntry(aliveCount, 0.0, 0)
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
				history += HistoryEntry(aliveCount, cumError, removedOrder.size)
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

		private fun segmentConflicts(a: Point, b: Point, c: Point, d: Point): Boolean {
			if ((a == c && b == d) || (a == d && b == c)) return true
			if (segmentsProperlyIntersect(a, b, c, d)) return true
			if (pointOnSegment(c, a, b) && c != a && c != b) return true
			if (pointOnSegment(d, a, b) && d != a && d != b) return true
			if (pointOnSegment(a, c, d) && a != c && a != d) return true
			if (pointOnSegment(b, c, d) && b != c && b != d) return true
			return false
		}

		// ---- Public graph assembly (Section 2.2) -----------------------------------------------

		fun extractPslg(
			width: Int,
			height: Int,
			rgba: ByteArray,
			alphaThreshold: Int = 8,
			coverAllAlpha: Boolean = false,
			wrapRadius: Double = 0.0,
			params: PslgParameters = PslgParameters(),
		): PslgGraph? {
			val extraction = extract(width, height, rgba, alphaThreshold, coverAllAlpha, wrapRadius, params) ?: return null
			val silhouette = extraction.decimateBoundaryLoops(params)
			if (silhouette.none { it.kind == PslgLoopKind.OuterIsland }) return null
			val internal = extraction.extractInternalLines(silhouette, params)
			val allLoops = ArrayList<PslgLoopGeometry>(silhouette.size + internal.patches.size)
			allLoops += silhouette
			for (patch in internal.patches) allLoops += PslgLoopGeometry(PslgLoopKind.MaterialPatch, patch.island, patch.points)

			val pointIds = HashMap<Point, Int>()
			val positionsPixels = ArrayList<Point>()
			fun idOf(p: Point): Int = pointIds.getOrPut(p) {
				positionsPixels += p
				positionsPixels.size - 1
			}
			val snappedPoints = HashSet<Point>()
			for (stroke in internal.strokes) if (!stroke.closed) {
				snappedPoints += stroke.points.first()
				snappedPoints += stroke.points.last()
			}
			val loops = ArrayList<PslgClosedLoop>(allLoops.size)
			for (loop in allLoops) {
				val vertices = IntArray(loop.points.size) { idOf(loop.points[it]) }
				val sharp = BooleanArray(loop.points.size)
				if (loop.kind == PslgLoopKind.OuterIsland || loop.kind == PslgLoopKind.InnerLake) {
					val m = loop.points.size
					val cosThreshold = cos(Math.toRadians(params.sharpAngleDegrees))
					for (i in 0 until m) {
						val prev = loop.points[(i + m - 1) % m]
						val curr = loop.points[i]
						val next = loop.points[(i + 1) % m]
						val v1x = curr.x - prev.x; val v1y = curr.y - prev.y
						val v2x = next.x - curr.x; val v2y = next.y - curr.y
						val len1 = hypot(v1x, v1y).coerceAtLeast(1e-12)
						val len2 = hypot(v2x, v2y).coerceAtLeast(1e-12)
						val cosTurn = (v1x * v2x + v1y * v2y) / (len1 * len2)
						sharp[i] = curr in snappedPoints || cosTurn < cosThreshold
					}
				}
				loops += PslgClosedLoop(loop.kind, vertices, sharp)
			}
			val strokes = ArrayList<PslgOpenStroke>(internal.strokes.size)
			for (stroke in internal.strokes) {
				strokes += PslgOpenStroke(stroke.kind, IntArray(stroke.points.size) { idOf(stroke.points[it]) })
			}
			val scale = extraction.scale
			return PslgGraph(positionsPixels.map { Point(it.x / scale, it.y / scale) }, loops, strokes, scale)
		}
	}
}
