/** Extracts and decimates layer silhouettes and internal feature lines into a planar straight-line graph (PSLG). */
package io.github.psd2live.core.mesh

import io.github.psd2live.codec.art.BinaryAlphaMask
import io.github.psd2live.core.MeshWrap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class PslgLoopKind { OuterIsland, InnerLake, MaterialPatch }
enum class PslgStrokeKind { AlphaGroove, ColorRidge }

class PslgClosedLoop(
	val kind: PslgLoopKind,
	val vertices: IntArray,
	val isSharp: BooleanArray,
)

class PslgOpenStroke(
	val kind: PslgStrokeKind,
	val vertices: IntArray,
)

/** Planar straight-line graph of one layer: closed silhouette loops and semantic internal lines. */
class PslgGraph(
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
data class PslgParameters(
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
class PslgLoopGeometry(
	val kind: PslgLoopKind,
	val island: Int,
	val points: List<Point>,
)

class PslgStrokeGeometry(
	val kind: PslgStrokeKind,
	val island: Int,
	val points: List<Point>,
	val closed: Boolean,
	val energy: Double,
)

class PslgInternalLines(
	val strokes: List<PslgStrokeGeometry>,
	val patches: List<PslgStrokeGeometry>,
)

class PslgExtraction private constructor(
	val width: Int,
	val height: Int,
	val scale: Double,
	val roiX: Int,
	val roiY: Int,
	val roiW: Int,
	val roiH: Int,
	val rgba: ByteArray,
	/** 8-bit alpha values inside the active ROI (size roiW * roiH); divide via [ALPHA_LUT] for [0, 1]. */
	val alpha8: ByteArray,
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
		return finishInternalLines(candidates, boundary, boundaryByIsland, fgAreaPixels, params)
	}

	companion object {
		val ALPHA_LUT = DoubleArray(256) { it / 255.0 }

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
			var totalMassInt = 0L
			var aIdx = 3
			for (y in 0 until height) {
				var rowMinX = width
				var rowMaxX = -1
				for (x in 0 until width) {
					val a8 = rgba[aIdx].toInt() and 0xff
					aIdx += 4
					if (a8 > 0) {
						totalMassInt += a8
						if (rowMinX == width) rowMinX = x
						rowMaxX = x
					}
				}
				if (rowMaxX >= 0) {
					if (rowMinX < minX) minX = rowMinX
					if (rowMaxX > maxX) maxX = rowMaxX
					if (y < minY) minY = y
					maxY = y
				}
			}
			val totalMass = totalMassInt / 255.0
			if (maxX < minX || totalMass <= 1e-9) return null

			val pad = max(2, ceil(wrapRadius).toInt() + 2)
			val roiX = max(0, minX - pad)
			val roiY = max(0, minY - pad)
			val roiMaxX = min(width - 1, maxX + pad)
			val roiMaxY = min(height - 1, maxY + pad)
			val roiW = roiMaxX - roiX + 1
			val roiH = roiMaxY - roiY + 1
			val roiN = roiW * roiH
			val roiAlpha8 = ByteArray(roiN)
			for (ly in 0 until roiH) {
				var gIdx = ((roiY + ly) * width + roiX) * 4 + 3
				val rRow = ly * roiW
				for (lx in 0 until roiW) {
					roiAlpha8[rRow + lx] = rgba[gIdx]
					gIdx += 4
				}
			}

			val foot = if (coverAllAlpha) 0.5 / 255.0 else max(params.featherFoot, alphaThreshold / 255.0)
			val foot8 = if (coverAllAlpha) 0 else floor(foot * 255.0 + 1e-9).toInt()
			val noiseFloor = if (coverAllAlpha) 0.0 else min(params.noiseFloor, foot * 0.5)
			val noiseFloor8 = if (coverAllAlpha) 0 else floor(noiseFloor * 255.0 + 1e-9).toInt()

			val workAlpha: DoubleArray?
			val workAlpha8: ByteArray
			if (wrapRadius > 0.0) {
				workAlpha = DoubleArray(roiN) { ALPHA_LUT[roiAlpha8[it].toInt() and 0xff] }
				workAlpha8 = roiAlpha8.copyOf()
				val mask = BinaryAlphaMask(roiW, roiH)
				var any = false
				for (ly in 0 until roiH) {
					val rRow = ly * roiW
					for (lx in 0 until roiW) {
						val idx = rRow + lx
						if (if (coverAllAlpha) (roiAlpha8[idx].toInt() and 0xff) > 0 else workAlpha[idx] > foot) {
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
							workAlpha8[idx] = max(workAlpha8[idx].toInt() and 0xff, closedLevel8).toByte()
						}
					}
				}
			} else {
				workAlpha = null
				workAlpha8 = roiAlpha8
			}

			val finalMask = BooleanArray(roiN)
			val reefs = ArrayList<Point>()

			if (coverAllAlpha) {
				var any = false
				for (i in 0 until roiN) if (workAlpha8[i].toInt() != 0) { finalMask[i] = true; any = true }
				if (!any) return null
			} else {
				// ---- 3.1.1: Najman-Couprie 8-connected Max-Tree ----
				if (!buildMaxTreeMask(
						roiW, roiH, roiX, roiY, workAlpha8, workAlpha,
						foot, noiseFloor, noiseFloor8, totalMass, params.islandMassRatio,
						finalMask, reefs,
					)
				) return null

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
				for ((ring, outer) in marchingRings(roiW, roiH, roiX, roiY, finalMask, workAlpha, workAlpha8, foot)) {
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
			val solid = BooleanArray(roiN) { finalMask[it] && ALPHA_LUT[roiAlpha8[it].toInt() and 0xff] > solidAlpha }
			return PslgExtraction(
				width = width,
				height = height,
				scale = max(width, height).toDouble(),
				roiX = roiX,
				roiY = roiY,
				roiW = roiW,
				roiH = roiH,
				rgba = rgba,
				alpha8 = roiAlpha8,
				solidDomain = solid,
				fgAreaPixels = fgArea,
				rawLoops = ordered,
				reefCentroids = reefs,
				coverAllAlpha = coverAllAlpha,
			)
		}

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
		): List<PslgLoopGeometry> = decimateOuterLoopsGlobalImpl(
			loops = loops,
			pinnedPerLoop = pinnedPerLoop,
			fgArea = fgArea,
			gamma = gamma,
			errorCap = errorCap,
			fixedLoops = fixedLoops,
			reefPoints = reefPoints,
			exactMode = exactMode,
			exactTolerance = exactTolerance,
		)

		fun decimateInnerLines(
			lines: List<PslgStrokeGeometry>,
			boundary: List<PslgLoopGeometry>,
			boundaryByIsland: Map<Int, List<PslgLoopGeometry>>,
			gamma: Double,
			errorCap: Double,
			fgArea: Double,
		): List<PslgStrokeGeometry> = decimateInnerLinesImpl(
			lines = lines,
			boundary = boundary,
			boundaryByIsland = boundaryByIsland,
			gamma = gamma,
			errorCap = errorCap,
			fgArea = fgArea,
		)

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
