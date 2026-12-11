package io.github.psd2live.ui.imgui.kit

import imgui.ImGui
import kotlin.math.floor

/**
 * Standard DCC row heights in `dp` (Section 5.3 of design spec).
 */
enum class RowHeight(val dp: Float) {
	/** Parameter sliders, hierarchy tree rows, timeline keyframe tracks. */
	COMPACT(22f),
	/** Inspector property rows, dialog form fields. */
	STANDARD(26f),
	/** Top bar, floating canvas toolbars. */
	TOOLBAR(28f),
}

/**
 * Computed physical pixel geometry for one horizontally aligned row around a single `centerY`.
 */
data class RowGeometry(
	val topPx: Float,
	val heightPx: Int,
	val centerY: Float,
	val iconSizePx: Int,
	val iconTopPx: Float,
	val buttonSizePx: Int,
	val buttonTopPx: Float,
	val textTopPx: Float,
	val controlHeightPx: Int,
	val controlTopPx: Float,
) {
	companion object {
		const val LEADING_ICON_DP = 14f

		fun compute(
			rowTopPx: Float,
			rowHeight: RowHeight,
			metrics: UiMetrics,
			textHeightPx: Float,
			controlHeightPx: Int = metrics.px(rowHeight.dp - 4f).coerceAtLeast(16),
		): RowGeometry {
			val h = metrics.pxAtLeast1(rowHeight.dp)
			val centerY = floor(rowTopPx + h * 0.5f)
			val iconSz = metrics.pxAtLeast1(LEADING_ICON_DP)
			val iconTop = floor(centerY - iconSz * 0.5f)
			val btnSz = h
			val btnTop = floor(centerY - btnSz * 0.5f)
			val textTop = floor(centerY - textHeightPx * 0.5f)
			val ctrlH = controlHeightPx.coerceIn(1, h)
			val ctrlTop = floor(centerY - ctrlH * 0.5f)
			return RowGeometry(
				topPx = rowTopPx,
				heightPx = h,
				centerY = centerY,
				iconSizePx = iconSz,
				iconTopPx = iconTop,
				buttonSizePx = btnSz,
				buttonTopPx = btnTop,
				textTopPx = textTop,
				controlHeightPx = ctrlH,
				controlTopPx = ctrlTop,
			)
		}
	}
}

/**
 * Shared ImGui row layout helper that computes a single [RowGeometry.centerY] and aligns
 * leading icons (`14dp`), text labels, main controls, and trailing square buttons around it.
 */
object RowLayout {

	/** Begins a horizontal row of [rowHeight], returning its exact [RowGeometry]. */
	fun computeCurrentRow(rowHeight: RowHeight, metrics: UiMetrics): RowGeometry {
		val cursorScreenY = ImGui.getCursorScreenPosY()
		val textH = ImGui.getTextLineHeight()
		return RowGeometry.compute(
			rowTopPx = floor(cursorScreenY),
			rowHeight = rowHeight,
			metrics = metrics,
			textHeightPx = textH,
		)
	}

	/** Places the ImGui cursor vertically centered for an item of [itemHeightPx] inside [row]. */
	fun positionCursorYFor(row: RowGeometry, itemHeightPx: Float) {
		val y = floor(row.centerY - itemHeightPx * 0.5f)
		ImGui.setCursorScreenPos(ImGui.getCursorScreenPosX(), y)
	}

	/** Places the ImGui cursor at `(screenX, centeredY)` inside [row]. */
	fun positionCursorAt(screenX: Float, row: RowGeometry, itemHeightPx: Float) {
		val y = floor(row.centerY - itemHeightPx * 0.5f)
		ImGui.setCursorScreenPos(floor(screenX), y)
	}

	/** Advances ImGui layout cursor cleanly past the bottom of [row] plus standard vertical gap. */
	fun advancePastRow(row: RowGeometry, metrics: UiMetrics, extraGapDp: Float = 0f) {
		val nextY = row.topPx + row.heightPx + if (extraGapDp > 0f) metrics.pxF(extraGapDp) else 0f
		ImGui.setCursorScreenPos(ImGui.getWindowPosX() + ImGui.getWindowContentRegionMinX(), nextY)
		ImGui.dummy(0f, 0f)
	}
}
