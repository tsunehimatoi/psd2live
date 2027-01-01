/** Fixed-height hierarchy display model, row hit metrics, scroll controller, and O(1) row coordinate math. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.v2.ScrollbarAdapter
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.state.PSD2LiveState
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal const val HIERARCHY_BOTTOM_SPACER_DP = 60f
internal const val HIERARCHY_TOP_PAD_DP = 2f
internal const val HIERARCHY_ROOT_BANNER_DP = 26f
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

	fun reset() {
		chevronLeft = -1f
		chevronRight = -1f
		eyeLeft = -1f
		eyeRight = -1f
		drawOrderLeft = -1f
		drawOrderRight = -1f
		skeletonLeft = -1f
		skeletonRight = -1f
		skeletonOwnerId = null
		segmentIds = emptyArray()
		segmentLefts = FloatArray(0)
		segmentRights = FloatArray(0)
	}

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
		if (abs(next - offsetPx) < 0.05) return false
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
		if (abs(next - offsetPx) < 0.05) return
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
