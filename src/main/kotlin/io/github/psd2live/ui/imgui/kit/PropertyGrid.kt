package io.github.psd2live.ui.imgui.kit

import imgui.ImGui
import imgui.flag.ImGuiCol
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Computed physical pixel columns for a two-column inspector [PropertyGrid].
 * Keeps three vertical alignment lines straight down the entire inspector:
 * 1. Left edge (`rowLeftPx`)
 * 2. Middle label/control axis (`controlLeftPx = rowLeftPx + labelWidthPx + gapPx`)
 * 3. Right edge (`rowLeftPx + availWidthPx`)
 */
data class PropertyGridColumns(
	val rowLeftPx: Float,
	val availWidthPx: Int,
	val labelWidthPx: Int,
	val gapPx: Int,
	val controlLeftPx: Float,
	val controlWidthPx: Int,
	val adornmentsWidthPx: Int,
	val rowRightPx: Float,
) {
	companion object {
		const val LABEL_RATIO = 0.36f
		const val LABEL_MIN_DP = 84f
		const val LABEL_MAX_DP = 144f

		fun compute(
			rowLeftPx: Float,
			availWidthPx: Int,
			metrics: UiMetrics,
			rightAdornmentsWidthPx: Int = 0,
		): PropertyGridColumns {
			val avail = availWidthPx.coerceAtLeast(1)
			val minLabel = metrics.px(LABEL_MIN_DP)
			val maxLabel = metrics.px(LABEL_MAX_DP).coerceAtLeast(minLabel)
			val gap = metrics.pxAtLeast1(ImSpacing.GAP)
			val labelW = (avail * LABEL_RATIO).roundToInt().coerceIn(minLabel, maxLabel)
				.coerceAtMost((avail - gap - 1).coerceAtLeast(1))
			val adornW = rightAdornmentsWidthPx.coerceAtLeast(0)
			val controlW = (avail - labelW - gap - adornW).coerceAtLeast(1)
			val left = floor(rowLeftPx)
			return PropertyGridColumns(
				rowLeftPx = left,
				availWidthPx = avail,
				labelWidthPx = labelW,
				gapPx = gap,
				controlLeftPx = left + labelW + gap,
				controlWidthPx = controlW,
				adornmentsWidthPx = adornW,
				rowRightPx = left + avail,
			)
		}
	}
}

/** Truncates [text] with `"..."` when its measured width exceeds [maxWidthPx]. */
data class TruncatedLabel(
	val displayText: String,
	val wasTruncated: Boolean,
)

/**
 * Two-column inspector property grid enforcing clamped label width, ellipsis + tooltip overflow,
 * centered [RowHeight.STANDARD] alignment, and full-width right-edge alignment.
 */
object PropertyGrid {

	fun truncateLabel(
		text: String,
		maxWidthPx: Float,
		measureWidthPx: (String) -> Float,
	): TruncatedLabel {
		if (text.isEmpty() || maxWidthPx <= 0f) return TruncatedLabel("", text.isNotEmpty())
		if (measureWidthPx(text) <= maxWidthPx) return TruncatedLabel(text, false)
		val ellipsis = "..."
		val ellipsisW = measureWidthPx(ellipsis)
		if (ellipsisW >= maxWidthPx) return TruncatedLabel(ellipsis, true)

		var lo = 0
		var hi = text.length
		while (lo < hi) {
			val mid = (lo + hi + 1) ushr 1
			val candidate = text.substring(0, mid) + ellipsis
			if (measureWidthPx(candidate) <= maxWidthPx) {
				lo = mid
			} else {
				hi = mid - 1
			}
		}
		return TruncatedLabel(text.substring(0, lo) + ellipsis, true)
	}

	/**
	 * Renders one inspector row with [label] on the left and [controlBlock] filling the right column.
	 * Optional [adornmentsBlock] (reset button, unit badge) occupies [rightAdornmentsDp] at the far right.
	 */
	inline fun row(
		id: String,
		label: String,
		metrics: UiMetrics,
		tokens: ImStyleTokens,
		rowHeight: RowHeight = RowHeight.STANDARD,
		rightAdornmentsDp: Float = 0f,
		crossinline adornmentsBlock: (RowGeometry) -> Unit = {},
		crossinline controlBlock: (widthPx: Float, row: RowGeometry) -> Unit,
	) {
		val availW = ImGui.getContentRegionAvailX().toInt().coerceAtLeast(1)
		val adornW = if (rightAdornmentsDp > 0f) metrics.px(rightAdornmentsDp) + metrics.px(ImSpacing.GAP) else 0
		val rowLeft = ImGui.getCursorScreenPosX()
		val cols = PropertyGridColumns.compute(rowLeft, availW, metrics, adornW)
		val geom = RowLayout.computeCurrentRow(rowHeight, metrics)

		ImGui.pushID(id)
		try {
			// Left column: truncated label vertically centered, full text tooltip when clipped
			val truncated = truncateLabel(label, cols.labelWidthPx.toFloat()) { s -> ImGui.calcTextSizeX(s) }
			RowLayout.positionCursorAt(cols.rowLeftPx, geom, ImGui.getTextLineHeight())
			ImGui.pushStyleColor(ImGuiCol.Text, tokens.textMuted.abgr)
			ImGui.textUnformatted(truncated.displayText)
			ImGui.popStyleColor()

			// Invisible hit box across the full label column so hover tooltip triggers cleanly
			ImGui.setCursorScreenPos(cols.rowLeftPx, geom.topPx)
			ImGui.invisibleButton("##lbl", cols.labelWidthPx.toFloat(), geom.heightPx.toFloat())
			if (truncated.wasTruncated && ImGui.isItemHovered()) {
				ImGui.beginTooltip()
				ImGui.textUnformatted(label)
				ImGui.endTooltip()
			}

			// Right column: control aligned to middle axis and extending to controlWidthPx
			RowLayout.positionCursorAt(cols.controlLeftPx, geom, geom.controlHeightPx.toFloat())
			ImGui.setNextItemWidth(cols.controlWidthPx.toFloat())
			controlBlock(cols.controlWidthPx.toFloat(), geom)

			if (rightAdornmentsDp > 0f) {
				val adornX = cols.controlLeftPx + cols.controlWidthPx + metrics.pxF(ImSpacing.GAP)
				RowLayout.positionCursorAt(adornX, geom, geom.buttonSizePx.toFloat())
				adornmentsBlock(geom)
			}

			RowLayout.advancePastRow(geom, metrics, extraGapDp = 1f)
		} finally {
			ImGui.popID()
		}
	}
}
