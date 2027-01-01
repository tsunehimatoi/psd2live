package io.github.psd2live.core.atlas

import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasLockConflict
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Single high-efficiency hollow-aware 2D atlas packing kernel shared by both `AUTO` and `MANUAL` modes.
 *
 * Key engineering pillars:
 * 1. **Dual-Level Bitmask Pyramid ([PageBitmaskGrid])**: L2 64-bit rows with `maxOccupiedRow` watermark +
 *    first-row L2 fast-reject + L1 `8×8` `coarseAny` / `coarseFull`.
 * 2. **Cubism-Aware Adaptive Page Sizing & Page Count Allocation**: When [AtlasPackConfig.shrinkTailPage] is
 *    enabled, automatically chooses optimal Cubism standard square power-of-two page tiers (`256..pageSize`)
 *    and page counts (`1..maxPages`) at full resolution (`fit = 1.0`) using tight O(N) area/span lower bounds
 *    and tail-page tight repacking—never wasting a 4096×4096 page when 256/512/1024/2048 suffices.
 * 3. **Pruned Hollow Pocket Queue**: Interior hollow cavities of placed rings are probed FIRST via L1/L2
 *    region search, allow multi-level hollow-in-hollow nesting, and shrink/prune immediately as they fill.
 * 4. **Exact Controllable Safety Margin**: `marginCells = ceil(safetyMarginPx / cellSizePx)` dilated around every
 *    island guarantees `>= 2 * safetyMarginPx` artwork-to-artwork clearance everywhere (including inside pockets).
 * 5. **Cached Base Rasterization + Deduplicated Multi-Order Solver**: Pre-rasterizes `(island, angle)` cores
 *    once at `fit = 1.0`, reuses identical `IslandMask`s across adaptive tiers, deduplicates identical sort orders
 *    when no hollow islands exist, short-circuits provably optimal single-page fits, and prunes worse page counts.
 * 6. **Strict `MANUAL` Mode Zero-Shuffle Guarantee**: Stamps existing placements verbatim on their preserved page
 *    dimensions and packs only newly added / explicitly repacked islands.
 */
internal object HollowBitmaskPacker {
	private const val FIT_STEPS = 4096
	/** Cubism GPU sweet spot ceiling: prefer multiple 4096 pages over 8192/16384 when budget allows. */
	private const val CUBISM_SWEET_SPOT_PX = 4096
	/** Base multi-page texture-bind penalty in texels (~10 MB equivalent): avoids fragmenting tiny <=2048 atlases. */
	private const val MULTI_PAGE_BIND_FLOOR_TEXELS = 2_500_000.0
	/** Proportional multi-page overhead per extra page (15% of total VRAM texels). */
	private const val MULTI_PAGE_BIND_RATIO = 0.15

	private enum class PackOrder {
		HOLLOW_FIRST_AREA_DESC,
		AREA_DESC,
		MAX_SIDE_DESC,
		PERIMETER_DESC,
	}

	private class SolvedAttempt(
		val fit: Float,
		val pageCount: Int,
		val tailMaxExtent: Int,
		val totalOccupiedArea: Long,
		val placements: Map<String, AtlasIslandPlacement>,
		val pageMaxExtent: IntArray,
		val baseTierPx: Int,
	)

	private class AdaptiveCandidate(
		val pages: List<AtlasPageSpec>,
		val placements: Map<String, AtlasIslandPlacement>,
		val totalOccupiedArea: Long,
		val cost: Double,
	)

	private class PlacedChoice(val placement: AtlasIslandPlacement, val mask: IslandMask)

	/** Packs [islands] in [mode] (`AUTO` or `MANUAL`) under [config], preserving existing spots verbatim in `MANUAL`. */
	fun pack(
		islands: List<UvIsland>,
		config: AtlasPackConfig,
		mode: AtlasMode = AtlasMode.AUTO,
		existingPlacements: Map<String, AtlasIslandPlacement> = emptyMap(),
		existingPages: List<AtlasPageSpec> = emptyList(),
		repackOnlyIds: Set<String>? = null,
		checkCancelled: () -> Unit = {},
	): AtlasLayoutPlan {
		if (islands.isEmpty()) return AtlasLayoutPlan(mode, config, 1f, emptyList(), emptyMap())
		checkAtlasCancelled(checkCancelled)
		if (mode == AtlasMode.MANUAL && existingPlacements.isNotEmpty()) {
			return packManualPreservingExisting(islands, config, existingPlacements, existingPages, repackOnlyIds, checkCancelled)
		}

		val cell = config.cellSizePx
		val maxGridDim = (config.pageSize / cell).coerceAtLeast(1)
		val totalBudgetCells = config.maxPages.toLong() * maxGridDim.toLong() * maxGridDim.toLong()
		val marginCells = IslandMaskBuilder.ceilDiv(config.safetyMarginPx, cell)
		val hasHollow = islands.any { it.hasHollowInterior }

		// Precompute candidate angles AND reference fit=1.0 rasterized cores ONCE per island (parallel for >= 16).
		val baseCoresList: List<Pair<String, List<BaseIslandCore>>> = run {
			val stream = islands.stream().map { island ->
				checkAtlasCancelled(checkCancelled)
				val isRectFull = island.localIndices.isEmpty() || island.kind != AtlasIslandKind.NORMAL
				val angles = AngleCandidateSelector.candidatesFor(
					config.rotationMode, island.hullPoints, island.sourceWidth, island.sourceHeight, isRectFull,
				)
				val baseScale = effectiveScale(island, 1.0).toFloat()
				island.id to angles.map { ang -> IslandMaskBuilder.buildBaseCore(island, ang, baseScale, config) }
			}
			(if (islands.size >= 16) stream.parallel() else stream).toList()
		}
		val baseCoresByIsland = LinkedHashMap<String, List<BaseIslandCore>>(islands.size)
		for ((id, cores) in baseCoresList) baseCoresByIsland[id] = cores
		val lockedMasksCache = HashMap<String, List<IslandMask>>()

		// Fast path: attempt full resolution (fit = 1.0) first, reusing one set of IslandMasks across all Cubism tiers.
		val fit1Variants = buildVariantsFromBase(islands, baseCoresByIsland, lockedMasksCache, config, 1.0, checkCancelled)
		if (fit1Variants != null) {
			if (config.shrinkTailPage) {
				solveAdaptiveAtFullResolution(islands, fit1Variants, config, hasHollow, checkCancelled)?.let { winner ->
					return AtlasLayoutPlan(
						mode = mode,
						config = config,
						fit = 1f,
						pages = winner.pages,
						placements = winner.placements,
					)
				}
			} else {
				val fixed = solveAtTier(
					islands = islands,
					variantsByIsland = fit1Variants,
					tierPx = config.pageSize,
					maxPagesLimit = config.maxPages,
					config = config,
					fit = 1f,
					hasHollow = hasHollow,
					stopOnSinglePage = true,
					checkCancelled = checkCancelled,
				)
				if (fixed != null) {
					return AtlasLayoutPlan(
						mode = mode,
						config = config,
						fit = 1f,
						pages = List(fixed.pageCount) { idx -> AtlasPageSpec(idx, config.pageSize, config.pageSize) },
						placements = fixed.placements,
					)
				}
			}
		}

		// Resolution-scaling fallback: binary search largest fit < 1.0 that fits within (config.pageSize, config.maxPages).
		fun tryFit(step: Int): SolvedAttempt? {
			checkAtlasCancelled(checkCancelled)
			val fit = step.toDouble() / FIT_STEPS

			val maxCoreCells = (maxGridDim - 2 * marginCells).coerceAtLeast(1)
			for (island in islands) {
				val effScale = effectiveScale(island, fit).toFloat()
				val cores = baseCoresByIsland.getValue(island.id)
				var anyFits = false
				for (base in cores) {
					val ratio = if (base.baseScale > 1e-6f) effScale / base.baseScale else 1f
					val cw = IslandMaskBuilder.ceilDiv(ceil(max(1f, base.baseSpanX * ratio)).toInt().coerceAtLeast(1), cell)
					val ch = IslandMaskBuilder.ceilDiv(ceil(max(1f, base.baseSpanY * ratio)).toInt().coerceAtLeast(1), cell)
					if (cw <= maxCoreCells && ch <= maxCoreCells) {
						anyFits = true
						break
					}
				}
				if (!anyFits) return null
			}

			val variantsByIsland = buildVariantsFromBase(islands, baseCoresByIsland, lockedMasksCache, config, fit, checkCancelled)
				?: return null

			var exactMinArea = 0L
			for (island in islands) {
				exactMinArea += variantsByIsland.getValue(island.id).minOf { it.occupiedCells }.toLong()
			}
			if (exactMinArea > totalBudgetCells) return null

			return solveAtTier(
				islands = islands,
				variantsByIsland = variantsByIsland,
				tierPx = config.pageSize,
				maxPagesLimit = config.maxPages,
				config = config,
				fit = fit.toFloat(),
				hasHollow = hasHollow,
				stopOnSinglePage = !config.shrinkTailPage,
				checkCancelled = checkCancelled,
			)
		}

		var best: SolvedAttempt? = null
		var bestStep = 0
		var cLo = 1
		var cHi = (FIT_STEPS / 32) - 1
		while (cLo <= cHi) {
			val mid = (cLo + cHi) ushr 1
			val attempt = tryFit(mid * 32)
			if (attempt != null) {
				best = attempt
				bestStep = mid * 32
				cLo = mid + 1
			} else {
				cHi = mid - 1
			}
		}
		var delta = 16
		while (delta >= 4) {
			val cand = bestStep + delta
			if (cand < FIT_STEPS) {
				tryFit(cand)?.let {
					best = it
					bestStep = cand
				}
			}
			delta /= 2
		}
		if (best == null) {
			return packFallbackUnbounded(islands, baseCoresByIsland, config, mode, checkCancelled)
		}

		val solved = best
		val (pages, finalPlacements) = if (config.shrinkTailPage) {
			val variantsAtFit = buildVariantsFromBase(islands, baseCoresByIsland, lockedMasksCache, config, solved.fit.toDouble(), checkCancelled)
			if (variantsAtFit != null) {
				val tightened = tightenTailPage(solved, islands, variantsAtFit, config, hasHollow, checkCancelled)
				tightened.pages to tightened.placements
			} else {
				buildPageSpecsFromExtents(solved, config) to solved.placements
			}
		} else {
			List(solved.pageCount) { idx -> AtlasPageSpec(idx, config.pageSize, config.pageSize) } to solved.placements
		}
		val notices = ArrayList<String>()
		if (bestStep < FIT_STEPS) {
			notices += "Textures scaled to ${String.format(Locale.ROOT, "%.1f", solved.fit * 100f)}% to fit ${config.maxPages} page(s) of ${config.pageSize}px."
		}
		return AtlasLayoutPlan(
			mode = mode,
			config = config,
			fit = solved.fit,
			pages = pages,
			placements = finalPlacements,
			notices = notices,
		)
	}

	/**
	 * Cubism-aware adaptive page-size & page-count solver at full `fit = 1.0` resolution:
	 * - Computes tight O(N) lower bounds (`minRequiredTier`, `totalMinCells`, `minSinglePageTier`).
	 * - Solves the most promising Cubism power-of-two tier FIRST (often 4x–16x smaller grid than 4096!).
	 * - Short-circuits immediately when provably optimal (1 solve for >90% of models), otherwise compares
	 *   at most 1–2 lower-bound-promising tiers under [adaptiveSolutionCost] and tightly repacks tail pages.
	 */
	private fun solveAdaptiveAtFullResolution(
		islands: List<UvIsland>,
		allVariants: Map<String, List<IslandMask>>,
		config: AtlasPackConfig,
		hasHollow: Boolean,
		checkCancelled: () -> Unit,
	): AdaptiveCandidate? {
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
		var best: AdaptiveCandidate? = null
		val triedTiers = HashSet<Int>(4)

		fun considerTier(tierPx: Int, maxPagesLimit: Int, stopOnSinglePage: Boolean): AdaptiveCandidate? {
			if (tierPx < minRequiredTier || tierPx > capPx || !triedTiers.add(tierPx)) return null
			val attempt = solveAtTier(
				islands = islands,
				variantsByIsland = allVariants,
				tierPx = tierPx,
				maxPagesLimit = maxPagesLimit,
				config = config,
				fit = 1f,
				hasHollow = hasHollow,
				stopOnSinglePage = stopOnSinglePage,
				checkCancelled = checkCancelled,
			) ?: return null
			val candidate = tightenTailPage(attempt, islands, allVariants, config, hasHollow, checkCancelled)
			if (best == null || isBetterAdaptive(candidate, best!!)) {
				best = candidate
			}
			return candidate
		}

		// Choose the primary Cubism tier most likely to win outright on the very first solve.
		val primaryTier: Int
		val primaryMaxPages: Int
		val halfOf4096Cells = (2048L / cell) * (2048L / cell)
		when {
			capPx >= 8192 && minSinglePageTier >= 8192 && minRequiredTier <= CUBISM_SWEET_SPOT_PX && config.maxPages >= 2 -> {
				// Cubism recommends multiple 4096 pages over 8192/16384 for VRAM & mobile/GPU compatibility.
				primaryTier = CUBISM_SWEET_SPOT_PX
				primaryMaxPages = config.maxPages
			}
			minSinglePageTier == CUBISM_SWEET_SPOT_PX && minRequiredTier <= 2048 && config.maxPages >= 2 &&
				totalMinCells <= (halfOf4096Cells * 18L) / 10L -> {
				// Sweet spot: fits in <=2 pages of 2048 (16-32 MB) instead of 1 page of 4096 (64 MB)!
				primaryTier = 2048
				primaryMaxPages = min(config.maxPages, 2)
			}
			else -> {
				primaryTier = minSinglePageTier
				primaryMaxPages = config.maxPages
			}
		}

		val primary = considerTier(primaryTier, primaryMaxPages, stopOnSinglePage = primaryTier <= minSinglePageTier)

		// Provably-optimal fast-exit checks (zero wasted extra solves on common cases).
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

		// If primary was 4096 (1 page) and total area could still fit on <=2 pages of 2048, check 2048 (4x smaller grid).
		if (primary != null && primaryTier == CUBISM_SWEET_SPOT_PX && primary.pages.size == 1 &&
			minRequiredTier <= 2048 && config.maxPages >= 2 && totalMinCells <= halfOf4096Cells * 2L
		) {
			val lb2048 = lowerBoundAdaptiveCost(2048, totalMinCells, cell, min(config.maxPages, 2))
			if (lb2048 < primary.cost) {
				considerTier(2048, min(config.maxPages, 2), stopOnSinglePage = false)
			}
		}

		// If primary failed or spilled onto multiple pages, step up Cubism tiers only while lower-bound cost can win.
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
	private fun tightenTailPage(
		attempt: SolvedAttempt,
		allIslands: List<UvIsland>,
		variantsByIsland: Map<String, List<IslandMask>>,
		config: AtlasPackConfig,
		hasHollow: Boolean,
		checkCancelled: () -> Unit,
	): AdaptiveCandidate {
		val baseTier = attempt.baseTierPx
		val pageSpecs = MutableList(attempt.pageCount) { idx -> AtlasPageSpec(idx, baseTier, baseTier) }
		val lastIdx = attempt.pageCount - 1
		if (lastIdx < 0) {
			return AdaptiveCandidate(pageSpecs, attempt.placements, attempt.totalOccupiedArea, 0.0)
		}

		val extentTier = smallestPow2AtLeast(attempt.pageMaxExtent[lastIdx], AtlasPackConfig.MIN_PAGE_SIZE, baseTier)
		pageSpecs[lastIdx] = AtlasPageSpec(lastIdx, extentTier, extentTier)
		var finalPlacements = attempt.placements
		var finalArea = attempt.totalOccupiedArea

		// Check whether repacking ONLY the tail page's islands onto a smaller square Cubism tier drops at least 1 tier.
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
						val repacked = solveAtTier(
							islands = tailIslands,
							variantsByIsland = variantsByIsland,
							tierPx = targetTier,
							maxPagesLimit = 1,
							config = config,
							fit = attempt.fit,
							hasHollow = hasHollow && tailIslands.any { it.hasHollowInterior },
							stopOnSinglePage = true,
							checkCancelled = checkCancelled,
						)
						if (repacked != null && repacked.pageCount == 1) {
							val merged = LinkedHashMap(attempt.placements)
							for ((id, p) in repacked.placements) {
								merged[id] = if (lastIdx == 0) p else p.copy(page = lastIdx)
							}
							val finalTailDim = smallestPow2AtLeast(repacked.pageMaxExtent[0], AtlasPackConfig.MIN_PAGE_SIZE, targetTier)
							pageSpecs[lastIdx] = AtlasPageSpec(lastIdx, finalTailDim, finalTailDim)
							finalPlacements = merged
							finalArea = attempt.totalOccupiedArea // preserve total cell metric
							break
						}
						targetTier = targetTier shl 1
					}
				}
			}
		}

		val cost = adaptiveSolutionCost(pageSpecs)
		return AdaptiveCandidate(pageSpecs, finalPlacements, finalArea, cost)
	}

	/**
	 * Cubism-aware resource cost balancing VRAM texels, GPU compatibility tiers, and multi-page texture binds:
	 * - Standard tiers `<= 4096`: 1.0× weight.
	 * - Oversized `8192`: 1.35× weight (Cubism prefers 2–3×4096 pages over 1×8192 for mobile/GPU compatibility).
	 * - Extreme `16384`: 2.0× weight (last resort).
	 * - Extra page penalty: `MULTI_PAGE_BIND_FLOOR_TEXELS + vramTexels * MULTI_PAGE_BIND_RATIO` per added page.
	 */
	internal fun adaptiveSolutionCost(pages: List<AtlasPageSpec>): Double {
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

	private fun isBetterAdaptive(a: AdaptiveCandidate, b: AdaptiveCandidate): Boolean {
		if (a.cost != b.cost) return a.cost < b.cost
		if (a.pages.size != b.pages.size) return a.pages.size < b.pages.size
		val aTexels = a.pages.sumOf { it.width.toLong() * it.height.toLong() }
		val bTexels = b.pages.sumOf { it.width.toLong() * it.height.toLong() }
		if (aTexels != bTexels) return aTexels < bTexels
		return a.totalOccupiedArea < b.totalOccupiedArea
	}

	private fun maskFitsTier(mask: IslandMask, tierPx: Int, cell: Int): Boolean {
		val tierGrid = (tierPx / cell).coerceAtLeast(1)
		return mask.maskCellsW <= tierGrid && mask.maskCellsH <= tierGrid &&
			mask.marginCells * cell + mask.corePixelW <= tierPx &&
			mask.marginCells * cell + mask.corePixelH <= tierPx
	}

	private fun computeMinRequiredTier(
		islands: List<UvIsland>,
		variantsByIsland: Map<String, List<IslandMask>>,
		maxTierPx: Int,
		cell: Int,
		rotationMode: io.github.psd2live.document.atlas.AtlasRotationMode = io.github.psd2live.document.atlas.AtlasRotationMode.ORTHOGONAL_90,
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
			if (rotationMode == io.github.psd2live.document.atlas.AtlasRotationMode.FREE_ANGLE && variants.size > 1) {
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

	private fun smallestPow2AtLeast(neededPx: Int, minPx: Int, maxPx: Int): Int {
		val target = neededPx.coerceAtLeast(minPx)
		var dim = minPx
		while (dim < target && dim < maxPx) dim = dim shl 1
		return dim.coerceAtMost(maxPx)
	}

	/**
	 * Strict `MANUAL` mode incremental placement:
	 * Locks every preserved island at its exact stored `(page, x, y, width, height, rotationDeg, scaleX, scaleY)`
	 * on its preserved page dimensions, and places ONLY newly added / explicitly requested islands into remaining
	 * free space / hollow pockets.
	 */
	private fun packManualPreservingExisting(
		islands: List<UvIsland>,
		config: AtlasPackConfig,
		existingPlacements: Map<String, AtlasIslandPlacement>,
		existingPages: List<AtlasPageSpec>,
		repackOnlyIds: Set<String>?,
		checkCancelled: () -> Unit,
	): AtlasLayoutPlan {
		val cell = config.cellSizePx
		val defaultGridDim = (config.pageSize / cell).coerceAtLeast(1)
		val marginCells = IslandMaskBuilder.ceilDiv(config.safetyMarginPx, cell)
		val pages = ArrayList<PageBitmaskGrid>()
		val pageDimsPx = ArrayList<Pair<Int, Int>>()
		val pockets = ArrayList<PagePocket>()
		val outPlacements = LinkedHashMap<String, AtlasIslandPlacement>()
		val conflicts = ArrayList<AtlasLockConflict>()
		val notices = ArrayList<String>()
		val scratchBox = IntArray(4)

		// Pre-seed preserved pages so manual plans keep their existing page specs verbatim,
		// expanding adaptively shrunk pages up to config.pageSize if any preserved fixed placement requires it.
		val effectiveExistingPages = existingPages.toMutableList()
		if (config.shrinkTailPage) {
			for (island in islands) {
				val prev = existingPlacements[island.id] ?: continue
				if (prev.page !in effectiveExistingPages.indices || prev.x < 0 || prev.y < 0) continue
				val needed = max(prev.x + prev.width, prev.y + prev.height)
				val curSpec = effectiveExistingPages[prev.page]
				if (needed > max(curSpec.width, curSpec.height) && needed <= config.pageSize) {
					val grown = smallestPow2AtLeast(needed, max(curSpec.width, curSpec.height), config.pageSize)
					effectiveExistingPages[prev.page] = AtlasPageSpec(curSpec.index, grown, grown)
				}
			}
		}
		fun ensurePage(index: Int): PageBitmaskGrid {
			while (pages.size <= index) {
				val spec = effectiveExistingPages.getOrNull(pages.size)
				val pw = spec?.width ?: config.pageSize
				val ph = spec?.height ?: config.pageSize
				pageDimsPx += pw to ph
				pages += PageBitmaskGrid((pw / cell).coerceAtLeast(1), (ph / cell).coerceAtLeast(1))
			}
			return pages[index]
		}

		for (idx in effectiveExistingPages.indices) ensurePage(idx)

		val fixedIslands = ArrayList<UvIsland>()
		val movingIslands = ArrayList<UvIsland>()
		for (island in islands) {
			val prev = existingPlacements[island.id]
			val footprintUnchanged = prev != null &&
				island.kind == prev.kind &&
				island.sourceWidth == prev.sourceWidth &&
				island.sourceHeight == prev.sourceHeight &&
				island.collapsedRgba == prev.collapsedRgba &&
				island.shaped == prev.shaped
			if (footprintUnchanged && (repackOnlyIds == null || island.id !in repackOnlyIds)) {
				fixedIslands += island
			} else {
				movingIslands += island
			}
		}

		// 1. Stamp every fixed island at its EXACT stored spot — ZERO movement, ZERO shuffling!
		var commonFit = 1f
		for (island in fixedIslands) {
			checkAtlasCancelled(checkCancelled)
			val prev = existingPlacements.getValue(island.id)
			commonFit = min(commonFit, prev.scaleX / island.density.coerceAtLeast(1e-4f))
			val mask = IslandMaskBuilder.buildMask(island, prev.rotationDeg, prev.scaleX, prev.scaleY, config)
			val grid = ensurePage(prev.page)
			val (pw, ph) = pageDimsPx[prev.page]
			val placeCx = (prev.x / cell) - marginCells
			val placeCy = (prev.y / cell) - marginCells
			val outOfBounds = prev.x < 0 || prev.y < 0 || prev.x + prev.width > pw || prev.y + prev.height > ph
			if (outOfBounds) {
				conflicts += AtlasLockConflict(island.id, "Locked island lies outside page bounds at (${prev.x}, ${prev.y}) on page ${prev.page}")
			} else if (grid.collidesClipped(mask, placeCx, placeCy)) {
				conflicts += AtlasLockConflict(island.id, "Locked island overlaps neighbor at (${prev.x}, ${prev.y}) on page ${prev.page}")
			}
			grid.stamp(mask, placeCx, placeCy)
			grid.prunePockets(pockets, prev.page, placeCx, placeCy, placeCx + mask.maskCellsW, placeCy + mask.maskCellsH, scratchBox)
			for (lp in mask.localPockets) {
				pockets += PagePocket(prev.page, placeCx + lp.x0, placeCy + lp.y0, placeCx + lp.x1, placeCy + lp.y1, lp.freeCells)
			}
			outPlacements[island.id] = prev.copy(assetId = island.assetId, meshIds = island.meshIds, sourceX = island.sourceX, sourceY = island.sourceY, shaped = island.shaped)
		}

		// 2. Place ONLY new / explicitly repacked islands into remaining free space or hollow pockets.
		val preservedPageCount = existingPages.size
		if (movingIslands.isNotEmpty()) {
			val anglesByIsland = movingIslands.associate { island ->
				val isRectFull = island.localIndices.isEmpty() || island.kind != AtlasIslandKind.NORMAL
				island.id to AngleCandidateSelector.candidatesFor(config.rotationMode, island.hullPoints, island.sourceWidth, island.sourceHeight, isRectFull)
			}
			for (island in sortIslands(movingIslands, PackOrder.HOLLOW_FIRST_AREA_DESC)) {
				checkAtlasCancelled(checkCancelled)
				val effScale = effectiveScale(island, commonFit.toDouble()).toFloat()
				val bases = anglesByIsland.getValue(island.id).map { IslandMaskBuilder.buildBaseCore(island, it, effScale, config) }
				val (variants, appliedScale) = buildBoundedVariants(bases, effScale, config, defaultGridDim)
				val placed = placeIntoPages(
					island = island,
					variants = variants,
					pages = pages,
					pockets = pockets,
					newPageGridDim = defaultGridDim,
					cell = cell,
					maxPages = Int.MAX_VALUE,
					allowNewPage = true,
					scratchBox = scratchBox,
				) ?: error("Unreachable: unbounded page placement failed for ${island.id}")
				while (pageDimsPx.size < pages.size) pageDimsPx += config.pageSize to config.pageSize
				outPlacements[island.id] = placed.placement
				if (island.locked && appliedScale < effScale * 0.99f) {
					conflicts += AtlasLockConflict(island.id, "Locked island exceeded page size ${config.pageSize}px and was clamped")
				}
			}
		}

		// Drop empty trailing pages beyond any placed island, and adaptively shrink any newly appended overflow page.
		val maxUsedPage = outPlacements.values.maxOfOrNull { it.page } ?: -1
		val finalPageCount = max(1, max(preservedPageCount, maxUsedPage + 1)).coerceAtMost(pages.size)
		val pageSpecs = MutableList(finalPageCount) { idx ->
			val (pw, ph) = pageDimsPx[idx]
			AtlasPageSpec(idx, pw, ph)
		}
		if (config.shrinkTailPage && finalPageCount > preservedPageCount) {
			val lastIdx = finalPageCount - 1
			var extent = 0
			for (p in outPlacements.values) {
				if (p.page == lastIdx) {
					extent = max(extent, max(p.x + p.width + config.safetyMarginPx, p.y + p.height + config.safetyMarginPx))
				}
			}
			val shrunk = smallestPow2AtLeast(extent, AtlasPackConfig.MIN_PAGE_SIZE, config.pageSize)
			pageSpecs[lastIdx] = AtlasPageSpec(lastIdx, shrunk, shrunk)
		}

		if (pageSpecs.size > config.maxPages) notices += "Manual layout uses ${pageSpecs.size} page(s), exceeding budget of ${config.maxPages}."
		if (conflicts.isNotEmpty()) notices += "${conflicts.size} locked island(s) overlap a neighbor in manual layout."
		return AtlasLayoutPlan(AtlasMode.MANUAL, config, commonFit.coerceIn(1f / FIT_STEPS, 1f), pageSpecs, outPlacements, notices, conflicts)
	}

	private fun packFallbackUnbounded(
		islands: List<UvIsland>, baseCoresByIsland: Map<String, List<BaseIslandCore>>,
		config: AtlasPackConfig, mode: AtlasMode, checkCancelled: () -> Unit,
	): AtlasLayoutPlan {
		val cell = config.cellSizePx
		val gridDim = (config.pageSize / cell).coerceAtLeast(1)
		val pages = ArrayList<PageBitmaskGrid>(); val pockets = ArrayList<PagePocket>()
		val placements = LinkedHashMap<String, AtlasIslandPlacement>(); val conflicts = ArrayList<AtlasLockConflict>()
		val scratchBox = IntArray(4)
		for (island in sortIslands(islands, PackOrder.HOLLOW_FIRST_AREA_DESC)) {
			checkAtlasCancelled(checkCancelled)
			val baseScale = effectiveScale(island, 1.0).toFloat()
			val (variants, clampScale) = buildBoundedVariants(baseCoresByIsland.getValue(island.id), baseScale, config, gridDim)
			placements[island.id] = placeIntoPages(island, variants, pages, pockets, gridDim, cell, Int.MAX_VALUE, allowNewPage = true, scratchBox = scratchBox)!!.placement
			if (island.locked && clampScale < baseScale * 0.99f) {
				conflicts += AtlasLockConflict(island.id, "Locked island exceeded page size ${config.pageSize}px and was clamped")
			}
		}
		val pageSpecs = MutableList(pages.size) { AtlasPageSpec(it, config.pageSize, config.pageSize) }
		if (config.shrinkTailPage && pageSpecs.isNotEmpty()) {
			val lastIdx = pageSpecs.lastIndex
			var extent = 0
			for (p in placements.values) {
				if (p.page == lastIdx) {
					extent = max(extent, max(p.x + p.width + config.safetyMarginPx, p.y + p.height + config.safetyMarginPx))
				}
			}
			val shrunk = smallestPow2AtLeast(extent, AtlasPackConfig.MIN_PAGE_SIZE, config.pageSize)
			pageSpecs[lastIdx] = AtlasPageSpec(lastIdx, shrunk, shrunk)
		}
		val notices = listOf("Textures require ${pages.size} page(s), exceeding budget of ${config.maxPages}.")
		return AtlasLayoutPlan(mode, config, 1f, pageSpecs, placements, notices, conflicts)
	}

	/** Builds dilated masks fitting `[0..gridDim)` & `[0..pageSize)` for rotated spans; clamps scale only if none fit. */
	private fun buildBoundedVariants(
		bases: List<BaseIslandCore>, targetScale: Float, config: AtlasPackConfig, gridDim: Int,
	): Pair<List<IslandMask>, Float> {
		val cell = config.cellSizePx
		val marginCells = IslandMaskBuilder.ceilDiv(config.safetyMarginPx, cell)
		val maxCorePx = min((gridDim - 2 * marginCells).coerceAtLeast(1) * cell, (config.pageSize - 2 * marginCells * cell).coerceAtLeast(1))
		fun fittingAt(scale: Float): List<IslandMask> = bases.mapNotNull { base ->
			IslandMaskBuilder.buildScaledMaskFromBase(base, scale, config).takeIf { m ->
				m.maskCellsW <= gridDim && m.maskCellsH <= gridDim &&
					m.marginCells * cell + m.corePixelW <= config.pageSize &&
					m.marginCells * cell + m.corePixelH <= config.pageSize
			}
		}
		fittingAt(targetScale).takeIf { it.isNotEmpty() }?.let { return it to targetScale }

		var clampScale = bases.maxOf { base ->
			val maxSpan = max(base.baseSpanX, base.baseSpanY).coerceAtLeast(1f)
			if (base.baseScale > 1e-6f) base.baseScale * (maxCorePx.toFloat() / maxSpan) else targetScale
		}
		clampScale = min(targetScale, clampScale).coerceAtLeast(1e-6f)
		var clamped = fittingAt(clampScale)
		var tries = 0
		while (clamped.isEmpty() && tries++ < 16 && clampScale > 1e-6f) {
			clampScale *= 0.99f
			clamped = fittingAt(clampScale)
		}
		if (clamped.isNotEmpty()) return clamped to clampScale
		val smallest = bases.map { IslandMaskBuilder.buildScaledMaskFromBase(it, clampScale, config) }
			.minBy { it.maskCellsW.toLong() * it.maskCellsH.toLong() }
		return listOf(smallest) to clampScale
	}

	private fun buildPageSpecsFromExtents(solved: SolvedAttempt, config: AtlasPackConfig): List<AtlasPageSpec> =
		List(solved.pageCount) { idx ->
			val baseDim = solved.baseTierPx
			if (config.shrinkTailPage && idx == solved.pageCount - 1) {
				val dim = smallestPow2AtLeast(solved.pageMaxExtent[idx], AtlasPackConfig.MIN_PAGE_SIZE, baseDim)
				AtlasPageSpec(idx, dim, dim)
			} else {
				AtlasPageSpec(idx, baseDim, baseDim)
			}
		}

	private fun effectiveScale(island: UvIsland, fit: Double): Double = when (island.kind) {
		AtlasIslandKind.EMPTY_COLLAPSED, AtlasIslandKind.SOLID_COLLAPSED -> 1.0
		AtlasIslandKind.NORMAL -> if (island.locked) island.density.toDouble() else island.density.toDouble() * fit
	}

	private fun buildVariantsFromBase(
		islands: List<UvIsland>,
		baseCoresByIsland: Map<String, List<BaseIslandCore>>,
		lockedMasksCache: HashMap<String, List<IslandMask>>,
		config: AtlasPackConfig,
		fit: Double,
		checkCancelled: () -> Unit,
	): Map<String, List<IslandMask>>? {
		val gridDim = (config.pageSize / config.cellSizePx).coerceAtLeast(1)
		val entries = run {
			val stream = islands.stream().map { island ->
				checkAtlasCancelled(checkCancelled)
				val isInvariant = island.locked || island.kind != AtlasIslandKind.NORMAL
				if (isInvariant) {
					val cached = synchronized(lockedMasksCache) { lockedMasksCache[island.id] }
					if (cached != null) return@map island.id to cached
				}
				val s = effectiveScale(island, fit).toFloat()
				val cores = baseCoresByIsland.getValue(island.id)
				val masks = ArrayList<IslandMask>(cores.size)
				for (base in cores) {
					val m = IslandMaskBuilder.buildScaledMaskFromBase(base, s, config)
					if (m.maskCellsW <= gridDim && m.maskCellsH <= gridDim) {
						masks += m
					}
				}
				if (isInvariant && masks.isNotEmpty()) {
					synchronized(lockedMasksCache) { lockedMasksCache[island.id] = masks }
				}
				island.id to masks
			}
			(if (islands.size >= 16) stream.parallel() else stream).toList()
		}
		val out = LinkedHashMap<String, List<IslandMask>>(islands.size)
		for ((id, masks) in entries) {
			if (masks.isEmpty()) return null
			out[id] = masks
		}
		return out
	}

	/**
	 * Solves [islands] onto square pages of size [tierPx] (at most [maxPagesLimit] pages).
	 * - Filters cached [variantsByIsland] for [tierPx] with zero mask re-rasterization.
	 * - Deduplicates `HOLLOW_FIRST_AREA_DESC` vs `AREA_DESC` when [hasHollow] is false.
	 * - Short-circuits on the primary order when `stopOnSinglePage` is true and it already fits on 1 page.
	 * - Caps remaining orders to `primary.pageCount` so worse orders abort immediately.
	 */
	private fun solveAtTier(
		islands: List<UvIsland>,
		variantsByIsland: Map<String, List<IslandMask>>,
		tierPx: Int,
		maxPagesLimit: Int,
		config: AtlasPackConfig,
		fit: Float,
		hasHollow: Boolean,
		stopOnSinglePage: Boolean,
		checkCancelled: () -> Unit,
	): SolvedAttempt? {
		val cell = config.cellSizePx
		val tierGrid = (tierPx / cell).coerceAtLeast(1)
		val tierVariants: Map<String, List<IslandMask>> = if (tierPx == config.pageSize) {
			variantsByIsland
		} else {
			val filtered = LinkedHashMap<String, List<IslandMask>>(islands.size)
			var minCells = 0L
			for (island in islands) {
				val src = variantsByIsland[island.id] ?: return null
				val ok = src.filter { maskFitsTier(it, tierPx, cell) }
				if (ok.isEmpty()) return null
				filtered[island.id] = ok
				minCells += ok.minOf { it.occupiedCells }.toLong()
			}
			if (minCells > maxPagesLimit.toLong() * tierGrid.toLong() * tierGrid.toLong()) return null
			filtered
		}

		val orders = when {
			islands.size < 8 -> if (hasHollow) listOf(PackOrder.HOLLOW_FIRST_AREA_DESC, PackOrder.AREA_DESC) else listOf(PackOrder.AREA_DESC)
			hasHollow -> PackOrder.entries
			else -> listOf(PackOrder.AREA_DESC, PackOrder.MAX_SIDE_DESC, PackOrder.PERIMETER_DESC)
		}

		val primary = solveOrder(islands, tierVariants, tierPx, maxPagesLimit, config, fit, orders[0], checkCancelled)
		if (primary != null && primary.pageCount == 1 && stopOnSinglePage) {
			return primary
		}
		if (orders.size == 1) return primary

		val tightPageCap = if (primary != null) min(maxPagesLimit, primary.pageCount) else maxPagesLimit
		val remaining = orders.subList(1, orders.size)
		val extra = if (remaining.size > 1 && islands.size >= 16) {
			remaining.parallelStream().map { order ->
				solveOrder(islands, tierVariants, tierPx, tightPageCap, config, fit, order, checkCancelled)
			}.toList().filterNotNull()
		} else {
			remaining.mapNotNull { order ->
				solveOrder(islands, tierVariants, tierPx, tightPageCap, config, fit, order, checkCancelled)
			}
		}

		var best = primary
		for (cand in extra) {
			if (best == null || compareSolvedAttempts(cand, best) < 0) best = cand
		}
		return best
	}

	private fun compareSolvedAttempts(a: SolvedAttempt, b: SolvedAttempt): Int {
		if (a.pageCount != b.pageCount) return a.pageCount.compareTo(b.pageCount)
		if (a.tailMaxExtent != b.tailMaxExtent) return a.tailMaxExtent.compareTo(b.tailMaxExtent)
		return a.totalOccupiedArea.compareTo(b.totalOccupiedArea)
	}

	private fun sortIslands(islands: List<UvIsland>, order: PackOrder): List<UvIsland> = when (order) {
		PackOrder.HOLLOW_FIRST_AREA_DESC -> islands.sortedWith(
			compareByDescending<UvIsland> { it.hasHollowInterior }
				.thenByDescending { it.sourceWidth.toLong() * it.sourceHeight.toLong() * it.density * it.density }
				.thenBy { it.packingId }
				.thenBy { it.id },
		)
		PackOrder.AREA_DESC -> islands.sortedWith(
			compareByDescending<UvIsland> { it.sourceWidth.toLong() * it.sourceHeight.toLong() * it.density * it.density }
				.thenBy { it.packingId }
				.thenBy { it.id },
		)
		PackOrder.MAX_SIDE_DESC -> islands.sortedWith(
			compareByDescending<UvIsland> { max(it.sourceWidth, it.sourceHeight) * it.density }
				.thenByDescending { it.sourceWidth.toLong() * it.sourceHeight.toLong() }
				.thenBy { it.packingId }
				.thenBy { it.id },
		)
		PackOrder.PERIMETER_DESC -> islands.sortedWith(
			compareByDescending<UvIsland> { (it.sourceWidth + it.sourceHeight) * it.density }
				.thenBy { it.packingId }
				.thenBy { it.id },
		)
	}

	private fun solveOrder(
		islands: List<UvIsland>,
		variantsByIsland: Map<String, List<IslandMask>>,
		tierPx: Int,
		maxPagesLimit: Int,
		config: AtlasPackConfig,
		fit: Float,
		order: PackOrder,
		checkCancelled: () -> Unit,
	): SolvedAttempt? {
		val cell = config.cellSizePx
		val gridDim = (tierPx / cell).coerceAtLeast(1)
		val pages = ArrayList<PageBitmaskGrid>(min(maxPagesLimit, 4))
		val pockets = ArrayList<PagePocket>()
		val placements = LinkedHashMap<String, AtlasIslandPlacement>(islands.size)
		val scratchBox = IntArray(4)
		var totalArea = 0L

		val sorted = sortIslands(islands, order)
		for (island in sorted) {
			checkAtlasCancelled(checkCancelled)
			val variants = variantsByIsland.getValue(island.id)
			val placed = placeIntoPages(island, variants, pages, pockets, gridDim, cell, maxPagesLimit, allowNewPage = true, scratchBox = scratchBox)
				?: return null
			placements[island.id] = placed.placement
			totalArea += placed.mask.occupiedCells.toLong()
		}

		val pageExtents = IntArray(pages.size)
		for (p in placements.values) {
			val extent = max(p.x + p.width + config.safetyMarginPx, p.y + p.height + config.safetyMarginPx)
			if (extent > pageExtents[p.page]) pageExtents[p.page] = extent
		}
		val tailExtent = if (pageExtents.isEmpty()) 0 else pageExtents.last()
		return SolvedAttempt(fit, pages.size, tailExtent, totalArea, placements, pageExtents, tierPx)
	}

	private fun placeIntoPages(
		island: UvIsland,
		variants: List<IslandMask>,
		pages: ArrayList<PageBitmaskGrid>,
		pockets: ArrayList<PagePocket>,
		newPageGridDim: Int,
		cell: Int,
		maxPages: Int,
		allowNewPage: Boolean,
		scratchBox: IntArray,
	): PlacedChoice? {
		// 1. Hollow pocket priority pass (allows smaller hollow rings to nest inside larger hollow rings too!).
		if (pockets.isNotEmpty()) {
			var bestPocketPage = -1
			var bestPocketX = 0
			var bestPocketY = 0
			var bestPocketMask: IslandMask? = null
			var bestPocketScore = Long.MAX_VALUE

			for (pocket in pockets) {
				val pw = pocket.x1 - pocket.x0
				val ph = pocket.y1 - pocket.y0
				if (pw <= 0 || ph <= 0 || pocket.remainingFreeCells < 4) continue
				val grid = pages[pocket.page]
				for (mask in variants) {
					if (mask.occupiedCells > pocket.remainingFreeCells) continue
					if (mask.maskCellsW > pw || mask.maskCellsH > ph) continue
					val spot = grid.findFirstFreeInRegion(
						mask = mask,
						minCx = pocket.x0,
						maxCx = pocket.x1 - mask.maskCellsW,
						minCy = pocket.y0,
						maxCy = pocket.y1 - mask.maskCellsH,
					) ?: continue
					val cx = spot ushr 16
					val cy = spot and 0xFFFF
					val score = pocket.page.toLong() * 1_000_000_000L +
						(pocket.remainingFreeCells.toLong() - mask.occupiedCells.toLong()) * 4L +
						(if (mask.rotationDeg == 0f) 0L else 1L)
					if (score < bestPocketScore) {
						bestPocketScore = score
						bestPocketPage = pocket.page
						bestPocketX = cx
						bestPocketY = cy
						bestPocketMask = mask
					}
				}
			}

			if (bestPocketMask != null) {
				return commitPlacement(island, bestPocketMask, bestPocketPage, bestPocketX, bestPocketY, pages[bestPocketPage], pockets, cell, scratchBox)
			}
		}

		// 2. Scan existing pages using L1 coarse pyramid + L2 bitmask.
		for (pageIdx in pages.indices) {
			val grid = pages[pageIdx]
			var bestMask: IslandMask? = null
			var bestX = 0
			var bestY = 0
			var bestScore = Long.MAX_VALUE

			for (mask in variants) {
				if (mask.maskCellsW > grid.cols || mask.maskCellsH > grid.rows) continue
				val spot = grid.findFirstFree(mask) ?: continue
				val cx = spot ushr 16
				val cy = spot and 0xFFFF
				val score = (cy + mask.maskCellsH).toLong() * 4_194_304L +
					(cx + mask.maskCellsW).toLong() * 4096L +
					cy.toLong() * 4L +
					(if (mask.rotationDeg == 0f) 0L else 1L)
				if (score < bestScore) {
					bestScore = score
					bestMask = mask
					bestX = cx
					bestY = cy
				}
			}
			if (bestMask != null) {
				return commitPlacement(island, bestMask, pageIdx, bestX, bestY, grid, pockets, cell, scratchBox)
			}
		}

		// 3. Allocate a new page if within budget.
		if (!allowNewPage || pages.size >= maxPages) return null
		val fitting = variants.filter { it.maskCellsW <= newPageGridDim && it.maskCellsH <= newPageGridDim }
		if (fitting.isEmpty()) return null
		val newPageIdx = pages.size
		val newGrid = PageBitmaskGrid(newPageGridDim, newPageGridDim)
		pages += newGrid
		val chosen = fitting.minWith(
			compareBy<IslandMask> { it.maskCellsW.toLong() * it.maskCellsH.toLong() }
				.thenBy { it.maskCellsH }
				.thenBy { if (it.rotationDeg == 0f) 0 else 1 },
		)
		return commitPlacement(island, chosen, newPageIdx, 0, 0, newGrid, pockets, cell, scratchBox)
	}

	private fun commitPlacement(
		island: UvIsland, mask: IslandMask, pageIdx: Int, cx: Int, cy: Int,
		grid: PageBitmaskGrid, pockets: ArrayList<PagePocket>, cell: Int, scratchBox: IntArray,
	): PlacedChoice {
		grid.stamp(mask, cx, cy)
		grid.prunePockets(pockets, pageIdx, cx, cy, cx + mask.maskCellsW, cy + mask.maskCellsH, scratchBox)
		for (lp in mask.localPockets) {
			pockets += PagePocket(pageIdx, cx + lp.x0, cy + lp.y0, cx + lp.x1, cy + lp.y1, lp.freeCells)
		}
		val placement = AtlasIslandPlacement(
			islandId = island.id, assetId = island.assetId, meshIds = island.meshIds, page = pageIdx,
			x = (cx + mask.marginCells) * cell, y = (cy + mask.marginCells) * cell,
			width = mask.corePixelW, height = mask.corePixelH,
			sourceX = island.sourceX, sourceY = island.sourceY,
			sourceWidth = island.sourceWidth, sourceHeight = island.sourceHeight,
			scaleX = mask.scaleX, scaleY = mask.scaleY, rotationDeg = mask.rotationDeg,
			kind = island.kind, collapsedRgba = island.collapsedRgba,
			safetyMarginPx = mask.marginCells * cell,
			rotatedOffsetX = mask.rotatedOffsetX, rotatedOffsetY = mask.rotatedOffsetY,
			shaped = island.shaped,
		)
		return PlacedChoice(placement, mask)
	}

	internal fun buildMask(island: UvIsland, rotationDeg: Float, scaleX: Float, scaleY: Float, config: AtlasPackConfig): IslandMask =
		IslandMaskBuilder.buildMask(island, rotationDeg, scaleX, scaleY, config)
}
