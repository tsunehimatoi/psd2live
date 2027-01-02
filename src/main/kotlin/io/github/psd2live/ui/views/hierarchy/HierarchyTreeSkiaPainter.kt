/** Atlas-backed Skia painter for virtualized hierarchy tree rows with async GPU/CPU ArtMesh thumbnails. */
package io.github.psd2live.ui.views

import androidx.compose.ui.graphics.asSkiaBitmap
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.render.GpuThumbnailService
import io.github.psd2live.render.SkiaShelfAtlas
import io.github.psd2live.render.SkiaShelfAtlasRegistry
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.components.ArtMeshThumbOutcome
import io.github.psd2live.ui.components.ArtMeshThumbnailCache
import io.github.psd2live.ui.state.FileDropIntent
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.TreeDropMark
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.util.UiThreadDispatch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.SamplingMode
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val HIERARCHY_ROW_ATLAS_NS = "hierarchy_rows"

/** Cached visual snapshot key for one hierarchy row strip. Excludes hover state so hover never invalidates row cache. */
private data class HierarchyRowCacheKey(
	val rowKey: String,
	val widthPx: Int,
	val heightPx: Int,
	val densityBits: Int,
	val fontScaleBits: Int,
	val themeHash: Int,
	val stateHash: Int,
)

/** Native Skia painter for fixed-height hierarchy rows, backed by [SkiaShelfAtlas] + [GpuThumbnailService]. */
internal class HierarchySkiaPainter(
	cpuThumbDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AutoCloseable {
	private val primitives = HierarchySkiaPrimitives()
	private val fillPaint get() = primitives.fillPaint
	private val strokePaint get() = primitives.strokePaint
	private val hitMetricsByKey = HashMap<String, HierarchyRowHitMetrics>(256)
	private val hitMetricsKeyByRowKey = HashMap<String, HierarchyRowCacheKey>(256)
	private val keyScratch = HashMap<Int, HierarchyRowCacheKey>(64)
	private val cpuThumbScope = CoroutineScope(SupervisorJob() + cpuThumbDispatcher)
	private val cpuThumbInFlight = ConcurrentHashMap.newKeySet<ArtMeshThumbnailCache.Request>()

	internal var cpuThumbnailDrawsForTest: Int = 0
		private set

	fun hitMetricsOf(rowKey: String): HierarchyRowHitMetrics? = hitMetricsByKey[rowKey]

	fun drawViewport(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		gpu: WindowGpu?,
		fillBackground: Boolean,
		colors: ToolColors,
		displayModel: HierarchyDisplayModel,
		scrollOffsetPx: Float,
		model: RigPreviewModel,
		state: PSD2LiveState,
		searchFilter: HierarchySearchFilter,
		selectedAncestorDeformerIds: Set<String>,
		selectedDescendantLabelByAncestor: Map<String, String>,
		skeletonOwnerByDrawableId: Map<String, Pair<String, String>>,
		treeDragState: TreeDragState,
		fileDrop: FileDropIntent.InsertLayers?,
		hoveredRowIndex: Int,
		hoveredSegmentId: String?,
		thumbGen: Int,
		onThumbBatchReady: () -> Unit,
		showDrawOrderNumbers: Boolean = true,
		atlasOverride: SkiaShelfAtlas? = null,
	) {
		val panelBgArgb = colors.panelBackground.toSkiaArgb()
		if (fillBackground) {
			fillPaint.color = panelBgArgb
			canvas.drawRect(SkiaRect.makeWH(width, height), fillPaint)
		}
		val rows = displayModel.rows
		if (rows.isEmpty() || width <= 1f || height <= 1f) return

		val topPadPx = hierarchyEffectiveTopPadPx(
			baseTopPadPx = HIERARCHY_TOP_PAD_DP * density,
			rootBannerHeightPx = HIERARCHY_ROOT_BANNER_DP * density,
			isDragging = treeDragState.isDragging,
		)
		val rowHeightPx = TREE_ROW_HEIGHT_DP * density
		val rowWidthPx = ceil(width).toInt().coerceAtLeast(1)
		val rowHeightInt = ceil(rowHeightPx).toInt().coerceAtLeast(1)
		val visible = HierarchyFixedRowMath.visibleRange(height, rows.size, topPadPx, rowHeightPx, scrollOffsetPx)
		if (visible.isEmpty()) return

		val themeHash = computeThemeHash(colors)
		val skia = gpu?.activeSkiaContext
		val atlas = atlasOverride ?: if (skia != null) {
			SkiaShelfAtlasRegistry.forWindow(gpu, HIERARCHY_ROW_ATLAS_NS).also {
				it.beginFrame(skia, gpu.renderTurnCount.get())
			}
		} else null

		val dBits = density.toRawBits()
		val fsBits = fontScale.toRawBits()
		keyScratch.clear()

		// Phase A: ensure all visible row strips are baked into the shared GPU shelf atlas (0 snapshots yet).
		if (atlas != null && (skia != null || atlasOverride != null)) {
			for (idx in visible) {
				val item = rows[idx]
				val thumbStamp = if (item is HierarchyDisplayRow.DrawableItem) {
					ensureVisibleDrawableThumbnail(item, model, state, density, gpu, onThumbBatchReady)
				} else 0L
				val stateHash = computeRowStateHash(
					item, model, state, searchFilter, selectedAncestorDeformerIds,
					selectedDescendantLabelByAncestor, skeletonOwnerByDrawableId, treeDragState, thumbStamp, showDrawOrderNumbers,
				)
				val cacheKey = HierarchyRowCacheKey(item.key, rowWidthPx, rowHeightInt, dBits, fsBits, themeHash, stateHash)
				keyScratch[idx] = cacheKey
				if (atlas.peek(cacheKey) == null) {
					atlas.ensureBaked(skia, cacheKey, rowWidthPx, rowHeightInt) { rowCanvas ->
						paintRowStrip(
							rowCanvas, rowWidthPx.toFloat(), rowHeightPx, density, fontScale, colors, item,
							model, state, searchFilter, selectedAncestorDeformerIds, selectedDescendantLabelByAncestor,
							skeletonOwnerByDrawableId, treeDragState, gpu, showDrawOrderNumbers, onThumbBatchReady,
						)
						hitMetricsKeyByRowKey[item.key] = cacheKey
					}
				}
				if (hitMetricsKeyByRowKey[item.key] != cacheKey || !hitMetricsByKey.containsKey(item.key)) {
					val metrics = hitMetricsByKey.getOrPut(item.key) { HierarchyRowHitMetrics() }
					populateHierarchyHitMetrics(
						metrics, primitives, item, rowWidthPx.toFloat(), density, fontScale, model, state,
						searchFilter, selectedAncestorDeformerIds, selectedDescendantLabelByAncestor,
						skeletonOwnerByDrawableId, showDrawOrderNumbers,
					)
					hitMetricsKeyByRowKey[item.key] = cacheKey
				}
			}
			// Phase B: at most ONE makeImageSnapshot() per dirty page for the whole viewport.
			atlas.flushSnapshots()
		}

		// Phase C: draw all visible rows from the shared atlas (batched into 1-2 GPU draw calls).
		for (idx in visible) {
			val item = rows[idx]
			val y = HierarchyFixedRowMath.rowTopY(idx, topPadPx, rowHeightPx, scrollOffsetPx)
			val slice = if (atlas != null) keyScratch[idx]?.let(atlas::peek) else null
			if (slice != null) {
				val dst = SkiaRect.makeXYWH(0f, y, rowWidthPx.toFloat(), rowHeightInt.toFloat())
				canvas.drawImageRect(slice.image, slice.srcRect, dst, SamplingMode.DEFAULT, null, true)
			} else {
				val saved = canvas.save()
				try {
					canvas.translate(0f, y)
					canvas.clipRect(SkiaRect.makeWH(width, rowHeightPx))
					paintRowStrip(
						canvas, width, rowHeightPx, density, fontScale, colors, item,
						model, state, searchFilter, selectedAncestorDeformerIds, selectedDescendantLabelByAncestor,
						skeletonOwnerByDrawableId, treeDragState, gpu, showDrawOrderNumbers, onThumbBatchReady,
					)
				} finally {
					canvas.restoreToCount(saved)
				}
			}
		}

		drawHoverAndDragOverlays(
			canvas, width, height, density, colors, rows, visible, topPadPx, rowHeightPx,
			scrollOffsetPx, model, state, treeDragState, fileDrop, hoveredRowIndex, hoveredSegmentId,
		)
	}

	private fun drawHoverAndDragOverlays(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		colors: ToolColors,
		rows: List<HierarchyDisplayRow>,
		visible: IntRange,
		topPadPx: Float,
		rowHeightPx: Float,
		scrollOffsetPx: Float,
		model: RigPreviewModel,
		state: PSD2LiveState,
		treeDragState: TreeDragState,
		fileDrop: FileDropIntent.InsertLayers?,
		hoveredRowIndex: Int,
		hoveredSegmentId: String?,
	) {
		if (hoveredRowIndex in visible && !treeDragState.isDragging) {
			val item = rows[hoveredRowIndex]
			val y = HierarchyFixedRowMath.rowTopY(hoveredRowIndex, topPadPx, rowHeightPx, scrollOffsetPx)
			val isSelected = isHierarchyRowSelected(item, model, state)
			if (!isSelected) {
				fillPaint.color = colors.controlHover.copy(alpha = 0.30f).toSkiaArgb()
				canvas.drawRect(SkiaRect.makeXYWH(0f, y, width, rowHeightPx), fillPaint)
			}
			if (item is HierarchyDisplayRow.DeformerItem && hoveredSegmentId != null) {
				val bounds = hitMetricsByKey[item.key]?.segmentBounds(hoveredSegmentId)
				if (bounds != null && hoveredSegmentId != state.selectedDeformerId) {
					strokePaint.color = (if (isSelected) colors.selectionText else colors.accentHover).toSkiaArgb()
					strokePaint.strokeWidth = 1f * density
					val uy = y + rowHeightPx - 3.5f * density
					canvas.drawLine(bounds.first, uy, bounds.second, uy, strokePaint)
				}
			}
		}

		val linePx = 2f * density
		val insertY = treeDragState.hoverInsertLineY
		if (treeDragState.isDragging && insertY != null) {
			val indentX = ((TREE_BASE_PADDING_DP + treeDragState.hoverInsertDepth * TREE_INDENT_STEP_DP) * density)
				.coerceIn(4f * density, (width - 24f * density).coerceAtLeast(4f * density))
			fillPaint.color = colors.accent.toSkiaArgb()
			canvas.drawCircle(indentX, insertY, 3f * density, fillPaint)
			canvas.drawRect(SkiaRect.makeXYWH(indentX, insertY - linePx * 0.5f, (width - indentX - 4f * density).coerceAtLeast(1f), linePx), fillPaint)
		}
		if (fileDrop != null) {
			when (fileDrop.mark) {
				TreeDropMark.INTO -> {
					fillPaint.color = colors.accent.copy(alpha = 0.26f).toSkiaArgb()
					canvas.drawRect(SkiaRect.makeXYWH(0f, fileDrop.rowTop, width, fileDrop.rowBottom - fileDrop.rowTop), fillPaint)
				}
				TreeDropMark.ABOVE -> {
					fillPaint.color = colors.accent.toSkiaArgb()
					canvas.drawRect(SkiaRect.makeXYWH(0f, fileDrop.rowTop - linePx * 0.5f, width, linePx), fillPaint)
				}
				TreeDropMark.BELOW -> {
					fillPaint.color = colors.accent.toSkiaArgb()
					canvas.drawRect(SkiaRect.makeXYWH(0f, fileDrop.rowBottom - linePx * 0.5f, width, linePx), fillPaint)
				}
				TreeDropMark.ROOT -> {
					strokePaint.color = colors.accent.toSkiaArgb()
					strokePaint.strokeWidth = 1.5f * density
					canvas.drawRect(SkiaRect.makeXYWH(0.75f * density, 0.75f * density, width - 1.5f * density, height - 1.5f * density), strokePaint)
				}
			}
		}
	}

	private fun computeThemeHash(c: ToolColors): Int {
		var h = c.panelBackground.toSkiaArgb()
		h = 31 * h + c.selection.toSkiaArgb()
		h = 31 * h + c.selectionText.toSkiaArgb()
		h = 31 * h + c.accent.toSkiaArgb()
		h = 31 * h + c.textPrimary.toSkiaArgb()
		h = 31 * h + c.textMuted.toSkiaArgb()
		h = 31 * h + c.textDisabled.toSkiaArgb()
		h = 31 * h + c.warning.toSkiaArgb()
		h = 31 * h + c.border.toSkiaArgb()
		return h
	}

	private fun ensureVisibleDrawableThumbnail(
		item: HierarchyDisplayRow.DrawableItem,
		model: RigPreviewModel,
		state: PSD2LiveState,
		density: Float,
		gpu: WindowGpu?,
		onThumbBatchReady: () -> Unit,
	): Long {
		val d = item.row.drawable
		val isCopy = d.id.raw in model.rig.seeThroughCopies
		val layerId = if (isCopy) null else model.rig.ownLayerIdByDrawableId[d.id.raw]
		if (layerId != null && layerId in state.layout.referenceLayerIds) return 0L
		if (gpu != null && GpuThumbnailService.isEnabled(gpu)) {
			val key = ArtMeshThumbnailCache.buildGpuKey(model, d) ?: return 0L
			val slot = GpuThumbnailService.peek(gpu, key)
			if (slot != null && !slot.image.isClosed) {
				val stamp = (2L shl 32) or (key.hashCode().toLong() and 0xFFFFFFFFL)
				return if (stamp == 0L) 1L else stamp
			}
			ArtMeshThumbnailCache.buildGpuRequest(model, d, key)?.let { req ->
				GpuThumbnailService.request(gpu, req, onThumbBatchReady)
			}
			return 0L
		}
		val tier = ArtMeshThumbnailCache.tier(ceil(14f * density).toInt().coerceAtLeast(1))
		val req = ArtMeshThumbnailCache.buildRequest(model, d, tier) ?: return 0L
		val found = lookupOrRenderCpuThumbnail(req, onThumbBatchReady)
		return when (found.exact) {
			is ArtMeshThumbOutcome.Ready -> {
				val stamp = (2L shl 32) or (req.key.hashCode().toLong() and 0xFFFFFFFFL)
				if (stamp == 0L) 1L else stamp
			}
			ArtMeshThumbOutcome.Empty -> 0L
			null -> if (found.fallback != null) {
				val stamp = (1L shl 32) or (req.key.hashCode().toLong() and 0xFFFFFFFFL)
				if (stamp == 0L) 1L else stamp
			} else 0L
		}
	}

	/**
	 * Returns what the cache holds for [req] now. If the exact thumbnail is missing and not being rendered yet,
	 * also starts one background render, which ends in exactly one [onThumbBatchReady].
	 */
	private fun lookupOrRenderCpuThumbnail(
		req: ArtMeshThumbnailCache.Request,
		onThumbBatchReady: () -> Unit,
	): ArtMeshThumbnailCache.Lookup {
		val before = ArtMeshThumbnailCache.lookup(req)
		if (before.exact != null || !cpuThumbInFlight.add(req)) return before
		// This painter's previous render of the thumbnail may have finished between the lookup and the claim.
		val found = ArtMeshThumbnailCache.lookup(req)
		if (found.exact != null) {
			cpuThumbInFlight.remove(req)
			return found
		}
		cpuThumbScope.launch {
			try {
				ArtMeshThumbnailCache.getOrRender(req)
			} finally {
				// Must come before the callback: the repaint it causes has to be able to start a new render.
				cpuThumbInFlight.remove(req)
			}
			UiThreadDispatch.post { onThumbBatchReady() }
		}
		return found
	}

	private fun computeRowStateHash(
		item: HierarchyDisplayRow,
		model: RigPreviewModel,
		state: PSD2LiveState,
		searchFilter: HierarchySearchFilter,
		selectedAncestorDeformerIds: Set<String>,
		selectedDescendantLabelByAncestor: Map<String, String>,
		skeletonOwnerByDrawableId: Map<String, Pair<String, String>>,
		treeDragState: TreeDragState,
		thumbStamp: Long,
		showDrawOrderNumbers: Boolean,
	): Int = when (item) {
		is HierarchyDisplayRow.ReferenceItem -> {
			val r = item.reference
			val sel = isHierarchyRowSelected(item, model, state)
			var h = r.name.hashCode()
			h = 31 * h + r.mode.ordinal
			h = 31 * h + (if (r.visible) 1 else 0) + (if (r.pinned) 2 else 0) + (if (r.locked) 4 else 0) + (if (sel) 8 else 0)
			h
		}
		is HierarchyDisplayRow.DeformerItem -> {
			val r = item.row
			val chain = r.chain
			val headId = chain.head.id.raw
			val tailId = chain.tail.id.raw
			val selSeg = chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }?.id?.raw
			val isAncestor = selSeg == null && chain.deformers.any { it.id.raw in selectedAncestorDeformerIds }
			val collapsedLabel = if (!r.isExpanded && isAncestor) {
				chain.deformers.asReversed().firstNotNullOfOrNull { selectedDescendantLabelByAncestor[it.id.raw] }
			} else null
			val isVis = chain.deformers.all { state.isDeformerVisible(it.id.raw) }
			val isDragged = treeDragState.isDragging && treeDragState.draggedId == headId
			val isDropTarget = treeDragState.isDragging && treeDragState.hoverTargetId == tailId
			val isBlockedTarget = treeDragState.isDragging && treeDragState.hoverBlockedTargetId == tailId
			var h = chain.displayName.hashCode()
			h = 31 * h + r.depth
			h = 31 * h + (if (r.isLastChild) 1 else 0) + (if (r.isExpanded) 2 else 0) + (if (r.hasChildren) 4 else 0) +
				(if (r.hasSelectedSiblingBelow) 8 else 0) + (if (isAncestor) 16 else 0) + (if (isVis) 32 else 0) +
				(if (isDragged) 64 else 0) + (if (isDropTarget) 128 else 0) + (if (isBlockedTarget) 256 else 0)
			h = 31 * h + (selSeg?.hashCode() ?: 0)
			h = 31 * h + (collapsedLabel?.hashCode() ?: 0)
			h = 31 * h + r.ancestorHasNextSibling.hashCode()
			h = 31 * h + r.ancestorPathActive.hashCode()
			if (searchFilter.active) {
				h = 31 * h + searchFilter.query.hashCode()
				for (d in chain.deformers) h = 31 * h + (if (searchFilter.isMatch(d.id.raw)) 1 else 0)
			}
			h
		}
		is HierarchyDisplayRow.BoneItem -> {
			val r = item.row
			val bId = r.bone.id.raw
			val sel = state.selectedDeformerId == bId
			val drop = treeDragState.isDragging && treeDragState.hoverTargetId == bId
			var h = r.bone.name.hashCode()
			h = 31 * h + r.depth
			h = 31 * h + (if (r.isExpanded) 1 else 0) + (if (r.hasChildren) 2 else 0) + (if (sel) 4 else 0) + (if (drop) 8 else 0)
			if (searchFilter.active) h = 31 * h + searchFilter.query.hashCode()
			h
		}
		is HierarchyDisplayRow.DrawableItem -> {
			val r = item.row
			val d = r.drawable
			val isCopy = d.id.raw in model.rig.seeThroughCopies
			val ownLayerId = model.rig.ownLayerIdByDrawableId[d.id.raw]
			val layerId = if (isCopy) null else ownLayerId
			val itemId = layerId ?: d.id.raw
			val sel = itemId == state.selectedLayerId || itemId in state.selectedLayerIds
			val visLayerId = ownLayerId ?: model.rig.layerIdByDrawableId[d.id.raw]
			val selfVis = visLayerId == null || state.isLayerVisible(visLayerId)
			val effVis = visLayerId == null || visLayerId in state.effectiveVisibleLayerIds
			val isRef = layerId != null && layerId in state.layout.referenceLayerIds
			val pinned = isRef && layerId in state.layout.referencePins
			val isDragged = treeDragState.isDragging && treeDragState.draggedId == itemId
			val isClipTarget = treeDragState.isDragging &&
				treeDragState.hoverDropKind == TreeDropKind.CLIP_MASK &&
				treeDragState.hoverTargetId == d.id.raw
			val isBlockedTarget = treeDragState.isDragging && treeDragState.hoverBlockedTargetId == d.id.raw
			val invertClip = isClipTarget && treeDragState.hoverInvertMask
			val ownerName = skeletonOwnerByDrawableId[d.id.raw]?.second
			val thumbReady = if (thumbStamp != 0L) 1 else 0
			val showOrder = showDrawOrderNumbers && !isRef
			val effectiveOrderInt = if (showOrder) {
				state.getEffectiveDrawOrder(d.id.raw, ownLayerId ?: d.id.raw, d.drawOrder).roundToInt()
			} else 0
			val isOrderOverridden = showOrder && (
				(layerId != null && layerId in state.drawOrderOverrides) ||
					d.id.raw in state.drawOrderOverrides
				)
			var h = d.name.hashCode()
			h = 31 * h + r.depth
			h = 31 * h + (if (r.isLastChild) 1 else 0) + (if (r.hasSelectedSiblingBelow) 2 else 0) +
				(if (sel) 4 else 0) + (if (selfVis) 8 else 0) + (if (effVis) 16 else 0) +
				(if (isRef) 32 else 0) + (if (pinned) 64 else 0) + (if (isDragged) 128 else 0) +
				(if (isClipTarget) 256 else 0) + (if (invertClip) 512 else 0) + (thumbReady shl 10) +
				(if (showOrder) 1 shl 11 else 0) + (if (isOrderOverridden) 1 shl 12 else 0) + (if (isBlockedTarget) 1 shl 13 else 0)
			if (showOrder) h = 31 * h + effectiveOrderInt
			if (thumbStamp != 0L) h = 31 * h + thumbStamp.hashCode()
			h = 31 * h + (ownerName?.hashCode() ?: 0)
			h = 31 * h + r.ancestorHasNextSibling.hashCode()
			h = 31 * h + r.ancestorPathActive.hashCode()
			if (searchFilter.active && searchFilter.isMatch(d.id.raw)) h = 31 * h + searchFilter.query.hashCode()
			h
		}
		is HierarchyDisplayRow.SurfaceSliceItem -> {
			var h = item.name.hashCode()
			h = 31 * h + item.drawOrder.roundToInt()
			h = 31 * h + item.depth
			h
		}
	}

	private fun paintRowStrip(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		colors: ToolColors,
		item: HierarchyDisplayRow,
		model: RigPreviewModel,
		state: PSD2LiveState,
		searchFilter: HierarchySearchFilter,
		selectedAncestorDeformerIds: Set<String>,
		selectedDescendantLabelByAncestor: Map<String, String>,
		skeletonOwnerByDrawableId: Map<String, Pair<String, String>>,
		treeDragState: TreeDragState,
		gpu: WindowGpu?,
		showDrawOrderNumbers: Boolean,
		onThumbBatchReady: () -> Unit,
	) {
		val metrics = hitMetricsByKey.getOrPut(item.key) { HierarchyRowHitMetrics() }
		metrics.reset()
		when (item) {
			is HierarchyDisplayRow.ReferenceItem -> paintHierarchyReferenceRow(canvas, primitives, width, height, density, fontScale, colors, item, model, state, metrics)
			is HierarchyDisplayRow.DeformerItem -> paintHierarchyDeformerRow(
				canvas, primitives, width, height, density, fontScale, colors, item.row, state, searchFilter,
				selectedAncestorDeformerIds, selectedDescendantLabelByAncestor, treeDragState, metrics,
			)
			is HierarchyDisplayRow.BoneItem -> paintHierarchyBoneRow(canvas, primitives, width, height, density, fontScale, colors, item.row, state, searchFilter, treeDragState, metrics)
			is HierarchyDisplayRow.DrawableItem -> paintHierarchyDrawableRow(
				canvas, primitives, width, height, density, fontScale, colors, item.row, model, state, searchFilter,
				skeletonOwnerByDrawableId, treeDragState, gpu, showDrawOrderNumbers, onThumbBatchReady, metrics, ::drawArtMeshIconGpu,
			)
			is HierarchyDisplayRow.SurfaceSliceItem -> paintHierarchySurfaceSliceRow(canvas, primitives, width, height, density, fontScale, colors, item)
		}
	}

	private fun drawArtMeshIconGpu(
		canvas: SkiaCanvas,
		left: Float,
		top: Float,
		sizePx: Float,
		density: Float,
		selected: Boolean,
		alpha: Float,
		fallbackArgb: Int,
		colors: ToolColors,
		model: RigPreviewModel,
		drawable: Drawable,
		gpu: WindowGpu?,
		onThumbBatchReady: () -> Unit,
	) {
		val rrect = SkiaRRect.makeXYWH(left, top, sizePx, sizePx, 2f * density)
		fillPaint.color = colors.panelElevated.toSkiaArgb()
		canvas.drawRRect(rrect, fillPaint)

		var drewThumb = false
		val pad = 0.5f * density
		val inner = SkiaRect.makeXYWH(left + pad, top + pad, (sizePx - pad * 2f).coerceAtLeast(1f), (sizePx - pad * 2f).coerceAtLeast(1f))
		if (gpu != null && GpuThumbnailService.isEnabled(gpu)) {
			val key = ArtMeshThumbnailCache.buildGpuKey(model, drawable)
			if (key != null) {
				val slot = GpuThumbnailService.peek(gpu, key)
				if (slot != null && !slot.image.isClosed) {
					primitives.drawFittedThumbnail(canvas, slot.image, slot.srcLeft, slot.srcTop, slot.srcWidth, slot.srcHeight, inner, alpha)
					drewThumb = true
				} else {
					ArtMeshThumbnailCache.buildGpuRequest(model, drawable, key)?.let { req ->
						GpuThumbnailService.request(gpu, req, onThumbBatchReady)
					}
				}
			}
		} else {
			val tier = ArtMeshThumbnailCache.tier(ceil(sizePx).toInt().coerceAtLeast(1))
			val req = ArtMeshThumbnailCache.buildRequest(model, drawable, tier)
			if (req != null) {
				val readyBitmap = lookupOrRenderCpuThumbnail(req, onThumbBatchReady).image
				if (readyBitmap != null) {
					SkiaImage.makeFromBitmap(readyBitmap.asSkiaBitmap()).use { img ->
						primitives.drawFittedThumbnail(canvas, img, 0f, 0f, img.width.toFloat(), img.height.toFloat(), inner, alpha)
					}
					cpuThumbnailDrawsForTest++
					drewThumb = true
				}
			}
		}

		if (!drewThumb) {
			primitives.drawTrianglePlaceholder(canvas, left, top, sizePx, density, fallbackArgb, alpha)
		}
		strokePaint.color = (if (selected) colors.accent.copy(alpha = 0.70f) else colors.border.copy(alpha = 0.58f)).toSkiaArgb()
		strokePaint.strokeWidth = 0.5f * density
		canvas.drawRRect(rrect, strokePaint)
	}

	override fun close() {
		cpuThumbScope.cancel()
		cpuThumbInFlight.clear()
		hitMetricsByKey.clear()
		hitMetricsKeyByRowKey.clear()
		keyScratch.clear()
		primitives.close()
	}
}
