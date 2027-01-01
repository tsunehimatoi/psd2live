/** Hollow-aware 2D bitmask atlas packing kernel shared by AUTO and MANUAL placement modes. */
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
 * Delegates Cubism-aware adaptive page-size / page-count selection and tail-page tightening to
 * [AdaptiveAtlasSizer] while owning the bitmask placement engine, multi-order solver, resolution binary
 * search, and strict zero-shuffle `MANUAL` placement path.
 */
object HollowBitmaskPacker {
	private const val FIT_STEPS = 4096

	private enum class PackOrder {
		HOLLOW_FIRST_AREA_DESC,
		AREA_DESC,
		MAX_SIDE_DESC,
		PERIMETER_DESC,
	}

	class SolvedAttempt(
		val fit: Float,
		val pageCount: Int,
		val tailMaxExtent: Int,
		val totalOccupiedArea: Long,
		val placements: Map<String, AtlasIslandPlacement>,
		val pageMaxExtent: IntArray,
		val baseTierPx: Int,
	)

	private class PlacedChoice(val placement: AtlasIslandPlacement, val mask: IslandMask, val cx: Int, val cy: Int)

	private class StampedMask(val mask: IslandMask, val cx: Int, val cy: Int)

	fun adaptiveSolutionCost(pages: List<AtlasPageSpec>): Double = AdaptiveAtlasSizer.adaptiveSolutionCost(pages)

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

		val tierSolver: (List<UvIsland>, Map<String, List<IslandMask>>, Int, Int, Float, Boolean, Boolean) -> SolvedAttempt? =
			{ subIslands, variants, tierPx, maxPagesLimit, fitVal, subHasHollow, stopSingle ->
				solveAtTier(subIslands, variants, tierPx, maxPagesLimit, config, fitVal, subHasHollow, stopSingle, checkCancelled)
			}

		// Fast path: attempt full resolution (fit = 1.0) first, reusing one set of IslandMasks across all Cubism tiers.
		val fit1Variants = buildVariantsFromBase(islands, baseCoresByIsland, lockedMasksCache, config, 1.0, checkCancelled)
		if (fit1Variants != null) {
			if (config.shrinkTailPage) {
				AdaptiveAtlasSizer.solveAtFullResolution(islands, fit1Variants, config, hasHollow, checkCancelled, tierSolver)?.let { winner ->
					return AtlasLayoutPlan(mode, config, 1f, winner.pages, winner.placements)
				}
			} else {
				var exactMinArea = 0L
				for (island in islands) {
					exactMinArea += fit1Variants.getValue(island.id).minOf { it.occupiedCells }.toLong()
				}
				if (exactMinArea <= totalBudgetCells) {
					solveAtTier(islands, fit1Variants, config.pageSize, config.maxPages, config, 1f, hasHollow, true, checkCancelled)?.let { fixed ->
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
			return solveAtTier(islands, variantsByIsland, config.pageSize, config.maxPages, config, fit.toFloat(), hasHollow, !config.shrinkTailPage, checkCancelled)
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
				val tightened = AdaptiveAtlasSizer.tightenTailPage(solved, islands, variantsAtFit, config, hasHollow, checkCancelled, emptySet(), tierSolver)
				tightened.pages to tightened.placements
			} else {
				AdaptiveAtlasSizer.buildPageSpecsFromExtents(solved, config) to solved.placements
			}
		} else {
			List(solved.pageCount) { idx -> AtlasPageSpec(idx, config.pageSize, config.pageSize) } to solved.placements
		}
		val notices = ArrayList<String>()
		if (bestStep < FIT_STEPS) {
			notices += "Textures scaled to ${String.format(Locale.ROOT, "%.1f", solved.fit * 100f)}% to fit ${config.maxPages} page(s) of ${config.pageSize}px."
		}
		return AtlasLayoutPlan(mode, config, solved.fit, pages, finalPlacements, notices)
	}

	/**
	 * Strict `MANUAL` mode incremental placement:
	 * Locks every preserved island at its exact stored `(page, x, y, width, height, rotationDeg, scaleX, scaleY)`
	 * while enforcing [AtlasPackConfig.pageSize] and [AtlasPackConfig.shrinkTailPage], and places ONLY newly
	 * added / explicitly requested islands into remaining space (expanding adaptively shrunk pages up to
	 * [AtlasPackConfig.pageSize] before allocating an overflow page).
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
		val pageStamps = ArrayList<MutableList<StampedMask>>()
		val expandedPages = HashSet<Int>()
		val pockets = ArrayList<PagePocket>()
		val outPlacements = LinkedHashMap<String, AtlasIslandPlacement>()
		val conflicts = ArrayList<AtlasLockConflict>()
		val notices = ArrayList<String>()
		val scratchBox = IntArray(4)

		// Normalize preserved pages against current config.pageSize and config.shrinkTailPage.
		val effectiveExistingPages = existingPages.map { spec ->
			if (!config.shrinkTailPage) {
				AtlasPageSpec(spec.index, config.pageSize, config.pageSize)
			} else {
				AtlasPageSpec(spec.index, min(spec.width, config.pageSize), min(spec.height, config.pageSize))
			}
		}.toMutableList()
		if (config.shrinkTailPage) {
			for (island in islands) {
				val prev = existingPlacements[island.id] ?: continue
				if (prev.page !in effectiveExistingPages.indices || prev.x < 0 || prev.y < 0) continue
				val reqW = prev.x.toLong() + prev.width.toLong()
				val reqH = prev.y.toLong() + prev.height.toLong()
				val curSpec = effectiveExistingPages[prev.page]
				if (reqW <= curSpec.width && reqH <= curSpec.height) continue
				val needed = max(reqW, reqH)
				if (needed <= config.pageSize) {
					val grown = AdaptiveAtlasSizer.smallestPow2AtLeast(needed.toInt(), AtlasPackConfig.MIN_PAGE_SIZE, config.pageSize)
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
				pageStamps.add(ArrayList())
				pages += PageBitmaskGrid((pw / cell).coerceAtLeast(1), (ph / cell).coerceAtLeast(1))
			}
			return pages[index]
		}

		fun expandPageToCap(pageIdx: Int): Boolean {
			val (pw, ph) = pageDimsPx[pageIdx]
			if (pw >= config.pageSize && ph >= config.pageSize) return false
			val grownGrid = PageBitmaskGrid(defaultGridDim, defaultGridDim)
			for (s in pageStamps[pageIdx]) {
				grownGrid.stamp(s.mask, s.cx, s.cy)
			}
			pages[pageIdx] = grownGrid
			pageDimsPx[pageIdx] = config.pageSize to config.pageSize
			expandedPages += pageIdx
			return true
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
			val outOfBounds = prev.x < 0 || prev.y < 0 || prev.x.toLong() + prev.width.toLong() > pw || prev.y.toLong() + prev.height.toLong() > ph
			if (outOfBounds) {
				conflicts += AtlasLockConflict(island.id, "Locked island lies outside page bounds at (${prev.x}, ${prev.y}) on page ${prev.page}")
			} else if (grid.collidesClipped(mask, placeCx, placeCy)) {
				conflicts += AtlasLockConflict(island.id, "Locked island overlaps neighbor at (${prev.x}, ${prev.y}) on page ${prev.page}")
			}
			grid.stamp(mask, placeCx, placeCy)
			pageStamps[prev.page] += StampedMask(mask, placeCx, placeCy)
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
				var placed = placeIntoPages(island, variants, pages, pockets, defaultGridDim, cell, Int.MAX_VALUE, allowNewPage = false, scratchBox = scratchBox)
				// Before overflowing to a new page, expand any adaptively shrunk existing page up to config.pageSize.
				if (placed == null && config.shrinkTailPage) {
					for (pageIdx in pages.indices) {
						if (!expandPageToCap(pageIdx)) continue
						placed = placeIntoPages(island, variants, pages, pockets, defaultGridDim, cell, Int.MAX_VALUE, allowNewPage = false, scratchBox = scratchBox)
						if (placed != null) break
					}
				}
				if (placed == null) {
					placed = placeIntoPages(island, variants, pages, pockets, defaultGridDim, cell, Int.MAX_VALUE, allowNewPage = true, scratchBox = scratchBox)
						?: error("Unreachable: unbounded page placement failed for ${island.id}")
				}
				while (pageDimsPx.size < pages.size) {
					pageDimsPx += config.pageSize to config.pageSize
					pageStamps.add(ArrayList())
				}
				pageStamps[placed.placement.page] += StampedMask(placed.mask, placed.cx, placed.cy)
				outPlacements[island.id] = placed.placement
				if (island.locked && appliedScale < effScale * 0.99f) {
					conflicts += AtlasLockConflict(island.id, "Locked island exceeded page size ${config.pageSize}px and was clamped")
				}
			}
		}

		// Drop empty trailing pages beyond any placed island, and tighten any expanded or newly appended page.
		val maxUsedPage = outPlacements.values.maxOfOrNull { it.page } ?: -1
		val finalPageCount = max(1, max(preservedPageCount, maxUsedPage + 1)).coerceAtMost(pages.size)
		val pageSpecs = MutableList(finalPageCount) { idx ->
			val (pw, ph) = pageDimsPx[idx]
			AtlasPageSpec(idx, pw, ph)
		}
		if (config.shrinkTailPage) {
			for (idx in 0 until finalPageCount) {
				if (idx !in expandedPages && idx < preservedPageCount) continue
				val origMin = effectiveExistingPages.getOrNull(idx)?.let { max(it.width, it.height) } ?: AtlasPackConfig.MIN_PAGE_SIZE
				var extent = 0
				for (p in outPlacements.values) {
					if (p.page == idx) {
						extent = max(extent, max(p.x + p.width + config.safetyMarginPx, p.y + p.height + config.safetyMarginPx))
					}
				}
				val tightened = AdaptiveAtlasSizer.smallestPow2AtLeast(extent, max(origMin, AtlasPackConfig.MIN_PAGE_SIZE), config.pageSize)
				pageSpecs[idx] = AtlasPageSpec(idx, tightened, tightened)
			}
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
			val shrunk = AdaptiveAtlasSizer.smallestPow2AtLeast(extent, AtlasPackConfig.MIN_PAGE_SIZE, config.pageSize)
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
				val ok = src.filter { AdaptiveAtlasSizer.maskFitsTier(it, tierPx, cell) }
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
		return PlacedChoice(placement, mask, cx, cy)
	}

	fun buildMask(island: UvIsland, rotationDeg: Float, scaleX: Float, scaleY: Float, config: AtlasPackConfig): IslandMask =
		IslandMaskBuilder.buildMask(island, rotationDeg, scaleX, scaleY, config)
}
