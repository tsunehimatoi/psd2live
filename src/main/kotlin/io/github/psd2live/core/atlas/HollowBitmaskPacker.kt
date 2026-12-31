package io.github.psd2live.core.atlas

import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasLockConflict
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasRotationMode
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Single high-efficiency hollow-aware 2D atlas packing kernel shared by both `AUTO` and `MANUAL` modes.
 *
 * Key engineering pillars:
 * 1. **Dual-Level Bitmask Pyramid ([PageBitmaskGrid])**: L2 64-bit rows + L1 `8×8` `coarseAny` / `coarseFull`.
 * 2. **Pruned Hollow Pocket Queue**: Interior hollow cavities of placed rings are probed FIRST via L1/L2
 *    region search, allow multi-level hollow-in-hollow nesting, and shrink/prune immediately as they fill.
 * 3. **Exact Controllable Safety Margin**: `marginCells = ceil(safetyMarginPx / cellSizePx)` dilated around every
 *    island guarantees `>= 2 * safetyMarginPx` artwork-to-artwork clearance everywhere (including inside pockets).
 * 4. **Cached Base Rasterization + Parallel 4-Order Solver**: Pre-rasterizes `(island, angle)` cores once at
 *    `fit = 1.0`, downsamples conservatively during binary search, and runs all 4 pack orders in parallel.
 * 5. **Strict `MANUAL` Mode Zero-Shuffle Guarantee**: Stamps existing placements verbatim (including edge-placed
 *    `x = 0` islands with `safetyMarginPx > 0`) and packs only newly added / explicitly repacked islands.
 */
internal object HollowBitmaskPacker {
	private const val FIT_STEPS = 4096

	private enum class PackOrder {
		HOLLOW_FIRST_AREA_DESC,
		AREA_DESC,
		MAX_SIDE_DESC,
		PERIMETER_DESC,
	}

	private class SolvedAttempt(
		val fit: Float, val pageCount: Int, val tailMaxExtent: Int,
		val totalOccupiedArea: Long, val placements: Map<String, AtlasIslandPlacement>, val pageMaxExtent: IntArray,
	)

	private class PlacedChoice(val placement: AtlasIslandPlacement, val mask: IslandMask)

	/** Packs [islands] in [mode] (`AUTO` or `MANUAL`) under [config], preserving existing spots verbatim in `MANUAL`. */
	fun pack(
		islands: List<UvIsland>,
		config: AtlasPackConfig,
		mode: AtlasMode = AtlasMode.AUTO,
		existingPlacements: Map<String, AtlasIslandPlacement> = emptyMap(),
		repackOnlyIds: Set<String>? = null,
		checkCancelled: () -> Unit = {},
	): AtlasLayoutPlan {
		if (islands.isEmpty()) return AtlasLayoutPlan(mode, config, 1f, emptyList(), emptyMap())
		checkAtlasCancelled(checkCancelled)
		if (mode == AtlasMode.MANUAL && existingPlacements.isNotEmpty()) {
			return packManualPreservingExisting(islands, config, existingPlacements, repackOnlyIds, checkCancelled)
		}

		val cell = config.cellSizePx
		val gridDim = (config.pageSize / cell).coerceAtLeast(1)
		val totalBudgetCells = config.maxPages.toLong() * gridDim.toLong() * gridDim.toLong()
		val marginCells = IslandMaskBuilder.ceilDiv(config.safetyMarginPx, cell)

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

		fun tryFit(step: Int): SolvedAttempt? {
			checkAtlasCancelled(checkCancelled)
			val fit = step.toDouble() / FIT_STEPS

			// 100% sound per-island dimension pruning across exact rotated candidate spans (handles FREE_ANGLE!).
			val maxCoreCells = (gridDim - 2 * marginCells).coerceAtLeast(1)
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

			// Exact dilated-cell area lower-bound check!
			var exactMinArea = 0L
			for (island in islands) {
				exactMinArea += variantsByIsland.getValue(island.id).minOf { it.occupiedCells }.toLong()
			}
			if (exactMinArea > totalBudgetCells) return null

			val orders = if (islands.size >= 8) PackOrder.entries else listOf(PackOrder.HOLLOW_FIRST_AREA_DESC, PackOrder.AREA_DESC)
			val candidates = if (orders.size > 1 && islands.size >= 16) {
				orders.parallelStream().map { order ->
					solveOrder(islands, variantsByIsland, config, fit.toFloat(), order, checkCancelled)
				}.toList().filterNotNull()
			} else {
				orders.mapNotNull { order ->
					solveOrder(islands, variantsByIsland, config, fit.toFloat(), order, checkCancelled)
				}
			}
			return candidates.minWithOrNull(
				compareBy<SolvedAttempt> { it.pageCount }
					.thenBy { it.tailMaxExtent }
					.thenBy { it.totalOccupiedArea },
			)
		}

		// Fast path: try full resolution (fit = 1.0) first!
		var best = tryFit(FIT_STEPS)
		var bestStep = if (best != null) FIT_STEPS else 0

		if (best == null) {
			// Coarse binary search (step 32) then refine down to step 4 — keeping parallel strategies & base-core cache!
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
		}

		val solved = best
		val pages = buildPageSpecs(solved, config)
		val notices = ArrayList<String>()
		if (bestStep < FIT_STEPS) {
			notices += "Textures scaled to ${String.format(Locale.ROOT, "%.1f", solved.fit * 100f)}% to fit ${config.maxPages} page(s) of ${config.pageSize}px."
		}
		return AtlasLayoutPlan(
			mode = mode,
			config = config,
			fit = solved.fit,
			pages = pages,
			placements = solved.placements,
			notices = notices,
		)
	}

	/**
	 * Strict `MANUAL` mode incremental placement:
	 * Locks every preserved island at its exact stored `(page, x, y, width, height, rotationDeg, scaleX, scaleY)`
	 * and places ONLY newly added / explicitly requested islands into remaining free space / hollow pockets.
	 */
	private fun packManualPreservingExisting(
		islands: List<UvIsland>,
		config: AtlasPackConfig,
		existingPlacements: Map<String, AtlasIslandPlacement>,
		repackOnlyIds: Set<String>?,
		checkCancelled: () -> Unit,
	): AtlasLayoutPlan {
		val cell = config.cellSizePx
		val gridDim = (config.pageSize / cell).coerceAtLeast(1)
		val marginCells = IslandMaskBuilder.ceilDiv(config.safetyMarginPx, cell)
		val pages = ArrayList<PageBitmaskGrid>()
		val pockets = ArrayList<PagePocket>()
		val outPlacements = LinkedHashMap<String, AtlasIslandPlacement>()
		val conflicts = ArrayList<AtlasLockConflict>()
		val notices = ArrayList<String>()
		val scratchBox = IntArray(4)

		fun ensurePage(index: Int): PageBitmaskGrid {
			while (pages.size <= index) pages += PageBitmaskGrid(gridDim, gridDim)
			return pages[index]
		}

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
			val placeCx = (prev.x / cell) - marginCells
			val placeCy = (prev.y / cell) - marginCells
			// Use collidesClipped so edge-placed islands (e.g. x = 0 with safetyMarginPx > 0 -> placeCx = -1)
			// never produce false lock conflicts, and stamp() clips negative coords cleanly!
			val outOfBounds = prev.x < 0 || prev.y < 0 || prev.x + prev.width > config.pageSize || prev.y + prev.height > config.pageSize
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
		if (movingIslands.isNotEmpty()) {
			val anglesByIsland = movingIslands.associate { island ->
				val isRectFull = island.localIndices.isEmpty() || island.kind != AtlasIslandKind.NORMAL
				island.id to AngleCandidateSelector.candidatesFor(config.rotationMode, island.hullPoints, island.sourceWidth, island.sourceHeight, isRectFull)
			}
			for (island in sortIslands(movingIslands, PackOrder.HOLLOW_FIRST_AREA_DESC)) {
				checkAtlasCancelled(checkCancelled)
				val effScale = effectiveScale(island, commonFit.toDouble()).toFloat()
				val bases = anglesByIsland.getValue(island.id).map { IslandMaskBuilder.buildBaseCore(island, it, effScale, config) }
				val (variants, appliedScale) = buildBoundedVariants(bases, effScale, config, gridDim)
				val placed = placeIntoPages(island, variants, pages, pockets, gridDim, cell, maxPages = Int.MAX_VALUE, allowNewPage = true, scratchBox = scratchBox)
					?: error("Unreachable: unbounded page placement failed for ${island.id}")
				outPlacements[island.id] = placed.placement
				if (island.locked && appliedScale < effScale * 0.99f) {
					conflicts += AtlasLockConflict(island.id, "Locked island exceeded page size ${config.pageSize}px and was clamped")
				}
			}
		}

		if (pages.size > config.maxPages) notices += "Manual layout uses ${pages.size} page(s), exceeding budget of ${config.maxPages}."
		if (conflicts.isNotEmpty()) notices += "${conflicts.size} locked island(s) overlap a neighbor in manual layout."
		val pageSpecs = pages.indices.map { idx -> AtlasPageSpec(idx, config.pageSize, config.pageSize) }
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
		val pageSpecs = pages.indices.map { AtlasPageSpec(it, config.pageSize, config.pageSize) }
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

	private fun buildPageSpecs(solved: SolvedAttempt, config: AtlasPackConfig): List<AtlasPageSpec> =
		List(solved.pageCount) { idx ->
			if (config.shrinkTailPage && idx == solved.pageCount - 1) {
				val needed = solved.pageMaxExtent[idx].coerceAtLeast(AtlasPackConfig.MIN_PAGE_SIZE)
				var dim = AtlasPackConfig.MIN_PAGE_SIZE
				while (dim < needed && dim < config.pageSize) dim = dim shl 1
				AtlasPageSpec(idx, dim.coerceAtMost(config.pageSize), dim.coerceAtMost(config.pageSize))
			} else {
				AtlasPageSpec(idx, config.pageSize, config.pageSize)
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
		config: AtlasPackConfig,
		fit: Float,
		order: PackOrder,
		checkCancelled: () -> Unit,
	): SolvedAttempt? {
		val cell = config.cellSizePx
		val gridDim = (config.pageSize / cell).coerceAtLeast(1)
		val pages = ArrayList<PageBitmaskGrid>(min(config.maxPages, 4))
		val pockets = ArrayList<PagePocket>()
		val placements = LinkedHashMap<String, AtlasIslandPlacement>(islands.size)
		val scratchBox = IntArray(4)
		var totalArea = 0L

		val sorted = sortIslands(islands, order)
		for (island in sorted) {
			checkAtlasCancelled(checkCancelled)
			val variants = variantsByIsland.getValue(island.id)
			val placed = placeIntoPages(island, variants, pages, pockets, gridDim, cell, config.maxPages, allowNewPage = true, scratchBox = scratchBox)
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
		return SolvedAttempt(fit, pages.size, tailExtent, totalArea, placements, pageExtents)
	}

	private fun placeIntoPages(
		island: UvIsland,
		variants: List<IslandMask>,
		pages: ArrayList<PageBitmaskGrid>,
		pockets: ArrayList<PagePocket>,
		gridDim: Int,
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
		val fitting = variants.filter { it.maskCellsW <= gridDim && it.maskCellsH <= gridDim }
		if (fitting.isEmpty()) return null
		val newPageIdx = pages.size
		val newGrid = PageBitmaskGrid(gridDim, gridDim)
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
