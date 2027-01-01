/** Skia-backed virtualized hierarchy tree viewport with GPU compositing and inline overlays. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.v2.ScrollbarAdapter
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed as isPrimaryButtonPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import io.github.psd2live.ui.state.isPrimaryPressed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.ComponentPalette
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.GpuThumbnailService
import io.github.psd2live.render.SkiaShelfAtlas
import io.github.psd2live.render.SkiaShelfAtlasRegistry
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.components.ArtMeshThumbOutcome
import io.github.psd2live.ui.components.ArtMeshThumbnailCache
import io.github.psd2live.ui.components.DrawOrderPopover
import io.github.psd2live.ui.components.IconMoveToRoot
import io.github.psd2live.ui.state.FileDropIntent
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ReferenceTarget
import io.github.psd2live.ui.state.TreeDropMark
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.util.UiThreadDispatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PaintStrokeCap as SkiaPaintStrokeCap
import org.jetbrains.skia.PaintStrokeJoin as SkiaPaintStrokeJoin
import org.jetbrains.skia.PathBuilder as SkiaPathBuilder
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.paragraph.FontCollection
import org.jetbrains.skia.paragraph.Paragraph
import org.jetbrains.skia.paragraph.ParagraphBuilder
import org.jetbrains.skia.paragraph.ParagraphStyle
import org.jetbrains.skia.paragraph.TextStyle
import java.awt.Cursor
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val HIERARCHY_ROW_ATLAS_NS = "hierarchy_rows"
private const val HIERARCHY_BOTTOM_SPACER_DP = 60f
private const val HIERARCHY_TOP_PAD_DP = 2f
private const val HIERARCHY_ROOT_BANNER_DP = 26f
private const val SCROLL_ACTIVE_TIMEOUT_NS = 140_000_000L

/** Effective top padding: reserves space for the ROOT drop banner strictly during active drags. */
internal fun hierarchyEffectiveTopPadPx(baseTopPadPx: Float, rootBannerHeightPx: Float, isDragging: Boolean): Float =
	if (isDragging) baseTopPadPx + rootBannerHeightPx else baseTopPadPx

/** Whether [row] can initiate a drag-and-drop reparent/reorder gesture (BoneItem never reparents). */
internal fun canInitiateHierarchyDrag(row: HierarchyDisplayRow): Boolean = when (row) {
	is HierarchyDisplayRow.DeformerItem,
	is HierarchyDisplayRow.DrawableItem,
	-> true
	is HierarchyDisplayRow.BoneItem,
	is HierarchyDisplayRow.ReferenceItem,
	is HierarchyDisplayRow.SurfaceSliceItem,
	-> false
}

/** Toggle selection for clicking a [HierarchyDisplayRow.BoneItem], restoring v4.1.4 click-to-deselect behavior. */
internal fun resolveBoneToggleSelection(selectedDeformerId: String?, boneId: String): String? =
	if (selectedDeformerId == boneId) null else boneId

/** Formats a drawable's effective draw order integer shown to the left of its eye icon. */
internal fun drawableOrderText(drawable: Drawable, ownLayerId: String?, state: PSD2LiveState): String =
	state.getEffectiveDrawOrder(drawable.id.raw, ownLayerId ?: drawable.id.raw, drawable.drawOrder).roundToInt().toString()

/** Interpolates row indices swept during a fast vertical drag across eye icons so no row is skipped. */
internal fun resolveEyeScrubRowRange(lastRowIndex: Int, currentRowIndex: Int, rowCount: Int): IntRange {
	if (rowCount <= 0 || currentRowIndex !in 0 until rowCount) return IntRange.EMPTY
	val anchor = if (lastRowIndex in 0 until rowCount) lastRowIndex else currentRowIndex
	return min(anchor, currentRowIndex)..max(anchor, currentRowIndex)
}

/** Unified fixed-height (`TREE_ROW_HEIGHT_DP = 20.dp`) display row for O(1) virtualized tree rendering & hit-testing. */
internal sealed class HierarchyDisplayRow {
	abstract val key: String

	data class ReferenceItem(
		override val key: String,
		val reference: ReferenceRow,
	) : HierarchyDisplayRow()

	data class DeformerItem(
		override val key: String,
		val row: HierarchyFlatRow.DeformerRow,
	) : HierarchyDisplayRow()

	data class BoneItem(
		override val key: String,
		val row: HierarchyFlatRow.BoneRow,
	) : HierarchyDisplayRow()

	data class DrawableItem(
		override val key: String,
		val row: HierarchyFlatRow.DrawableRow,
	) : HierarchyDisplayRow()

	data class SurfaceSliceItem(
		override val key: String,
		val parentDrawableId: String,
		val hostLayerId: String,
		val name: String,
		val drawOrder: Float,
		val depth: Int,
	) : HierarchyDisplayRow()
}

internal class HierarchyDisplayModel(
	val rows: List<HierarchyDisplayRow>,
	val drawableIndexById: Map<String, Int>,
)

internal fun buildHierarchyDisplayModel(
	overReferences: List<ReferenceRow>,
	flatRows: List<HierarchyFlatRow>,
	underReferences: List<ReferenceRow>,
	relations: HierarchyRelationIndex,
	model: RigPreviewModel,
): HierarchyDisplayModel {
	val out = ArrayList<HierarchyDisplayRow>(overReferences.size + flatRows.size + underReferences.size + 16)
	val drawableIndex = HashMap<String, Int>(flatRows.size)
	overReferences.forEachIndexed { idx, ref ->
		out.add(HierarchyDisplayRow.ReferenceItem("ref_over_$idx", ref))
	}
	for (row in flatRows) {
		when (row) {
			is HierarchyFlatRow.DeformerRow -> out.add(HierarchyDisplayRow.DeformerItem(row.rowKey, row))
			is HierarchyFlatRow.BoneRow -> out.add(HierarchyDisplayRow.BoneItem(row.rowKey, row))
			is HierarchyFlatRow.DrawableRow -> {
				drawableIndex[row.drawable.id.raw] = out.size
				out.add(HierarchyDisplayRow.DrawableItem(row.rowKey, row))
				val slices = relations.surfaceSlicesOf(row.drawable.id.raw)
				for (sIdx in slices.indices) {
					val slice = slices[sIdx]
					val hostLayerId = model.rig.layerIdByDrawableId[row.drawable.id.raw] ?: row.drawable.id.raw
					out.add(
						HierarchyDisplayRow.SurfaceSliceItem(
							key = "${row.rowKey}:slice:$sIdx",
							parentDrawableId = row.drawable.id.raw,
							hostLayerId = hostLayerId,
							name = slice.name,
							drawOrder = slice.drawOrder,
							depth = row.depth + 1,
						),
					)
				}
			}
		}
	}
	underReferences.forEachIndexed { idx, ref ->
		out.add(HierarchyDisplayRow.ReferenceItem("ref_under_$idx", ref))
	}
	return HierarchyDisplayModel(out, drawableIndex)
}

/**
 * Per-row cached horizontal hit intervals recorded when a row strip is painted so clicks and segment hover
 * resolve in O(1) without per-segment Compose `onGloballyPositioned` nodes.
 */
internal class HierarchyRowHitMetrics {
	var chevronLeft: Float = -1f
	var chevronRight: Float = -1f
	var eyeLeft: Float = -1f
	var eyeRight: Float = -1f
	var drawOrderLeft: Float = -1f
	var drawOrderRight: Float = -1f
	var skeletonLeft: Float = -1f
	var skeletonRight: Float = -1f
	var skeletonOwnerId: String? = null
	var segmentIds: Array<String> = emptyArray()
	var segmentLefts: FloatArray = FloatArray(0)
	var segmentRights: FloatArray = FloatArray(0)

	fun resolveSegment(localX: Float, fallback: String): String {
		for (i in segmentIds.indices) {
			if (localX >= segmentLefts[i] && localX <= segmentRights[i]) return segmentIds[i]
		}
		return fallback
	}

	fun segmentBounds(segmentId: String): Pair<Float, Float>? {
		for (i in segmentIds.indices) {
			if (segmentIds[i] == segmentId) return segmentLefts[i] to segmentRights[i]
		}
		return null
	}
}

/** Non-snapshot scroll state + [ScrollbarAdapter] so wheel & scrollbar scroll with zero Compose row recompositions. */
internal class HierarchyScrollController : ScrollbarAdapter {
	@Volatile var offsetPx: Double = 0.0
		private set
	@Volatile var viewportPx: Double = 1.0
		private set
	@Volatile var contentPx: Double = 0.0
		private set
	@Volatile var scrollVersion: Int = 0
		private set
	@Volatile var lastScrollNs: Long = 0L
		private set

	/** Observed strictly by `VerticalScrollbar` so its thumb tracks wheel scroll without recomposing tree rows. */
	private var scrollbarTick by mutableIntStateOf(0)

	var onScrollMutated: (() -> Unit)? = null

	val isScrollActive: Boolean
		get() = lastScrollNs != 0L && (System.nanoTime() - lastScrollNs) < SCROLL_ACTIVE_TIMEOUT_NS

	override val scrollOffset: Double
		get() {
			@Suppress("UNUSED_VARIABLE")
			val tick = scrollbarTick
			return offsetPx
		}

	override val contentSize: Double
		get() {
			@Suppress("UNUSED_VARIABLE")
			val tick = scrollbarTick
			return contentPx
		}

	override val viewportSize: Double
		get() {
			@Suppress("UNUSED_VARIABLE")
			val tick = scrollbarTick
			return viewportPx
		}

	fun updateBounds(viewportHeightPx: Float, contentHeightPx: Float) {
		val vp = viewportHeightPx.toDouble().coerceAtLeast(1.0)
		val ct = contentHeightPx.toDouble().coerceAtLeast(0.0)
		val maxOff = max(0.0, ct - vp)
		val clamped = offsetPx.coerceIn(0.0, maxOff)
		val changed = vp != viewportPx || ct != contentPx || clamped != offsetPx
		viewportPx = vp
		contentPx = ct
		if (clamped != offsetPx) {
			offsetPx = clamped
			scrollVersion++
		}
		if (changed) {
			scrollbarTick++
		}
	}

	fun scrollBy(deltaPx: Double): Boolean {
		val maxOff = max(0.0, contentPx - viewportPx)
		val next = (offsetPx + deltaPx).coerceIn(0.0, maxOff)
		if (kotlin.math.abs(next - offsetPx) < 0.05) return false
		offsetPx = next
		lastScrollNs = System.nanoTime()
		scrollVersion++
		scrollbarTick++
		onScrollMutated?.invoke()
		return true
	}

	fun scrollToImmediate(targetPx: Double) {
		val maxOff = max(0.0, contentPx - viewportPx)
		val next = targetPx.coerceIn(0.0, maxOff)
		if (kotlin.math.abs(next - offsetPx) < 0.05) return
		offsetPx = next
		lastScrollNs = System.nanoTime()
		scrollVersion++
		scrollbarTick++
		onScrollMutated?.invoke()
	}

	fun ensureRowVisible(rowIndex: Int, topPadPx: Float, rowHeightPx: Float) {
		if (rowIndex < 0) return
		val rowTop = (topPadPx + rowIndex * rowHeightPx).toDouble()
		val rowBottom = rowTop + rowHeightPx
		if (rowTop < offsetPx) {
			scrollToImmediate(rowTop)
		} else if (rowBottom > offsetPx + viewportPx) {
			scrollToImmediate(rowBottom - viewportPx)
		}
	}

	override suspend fun scrollTo(scrollOffset: Double) {
		scrollToImmediate(scrollOffset)
	}
}

/** O(1) coordinate mapper for fixed-height hierarchy rows (`topPadPx + i * rowHeightPx - scrollOffsetPx`). */
internal object HierarchyFixedRowMath {
	fun rowTopY(rowIndex: Int, topPadPx: Float, rowHeightPx: Float, scrollOffsetPx: Float): Float =
		topPadPx + rowIndex * rowHeightPx - scrollOffsetPx

	fun rowMidY(rowIndex: Int, topPadPx: Float, rowHeightPx: Float, scrollOffsetPx: Float): Float =
		topPadPx + (rowIndex + 0.5f) * rowHeightPx - scrollOffsetPx

	fun rowIndexAt(localY: Float, rowCount: Int, topPadPx: Float, rowHeightPx: Float, scrollOffsetPx: Float): Int {
		if (rowCount <= 0 || rowHeightPx <= 0f) return -1
		val contentY = localY + scrollOffsetPx - topPadPx
		if (contentY < 0f) return -1
		val idx = floor(contentY / rowHeightPx).toInt()
		return if (idx in 0 until rowCount) idx else -1
	}

	fun visibleRange(
		viewportHeightPx: Float,
		rowCount: Int,
		topPadPx: Float,
		rowHeightPx: Float,
		scrollOffsetPx: Float,
	): IntRange {
		if (rowCount <= 0 || viewportHeightPx <= 0f || rowHeightPx <= 0f) return IntRange.EMPTY
		val first = floor((scrollOffsetPx - topPadPx) / rowHeightPx).toInt().coerceAtLeast(0)
		val last = ceil((scrollOffsetPx + viewportHeightPx - topPadPx) / rowHeightPx).toInt().coerceAtMost(rowCount - 1)
		return if (first <= last) first..last else IntRange.EMPTY
	}
}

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
internal class HierarchySkiaPainter : AutoCloseable {
	private val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
	private val strokePaint = SkiaPaint().apply {
		isAntiAlias = true
		mode = SkiaPaintMode.STROKE
		strokeCap = SkiaPaintStrokeCap.ROUND
		strokeJoin = SkiaPaintStrokeJoin.ROUND
	}
	private val imagePaint = SkiaPaint().apply { isAntiAlias = true }
	private val fontCollection: FontCollection = FontCollection().apply {
		setDefaultFontManager(FontMgr.default)
	}
	private val hitMetricsByKey = HashMap<String, HierarchyRowHitMetrics>(256)
	private val hitMetricsKeyByRowKey = HashMap<String, HierarchyRowCacheKey>(256)
	private val keyScratch = HashMap<Int, HierarchyRowCacheKey>(64)
	private val cpuThumbScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
					ensureVisibleDrawableThumbnail(
						item = item,
						model = model,
						state = state,
						density = density,
						gpu = gpu,
						onThumbBatchReady = onThumbBatchReady,
					)
				} else 0L
				val stateHash = computeRowStateHash(
					item = item,
					model = model,
					state = state,
					searchFilter = searchFilter,
					selectedAncestorDeformerIds = selectedAncestorDeformerIds,
					selectedDescendantLabelByAncestor = selectedDescendantLabelByAncestor,
					skeletonOwnerByDrawableId = skeletonOwnerByDrawableId,
					treeDragState = treeDragState,
					thumbStamp = thumbStamp,
					showDrawOrderNumbers = showDrawOrderNumbers,
				)
				val cacheKey = HierarchyRowCacheKey(
					rowKey = item.key,
					widthPx = rowWidthPx,
					heightPx = rowHeightInt,
					densityBits = dBits,
					fontScaleBits = fsBits,
					themeHash = themeHash,
					stateHash = stateHash,
				)
				keyScratch[idx] = cacheKey
				if (atlas.peek(cacheKey) == null) {
					atlas.ensureBaked(skia, cacheKey, rowWidthPx, rowHeightInt) { rowCanvas ->
						paintRowStrip(
							canvas = rowCanvas,
							width = rowWidthPx.toFloat(),
							height = rowHeightPx,
							density = density,
							fontScale = fontScale,
							colors = colors,
							item = item,
							model = model,
							state = state,
							searchFilter = searchFilter,
							selectedAncestorDeformerIds = selectedAncestorDeformerIds,
							selectedDescendantLabelByAncestor = selectedDescendantLabelByAncestor,
							skeletonOwnerByDrawableId = skeletonOwnerByDrawableId,
							treeDragState = treeDragState,
							gpu = gpu,
							showDrawOrderNumbers = showDrawOrderNumbers,
							onThumbBatchReady = onThumbBatchReady,
						)
						hitMetricsKeyByRowKey[item.key] = cacheKey
					}
				}
				// Reconstruct deterministic hit metrics whenever a cached atlas entry bypassed paintRowStrip
				// (e.g. after viewport remount with a fresh painter or resizing back to a cached width).
				if (hitMetricsKeyByRowKey[item.key] != cacheKey || !hitMetricsByKey.containsKey(item.key)) {
					populateHitMetrics(
						item = item,
						width = rowWidthPx.toFloat(),
						density = density,
						fontScale = fontScale,
						model = model,
						state = state,
						searchFilter = searchFilter,
						selectedAncestorDeformerIds = selectedAncestorDeformerIds,
						selectedDescendantLabelByAncestor = selectedDescendantLabelByAncestor,
						skeletonOwnerByDrawableId = skeletonOwnerByDrawableId,
						showDrawOrderNumbers = showDrawOrderNumbers,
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
						canvas = canvas,
						width = width,
						height = rowHeightPx,
						density = density,
						fontScale = fontScale,
						colors = colors,
						item = item,
						model = model,
						state = state,
						searchFilter = searchFilter,
						selectedAncestorDeformerIds = selectedAncestorDeformerIds,
						selectedDescendantLabelByAncestor = selectedDescendantLabelByAncestor,
						skeletonOwnerByDrawableId = skeletonOwnerByDrawableId,
						treeDragState = treeDragState,
						gpu = gpu,
						showDrawOrderNumbers = showDrawOrderNumbers,
						onThumbBatchReady = onThumbBatchReady,
					)
				} finally {
					canvas.restoreToCount(saved)
				}
			}
		}

		// Layer 2: Dynamic hover & drag overlay drawn ABOVE cached strips (0 row-cache invalidations on hover!).
		if (hoveredRowIndex in visible && !treeDragState.isDragging) {
			val item = rows[hoveredRowIndex]
			val y = HierarchyFixedRowMath.rowTopY(hoveredRowIndex, topPadPx, rowHeightPx, scrollOffsetPx)
			val isSelected = isRowSelected(item, model, state)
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

		// Drag insertion line (indented to target nesting depth with leading dot) & external file-drop markers.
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

	private fun isRowSelected(item: HierarchyDisplayRow, model: RigPreviewModel, state: PSD2LiveState): Boolean = when (item) {
		is HierarchyDisplayRow.ReferenceItem -> when (val t = item.reference.target) {
			is ReferenceTarget.Image -> state.selectedReferenceId == t.id
			is ReferenceTarget.Layer -> state.selectedLayerId == t.layerId || t.layerId in state.selectedLayerIds
		}
		is HierarchyDisplayRow.DeformerItem -> item.row.chain.deformers.any { it.id.raw == state.selectedDeformerId }
		is HierarchyDisplayRow.BoneItem -> state.selectedDeformerId == item.row.bone.id.raw
		is HierarchyDisplayRow.DrawableItem -> {
			val d = item.row.drawable
			val isCopy = d.id.raw in model.rig.seeThroughCopies
			val layerId = if (isCopy) null else model.rig.ownLayerIdByDrawableId[d.id.raw]
			val itemId = layerId ?: d.id.raw
			itemId == state.selectedLayerId || itemId in state.selectedLayerIds
		}
		is HierarchyDisplayRow.SurfaceSliceItem -> false
	}

	/**
	 * Checks thumbnail availability for a visible drawable row and ALWAYS schedules async GPU/CPU
	 * rendering whenever the thumbnail is missing — independent of whether [SkiaShelfAtlas] already
	 * holds a cached triangle-placeholder strip for this row's `stateHash`.
	 *
	 * Returns a non-zero content stamp when a thumbnail is ready (distinct between progressive fallback
	 * and exact/GPU ready, and sensitive to thumbnail key changes), or `0L` while placeholder is shown.
	 */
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
		return when (ArtMeshThumbnailCache.cachedExact(req)) {
			is ArtMeshThumbOutcome.Ready -> {
				val stamp = (2L shl 32) or (req.key.hashCode().toLong() and 0xFFFFFFFFL)
				if (stamp == 0L) 1L else stamp
			}
			ArtMeshThumbOutcome.Empty -> 0L
			null -> {
				if (cpuThumbInFlight.add(req)) {
					cpuThumbScope.launch {
						try {
							ArtMeshThumbnailCache.getOrRender(req)
							UiThreadDispatch.post { onThumbBatchReady() }
						} finally {
							cpuThumbInFlight.remove(req)
						}
					}
				}
				val fallback = ArtMeshThumbnailCache.bestCachedImage(req)
				if (fallback != null) {
					val stamp = (1L shl 32) or (req.key.hashCode().toLong() and 0xFFFFFFFFL)
					if (stamp == 0L) 1L else stamp
				} else 0L
			}
		}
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
			val sel = isRowSelected(item, model, state)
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
		resetHitMetrics(metrics)

		when (item) {
			is HierarchyDisplayRow.ReferenceItem -> paintReferenceRow(canvas, width, height, density, fontScale, colors, item, model, state, metrics)
			is HierarchyDisplayRow.DeformerItem -> paintDeformerRow(
				canvas, width, height, density, fontScale, colors, item.row, state, searchFilter,
				selectedAncestorDeformerIds, selectedDescendantLabelByAncestor, treeDragState, metrics,
			)
			is HierarchyDisplayRow.BoneItem -> paintBoneRow(canvas, width, height, density, fontScale, colors, item.row, state, searchFilter, treeDragState, metrics)
			is HierarchyDisplayRow.DrawableItem -> paintDrawableRow(
				canvas, width, height, density, fontScale, colors, item.row, model, state, searchFilter,
				skeletonOwnerByDrawableId, treeDragState, gpu, showDrawOrderNumbers, onThumbBatchReady, metrics,
			)
			is HierarchyDisplayRow.SurfaceSliceItem -> paintSurfaceSliceRow(canvas, width, height, density, fontScale, colors, item)
		}
	}

	private fun resetHitMetrics(metrics: HierarchyRowHitMetrics) {
		metrics.chevronLeft = -1f
		metrics.chevronRight = -1f
		metrics.eyeLeft = -1f
		metrics.eyeRight = -1f
		metrics.drawOrderLeft = -1f
		metrics.drawOrderRight = -1f
		metrics.skeletonLeft = -1f
		metrics.skeletonRight = -1f
		metrics.skeletonOwnerId = null
		metrics.segmentIds = emptyArray()
		metrics.segmentLefts = FloatArray(0)
		metrics.segmentRights = FloatArray(0)
	}

	/**
	 * Deterministically populates [hitMetricsByKey] for [item] without drawing pixels, so hover and click
	 * hit-testing stay intact immediately after remount when [SkiaShelfAtlas] hits an existing cached strip.
	 */
	private fun populateHitMetrics(
		item: HierarchyDisplayRow,
		width: Float,
		density: Float,
		fontScale: Float,
		model: RigPreviewModel,
		state: PSD2LiveState,
		searchFilter: HierarchySearchFilter,
		selectedAncestorDeformerIds: Set<String>,
		selectedDescendantLabelByAncestor: Map<String, String>,
		skeletonOwnerByDrawableId: Map<String, Pair<String, String>>,
		showDrawOrderNumbers: Boolean,
	) {
		val metrics = hitMetricsByKey.getOrPut(item.key) { HierarchyRowHitMetrics() }
		resetHitMetrics(metrics)
		when (item) {
			is HierarchyDisplayRow.ReferenceItem -> {
				val rightCursor = width - 6f * density
				val eyeSize = 16f * density
				metrics.eyeLeft = rightCursor - eyeSize
				metrics.eyeRight = rightCursor
			}
			is HierarchyDisplayRow.DeformerItem -> {
				val row = item.row
				val chain = row.chain
				val tailDeformer = chain.tail
				val selectedInChain = chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }
				val isSelected = selectedInChain != null
				val isAncestorOfSelected = !isSelected && chain.deformers.any { it.id.raw in selectedAncestorDeformerIds }
				var rightCursor = width - 6f * density
				val eyeSize = 16f * density
				metrics.eyeLeft = rightCursor - eyeSize
				metrics.eyeRight = rightCursor
				rightCursor = metrics.eyeLeft - 4f * density

				if (tailDeformer !is Deformer.Warp) {
					val badgePara = buildParagraph("[Rotation]", "", 0, 0, 9f * density * fontScale, false, max(1f, width * 0.35f))
					try {
						rightCursor -= badgePara.maxIntrinsicWidth + 4f * density
					} finally {
						badgePara.close()
					}
				}
				val collapsedSelectedLabel = if (!row.isExpanded && isAncestorOfSelected) {
					chain.deformers.asReversed().firstNotNullOfOrNull { selectedDescendantLabelByAncestor[it.id.raw] }
				} else null
				if (collapsedSelectedLabel != null) {
					val maxW = min(88f * density, max(1f, rightCursor * 0.4f))
					val colPara = buildParagraph(collapsedSelectedLabel, "", 0, 0, 10f * density * fontScale, true, maxW)
					try {
						rightCursor -= min(maxW, colPara.maxIntrinsicWidth) + 3f * density
					} finally {
						colPara.close()
					}
				}

				var x = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP + 1f) * density
				x += (TREE_ICON_SIZE_DP + 2f) * density
				val chevW = TREE_CHEVRON_WIDTH_DP * density
				if (row.hasChildren) {
					metrics.chevronLeft = x
					metrics.chevronRight = x + chevW
				}
				x += chevW + 2f * density

				val selectedSegmentId = selectedInChain?.id?.raw
				val segCount = chain.deformers.size
				val segIds = Array(segCount) { chain.deformers[it].id.raw }
				val segLefts = FloatArray(segCount)
				val segRights = FloatArray(segCount)
				val textSizePx = 11f * density * fontScale
				for (idx in 0 until segCount) {
					if (x >= rightCursor - 2f) {
						segLefts[idx] = x
						segRights[idx] = x
						continue
					}
					val def = chain.deformers[idx]
					val segId = segIds[idx]
					val segSelected = segId == selectedSegmentId
					if (idx > 0) {
						val slashPara = buildParagraph(" \\ ", "", 0, 0, textSizePx, false, max(1f, rightCursor - x))
						try {
							x += slashPara.maxIntrinsicWidth
						} finally {
							slashPara.close()
						}
					}
					val segStartX = x
					if (idx > 0 && x + 12f * density < rightCursor) {
						x += 12f * density
					}
					val avail = max(1f, rightCursor - x)
					val query = if (searchFilter.isMatch(segId)) searchFilter.query else ""
					val para = buildParagraph(def.name, query, 0, 0, textSizePx, segSelected, avail)
					try {
						x += min(avail, para.maxIntrinsicWidth)
					} finally {
						para.close()
					}
					segLefts[idx] = segStartX
					segRights[idx] = x
				}
				metrics.segmentIds = segIds
				metrics.segmentLefts = segLefts
				metrics.segmentRights = segRights
			}
			is HierarchyDisplayRow.BoneItem -> {
				val row = item.row
				val x = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP + TREE_ICON_SIZE_DP + 4f) * density
				val chevW = TREE_CHEVRON_WIDTH_DP * density
				if (row.hasChildren) {
					metrics.chevronLeft = x
					metrics.chevronRight = x + chevW
				}
			}
			is HierarchyDisplayRow.DrawableItem -> {
				val drawable = item.row.drawable
				val isCopy = drawable.id.raw in model.rig.seeThroughCopies
				val ownLayerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw]
				val layerId = if (isCopy) null else ownLayerId
				val isRef = layerId != null && layerId in state.layout.referenceLayerIds
				val isPinned = isRef && layerId in state.layout.referencePins
				var rightCursor = width - 6f * density
				val eyeSize = 16f * density
				if (layerId != null) {
					metrics.eyeLeft = rightCursor - eyeSize
					metrics.eyeRight = rightCursor
					rightCursor = metrics.eyeLeft - 4f * density
				} else if (showDrawOrderNumbers && !isRef) {
					rightCursor -= eyeSize + 4f * density
				}
				if (showDrawOrderNumbers && !isRef) {
					val orderText = drawableOrderText(drawable, ownLayerId, state)
					val orderPara = buildParagraph(orderText, "", 0, 0, 9.5f * density * fontScale, false, max(1f, width * 0.25f))
					try {
						val ow = orderPara.maxIntrinsicWidth
						metrics.drawOrderLeft = rightCursor - ow
						metrics.drawOrderRight = rightCursor
						rightCursor = metrics.drawOrderLeft - 4f * density
					} finally {
						orderPara.close()
					}
				}
				if (isPinned) {
					rightCursor -= 11f * density + 4f * density
				}
				val owner = skeletonOwnerByDrawableId[drawable.id.raw]
				if (owner != null) {
					val maxW = min(80f * density, max(1f, rightCursor * 0.35f))
					val ownerPara = buildParagraph(owner.second, "", 0, 0, 10f * density * fontScale, false, maxW)
					try {
						val ow = min(maxW, ownerPara.maxIntrinsicWidth) + 6f * density
						metrics.skeletonLeft = rightCursor - ow
						metrics.skeletonRight = rightCursor
						metrics.skeletonOwnerId = owner.first
					} finally {
						ownerPara.close()
					}
				}
			}
			is HierarchyDisplayRow.SurfaceSliceItem -> Unit
		}
	}

	private fun paintGuideLines(
		canvas: SkiaCanvas,
		height: Float,
		density: Float,
		depth: Int,
		isLastChild: Boolean,
		ancestorHasNextSibling: List<Boolean>,
		ancestorPathActive: List<Boolean>,
		hasSelectedSiblingBelow: Boolean,
		isOnSelectedPath: Boolean,
		isSelected: Boolean,
		isExpandedWithChildren: Boolean,
		isAncestorOfSelected: Boolean,
		colors: ToolColors,
	) {
		val midY = height * 0.5f
		val baseStroke = 1f * density
		val activeStroke = 2f * density
		val guideArgb = colors.textPrimary.copy(alpha = 0.42f).toSkiaArgb()
		val activeGuideArgb = if (isSelected) colors.selectionText.copy(alpha = 0.9f).toSkiaArgb() else guideArgb
		val pathArgb = colors.accent.toSkiaArgb()
		val startX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP) * density

		for (a in 0 until depth - 1) {
			if (a < ancestorHasNextSibling.size && ancestorHasNextSibling[a]) {
				val ancX = (TREE_BASE_PADDING_DP + a * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP) * density
				val active = ancestorPathActive.getOrElse(a) { false }
				strokePaint.color = if (active) pathArgb else guideArgb
				strokePaint.strokeWidth = if (active) activeStroke else baseStroke
				canvas.drawLine(ancX, 0f, ancX, height, strokePaint)
			}
		}
		if (depth > 0) {
			val parentX = (TREE_BASE_PADDING_DP + (depth - 1) * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP) * density
			val upperActive = isOnSelectedPath || hasSelectedSiblingBelow
			val lowerActive = !isLastChild && hasSelectedSiblingBelow
			strokePaint.color = if (upperActive) pathArgb else guideArgb
			strokePaint.strokeWidth = if (upperActive) activeStroke else baseStroke
			canvas.drawLine(parentX, 0f, parentX, midY, strokePaint)
			if (!isLastChild) {
				strokePaint.color = if (lowerActive) pathArgb else guideArgb
				strokePaint.strokeWidth = if (lowerActive) activeStroke else baseStroke
				canvas.drawLine(parentX, midY, parentX, height, strokePaint)
			}
			val branchEndX = startX + 1f * density
			strokePaint.color = if (isOnSelectedPath) pathArgb else activeGuideArgb
			strokePaint.strokeWidth = if (isOnSelectedPath) activeStroke else baseStroke
			canvas.drawLine(parentX, midY, branchEndX, midY, strokePaint)
		}
		if (isExpandedWithChildren) {
			val myX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP) * density
			strokePaint.color = if (isAncestorOfSelected) pathArgb else guideArgb
			strokePaint.strokeWidth = if (isAncestorOfSelected) activeStroke else baseStroke
			canvas.drawLine(myX, midY + (TREE_ICON_SIZE_DP * 0.5f) * density, myX, height, strokePaint)
		}
	}

	private fun paintReferenceRow(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		colors: ToolColors,
		item: HierarchyDisplayRow.ReferenceItem,
		model: RigPreviewModel,
		state: PSD2LiveState,
		metrics: HierarchyRowHitMetrics,
	) {
		val ref = item.reference
		val selected = isRowSelected(item, model, state)
		if (selected) {
			fillPaint.color = colors.selection.toSkiaArgb()
			canvas.drawRect(SkiaRect.makeWH(width, height), fillPaint)
		}
		val midY = height * 0.5f
		var rightCursor = width - 6f * density

		// Visibility eye
		val eyeSize = 16f * density
		val eyeLeft = rightCursor - eyeSize
		metrics.eyeLeft = eyeLeft
		metrics.eyeRight = rightCursor
		val eyeTint = if (ref.visible) (if (selected) colors.selectionText else colors.textMuted) else colors.textDisabled.copy(alpha = 0.5f)
		drawEyeIcon(canvas, eyeLeft + eyeSize * 0.5f, midY, 12f * density, ref.visible, eyeTint.toSkiaArgb(), density)
		rightCursor = eyeLeft - 4f * density

		if (ref.locked) {
			val lockSize = 11f * density
			drawLockIcon(canvas, rightCursor - lockSize * 0.5f, midY, lockSize, (if (selected) colors.selectionText else colors.textMuted).toSkiaArgb(), density)
			rightCursor -= lockSize + 4f * density
		}
		if (ref.pinned) {
			val pinSize = 11f * density
			drawPinIcon(canvas, rightCursor - pinSize * 0.5f, midY, pinSize, (if (selected) colors.selectionText else colors.accent).toSkiaArgb(), density)
			rightCursor -= pinSize + 4f * density
		}

		// Mode caption
		val modeText = tr(ref.mode.labelKey)
		val modePara = buildParagraph(
			text = modeText,
			query = "",
			baseArgb = (if (selected) colors.selectionText else colors.textMuted).toSkiaArgb(),
			highlightArgb = colors.accent.toSkiaArgb(),
			fontSizePx = 9.5f * density * fontScale,
			bold = false,
			maxWidth = max(1f, width * 0.35f),
		)
		try {
			val mw = modePara.maxIntrinsicWidth
			rightCursor -= mw
			modePara.paint(canvas, rightCursor, midY - modePara.height * 0.5f)
			rightCursor -= 4f * density
		} finally {
			modePara.close()
		}

		val xStart = (TREE_BASE_PADDING_DP + 1f) * density
		drawReferenceIcon(canvas, xStart + 6f * density, midY, 12f * density, (if (selected) colors.selectionText else colors.accent).toSkiaArgb(), density)
		val textX = xStart + (12f + 14f) * density
		val availW = max(1f, rightCursor - textX)
		val nameArgb = when {
			!ref.visible -> colors.textDisabled.toSkiaArgb()
			selected -> colors.selectionText.toSkiaArgb()
			else -> colors.textPrimary.toSkiaArgb()
		}
		val namePara = buildParagraph(ref.name, "", nameArgb, colors.accent.toSkiaArgb(), 11f * density * fontScale, false, availW)
		try {
			namePara.paint(canvas, textX, midY - namePara.height * 0.5f)
		} finally {
			namePara.close()
		}
	}

	private fun paintDeformerRow(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		colors: ToolColors,
		row: HierarchyFlatRow.DeformerRow,
		state: PSD2LiveState,
		searchFilter: HierarchySearchFilter,
		selectedAncestorDeformerIds: Set<String>,
		selectedDescendantLabelByAncestor: Map<String, String>,
		treeDragState: TreeDragState,
		metrics: HierarchyRowHitMetrics,
	) {
		val chain = row.chain
		val headDeformer = chain.head
		val tailDeformer = chain.tail
		val headId = headDeformer.id.raw
		val tailId = tailDeformer.id.raw
		val selectedInChain = chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }
		val isSelected = selectedInChain != null
		val isAncestorOfSelected = !isSelected && chain.deformers.any { it.id.raw in selectedAncestorDeformerIds }
		val isCurrentDragged = treeDragState.isDragging && treeDragState.draggedId == headId
		val isHoverTarget = treeDragState.isDragging && treeDragState.hoverTargetId == tailId
		val isBlockedTarget = treeDragState.isDragging && treeDragState.hoverBlockedTargetId == tailId

		val bgColor = when {
			isBlockedTarget -> colors.error.copy(alpha = 0.16f)
			isHoverTarget -> colors.accent.copy(alpha = 0.24f)
			isSelected -> colors.selection
			isCurrentDragged -> colors.panelElevated.copy(alpha = 0.45f)
			isAncestorOfSelected -> colors.accent.copy(alpha = 0.06f)
			else -> Color.Transparent
		}
		if (bgColor != Color.Transparent) {
			fillPaint.color = bgColor.toSkiaArgb()
			canvas.drawRect(SkiaRect.makeWH(width, height), fillPaint)
		}
		if (isHoverTarget || isBlockedTarget) {
			strokePaint.color = (if (isBlockedTarget) colors.error else colors.accent).toSkiaArgb()
			strokePaint.strokeWidth = 1.4f * density
			canvas.drawRRect(SkiaRRect.makeXYWH(0.7f * density, 0.7f * density, width - 1.4f * density, height - 1.4f * density, 2.5f * density), strokePaint)
		}

		paintGuideLines(
			canvas = canvas,
			height = height,
			density = density,
			depth = row.depth,
			isLastChild = row.isLastChild,
			ancestorHasNextSibling = row.ancestorHasNextSibling,
			ancestorPathActive = row.ancestorPathActive,
			hasSelectedSiblingBelow = row.hasSelectedSiblingBelow,
			isOnSelectedPath = isSelected || isAncestorOfSelected,
			isSelected = isSelected,
			isExpandedWithChildren = row.isExpanded && row.hasChildren,
			isAncestorOfSelected = isAncestorOfSelected,
			colors = colors,
		)

		val midY = height * 0.5f
		var rightCursor = width - 6f * density
		val isDeformerVis = chain.deformers.all { state.isDeformerVisible(it.id.raw) }

		// Visibility eye
		val eyeSize = 16f * density
		val eyeLeft = rightCursor - eyeSize
		metrics.eyeLeft = eyeLeft
		metrics.eyeRight = rightCursor
		val eyeTint = if (isDeformerVis) (if (isSelected) colors.selectionText else colors.textMuted) else colors.textDisabled.copy(alpha = 0.5f)
		drawEyeIcon(canvas, eyeLeft + eyeSize * 0.5f, midY, 12f * density, isDeformerVis, eyeTint.toSkiaArgb(), density)
		rightCursor = eyeLeft - 4f * density

		// [Rotation] badge
		if (tailDeformer !is Deformer.Warp) {
			val badgePara = buildParagraph(
				text = "[Rotation]",
				query = "",
				baseArgb = (if (isSelected) colors.selectionText.copy(alpha = 0.7f) else colors.textMuted).toSkiaArgb(),
				highlightArgb = colors.accent.toSkiaArgb(),
				fontSizePx = 9f * density * fontScale,
				bold = false,
				maxWidth = max(1f, width * 0.35f),
			)
			try {
				val bw = badgePara.maxIntrinsicWidth
				rightCursor -= bw
				badgePara.paint(canvas, rightCursor, midY - badgePara.height * 0.5f)
				rightCursor -= 4f * density
			} finally {
				badgePara.close()
			}
		}

		// Collapsed selected descendant label
		val collapsedSelectedLabel = if (!row.isExpanded && isAncestorOfSelected) {
			chain.deformers.asReversed().firstNotNullOfOrNull { selectedDescendantLabelByAncestor[it.id.raw] }
		} else null
		if (collapsedSelectedLabel != null) {
			val maxW = min(88f * density, max(1f, rightCursor * 0.4f))
			val colPara = buildParagraph(
				text = collapsedSelectedLabel,
				query = "",
				baseArgb = colors.accent.toSkiaArgb(),
				highlightArgb = colors.accent.toSkiaArgb(),
				fontSizePx = 10f * density * fontScale,
				bold = true,
				maxWidth = maxW,
			)
			try {
				val cw = min(maxW, colPara.maxIntrinsicWidth)
				rightCursor -= cw
				colPara.paint(canvas, rightCursor, midY - colPara.height * 0.5f)
				rightCursor -= 3f * density
			} finally {
				colPara.close()
			}
		}

		// Leading icon + chevron
		var x = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP + 1f) * density
		val headAwt = ComponentPalette.strong(headId)
		val headTint = Color(headAwt.red, headAwt.green, headAwt.blue).toSkiaArgb()
		drawTypeIcon(canvas, x + (TREE_ICON_SIZE_DP * 0.5f) * density, midY, TREE_ICON_SIZE_DP * density, deformerIconKind(headDeformer), headTint, density)
		x += (TREE_ICON_SIZE_DP + 2f) * density

		val chevW = TREE_CHEVRON_WIDTH_DP * density
		if (row.hasChildren) {
			metrics.chevronLeft = x
			metrics.chevronRight = x + chevW
			val chevArgb = (if (isSelected) colors.selectionText else colors.accent).toSkiaArgb()
			drawChevronIcon(canvas, x + chevW * 0.5f, midY, 7f * density, row.isExpanded, chevArgb, density)
		}
		x += chevW + 2f * density

		// Compact chain segments with hit-test bounds
		val selectedSegmentId = selectedInChain?.id?.raw
		val slashArgb = when {
			!isDeformerVis -> colors.textDisabled.toSkiaArgb()
			isSelected -> colors.selectionText.copy(alpha = 0.55f).toSkiaArgb()
			else -> colors.accent.toSkiaArgb()
		}
		val segCount = chain.deformers.size
		val segIds = Array(segCount) { chain.deformers[it].id.raw }
		val segLefts = FloatArray(segCount)
		val segRights = FloatArray(segCount)
		val textSizePx = 11f * density * fontScale

		for (idx in 0 until segCount) {
			if (x >= rightCursor - 2f) {
				segLefts[idx] = x
				segRights[idx] = x
				continue
			}
			val def = chain.deformers[idx]
			val segId = segIds[idx]
			val segSelected = segId == selectedSegmentId
			if (idx > 0) {
				val slashPara = buildParagraph(" \\ ", "", slashArgb, slashArgb, textSizePx, false, max(1f, rightCursor - x))
				try {
					val sw = slashPara.maxIntrinsicWidth
					slashPara.paint(canvas, x, midY - slashPara.height * 0.5f)
					x += sw
				} finally {
					slashPara.close()
				}
			}
			val segStartX = x
			val textArgb = when {
				!isDeformerVis -> colors.textDisabled.toSkiaArgb()
				segSelected -> colors.selectionText.toSkiaArgb()
				isSelected -> colors.selectionText.copy(alpha = 0.62f).toSkiaArgb()
				else -> colors.textPrimary.toSkiaArgb()
			}
			val iconArgb = when {
				!isDeformerVis -> colors.textDisabled.toSkiaArgb()
				segSelected -> colors.selectionText.toSkiaArgb()
				else -> {
					val awt = ComponentPalette.strong(segId)
					Color(awt.red, awt.green, awt.blue).toSkiaArgb()
				}
			}
			if (idx > 0 && x + 12f * density < rightCursor) {
				drawTypeIcon(canvas, x + 5f * density, midY, 10f * density, deformerIconKind(def), iconArgb, density)
				x += 12f * density
			}
			val avail = max(1f, rightCursor - x)
			val query = if (searchFilter.isMatch(segId)) searchFilter.query else ""
			val hiArgb = (if (segSelected || isSelected) colors.selectionText else colors.accent).toSkiaArgb()
			val para = buildParagraph(def.name, query, textArgb, hiArgb, textSizePx, segSelected, avail)
			try {
				para.paint(canvas, x, midY - para.height * 0.5f)
				val drawnW = min(avail, para.maxIntrinsicWidth)
				x += drawnW
			} finally {
				para.close()
			}
			segLefts[idx] = segStartX
			segRights[idx] = x
		}
		metrics.segmentIds = segIds
		metrics.segmentLefts = segLefts
		metrics.segmentRights = segRights
	}

	private fun paintBoneRow(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		colors: ToolColors,
		row: HierarchyFlatRow.BoneRow,
		state: PSD2LiveState,
		searchFilter: HierarchySearchFilter,
		treeDragState: TreeDragState,
		metrics: HierarchyRowHitMetrics,
	) {
		val bone = row.bone
		val boneId = bone.id.raw
		val selected = state.selectedDeformerId == boneId
		val isDrop = treeDragState.isDragging && treeDragState.hoverTargetId == boneId
		val bg = when {
			isDrop -> colors.accent.copy(alpha = 0.28f)
			selected -> colors.accent.copy(alpha = 0.22f)
			else -> Color.Transparent
		}
		if (bg != Color.Transparent) {
			fillPaint.color = bg.toSkiaArgb()
			canvas.drawRect(SkiaRect.makeWH(width, height), fillPaint)
		}
		val midY = height * 0.5f
		var rightCursor = width - 6f * density
		val badgePara = buildParagraph(
			text = tr("canvas.hierarchy.boneBadge"),
			query = "",
			baseArgb = colors.textMuted.toSkiaArgb(),
			highlightArgb = colors.accent.toSkiaArgb(),
			fontSizePx = 9f * density * fontScale,
			bold = false,
			maxWidth = max(1f, width * 0.35f),
		)
		try {
			val bw = badgePara.maxIntrinsicWidth
			rightCursor -= bw
			badgePara.paint(canvas, rightCursor, midY - badgePara.height * 0.5f)
			rightCursor -= 4f * density
		} finally {
			badgePara.close()
		}

		var x = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP) * density
		val iconArgb = (if (selected) colors.accent else colors.textPrimary).toSkiaArgb()
		drawTypeIcon(canvas, x + 6f * density, midY, TREE_ICON_SIZE_DP * density, HierarchyIconKind.BONE, iconArgb, density)
		x += (TREE_ICON_SIZE_DP + 4f) * density

		val chevW = TREE_CHEVRON_WIDTH_DP * density
		if (row.hasChildren) {
			metrics.chevronLeft = x
			metrics.chevronRight = x + chevW
			drawChevronIcon(canvas, x + chevW * 0.5f, midY, 7f * density, row.isExpanded, (if (selected) colors.accent else colors.textMuted).toSkiaArgb(), density)
		}
		x += chevW + 4f * density
		val avail = max(1f, rightCursor - x)
		val namePara = buildParagraph(
			text = bone.name,
			query = if (searchFilter.active) searchFilter.query else "",
			baseArgb = iconArgb,
			highlightArgb = colors.accent.toSkiaArgb(),
			fontSizePx = 11f * density * fontScale,
			bold = false,
			maxWidth = avail,
		)
		try {
			namePara.paint(canvas, x, midY - namePara.height * 0.5f)
		} finally {
			namePara.close()
		}
	}

	private fun paintDrawableRow(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		colors: ToolColors,
		row: HierarchyFlatRow.DrawableRow,
		model: RigPreviewModel,
		state: PSD2LiveState,
		searchFilter: HierarchySearchFilter,
		skeletonOwnerByDrawableId: Map<String, Pair<String, String>>,
		treeDragState: TreeDragState,
		gpu: WindowGpu?,
		showDrawOrderNumbers: Boolean,
		onThumbBatchReady: () -> Unit,
		metrics: HierarchyRowHitMetrics,
	) {
		val drawable = row.drawable
		val isCopy = drawable.id.raw in model.rig.seeThroughCopies
		val ownLayerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw]
		val layerId = if (isCopy) null else ownLayerId
		val itemId = layerId ?: drawable.id.raw
		val isSelected = itemId == state.selectedLayerId || itemId in state.selectedLayerIds
		val visibilityLayerId = ownLayerId ?: model.rig.layerIdByDrawableId[drawable.id.raw]
		val isSelfVisible = visibilityLayerId == null || state.isLayerVisible(visibilityLayerId)
		val isEffectiveVisible = visibilityLayerId == null || visibilityLayerId in state.effectiveVisibleLayerIds
		val isRef = layerId != null && layerId in state.layout.referenceLayerIds
		val isPinned = isRef && layerId in state.layout.referencePins
		val isCurrentDragged = treeDragState.isDragging && treeDragState.draggedId == itemId
		val isClipDropTarget = treeDragState.isDragging &&
			treeDragState.hoverDropKind == TreeDropKind.CLIP_MASK &&
			treeDragState.hoverTargetId == drawable.id.raw
		val isBlockedTarget = treeDragState.isDragging && treeDragState.hoverBlockedTargetId == drawable.id.raw

		val bgColor = when {
			isBlockedTarget -> colors.error.copy(alpha = 0.16f)
			isClipDropTarget -> (if (treeDragState.hoverInvertMask) colors.warning else colors.accent).copy(alpha = 0.26f)
			isSelected -> colors.selection
			isCurrentDragged -> colors.panelElevated.copy(alpha = 0.45f)
			else -> Color.Transparent
		}
		if (bgColor != Color.Transparent) {
			fillPaint.color = bgColor.toSkiaArgb()
			canvas.drawRect(SkiaRect.makeWH(width, height), fillPaint)
		}
		if (isClipDropTarget || isBlockedTarget) {
			strokePaint.color = (if (isBlockedTarget) colors.error else if (treeDragState.hoverInvertMask) colors.warning else colors.accent).toSkiaArgb()
			strokePaint.strokeWidth = 1.2f * density
			canvas.drawRect(SkiaRect.makeXYWH(0.6f * density, 0.6f * density, width - 1.2f * density, height - 1.2f * density), strokePaint)
		}

		paintGuideLines(
			canvas = canvas,
			height = height,
			density = density,
			depth = row.depth,
			isLastChild = row.isLastChild,
			ancestorHasNextSibling = row.ancestorHasNextSibling,
			ancestorPathActive = row.ancestorPathActive,
			hasSelectedSiblingBelow = row.hasSelectedSiblingBelow,
			isOnSelectedPath = isSelected,
			isSelected = isSelected,
			isExpandedWithChildren = false,
			isAncestorOfSelected = false,
			colors = colors,
		)

		val midY = height * 0.5f
		var rightCursor = width - 6f * density
		val eyeSize = 16f * density

		// Eye icon
		if (layerId != null) {
			val eyeLeft = rightCursor - eyeSize
			metrics.eyeLeft = eyeLeft
			metrics.eyeRight = rightCursor
			val eyeTint = if (isSelfVisible) {
				if (!isEffectiveVisible) colors.textDisabled else if (isSelected) colors.selectionText else colors.textMuted
			} else colors.textDisabled.copy(alpha = 0.5f)
			drawEyeIcon(canvas, eyeLeft + eyeSize * 0.5f, midY, 12f * density, isSelfVisible, eyeTint.toSkiaArgb(), density)
			rightCursor = eyeLeft - 4f * density
		} else if (showDrawOrderNumbers && !isRef) {
			rightCursor -= eyeSize + 4f * density
		}

		// Draw order number (to the left of the eye icon)
		if (showDrawOrderNumbers && !isRef) {
			val orderText = drawableOrderText(drawable, ownLayerId, state)
			val isOrderOverridden = (layerId != null && layerId in state.drawOrderOverrides) ||
				drawable.id.raw in state.drawOrderOverrides
			val orderArgb = when {
				!isEffectiveVisible -> colors.textDisabled.toSkiaArgb()
				isSelected -> colors.selectionText.copy(alpha = if (isOrderOverridden) 1f else 0.78f).toSkiaArgb()
				isOrderOverridden -> colors.accent.toSkiaArgb()
				else -> colors.textMuted.toSkiaArgb()
			}
			val orderPara = buildParagraph(
				text = orderText,
				query = "",
				baseArgb = orderArgb,
				highlightArgb = colors.accent.toSkiaArgb(),
				fontSizePx = 9.5f * density * fontScale,
				bold = false,
				maxWidth = max(1f, width * 0.25f),
			)
			try {
				val ow = orderPara.maxIntrinsicWidth
				val orderLeft = rightCursor - ow
				metrics.drawOrderLeft = orderLeft
				metrics.drawOrderRight = rightCursor
				orderPara.paint(canvas, orderLeft, midY - orderPara.height * 0.5f)
				rightCursor = orderLeft - 4f * density
			} finally {
				orderPara.close()
			}
		}

		if (isPinned) {
			val pinSize = 11f * density
			drawPinIcon(canvas, rightCursor - pinSize * 0.5f, midY, pinSize, (if (isSelected) colors.selectionText else colors.accent).toSkiaArgb(), density)
			rightCursor -= pinSize + 4f * density
		}

		// Skeleton owner tag
		val owner = skeletonOwnerByDrawableId[drawable.id.raw]
		if (owner != null) {
			val maxW = min(80f * density, max(1f, rightCursor * 0.35f))
			val ownerPara = buildParagraph(owner.second, "", colors.accent.toSkiaArgb(), colors.accent.toSkiaArgb(), 10f * density * fontScale, false, maxW)
			try {
				val ow = min(maxW, ownerPara.maxIntrinsicWidth) + 6f * density
				val left = rightCursor - ow
				metrics.skeletonLeft = left
				metrics.skeletonRight = rightCursor
				metrics.skeletonOwnerId = owner.first
				ownerPara.paint(canvas, left + 3f * density, midY - ownerPara.height * 0.5f)
				rightCursor = left - 2f * density
			} finally {
				ownerPara.close()
			}
		}

		// Leading icon / GPU mipmapped ArtMesh thumbnail
		val startX = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP) * density
		val layerDotAwt = if (layerId != null) ComponentPalette.strong(layerId) else java.awt.Color.GRAY
		val fallbackArgb = Color(layerDotAwt.red, layerDotAwt.green, layerDotAwt.blue).toSkiaArgb()
		if (isRef) {
			drawReferenceIcon(canvas, startX + 7f * density, midY, 12f * density, (if (isSelected) colors.selectionText else colors.accent).toSkiaArgb(), density)
		} else {
			drawArtMeshIconGpu(
				canvas = canvas,
				left = startX,
				top = midY - 7f * density,
				sizePx = 14f * density,
				density = density,
				selected = isSelected,
				alpha = if (isEffectiveVisible) 1f else 0.45f,
				fallbackArgb = fallbackArgb,
				colors = colors,
				model = model,
				drawable = drawable,
				gpu = gpu,
				onThumbBatchReady = onThumbBatchReady,
			)
		}
		val textX = startX + 27f * density
		val avail = max(1f, rightCursor - textX)
		val nameArgb = when {
			!isEffectiveVisible -> colors.textDisabled.toSkiaArgb()
			isSelected -> colors.selectionText.toSkiaArgb()
			else -> colors.textPrimary.toSkiaArgb()
		}
		val query = if (searchFilter.isMatch(drawable.id.raw)) searchFilter.query else ""
		val hiArgb = (if (isSelected) colors.selectionText else colors.accent).toSkiaArgb()
		val namePara = buildParagraph(drawable.name, query, nameArgb, hiArgb, 11f * density * fontScale, false, avail)
		try {
			namePara.paint(canvas, textX, midY - namePara.height * 0.5f)
		} finally {
			namePara.close()
		}
	}

	private fun paintSurfaceSliceRow(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		colors: ToolColors,
		item: HierarchyDisplayRow.SurfaceSliceItem,
	) {
		val midY = height * 0.5f
		var rightCursor = width - 6f * density
		val badgePara = buildParagraph(
			text = "${tr("canvas.hierarchy.sliceBadge")} #${item.drawOrder.roundToInt()}",
			query = "",
			baseArgb = colors.textMuted.toSkiaArgb(),
			highlightArgb = colors.accent.toSkiaArgb(),
			fontSizePx = 9f * density * fontScale,
			bold = false,
			maxWidth = max(1f, width * 0.4f),
		)
		try {
			val bw = badgePara.maxIntrinsicWidth
			rightCursor -= bw
			badgePara.paint(canvas, rightCursor, midY - badgePara.height * 0.5f)
			rightCursor -= 5f * density
		} finally {
			badgePara.close()
		}
		val x = (TREE_BASE_PADDING_DP + item.depth * TREE_INDENT_STEP_DP) * density
		drawTypeIcon(canvas, x + 6f * density, midY, TREE_ICON_SIZE_DP * density, HierarchyIconKind.SURFACE_SLICE, colors.textMuted.toSkiaArgb(), density)
		val textX = x + (TREE_ICON_SIZE_DP + 5f) * density
		val avail = max(1f, rightCursor - textX)
		val namePara = buildParagraph(item.name, "", colors.textMuted.toSkiaArgb(), colors.accent.toSkiaArgb(), 10.5f * density * fontScale, false, avail)
		try {
			namePara.paint(canvas, textX, midY - namePara.height * 0.5f)
		} finally {
			namePara.close()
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
		val r = 2f * density
		val rect = SkiaRect.makeXYWH(left, top, sizePx, sizePx)
		val rrect = SkiaRRect.makeXYWH(left, top, sizePx, sizePx, r)
		// Subtle dark backdrop inside the 14dp icon box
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
					drawFittedThumbnail(
						canvas = canvas,
						image = slot.image,
						srcLeft = slot.srcLeft,
						srcTop = slot.srcTop,
						srcWidth = slot.srcWidth,
						srcHeight = slot.srcHeight,
						inner = inner,
						alpha = alpha,
					)
					drewThumb = true
				} else {
					ArtMeshThumbnailCache.buildGpuRequest(model, drawable, key)?.let { req ->
						GpuThumbnailService.request(gpu, req, onThumbBatchReady)
					}
				}
			}
		} else {
			// CPU thumbnail fallback when GPU is unavailable or GPU thumbnails are disabled (software mode).
			val tier = ArtMeshThumbnailCache.tier(ceil(sizePx).toInt().coerceAtLeast(1))
			val req = ArtMeshThumbnailCache.buildRequest(model, drawable, tier)
			if (req != null) {
				val exact = ArtMeshThumbnailCache.cachedExact(req)
				val readyBitmap = when (exact) {
					is ArtMeshThumbOutcome.Ready -> exact.image
					ArtMeshThumbOutcome.Empty -> null
					null -> {
						if (cpuThumbInFlight.add(req)) {
							cpuThumbScope.launch {
								try {
									ArtMeshThumbnailCache.getOrRender(req)
									UiThreadDispatch.post { onThumbBatchReady() }
								} finally {
									cpuThumbInFlight.remove(req)
								}
							}
						}
						ArtMeshThumbnailCache.bestCachedImage(req)
					}
				}
				if (readyBitmap != null) {
					val skiaBmp = readyBitmap.asSkiaBitmap()
					SkiaImage.makeFromBitmap(skiaBmp).use { img ->
						drawFittedThumbnail(
							canvas = canvas,
							image = img,
							srcLeft = 0f,
							srcTop = 0f,
							srcWidth = img.width.toFloat(),
							srcHeight = img.height.toFloat(),
							inner = inner,
							alpha = alpha,
						)
					}
					cpuThumbnailDrawsForTest++
					drewThumb = true
				}
			}
		}

		if (!drewThumb) {
			val a = (((fallbackArgb ushr 24) and 0xFF) * alpha + 0.5f).toInt().coerceIn(0, 255)
			val tinted = (a shl 24) or (fallbackArgb and 0x00FFFFFF)
			val cx = left + sizePx * 0.5f
			val cy = top + sizePx * 0.5f
			val rad = sizePx * 0.30f
			val pb = SkiaPathBuilder()
			pb.moveTo(cx, cy - rad)
			pb.lineTo(cx + rad, cy + rad * 0.75f)
			pb.lineTo(cx - rad, cy + rad * 0.75f)
			pb.closePath()
			val p = pb.detach()
			try {
				strokePaint.color = tinted
				strokePaint.strokeWidth = 1.1f * density
				canvas.drawPath(p, strokePaint)
			} finally {
				p.close()
				pb.close()
			}
		}

		val borderColor = if (selected) colors.accent.copy(alpha = 0.70f) else colors.border.copy(alpha = 0.58f)
		strokePaint.color = borderColor.toSkiaArgb()
		strokePaint.strokeWidth = 0.5f * density
		canvas.drawRRect(rrect, strokePaint)
	}

	private fun drawFittedThumbnail(
		canvas: SkiaCanvas,
		image: SkiaImage,
		srcLeft: Float,
		srcTop: Float,
		srcWidth: Float,
		srcHeight: Float,
		inner: SkiaRect,
		alpha: Float,
	) {
		val aspect = (srcWidth / srcHeight.coerceAtLeast(1e-4f)).coerceAtLeast(1e-4f)
		val dstW: Float
		val dstH: Float
		if (aspect >= 1f) {
			dstW = inner.width
			dstH = inner.width / aspect
		} else {
			dstH = inner.height
			dstW = inner.height * aspect
		}
		val dst = SkiaRect.makeXYWH(
			inner.left + (inner.width - dstW) * 0.5f,
			inner.top + (inner.height - dstH) * 0.5f,
			dstW,
			dstH,
		)
		val src = SkiaRect.makeXYWH(srcLeft, srcTop, srcWidth, srcHeight)
		imagePaint.alpha = (alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
		canvas.drawImageRect(image, src, dst, SamplingMode.LINEAR, imagePaint, true)
	}

	private fun drawTypeIcon(
		canvas: SkiaCanvas,
		cx: Float,
		cy: Float,
		sizePx: Float,
		kind: HierarchyIconKind,
		argb: Int,
		density: Float,
	) {
		val r = sizePx * 0.38f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.15f * density
		when (kind) {
			HierarchyIconKind.WARP -> {
				val rect = SkiaRect.makeXYWH(cx - r, cy - r, r * 2f, r * 2f)
				canvas.drawRect(rect, strokePaint)
				strokePaint.strokeWidth = 0.85f * density
				canvas.drawLine(cx, cy - r, cx, cy + r, strokePaint)
				canvas.drawLine(cx - r, cy, cx + r, cy, strokePaint)
			}
			HierarchyIconKind.ROTATION -> {
				canvas.drawCircle(cx, cy, r * 0.92f, strokePaint)
				fillPaint.color = argb
				canvas.drawCircle(cx, cy, r * 0.28f, fillPaint)
			}
			HierarchyIconKind.BONE -> {
				canvas.drawLine(cx - r * 0.75f, cy + r * 0.75f, cx + r * 0.75f, cy - r * 0.75f, strokePaint)
				fillPaint.color = argb
				canvas.drawCircle(cx - r * 0.75f, cy + r * 0.75f, r * 0.30f, fillPaint)
				canvas.drawCircle(cx + r * 0.75f, cy - r * 0.75f, r * 0.30f, fillPaint)
			}
			HierarchyIconKind.SURFACE_SLICE -> {
				canvas.drawLine(cx - r, cy - r * 0.45f, cx + r, cy - r * 0.45f, strokePaint)
				canvas.drawLine(cx - r, cy + r * 0.45f, cx + r, cy + r * 0.45f, strokePaint)
			}
		}
	}

	private fun drawChevronIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, expanded: Boolean, argb: Int, density: Float) {
		val r = sizePx * 0.38f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.25f * density
		val pb = SkiaPathBuilder()
		if (expanded) {
			pb.moveTo(cx - r, cy - r * 0.45f)
			pb.lineTo(cx, cy + r * 0.55f)
			pb.lineTo(cx + r, cy - r * 0.45f)
		} else {
			pb.moveTo(cx - r * 0.45f, cy - r)
			pb.lineTo(cx + r * 0.55f, cy)
			pb.lineTo(cx - r * 0.45f, cy + r)
		}
		val p = pb.detach()
		try {
			canvas.drawPath(p, strokePaint)
		} finally {
			p.close()
			pb.close()
		}
	}

	private fun drawEyeIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, visible: Boolean, argb: Int, density: Float) {
		val rx = sizePx * 0.40f
		val ry = sizePx * 0.26f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.1f * density
		val pb = SkiaPathBuilder()
		pb.moveTo(cx - rx, cy)
		pb.quadTo(cx, cy - ry * 1.6f, cx + rx, cy)
		pb.quadTo(cx, cy + ry * 1.6f, cx - rx, cy)
		pb.closePath()
		val p = pb.detach()
		try {
			canvas.drawPath(p, strokePaint)
		} finally {
			p.close()
			pb.close()
		}
		if (visible) {
			fillPaint.color = argb
			canvas.drawCircle(cx, cy, ry * 0.62f, fillPaint)
		} else {
			canvas.drawLine(cx - rx * 0.85f, cy + ry * 1.15f, cx + rx * 0.85f, cy - ry * 1.15f, strokePaint)
		}
	}

	private fun drawReferenceIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, argb: Int, density: Float) {
		val r = sizePx * 0.40f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.1f * density
		canvas.drawRRect(SkiaRRect.makeXYWH(cx - r, cy - r * 0.8f, r * 2f, r * 1.6f, 1.2f * density), strokePaint)
		canvas.drawLine(cx - r * 0.65f, cy + r * 0.55f, cx - r * 0.1f, cy - r * 0.05f, strokePaint)
		canvas.drawLine(cx - r * 0.1f, cy - r * 0.05f, cx + r * 0.65f, cy + r * 0.55f, strokePaint)
	}

	private fun drawPinIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, argb: Int, density: Float) {
		val r = sizePx * 0.36f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.15f * density
		canvas.drawCircle(cx + r * 0.25f, cy - r * 0.25f, r * 0.45f, strokePaint)
		canvas.drawLine(cx - r * 0.1f, cy + r * 0.1f, cx - r * 0.75f, cy + r * 0.75f, strokePaint)
	}

	private fun drawLockIcon(canvas: SkiaCanvas, cx: Float, cy: Float, sizePx: Float, argb: Int, density: Float) {
		val r = sizePx * 0.36f
		strokePaint.color = argb
		strokePaint.strokeWidth = 1.1f * density
		canvas.drawRect(SkiaRect.makeXYWH(cx - r * 0.8f, cy - r * 0.1f, r * 1.6f, r * 1.1f), strokePaint)
		canvas.drawArc(cx - r * 0.5f, cy - r * 1.0f, cx + r * 0.5f, cy, 180f, 180f, false, strokePaint)
	}

	private fun buildParagraph(
		text: String,
		query: String,
		baseArgb: Int,
		highlightArgb: Int,
		fontSizePx: Float,
		bold: Boolean,
		maxWidth: Float,
	): Paragraph {
		val pStyle = ParagraphStyle().apply {
			maxLinesCount = 1
			ellipsis = "…"
		}
		val baseStyle = TextStyle().apply {
			color = baseArgb
			fontSize = fontSizePx
			fontStyle = if (bold) FontStyle.BOLD else FontStyle.NORMAL
		}
		val builder = ParagraphBuilder(pStyle, fontCollection)
		try {
			if (query.isEmpty()) {
				builder.pushStyle(baseStyle)
				builder.addText(text)
				builder.popStyle()
			} else {
				val lowerText = text.lowercase()
				val lowerQuery = query.lowercase()
				val hiStyle = TextStyle().apply {
					color = highlightArgb
					fontSize = fontSizePx
					fontStyle = FontStyle.BOLD
				}
				try {
					var cursor = 0
					while (cursor < text.length) {
						val hit = lowerText.indexOf(lowerQuery, cursor)
						if (hit < 0) {
							builder.pushStyle(baseStyle)
							builder.addText(text.substring(cursor))
							builder.popStyle()
							break
						}
						if (hit > cursor) {
							builder.pushStyle(baseStyle)
							builder.addText(text.substring(cursor, hit))
							builder.popStyle()
						}
						builder.pushStyle(hiStyle)
						builder.addText(text.substring(hit, hit + query.length))
						builder.popStyle()
						cursor = hit + query.length
					}
				} finally {
					hiStyle.close()
				}
			}
			return builder.build().apply { layout(maxWidth.coerceAtLeast(1f)) }
		} finally {
			builder.close()
			baseStyle.close()
			pStyle.close()
		}
	}

	override fun close() {
		cpuThumbScope.cancel()
		cpuThumbInFlight.clear()
		hitMetricsByKey.clear()
		hitMetricsKeyByRowKey.clear()
		keyScratch.clear()
		fillPaint.close()
		strokePaint.close()
		imagePaint.close()
		fontCollection.close()
	}
}

private sealed class ActiveTreeOverlay {
	data class ReferenceContextMenu(val ref: ReferenceRow, val offset: Offset) : ActiveTreeOverlay()
	data class DeformerContextMenu(val row: HierarchyFlatRow.DeformerRow, val focusDeformer: Deformer, val offset: Offset) : ActiveTreeOverlay()
	data class DrawableContextMenu(
		val drawable: Drawable,
		val layerId: String?,
		val actualParentDeformer: String?,
		val reference: ReferenceRow?,
		val selectionCount: Int,
		val offset: Offset,
	) : ActiveTreeOverlay()
	data class MaskPopover(val drawable: Drawable, val offset: Offset) : ActiveTreeOverlay()
	data class DrawOrderOverlay(val drawable: Drawable, val targetId: String, val offset: Offset) : ActiveTreeOverlay()
}

/**
 * Fixed-height (`TREE_ROW_HEIGHT_DP = 20.dp`) virtualized GPU hierarchy tree viewport.
 *
 * - Caches rendered row strips in the window's shared [SkiaShelfAtlas] (`"hierarchy_rows"`) so wheel and scrollbar
 *   scrolling triggers zero Compose row recompositions and zero CJK `Paragraph` re-shaping.
 * - Draws hover and drag overlays on top of cached strips so sweeping the pointer causes zero row-cache misses.
 * - Mounts context menus and popovers sparsely (at most 1 active overlay at a time).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun HierarchyTreeSkiaViewport(
	displayModel: HierarchyDisplayModel,
	flatHierarchy: HierarchyFlatData,
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	expandedMap: MutableMap<String, Boolean>,
	deformerChildrenMap: Map<String?, List<Deformer>>,
	deformerById: Map<String, Deformer>,
	drawableById: Map<String, Drawable>,
	deformerNameById: Map<String, String>,
	treeDragState: TreeDragState,
	relations: HierarchyRelationIndex,
	relationUi: HierarchyRelationUiContext,
	searchFilter: HierarchySearchFilter,
	selectedDrawableIds: Set<String>,
	selectedAncestorDeformerIds: Set<String>,
	selectedDescendantLabelByAncestor: Map<String, String>,
	scrollController: HierarchyScrollController,
	treeDrop: FileDropIntent.InsertLayers?,
	treeDropZone: Modifier,
	showDrawOrderNumbers: Boolean = true,
	modifierOwnership: HierarchyModifierOwnership = HierarchyModifierOwnership.Empty,
	onRequestOpenDeformPaths: ((String) -> Unit)?,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)?,
	onPendingClipDrop: (PendingClipDrop) -> Unit,
) {
	val colors = LocalToolColors.current
	val density = LocalDensity.current
	val softwareCanvas by io.github.psd2live.ui.state.AppSettings.softwareCanvasFlow.collectAsState()
	val gpuThumbnailsEnabled = !softwareCanvas && !io.github.psd2live.render.CanvasGpu.failed
	val windowGpu = rememberWindowGpu()?.takeIf { gpuThumbnailsEnabled || it.composited.value }
	LaunchedEffect(windowGpu, gpuThumbnailsEnabled) { windowGpu?.requestRedraw() }
	val hoverPreviewHost = LocalHierarchyHoverPreview.current
	val painter = remember { HierarchySkiaPainter() }
	DisposableEffect(painter) {
		onDispose { painter.close() }
	}

	val rowHeightPx = with(density) { TREE_ROW_HEIGHT_DP.dp.toPx() }
	val topPadPx = with(density) { HIERARCHY_TOP_PAD_DP.dp.toPx() }
	val bottomSpacerPx = with(density) { HIERARCHY_BOTTOM_SPACER_DP.dp.toPx() }
	val rootBannerHeightPx = with(density) { HIERARCHY_ROOT_BANNER_DP.dp.toPx() }
	val effectiveTopPadPx = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, treeDragState.isDragging)

	val skeletonOwnerByDrawableId = remember(model) {
		buildMap<String, Pair<String, String>> {
			for (bone in model.config.rigEdits.skeleton?.bones.orEmpty()) {
				for (dId in bone.drawableIds) {
					putIfAbsent(dId, bone.id to bone.name)
				}
			}
		}
	}

	// Non-snapshot mutable interaction state so hover & scroll never trigger Compose recomposition of the tree.
	val hoverBox = remember {
		object {
			var rowIndex: Int = -1
			var segmentId: String? = null
			var version: Int = 0
		}
	}
	val thumbBox = remember {
		object {
			var version: Int = 0
		}
	}
	val eyeScrub = remember {
		object {
			var active: Boolean = false
			var targetVisible: Boolean = true
			var lastRowIndex: Int = -1
			val visitedKeys = HashSet<String>()

			fun end() {
				active = false
				lastRowIndex = -1
				visitedKeys.clear()
			}
		}
	}
	var fallbackDrawTrigger by remember { mutableIntStateOf(0) }
	var viewportCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	var activeOverlay by remember { mutableStateOf<ActiveTreeOverlay?>(null) }
	var hoveringOrderNumber by remember { mutableStateOf(false) }

	val useHole = windowGpu != null && windowGpu.composited.value
	val requestViewportRedraw: () -> Unit = remember(windowGpu, useHole) {
		{
			if (useHole) windowGpu.requestRedraw() else fallbackDrawTrigger++
		}
	}
	DisposableEffect(scrollController, requestViewportRedraw) {
		scrollController.onScrollMutated = requestViewportRedraw
		onDispose {
			if (scrollController.onScrollMutated === requestViewportRedraw) {
				scrollController.onScrollMutated = null
			}
		}
	}

	val totalContentPx = effectiveTopPadPx + displayModel.rows.size * rowHeightPx + bottomSpacerPx
	var viewportHeightPx by remember { mutableStateOf(400f) }
	LaunchedEffect(viewportHeightPx, totalContentPx) {
		scrollController.updateBounds(viewportHeightPx, totalContentPx)
	}

	val displayModelNow by rememberUpdatedState(displayModel)
	val flatHierarchyNow by rememberUpdatedState(flatHierarchy)
	val stateNow by rememberUpdatedState(state)
	val modelNow by rememberUpdatedState(model)
	val skeletonEd = skeletonEditor(state, viewModel)
	val skeletonEdNow by rememberUpdatedState(skeletonEd)
	val searchFilterNow by rememberUpdatedState(searchFilter)
	val selectedAncNow by rememberUpdatedState(selectedAncestorDeformerIds)
	val selectedDescLabelNow by rememberUpdatedState(selectedDescendantLabelByAncestor)
	val treeDropNow by rememberUpdatedState(treeDrop)
	val showDrawOrderNumbersNow by rememberUpdatedState(showDrawOrderNumbers)
	val modifierOwnershipNow by rememberUpdatedState(modifierOwnership)
	val colorsNow by rememberUpdatedState(colors)
	val rowDepthByObjectId = remember(displayModel) {
		buildMap<String, Int>(displayModel.rows.size) {
			for (r in displayModel.rows) {
				when (r) {
					is HierarchyDisplayRow.DeformerItem -> put(r.row.chain.tail.id.raw, r.row.depth)
					is HierarchyDisplayRow.DrawableItem -> put(r.row.drawable.id.raw, r.row.depth)
					else -> Unit
				}
			}
		}
	}
	val rowDepthByObjectIdNow by rememberUpdatedState(rowDepthByObjectId)

	fun currentRowVisibility(row: HierarchyDisplayRow): Boolean? = when (row) {
		is HierarchyDisplayRow.ReferenceItem -> row.reference.visible
		is HierarchyDisplayRow.DeformerItem -> row.row.chain.deformers.all { stateNow.isDeformerVisible(it.id.raw) }
		is HierarchyDisplayRow.DrawableItem -> {
			val isCopy = row.row.drawable.id.raw in modelNow.rig.seeThroughCopies
			val layerId = if (isCopy) null else modelNow.rig.ownLayerIdByDrawableId[row.row.drawable.id.raw]
			layerId?.let { stateNow.isLayerVisible(it) }
		}
		is HierarchyDisplayRow.BoneItem,
		is HierarchyDisplayRow.SurfaceSliceItem,
		-> null
	}

	fun applyRowsVisibilityBatch(rowsToApply: List<HierarchyDisplayRow>, visible: Boolean) {
		if (rowsToApply.isEmpty()) return
		val layerUpdates = LinkedHashMap<String, Boolean>()
		val deformerUpdates = LinkedHashMap<String, Boolean>()
		for (r in rowsToApply) {
			when (r) {
				is HierarchyDisplayRow.ReferenceItem -> {
					if (r.reference.visible != visible) viewModel.setReferenceVisible(r.reference.target, visible)
				}
				is HierarchyDisplayRow.DeformerItem -> {
					for (def in r.row.chain.deformers) {
						if (stateNow.isDeformerVisible(def.id.raw) != visible) {
							deformerUpdates[def.id.raw] = visible
						}
					}
				}
				is HierarchyDisplayRow.DrawableItem -> {
					val isCopy = r.row.drawable.id.raw in modelNow.rig.seeThroughCopies
					val layerId = if (isCopy) null else modelNow.rig.ownLayerIdByDrawableId[r.row.drawable.id.raw]
					if (layerId != null && stateNow.isLayerVisible(layerId) != visible) {
						layerUpdates[layerId] = visible
					}
				}
				is HierarchyDisplayRow.BoneItem,
				is HierarchyDisplayRow.SurfaceSliceItem,
				-> Unit
			}
		}
		if (layerUpdates.isNotEmpty()) viewModel.setLayersVisibility(layerUpdates)
		if (deformerUpdates.isNotEmpty()) viewModel.setDeformersVisibility(deformerUpdates)
	}

	fun itemLayoutForRow(
		rowIdx: Int,
		localX: Float = 0f,
		activeTopPadPx: Float = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, treeDragState.isDragging),
	): ItemLayoutInfo? {
		val rows = displayModelNow.rows
		if (rowIdx !in rows.indices) return null
		val top = HierarchyFixedRowMath.rowTopY(rowIdx, activeTopPadPx, rowHeightPx, scrollController.offsetPx.toFloat())
		val bottom = top + rowHeightPx
		return when (val item = rows[rowIdx]) {
			is HierarchyDisplayRow.DeformerItem -> {
				val chain = item.row.chain
				val head = chain.head
				val tail = chain.tail
				val selInChain = chain.deformers.firstOrNull { it.id.raw == stateNow.selectedDeformerId }?.id?.raw ?: tail.id.raw
				val segId = painter.hitMetricsOf(item.key)?.resolveSegment(localX, selInChain) ?: selInChain
				ItemLayoutInfo(
					id = head.id.raw,
					targetId = tail.id.raw,
					selectId = segId,
					name = chain.displayName,
					isDeformer = true,
					currentParentId = effectiveParent(head.id.raw, head.parent?.raw, stateNow.hierarchyParentOverrides),
					top = top,
					bottom = bottom,
				)
			}
			is HierarchyDisplayRow.BoneItem -> {
				val bone = item.row.bone
				ItemLayoutInfo(
					id = bone.id.raw,
					targetId = bone.id.raw,
					selectId = bone.id.raw,
					name = bone.name,
					isDeformer = true,
					currentParentId = bone.parent,
					top = top,
					bottom = bottom,
				)
			}
			is HierarchyDisplayRow.DrawableItem -> {
				val d = item.row.drawable
				val isCopy = d.id.raw in modelNow.rig.seeThroughCopies
				val ownLayerId = modelNow.rig.ownLayerIdByDrawableId[d.id.raw]
				val layerId = if (isCopy) null else ownLayerId
				val itemId = layerId ?: d.id.raw
				ItemLayoutInfo(
					id = itemId,
					targetId = itemId,
					selectId = itemId,
					name = d.name,
					isDeformer = false,
					currentParentId = effectiveParent(d.id.raw, d.parentDeformerId?.raw, stateNow.hierarchyParentOverrides),
					top = top,
					bottom = bottom,
					objectId = d.id.raw,
				)
			}
			else -> null
		}
	}

	fun visibleDragBoundsSnapshot(includeRoot: Boolean = treeDragState.isDragging): List<ItemLayoutInfo> {
		val rows = displayModelNow.rows
		val activeTopPad = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, includeRoot)
		val vis = HierarchyFixedRowMath.visibleRange(viewportHeightPx, rows.size, activeTopPad, rowHeightPx, scrollController.offsetPx.toFloat())
		val list = ArrayList<ItemLayoutInfo>(vis.count() + 1)
		if (includeRoot) {
			list.add(
				ItemLayoutInfo(
					id = "ROOT",
					targetId = "ROOT",
					selectId = "ROOT",
					name = tr("canvas.hierarchy.root"),
					isDeformer = true,
					currentParentId = null,
					top = 0f,
					bottom = rootBannerHeightPx,
				),
			)
		}
		for (i in vis) {
			itemLayoutForRow(i, activeTopPadPx = activeTopPad)?.let(list::add)
		}
		return list
	}

	val visualStamp = remember(
		displayModel,
		state.selectedLayerId,
		state.selectedLayerIds,
		state.selectedDeformerId,
		state.selectedReferenceId,
		state.layerVisibility,
		state.deformerVisibility,
		state.effectiveVisibleLayerIds,
		state.hierarchyParentOverrides,
		state.drawOrderOverrides,
		state.layout.referenceLayerIds,
		state.layout.referencePins,
		showDrawOrderNumbers,
		searchFilter,
		colors,
		treeDragState.isDragging,
		treeDragState.draggedId,
		treeDragState.hoverTargetId,
		treeDragState.hoverBlockedTargetId,
		treeDragState.hoverDropKind,
		treeDragState.hoverInvertMask,
		treeDragState.hoverInsertLineY,
		treeDragState.hoverInsertDepth,
		treeDrop,
	) { Any() }

	val dirtyState = remember {
		object {
			var lastScrollVer = -1
			var lastHoverVer = -1
			var lastThumbVer = -1
			var lastVisual: Any? = null
		}
	}
	LaunchedEffect(windowGpu, visualStamp) {
		windowGpu?.requestRedraw()
	}

	val holeId = remember { "hierarchy_tree_viewport:${System.identityHashCode(painter)}" }
	val showRootDropBanner = treeDragState.isDragging
	val isRootTarget = showRootDropBanner && treeDragState.hoverTargetId == "ROOT"
	val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy

	Box(
		modifier = Modifier
			.fillMaxSize()
			.onGloballyPositioned { viewportCoords = it }
			.onSizeChanged { size ->
				viewportHeightPx = size.height.toFloat().coerceAtLeast(1f)
				scrollController.updateBounds(viewportHeightPx, totalContentPx)
			}
			.then(treeDropZone)
			.onPointerEvent(PointerEventType.Scroll) { event ->
				val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
				if (deltaY != 0f) {
					if (hoverPreviewHost?.value != null) hoverPreviewHost.value = null
					if (stateNow.hoveredLayerId != null || stateNow.hoveredDeformerId != null) {
						viewModel.setHoveredItem(null, null)
					}
					if (scrollController.scrollBy(deltaY * rowHeightPx * 3.0)) {
						event.changes.forEach { it.consume() }
					}
				}
			}
			.onPointerEvent(PointerEventType.Move) { event ->
				val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
				if (eyeScrub.active) {
					if (!event.buttons.isPrimaryButtonPressed) {
						eyeScrub.end()
						return@onPointerEvent
					}
					val scrubTopPad = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, isDragging = false)
					val rows = displayModelNow.rows
					val idx = HierarchyFixedRowMath.rowIndexAt(pos.y, rows.size, scrubTopPad, rowHeightPx, scrollController.offsetPx.toFloat())
					val range = resolveEyeScrubRowRange(eyeScrub.lastRowIndex, idx, rows.size)
					if (!range.isEmpty()) {
						val newlyVisited = ArrayList<HierarchyDisplayRow>()
						for (i in range) {
							val candidate = rows[i]
							if (eyeScrub.visitedKeys.add(candidate.key)) {
								newlyVisited += candidate
							}
						}
						eyeScrub.lastRowIndex = idx
						applyRowsVisibilityBatch(newlyVisited, eyeScrub.targetVisible)
					}
					event.changes.forEach { it.consume() }
					return@onPointerEvent
				}
				if (treeDragState.isPressed) {
					val willDrag = treeDragState.isDragging || (pos - treeDragState.pressPos).getDistance() > 4f
					treeDragState.onMove(
						pos = pos,
						itemBounds = visibleDragBoundsSnapshot(includeRoot = willDrag),
						deformers = modelNow.rig.puppet.deformers,
						parentOverrides = stateNow.hierarchyParentOverrides,
						relations = relations,
						altPressed = event.keyboardModifiers.isAltPressed,
						canClipTarget = { id ->
							val d = drawableById[id]
							val lId = modelNow.rig.layerIdByDrawableId[id]
							d != null && d.mesh != null &&
								!modifierOwnershipNow.isModifierGeneratedMesh(id) &&
								(lId == null || lId !in stateNow.layout.referenceLayerIds)
						},
						modifierOwnership = modifierOwnershipNow,
						rowDepthByObjectId = rowDepthByObjectIdNow,
					)
					requestViewportRedraw()
					return@onPointerEvent
				}
				if (scrollController.isScrollActive) return@onPointerEvent
				val hoverTopPad = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, isDragging = false)
				val idx = HierarchyFixedRowMath.rowIndexAt(pos.y, displayModelNow.rows.size, hoverTopPad, rowHeightPx, scrollController.offsetPx.toFloat())
				val row = displayModelNow.rows.getOrNull(idx)
				val hoverHit = row?.let { painter.hitMetricsOf(it.key) }
				val onOrderNum = editable && row is HierarchyDisplayRow.DrawableItem &&
					!modifierOwnershipNow.isModifierGeneratedMesh(row.row.drawable.id.raw) &&
					hoverHit != null && hoverHit.drawOrderLeft >= 0f && pos.x in hoverHit.drawOrderLeft..hoverHit.drawOrderRight
				if (hoveringOrderNumber != onOrderNum) hoveringOrderNumber = onOrderNum
				val segId = if (row is HierarchyDisplayRow.DeformerItem) {
					val fallback = row.row.chain.deformers.firstOrNull { it.id.raw == stateNow.selectedDeformerId }?.id?.raw ?: row.row.chain.tail.id.raw
					painter.hitMetricsOf(row.key)?.resolveSegment(pos.x, fallback) ?: fallback
				} else null
				if (hoverBox.rowIndex != idx || hoverBox.segmentId != segId) {
					hoverBox.rowIndex = idx
					hoverBox.segmentId = segId
					hoverBox.version++
					requestViewportRedraw()
					when (row) {
						is HierarchyDisplayRow.DeformerItem -> {
							if (hoverPreviewHost?.value is HierarchyHoverPreview.Mesh) hoverPreviewHost.value = null
							viewModel.setHoveredItem(layerId = null, deformerId = segId)
						}
						is HierarchyDisplayRow.DrawableItem -> {
							val d = row.row.drawable
							val isCopy = d.id.raw in modelNow.rig.seeThroughCopies
							val layerId = if (isCopy) null else modelNow.rig.ownLayerIdByDrawableId[d.id.raw]
							val itemId = layerId ?: d.id.raw
							viewModel.setHoveredItem(layerId = itemId, deformerId = null)
							val coords = viewportCoords
							if (coords != null && coords.isAttached && d.mesh != null) {
								val midY = HierarchyFixedRowMath.rowMidY(idx, topPadPx, rowHeightPx, scrollController.offsetPx.toFloat())
								hoverPreviewHost?.value = HierarchyHoverPreview.Mesh(d.id.raw, coords.positionInRoot().y + midY)
							}
						}
						else -> {
							if (hoverPreviewHost?.value is HierarchyHoverPreview.Mesh) hoverPreviewHost.value = null
							if (stateNow.hoveredLayerId != null || stateNow.hoveredDeformerId != null) {
								viewModel.setHoveredItem(null, null)
							}
						}
					}
				}
			}
			.onPointerEvent(PointerEventType.Exit) {
				if (hoveringOrderNumber) hoveringOrderNumber = false
				if (hoverBox.rowIndex != -1 || hoverBox.segmentId != null) {
					hoverBox.rowIndex = -1
					hoverBox.segmentId = null
					hoverBox.version++
					requestViewportRedraw()
				}
				if (hoverPreviewHost?.value is HierarchyHoverPreview.Mesh) hoverPreviewHost.value = null
				if (stateNow.hoveredLayerId != null || stateNow.hoveredDeformerId != null) {
					viewModel.setHoveredItem(null, null)
				}
			}
			.onPointerEvent(PointerEventType.Press) { event ->
				val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
				if (hoverPreviewHost?.value is HierarchyHoverPreview.Mesh) hoverPreviewHost.value = null
				val pressTopPad = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, treeDragState.isDragging)
				val idx = HierarchyFixedRowMath.rowIndexAt(pos.y, displayModelNow.rows.size, pressTopPad, rowHeightPx, scrollController.offsetPx.toFloat())
				val row = displayModelNow.rows.getOrNull(idx) ?: return@onPointerEvent
				val hit = painter.hitMetricsOf(row.key)

				if (event.button == PointerButton.Secondary) {
					treeDragState.clear()
					when (row) {
						is HierarchyDisplayRow.ReferenceItem -> {
							when (val t = row.reference.target) {
								is ReferenceTarget.Image -> if (stateNow.selectedReferenceId != t.id) viewModel.selectReference(t.id)
								is ReferenceTarget.Layer -> if (stateNow.selectedLayerId != t.layerId) viewModel.selectLayer(t.layerId)
							}
							activeOverlay = ActiveTreeOverlay.ReferenceContextMenu(row.reference, pos)
							event.changes.forEach { it.consume() }
						}
						is HierarchyDisplayRow.DeformerItem -> {
							val chain = row.row.chain
							val fallback = chain.deformers.firstOrNull { it.id.raw == stateNow.selectedDeformerId }?.id?.raw ?: chain.tail.id.raw
							val segId = hit?.resolveSegment(pos.x, fallback) ?: fallback
							if (stateNow.selectedDeformerId != segId) viewModel.selectDeformer(segId)
							val focusDef = chain.deformers.firstOrNull { it.id.raw == segId } ?: chain.tail
							activeOverlay = ActiveTreeOverlay.DeformerContextMenu(row.row, focusDef, pos)
							event.changes.forEach { it.consume() }
						}
						is HierarchyDisplayRow.DrawableItem -> {
							val d = row.row.drawable
							val isCopy = d.id.raw in modelNow.rig.seeThroughCopies
							val ownLayerId = modelNow.rig.ownLayerIdByDrawableId[d.id.raw]
							val layerId = if (isCopy) null else ownLayerId
							val ref = layerId?.takeIf { it in stateNow.layout.referenceLayerIds }?.let { referenceLayerRow(stateNow, it, d.name) }
							val isModMesh = modifierOwnershipNow.isModifierGeneratedMesh(d.id.raw)
							if (ref != null || layerId != null || isModMesh) {
								val isSel = layerId != null && (layerId == stateNow.selectedLayerId || layerId in stateNow.selectedLayerIds)
								if (layerId != null && !isSel) viewModel.selectLayer(layerId)
								val selCount = if (layerId != null && layerId in stateNow.selectedLayerIds) stateNow.selectedLayerIds.size else 1
								val parentDef = effectiveParent(d.id.raw, d.parentDeformerId?.raw, stateNow.hierarchyParentOverrides)
								activeOverlay = ActiveTreeOverlay.DrawableContextMenu(d, layerId, parentDef, ref, selCount, pos)
								event.changes.forEach { it.consume() }
							}
						}
						else -> Unit
					}
					return@onPointerEvent
				}

				if (event.button == PointerButton.Primary) {
					// Check inline icon hit regions first (chevron, eye, skeleton badge).
					if (hit != null) {
						if (hit.chevronLeft >= 0f && pos.x in hit.chevronLeft..hit.chevronRight) {
							treeDragState.clear()
							when (row) {
								is HierarchyDisplayRow.DeformerItem -> {
									val nextExp = !row.row.isExpanded
									row.row.chain.deformers.forEach { expandedMap[it.id.raw] = nextExp }
								}
								is HierarchyDisplayRow.BoneItem -> {
									expandedMap[row.row.bone.id.raw] = !row.row.isExpanded
								}
								else -> Unit
							}
							event.changes.forEach { it.consume() }
							return@onPointerEvent
						}
						if (hit.eyeLeft >= 0f && pos.x in hit.eyeLeft..hit.eyeRight) {
							treeDragState.clear()
							val curVis = currentRowVisibility(row)
							if (curVis != null) {
								val nextVis = !curVis
								eyeScrub.active = true
								eyeScrub.targetVisible = nextVis
								eyeScrub.lastRowIndex = idx
								eyeScrub.visitedKeys.clear()
								eyeScrub.visitedKeys.add(row.key)
								applyRowsVisibilityBatch(listOf(row), nextVis)
							}
							event.changes.forEach { it.consume() }
							return@onPointerEvent
						}
						if (hit.drawOrderLeft >= 0f && pos.x in hit.drawOrderLeft..hit.drawOrderRight &&
							row is HierarchyDisplayRow.DrawableItem && editable &&
							!modifierOwnershipNow.isModifierGeneratedMesh(row.row.drawable.id.raw)
						) {
							treeDragState.clear()
							val d = row.row.drawable
							val isCopy = d.id.raw in modelNow.rig.seeThroughCopies
							val ownLayerId = modelNow.rig.ownLayerIdByDrawableId[d.id.raw]
							val targetId = (if (isCopy) null else ownLayerId) ?: d.id.raw
							val rowMidY = HierarchyFixedRowMath.rowMidY(idx, pressTopPad, rowHeightPx, scrollController.offsetPx.toFloat())
							activeOverlay = ActiveTreeOverlay.DrawOrderOverlay(
								drawable = d,
								targetId = targetId,
								offset = Offset(hit.drawOrderRight, rowMidY),
							)
							event.changes.forEach { it.consume() }
							return@onPointerEvent
						}
						if (hit.skeletonOwnerId != null && pos.x in hit.skeletonLeft..hit.skeletonRight) {
							treeDragState.clear()
							skeletonEdNow.selectSkeleton(hit.skeletonOwnerId!!)
							event.changes.forEach { it.consume() }
							return@onPointerEvent
						}
					}

					when (row) {
						is HierarchyDisplayRow.ReferenceItem -> {
							when (val t = row.reference.target) {
								is ReferenceTarget.Image -> viewModel.selectReference(t.id)
								is ReferenceTarget.Layer -> viewModel.selectLayer(t.layerId)
							}
							event.changes.forEach { it.consume() }
						}
						is HierarchyDisplayRow.BoneItem -> {
							treeDragState.clear()
							val boneId = row.row.bone.id.raw
							viewModel.selectDeformer(resolveBoneToggleSelection(stateNow.selectedDeformerId, boneId))
							event.changes.forEach { it.consume() }
						}
						is HierarchyDisplayRow.SurfaceSliceItem -> {
							viewModel.selectLayer(row.hostLayerId)
							event.changes.forEach { it.consume() }
						}
						else -> {
							if (canInitiateHierarchyDrag(row)) {
								itemLayoutForRow(idx, pos.x, activeTopPadPx = pressTopPad)?.let { info ->
									treeDragState.onPress(info, pos)
								}
							}
						}
					}
				}
			}
			.onPointerEvent(PointerEventType.Release) { event ->
				if (event.button == PointerButton.Primary && eyeScrub.active) {
					eyeScrub.end()
					event.changes.forEach { it.consume() }
					return@onPointerEvent
				}
				if (event.button == PointerButton.Primary && treeDragState.isPressed) {
					val additive = event.keyboardModifiers.isShiftPressed
					val subtractive = event.keyboardModifiers.isAltPressed
					val toggle = event.keyboardModifiers.isPrimaryPressed
					val orderedLayers = flatHierarchyNow.orderedMeshSelectIds
					treeDragState.onRelease(
						viewModel = viewModel,
						onClipDrop = { dragged, maskDrawableId, invert, dropPos ->
							val batchTargets = if (dragged.selectId in stateNow.selectedLayerIds && stateNow.selectedLayerIds.size > 1) {
								selectedDrawableIds.filter { it != maskDrawableId && drawableById[it]?.mesh != null }
							} else {
								listOf(dragged.objectId)
							}
							if (batchTargets.isNotEmpty()) {
								val hasExistingMask = batchTargets.any { id ->
									relations.maskBindingOf(id)?.maskIds?.isNotEmpty() == true
								}
								if (hasExistingMask) {
									val targetLabel = if (batchTargets.size > 1) {
										tr("canvas.hierarchy.maskDropBatchTarget", batchTargets.size)
									} else {
										relations.nameOf(batchTargets.first())
									}
									onPendingClipDrop(
										PendingClipDrop(
											targetDrawableIds = batchTargets,
											targetDisplayName = targetLabel,
											maskDrawableId = maskDrawableId,
											maskDisplayName = relations.nameOf(maskDrawableId),
											dropOffset = dropPos,
										),
									)
								} else {
									viewModel.applyClipMask(batchTargets, maskDrawableId, replace = false, invert = invert)
								}
							}
						},
						onInsertSibling = { dragged, targetDrawableId, targetParentId, above ->
							if (dragged.currentParentId != targetParentId) {
								viewModel.reparentItem(dragged.objectId, targetParentId)
							} else if (!dragged.isDeformer && dragged.objectId != targetDrawableId) {
								val targetDrawable = drawableById[targetDrawableId]
								val draggedDrawable = drawableById[dragged.objectId]
								val isCopy = dragged.objectId in modelNow.rig.seeThroughCopies
								if (targetDrawable != null && draggedDrawable != null && !isCopy) {
									fun effectiveOrder(d: Drawable): Float {
										val own = modelNow.rig.ownLayerIdByDrawableId[d.id.raw] ?: d.id.raw
										return stateNow.getEffectiveDrawOrder(d.id.raw, own, d.drawOrder)
									}
									val meshIds = flatHierarchyNow.flatMeshObjectIds
									val targetIdx = meshIds.indexOf(targetDrawableId)
									val neighborId = when {
										targetIdx < 0 -> null
										above -> meshIds.getOrNull(targetIdx - 1)
										else -> meshIds.getOrNull(targetIdx + 1)
									}?.takeIf { it != dragged.objectId }
									val targetOrder = effectiveOrder(targetDrawable)
									val neighborOrder = neighborId?.let { drawableById[it] }?.let(::effectiveOrder)
									val sortNow = HierarchySort.decode(io.github.psd2live.ui.state.AppSettings.hierarchySort)
									val higherOnTop = !(sortNow.mode == HierarchySortMode.DRAW_ORDER && sortNow.reversed)
									val wantHigher = if (above) higherOnTop else !higherOnTop
									val nextOrder = when {
										neighborOrder != null && ((wantHigher && neighborOrder > targetOrder) || (!wantHigher && neighborOrder < targetOrder)) -> {
											val mid = ((targetOrder + neighborOrder) * 0.5f).roundToInt().toFloat()
											if (mid != targetOrder && mid != neighborOrder) mid
											else (targetOrder + if (wantHigher) 1f else -1f)
										}
										else -> targetOrder + if (wantHigher) 1f else -1f
									}.coerceIn(0f, 1000f)
									val orderKey = modelNow.rig.ownLayerIdByDrawableId[dragged.objectId] ?: dragged.objectId
									viewModel.setLayerDrawOrder(orderKey, nextOrder)
								}
							}
						},
						onSelectItem = { clickedItem ->
							selectHierarchyItem(viewModel, stateNow, clickedItem, orderedLayers, additive, subtractive, toggle)
						},
					)
					requestViewportRedraw()
				}
			}
			.pointerHoverIcon(
				PointerIcon(
					when {
						treeDragState.isDragging -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
						hoveringOrderNumber -> Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
						else -> Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
					},
				),
			),
	) {
		val onThumbReady: () -> Unit = remember(requestViewportRedraw) {
			{
				thumbBox.version++
				requestViewportRedraw()
			}
		}

		fun paintContent(canvas: SkiaCanvas, w: Float, h: Float, d: Float, fs: Float, fillBg: Boolean) {
			dirtyState.lastScrollVer = scrollController.scrollVersion
			dirtyState.lastHoverVer = hoverBox.version
			dirtyState.lastThumbVer = thumbBox.version
			dirtyState.lastVisual = visualStamp
			painter.drawViewport(
				canvas = canvas,
				width = w,
				height = h,
				density = d,
				fontScale = fs,
				gpu = windowGpu,
				fillBackground = fillBg,
				colors = colorsNow,
				displayModel = displayModelNow,
				scrollOffsetPx = scrollController.offsetPx.toFloat(),
				model = modelNow,
				state = stateNow,
				searchFilter = searchFilterNow,
				selectedAncestorDeformerIds = selectedAncNow,
				selectedDescendantLabelByAncestor = selectedDescLabelNow,
				skeletonOwnerByDrawableId = skeletonOwnerByDrawableId,
				treeDragState = treeDragState,
				fileDrop = treeDropNow,
				hoveredRowIndex = hoverBox.rowIndex,
				hoveredSegmentId = hoverBox.segmentId,
				thumbGen = thumbBox.version,
				onThumbBatchReady = onThumbReady,
				showDrawOrderNumbers = showDrawOrderNumbersNow,
			)
		}

		if (useHole) {
			LiveCompositedHole(
				modifier = Modifier.fillMaxSize().padding(end = 6.dp),
				gpu = windowGpu,
				viewId = holeId,
				enabled = activeOverlay == null,
				layer = holeId,
				stale = {
					scrollController.scrollVersion != dirtyState.lastScrollVer ||
						hoverBox.version != dirtyState.lastHoverVer ||
						thumbBox.version != dirtyState.lastThumbVer ||
						visualStamp !== dirtyState.lastVisual
				},
				skipClipWhenUnclipped = true,
				onFallbackDraw = {
					@Suppress("UNUSED_VARIABLE")
					val tick = fallbackDrawTrigger
					drawIntoCanvas { c ->
						paintContent(c.skiaCanvas, size.width, size.height, this.density, this.fontScale, fillBg = false)
					}
				},
				onSkiaDraw = { c, w, h, d, fs ->
					paintContent(c, w, h, d, fs, fillBg = true)
				},
			)
		} else {
			Canvas(modifier = Modifier.fillMaxSize().padding(end = 6.dp)) {
				@Suppress("UNUSED_VARIABLE")
				val tick = fallbackDrawTrigger
				drawIntoCanvas { c ->
					paintContent(c.skiaCanvas, size.width, size.height, this.density, this.fontScale, fillBg = false)
				}
			}
		}

		VerticalScrollbar(
			adapter = scrollController,
			modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp),
		)

		// Sparse root drop banner (composed ONLY while actively dragging).
		if (showRootDropBanner) {
			Row(
				modifier = Modifier
					.align(Alignment.TopCenter)
					.fillMaxWidth()
					.padding(horizontal = 6.dp, vertical = 2.dp)
					.background(
						if (isRootTarget) colors.accent.copy(alpha = 0.28f) else colors.panelElevated.copy(alpha = 0.90f),
						RoundedCornerShape(3.dp),
					)
					.border(
						BorderStroke(1.2.dp, if (isRootTarget) colors.accent else colors.divider),
						RoundedCornerShape(3.dp),
					)
					.padding(horizontal = 8.dp, vertical = 3.dp),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.SpaceBetween,
			) {
				Row(
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(6.dp),
				) {
					IconMoveToRoot(
						modifier = Modifier.size(11.dp),
						tint = if (isRootTarget) colors.accent else colors.textMuted,
					)
					Text(
						text = if (isRootTarget) tr("canvas.hierarchy.dropToRoot") else tr("canvas.hierarchy.root"),
						style = io.github.psd2live.ui.theme.LocalToolTypography.current.caption.copy(
							fontSize = 10.5.sp,
							fontWeight = if (isRootTarget) FontWeight.Bold else FontWeight.Medium,
						),
						color = if (isRootTarget) colors.accent else colors.textPrimary,
					)
				}
				if (isRootTarget) {
					Text(
						text = "↳ ${tr("canvas.hierarchy.moveToRoot")}",
						style = io.github.psd2live.ui.theme.LocalToolTypography.current.caption.copy(
							fontSize = 9.5.sp,
							fontWeight = FontWeight.Bold,
						),
						color = colors.accent,
					)
				}
			}
		}

		// Layer 3: Sparse Compose overlays (0 nodes at rest; at most 1 active menu/popover).
		when (val overlay = activeOverlay) {
			is ActiveTreeOverlay.ReferenceContextMenu -> {
				PressMenu(expanded = true, onDismissRequest = { activeOverlay = null }, press = overlay.offset) {
					ReferenceMenu(overlay.ref, state, viewModel) { activeOverlay = null }
				}
			}
			is ActiveTreeOverlay.DeformerContextMenu -> {
				val chain = overlay.row.chain
				val tailId = chain.tail.id.raw
				PressMenu(expanded = true, onDismissRequest = { activeOverlay = null }, press = overlay.offset) {
					DeformerMenu(
						deformer = overlay.focusDeformer,
						chainIds = chain.deformers.map { it.id.raw },
						state = state,
						viewModel = viewModel,
						close = { activeOverlay = null },
						expandBranch = {
							chain.deformers.forEach { expandedMap[it.id.raw] = true }
							fun expandRecursive(id: String) {
								expandedMap[id] = true
								deformerChildrenMap[id]?.forEach { expandRecursive(it.id.raw) }
							}
							expandRecursive(tailId)
						},
						collapseBranch = { chain.deformers.forEach { expandedMap[it.id.raw] = false } },
						onRequestCreate = onRequestCreate,
						modifierOwnership = modifierOwnership,
					)
				}
			}
			is ActiveTreeOverlay.DrawableContextMenu -> {
				PressMenu(expanded = true, onDismissRequest = { activeOverlay = null }, press = overlay.offset) {
					if (overlay.reference != null) {
						ReferenceMenu(overlay.reference, state, viewModel) { activeOverlay = null }
					} else {
						ArtMeshMenu(
							drawable = overlay.drawable,
							layerId = overlay.layerId,
							parentId = overlay.actualParentDeformer,
							state = state,
							viewModel = viewModel,
							close = { activeOverlay = null },
							onRequestCreate = onRequestCreate,
							selectionCount = overlay.selectionCount,
							onOpenMaskPopover = {
								activeOverlay = ActiveTreeOverlay.MaskPopover(overlay.drawable, overlay.offset)
							},
							modifierOwnership = modifierOwnership,
						)
					}
				}
			}
			is ActiveTreeOverlay.MaskPopover -> {
				Popup(
					alignment = Alignment.TopStart,
					offset = IntOffset(overlay.offset.x.roundToInt().coerceAtLeast(8), overlay.offset.y.roundToInt().coerceAtLeast(8)),
					onDismissRequest = { activeOverlay = null },
					properties = PopupProperties(focusable = true),
				) {
					DrawableMaskPopover(
						drawable = overlay.drawable,
						binding = relations.maskBindingOf(overlay.drawable.id.raw),
						allDrawables = relationUi.allDrawables,
						relations = relations,
						editable = editable,
						onApplyMask = { maskId, replace, invert -> viewModel.applyClipMask(listOf(overlay.drawable.id.raw), maskId, replace, invert) },
						onRemoveMask = { maskId -> viewModel.removeClipMask(overlay.drawable.id.raw, maskId) },
						onSetInvert = { inv -> viewModel.setInvertMask(listOf(overlay.drawable.id.raw), inv) },
						onClearMasks = { viewModel.clearClipMasks(listOf(overlay.drawable.id.raw)) },
						onPickFromCanvas = { viewModel.beginClipMaskPick(overlay.drawable.id.raw) },
						onRevealDrawable = relationUi.onRevealDrawable,
						onDismiss = { activeOverlay = null },
					)
				}
			}
			is ActiveTreeOverlay.DrawOrderOverlay -> {
				val currentOrder = state.getEffectiveDrawOrder(overlay.drawable.id.raw, overlay.targetId, overlay.drawable.drawOrder)
				val isOverridden = overlay.targetId in state.drawOrderOverrides || overlay.drawable.id.raw in state.drawOrderOverrides
				DrawOrderPopover(
					targetId = overlay.targetId,
					targetName = overlay.drawable.name,
					currentOrder = currentOrder,
					defaultOrder = overlay.drawable.drawOrder,
					isOverridden = isOverridden,
					anchorOffset = overlay.offset,
					onApply = { next -> viewModel.setLayerDrawOrder(overlay.targetId, next) },
					onReset = { viewModel.resetLayerDrawOrder(overlay.targetId) },
					onDismiss = { activeOverlay = null },
				)
			}
			null -> Unit
		}
	}
}
