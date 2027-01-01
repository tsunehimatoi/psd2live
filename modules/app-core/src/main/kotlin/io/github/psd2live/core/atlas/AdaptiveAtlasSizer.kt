/** Selects power-of-two atlas page tiers and tightens tail pages using Cubism-aware cost bounds. */
package io.github.psd2live.core.atlas

import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasRotationMode
import kotlin.math.max
import kotlin.math.min

/**
 * Cubism-aware adaptive page-size & page-count selector for [HollowBitmaskPacker].
 *
 * Uses O(N) area/span lower bounds and Cubism VRAM/bind-cost balancing to pick optimal power-of-two
 * square tiers (`256..config.pageSize`) at full resolution (`fit = 1.0`) and tightly repack tail pages.
 */
object AdaptiveAtlasSizer {
	/** Cubism GPU sweet spot ceiling: prefer multiple 4096 pages over 8192/16384 when budget allows. */
	private const val CUBISM_SWEET_SPOT_PX = 4096
	/** Base multi-page texture-bind penalty in texels (~10 MB equivalent): avoids fragmenting tiny <=2048 atlases. */
	private const val MULTI_PAGE_BIND_FLOOR_TEXELS = 2_500_000.0
	/** Proportional multi-page overhead per extra page (15% of total VRAM texels). */
	private const val MULTI_PAGE_BIND_RATIO = 0.15

	class Candidate(
		val pages: List<AtlasPageSpec>,
		val placements: Map<String, AtlasIslandPlacement>,
		val totalOccupiedArea: Long,
		val cost: Double,
	)

	/**
	 * Solves [islands] at full `fit = 1.0` resolution across Cubism power-of-two tiers:
	 * - Computes tight O(N) lower bounds (`minRequiredTier`, `totalMinCells`, `minSinglePageTier`).
	 * - Solves the most promising Cubism power-of-two tier FIRST (often 4x–16x smaller grid than 4096).
	 * - Short-circuits immediately when provably optimal, otherwise compares lower-bound-promising tiers
	 *   under [adaptiveSolutionCost] and tightly repacks tail pages.
	 */
	fun solveAtFullResolution(
		islands: List<UvIsland>,
		allVariants: Map<String, List<IslandMask>>,
		config: AtlasPackConfig,
		hasHollow: Boolean,
		checkCancelled: () -> Unit,
		solveTier: (List<UvIsland>, Map<String, List<IslandMask>>, Int, Int, Float, Boolean, Boolean) -> HollowBitmaskPacker.SolvedAttempt?,
	): Candidate? {
		val cell = config.cellSizePx
		val capPx = config.pageSize
		val minRequiredTier = computeMinRequiredTier(islands, allVariants, capPx, cell, config.rotationMode) ?: return null
		var totalMinCells = 0L
		for (island in islands) {
			totalMinCells += allVariants.getValue(island.id).minOf { it.occupiedCells }.toLong()
		}

		val maxGrid = (capPx / cell).coerceAtLeast(1)
		if (totalMinCells > config.maxPages.toLong() * maxGrid.toLong() * maxGrid.toLong()) return null

		val minSinglePageTier = smallestSinglePageTier(minRequiredTier, capPx, totalMinCells, cell)
		var best: Candidate? = null
		val triedTiers = HashSet<Int>(4)
		val failedSinglePageTiers = HashSet<Int>(4)

		fun considerTier(tierPx: Int, maxPagesLimit: Int, stopOnSinglePage: Boolean): Candidate? {
			if (tierPx < minRequiredTier || tierPx > capPx || !triedTiers.add(tierPx)) return null
			val attempt = solveTier(islands, allVariants, tierPx, maxPagesLimit, 1f, hasHollow, stopOnSinglePage)
			if (attempt == null) {
				failedSinglePageTiers += tierPx
				return null
			}
			if (attempt.pageCount > 1) {
				failedSinglePageTiers += tierPx
			}
			val skipTail = if (attempt.pageCount == 1) failedSinglePageTiers else emptySet()
			val candidate = tightenTailPage(attempt, islands, allVariants, config, hasHollow, checkCancelled, skipTail, solveTier)
			if (best == null || isBetterAdaptive(candidate, best!!)) {
				best = candidate
			}
			return candidate
		}

		val primaryTier: Int
		val primaryMaxPages: Int
		val halfOf4096Cells = (2048L / cell) * (2048L / cell)
		when {
			capPx >= 8192 && minSinglePageTier >= 8192 && minRequiredTier <= CUBISM_SWEET_SPOT_PX && config.maxPages >= 2 -> {
				primaryTier = CUBISM_SWEET_SPOT_PX
				primaryMaxPages = config.maxPages
			}
			minSinglePageTier == CUBISM_SWEET_SPOT_PX && minRequiredTier <= 2048 && config.maxPages >= 2 &&
				totalMinCells <= (halfOf4096Cells * 18L) / 10L -> {
				primaryTier = 2048
				primaryMaxPages = min(config.maxPages, 2)
			}
			else -> {
				primaryTier = minSinglePageTier
				primaryMaxPages = config.maxPages
			}
		}

		val primary = considerTier(primaryTier, primaryMaxPages, stopOnSinglePage = primaryTier <= minSinglePageTier)

		if (primary != null) {
			val pCount = primary.pages.size
			val singleAtSmallOrExact = pCount == 1 && primaryTier <= 2048
			val twoAt2048Beating4096 = primaryTier == 2048 && pCount <= 2 && minSinglePageTier == CUBISM_SWEET_SPOT_PX
			val multiAt4096Beating8192 = primaryTier == CUBISM_SWEET_SPOT_PX && pCount <= 3 && minSinglePageTier >= 8192
			val singleAt4096No2048Win = primaryTier == CUBISM_SWEET_SPOT_PX && pCount == 1 &&
				(minRequiredTier > 2048 || config.maxPages < 2 || totalMinCells > halfOf4096Cells * 2L)
			if (singleAtSmallOrExact || twoAt2048Beating4096 || multiAt4096Beating8192 || singleAt4096No2048Win) {
				return best
			}
		}

		if (primary != null && primaryTier == CUBISM_SWEET_SPOT_PX && primary.pages.size == 1 &&
			minRequiredTier <= 2048 && config.maxPages >= 2 && totalMinCells <= halfOf4096Cells * 2L
		) {
			val lb2048 = lowerBoundAdaptiveCost(2048, totalMinCells, cell, min(config.maxPages, 2))
			if (lb2048 < primary.cost) {
				considerTier(2048, min(config.maxPages, 2), stopOnSinglePage = false)
			}
		}

		var nextTier = primaryTier shl 1
		while (nextTier <= capPx) {
			val curBest = best
			if (curBest == null) {
				val cand = considerTier(nextTier, config.maxPages, stopOnSinglePage = nextTier <= minSinglePageTier)
				if (cand != null && cand.pages.size == 1) break
			} else {
				val lb = lowerBoundAdaptiveCost(nextTier, totalMinCells, cell, config.maxPages)
				if (lb < curBest.cost) {
					val cand = considerTier(nextTier, config.maxPages, stopOnSinglePage = true)
					if (cand != null && cand.pages.size == 1) break
				}
			}
			nextTier = nextTier shl 1
		}

		return best
	}

	/**
	 * Tightens the tail page of [attempt] to the smallest Cubism power-of-two tier that fits its islands:
	 * 1. If the existing max extent already fits a smaller tier, shrinks directly in O(1).
	 * 2. If the tail page's islands were stretched across a wider shelf but their combined area/spans fit an
	 *    even smaller square Cubism tier, repacks ONLY those tail-page islands onto that smaller square grid.
	 */
	fun tightenTailPage(
		attempt: HollowBitmaskPacker.SolvedAttempt,
		allIslands: List<UvIsland>,
		variantsByIsland: Map<String, List<IslandMask>>,
		config: AtlasPackConfig,
		hasHollow: Boolean,
		checkCancelled: () -> Unit,
		skipTiers: Set<Int> = emptySet(),
		solveTier: (List<UvIsland>, Map<String, List<IslandMask>>, Int, Int, Float, Boolean, Boolean) -> HollowBitmaskPacker.SolvedAttempt?,
	): Candidate {
		val baseTier = attempt.baseTierPx
		val pageSpecs = MutableList(attempt.pageCount) { idx -> AtlasPageSpec(idx, baseTier, baseTier) }
		val lastIdx = attempt.pageCount - 1
		if (lastIdx < 0) {
			return Candidate(pageSpecs, attempt.placements, attempt.totalOccupiedArea, 0.0)
		}

		val extentTier = smallestPow2AtLeast(attempt.pageMaxExtent[lastIdx], AtlasPackConfig.MIN_PAGE_SIZE, baseTier)
		pageSpecs[lastIdx] = AtlasPageSpec(lastIdx, extentTier, extentTier)
		var finalPlacements = attempt.placements
		var finalArea = attempt.totalOccupiedArea

		if (extentTier > AtlasPackConfig.MIN_PAGE_SIZE) {
			val cell = config.cellSizePx
			val tailIslands = if (attempt.pageCount == 1) {
				allIslands
			} else {
				allIslands.filter { attempt.placements[it.id]?.page == lastIdx }
			}
			if (tailIslands.isNotEmpty()) {
				val tailMinTier = computeMinRequiredTier(tailIslands, variantsByIsland, extentTier, cell, config.rotationMode)
				if (tailMinTier != null) {
					var tailMinCells = 0L
					for (island in tailIslands) {
						tailMinCells += variantsByIsland.getValue(island.id).minOf { it.occupiedCells }.toLong()
					}
					var targetTier = smallestSinglePageTier(tailMinTier, extentTier, tailMinCells, cell)
					while (targetTier < extentTier) {
						if (targetTier !in skipTiers) {
							checkAtlasCancelled(checkCancelled)
							val repacked = solveTier(
								tailIslands,
								variantsByIsland,
								targetTier,
								1,
								attempt.fit,
								hasHollow && tailIslands.any { it.hasHollowInterior },
								true,
							)
							if (repacked != null && repacked.pageCount == 1) {
								val merged = LinkedHashMap(attempt.placements)
								for ((id, p) in repacked.placements) {
									merged[id] = if (lastIdx == 0) p else p.copy(page = lastIdx)
								}
								val finalTailDim = smallestPow2AtLeast(repacked.pageMaxExtent[0], AtlasPackConfig.MIN_PAGE_SIZE, targetTier)
								pageSpecs[lastIdx] = AtlasPageSpec(lastIdx, finalTailDim, finalTailDim)
								finalPlacements = merged
								finalArea = attempt.totalOccupiedArea
								break
							}
						}
						targetTier = targetTier shl 1
					}
				}
			}
		}

		val cost = adaptiveSolutionCost(pageSpecs)
		return Candidate(pageSpecs, finalPlacements, finalArea, cost)
	}

	/**
	 * Cubism-aware resource cost balancing VRAM texels, GPU compatibility tiers, and multi-page texture binds:
	 * - Standard tiers `<= 4096`: 1.0× weight.
	 * - Oversized `8192`: 1.35× weight (Cubism prefers 2–3×4096 pages over 1×8192 for mobile/GPU compatibility).
	 * - Extreme `16384`: 2.0× weight (last resort).
	 * - Extra page penalty: `MULTI_PAGE_BIND_FLOOR_TEXELS + vramTexels * MULTI_PAGE_BIND_RATIO` per added page.
	 */
	fun adaptiveSolutionCost(pages: List<AtlasPageSpec>): Double {
		if (pages.isEmpty()) return 0.0
		var weightedTexels = 0.0
		for (p in pages) {
			val texels = p.width.toDouble() * p.height.toDouble()
			val tierWeight = when {
				p.width <= CUBISM_SWEET_SPOT_PX && p.height <= CUBISM_SWEET_SPOT_PX -> 1.0
				p.width <= 8192 && p.height <= 8192 -> 1.35
				else -> 2.0
			}
			weightedTexels += texels * tierWeight
		}
		val extraPages = (pages.size - 1).coerceAtLeast(0)
		return weightedTexels + extraPages * (MULTI_PAGE_BIND_FLOOR_TEXELS + weightedTexels * MULTI_PAGE_BIND_RATIO)
	}

	fun buildPageSpecsFromExtents(solved: HollowBitmaskPacker.SolvedAttempt, config: AtlasPackConfig): List<AtlasPageSpec> =
		List(solved.pageCount) { idx ->
			val baseDim = solved.baseTierPx
			if (config.shrinkTailPage && idx == solved.pageCount - 1) {
				val dim = smallestPow2AtLeast(solved.pageMaxExtent[idx], AtlasPackConfig.MIN_PAGE_SIZE, baseDim)
				AtlasPageSpec(idx, dim, dim)
			} else {
				AtlasPageSpec(idx, baseDim, baseDim)
			}
		}

	fun maskFitsTier(mask: IslandMask, tierPx: Int, cell: Int): Boolean {
		val tierGrid = (tierPx / cell).coerceAtLeast(1)
		return mask.maskCellsW <= tierGrid && mask.maskCellsH <= tierGrid &&
			mask.marginCells * cell + mask.corePixelW <= tierPx &&
			mask.marginCells * cell + mask.corePixelH <= tierPx
	}

	fun smallestPow2AtLeast(neededPx: Int, minPx: Int, maxPx: Int): Int {
		val target = neededPx.coerceAtLeast(minPx)
		var dim = minPx
		while (dim < target && dim < maxPx) dim = dim shl 1
		return dim.coerceAtMost(maxPx)
	}

	private fun lowerBoundAdaptiveCost(tierPx: Int, totalMinCells: Long, cell: Int, maxPages: Int): Double {
		val pageCells = (tierPx / cell).coerceAtLeast(1).toLong().let { it * it }
		val minPages = ((totalMinCells + pageCells - 1L) / pageCells).toInt().coerceAtLeast(1)
		if (minPages > maxPages) return Double.POSITIVE_INFINITY
		val specs = ArrayList<AtlasPageSpec>(minPages)
		for (i in 0 until minPages - 1) specs += AtlasPageSpec(i, tierPx, tierPx)
		val remCells = (totalMinCells - (minPages - 1).toLong() * pageCells).coerceAtLeast(1L)
		val remDim = smallestSinglePageTier(AtlasPackConfig.MIN_PAGE_SIZE, tierPx, remCells, cell)
		specs += AtlasPageSpec(minPages - 1, remDim, remDim)
		return adaptiveSolutionCost(specs)
	}

	private fun isBetterAdaptive(a: Candidate, b: Candidate): Boolean {
		if (a.cost != b.cost) return a.cost < b.cost
		if (a.pages.size != b.pages.size) return a.pages.size < b.pages.size
		val aTexels = a.pages.sumOf { it.width.toLong() * it.height.toLong() }
		val bTexels = b.pages.sumOf { it.width.toLong() * it.height.toLong() }
		if (aTexels != bTexels) return aTexels < bTexels
		return a.totalOccupiedArea < b.totalOccupiedArea
	}

	private fun computeMinRequiredTier(
		islands: List<UvIsland>,
		variantsByIsland: Map<String, List<IslandMask>>,
		maxTierPx: Int,
		cell: Int,
		rotationMode: AtlasRotationMode = AtlasRotationMode.ORTHOGONAL_90,
	): Int? {
		var required = AtlasPackConfig.MIN_PAGE_SIZE
		for (island in islands) {
			val variants = variantsByIsland[island.id] ?: return null
			fun spanOf(m: IslandMask): Int = max(
				max(m.maskCellsW, m.maskCellsH) * cell,
				max(m.marginCells * cell + m.corePixelW, m.marginCells * cell + m.corePixelH),
			)
			var islandMin = Int.MAX_VALUE
			for (m in variants) {
				val s = spanOf(m)
				if (s < islandMin) islandMin = s
			}
			// In FREE_ANGLE mode, do not shrink below the preferred minimum-area OBB orientation when it delivers
			// substantial bounding-box compaction (>15% smaller than orthogonal) and fits within maxTierPx.
			if (rotationMode == AtlasRotationMode.FREE_ANGLE && variants.size > 1) {
				val preferred = variants[0]
				val prefSpan = spanOf(preferred)
				if (prefSpan <= maxTierPx && prefSpan > islandMin) {
					val prefBoxArea = preferred.corePixelW.toLong() * preferred.corePixelH.toLong()
					val orthoMinArea = variants.filter { it.rotationDeg == 0f || it.rotationDeg == 90f || it.rotationDeg == -90f || it.rotationDeg == 180f }
						.minOfOrNull { it.corePixelW.toLong() * it.corePixelH.toLong() }
					if (orthoMinArea != null && prefBoxArea * 100L < orthoMinArea * 85L) {
						islandMin = prefSpan
					}
				}
			}
			if (islandMin > maxTierPx) return null
			while (required < islandMin && required < maxTierPx) required = required shl 1
		}
		return required.coerceAtMost(maxTierPx)
	}

	private fun smallestSinglePageTier(minTierPx: Int, maxTierPx: Int, totalMinCells: Long, cell: Int): Int {
		var dim = minTierPx
		while (dim < maxTierPx) {
			val g = (dim / cell).coerceAtLeast(1).toLong()
			if (totalMinCells <= g * g) return dim
			dim = dim shl 1
		}
		return maxTierPx
	}
}
