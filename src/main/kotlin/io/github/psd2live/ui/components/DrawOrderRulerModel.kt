/** State containers, Skia resource cache, and adaptive tick metrics for the draw-order ruler. */
package io.github.psd2live.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.SkiaStaticLayerCache
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PathBuilder as SkiaPathBuilder

data class DrawableOrderEntry(
	val drawable: Drawable,
	val layerId: String,
	val effectiveOrder: Float,
	val defaultOrder: Float,
	val isOverridden: Boolean,
	val isSelected: Boolean,
	val y: Float,
)

internal data class DrawOrderBaseEntry(
	val drawable: Drawable,
	val layerId: String,
	val effectiveOrder: Float,
	val defaultOrder: Float,
	val isOverridden: Boolean,
	val isSelected: Boolean,
	val markColor: Color,
)

internal data class DrawOrderHoverCardState(
	val anchorY: Float,
	val hitLayerId: String,
	val group: List<DrawableOrderEntry>,
)

internal data class DrawOrderStaticKey(
	val viewCenterBits: Int,
	val viewSpanBits: Int,
	val entries: List<DrawOrderBaseEntry>,
	val divider: Color,
	val borderHover: Color,
	val border: Color,
	val textMuted: Color,
)

internal class DrawOrderRulerLiveState(initialCenter: Float, initialSpan: Float) {
	@Volatile var viewCenter: Float = initialCenter
	@Volatile var viewSpan: Float = initialSpan
	@Volatile var isLeftDragging: Boolean = false
	@Volatile var isRightDragging: Boolean = false
	@Volatile var activeDragTargetId: String? = null
	@Volatile var activeDragOrder: Float = Float.NaN
	@Volatile var activeDragStartOrder: Float = Float.NaN
	@Volatile var activeDragMoved: Boolean = false
	@Volatile var rulerWidthPx: Float = 1f
	@Volatile var rulerHeightPx: Float = 1f
	var lastMousePos: Offset? = null
	var rightPressPos: Offset? = null
	var lastClickTime: Long = 0L
}

internal class DrawOrderRulerSkiaResources : AutoCloseable {
	val staticCache = SkiaStaticLayerCache()
	val bgPaint = SkiaPaint().apply { isAntiAlias = false; mode = SkiaPaintMode.FILL }
	val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
	val strokePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
	val arrowBuilder = SkiaPathBuilder()
	private var paintedAny = false
	private var paintedCenterBits = Int.MIN_VALUE
	private var paintedSpanBits = Int.MIN_VALUE
	private var paintedEntries: List<DrawOrderBaseEntry>? = null
	private var paintedSelected: DrawOrderBaseEntry? = null
	private var paintedDragging = false
	private var paintedDragTargetId: String? = null
	private var paintedDragOrderBits = Int.MIN_VALUE
	private var paintedColors: ToolColors? = null
	private var paintedDensityBits = Int.MIN_VALUE
	private var paintedFontScaleBits = Int.MIN_VALUE

	fun isLayerStale(
		center: Float,
		span: Float,
		entries: List<DrawOrderBaseEntry>,
		selected: DrawOrderBaseEntry?,
		dragging: Boolean,
		dragTargetId: String?,
		dragOrder: Float,
		colors: ToolColors,
		density: Float,
		fontScale: Float,
	): Boolean {
		if (!paintedAny) return true
		return center.toRawBits() != paintedCenterBits ||
			span.toRawBits() != paintedSpanBits ||
			entries !== paintedEntries ||
			selected !== paintedSelected ||
			dragging != paintedDragging ||
			dragTargetId != paintedDragTargetId ||
			dragOrder.toRawBits() != paintedDragOrderBits ||
			colors != paintedColors ||
			density.toRawBits() != paintedDensityBits ||
			fontScale.toRawBits() != paintedFontScaleBits
	}

	fun markPainted(
		center: Float,
		span: Float,
		entries: List<DrawOrderBaseEntry>,
		selected: DrawOrderBaseEntry?,
		dragging: Boolean,
		dragTargetId: String?,
		dragOrder: Float,
		colors: ToolColors,
		density: Float,
		fontScale: Float,
	) {
		paintedAny = true
		paintedCenterBits = center.toRawBits()
		paintedSpanBits = span.toRawBits()
		paintedEntries = entries
		paintedSelected = selected
		paintedDragging = dragging
		paintedDragTargetId = dragTargetId
		paintedDragOrderBits = dragOrder.toRawBits()
		paintedColors = colors
		paintedDensityBits = density.toRawBits()
		paintedFontScaleBits = fontScale.toRawBits()
	}

	override fun close() {
		staticCache.close()
		arrowBuilder.close()
		bgPaint.close()
		fillPaint.close()
		strokePaint.close()
	}
}

internal const val DRAW_ORDER_OVERLAP_DP = 2f

internal data class RulerMetrics(
	val trackX: Float,
	val leftPad: Float,
	val markStartX: Float,
	val markEndX: Float,
	val majorTickLen: Float,
	val minorTickLen: Float,
	val trackStrokePx: Float,
	val majorTickStrokePx: Float,
	val minorTickStrokePx: Float,
	val markThicknessPx: Float,
	val selectedBarThicknessPx: Float,
	val selectedLineStrokePx: Float,
	val labelRightX: Float,
	val labelAvailableWidthPx: Float,
	val targetLabelFontSp: Float,
	val widthFactor: Float,
)

internal fun computeRulerMetrics(widthPx: Float, density: Float, pixelsPerUnit: Float): RulerMetrics {
	val d = density.coerceAtLeast(0.5f)
	val wDp = widthPx / d
	val widthFactor = ((wDp - 20f) / 60f).coerceIn(0f, 1f)
	val ppuDp = (pixelsPerUnit / d).coerceAtLeast(0f)
	val zoomFactor = ((ppuDp - 1.5f) / 24f).coerceIn(0f, 1f)

	val trackRightInset = (3.5f * d).coerceAtMost(widthPx * 0.22f)
	val trackX = (widthPx - trackRightInset).coerceAtLeast(2f * d)
	val leftPad = (2.5f * d).coerceAtMost(widthPx * 0.12f)
	val markEndX = minOf(widthPx - 1f * d, trackX + 1.5f * d).coerceAtLeast(trackX)
	val targetLabelFontSp = 7.2f + ((wDp - 32f) / 52f).coerceIn(0f, 1f) * 3.3f

	val markStartX: Float
	val labelRightX: Float
	val labelAvailableWidthPx: Float
	if (wDp < 30f) {
		markStartX = leftPad
		labelRightX = leftPad
		labelAvailableWidthPx = 0f
	} else {
		val labelGap = (3.5f + widthFactor * 2f) * d
		val usableW = (trackX - leftPad - labelGap).coerceAtLeast(4f * d)
		val markFrac = 0.34f + widthFactor * 0.14f
		val markLen = (usableW * markFrac).coerceIn(6f * d, 44f * d)
		markStartX = (trackX - markLen).coerceAtLeast(leftPad)
		labelRightX = (markStartX - labelGap).coerceAtLeast(leftPad)
		labelAvailableWidthPx = (labelRightX - leftPad).coerceAtLeast(0f)
	}

	val markZoneWidth = (trackX - markStartX).coerceAtLeast(3f * d)
	val majorTickLen = (markZoneWidth * 0.72f).coerceIn(3.5f * d, 14f * d)
	val minorTickLen = (majorTickLen * 0.5f).coerceAtLeast(2f * d)

	val markThicknessPx = (1.4f + zoomFactor * 1.6f + widthFactor * 0.9f) * d
	val selectedBarThicknessPx = (markThicknessPx + 0.9f * d).coerceIn(2.0f * d, 4.8f * d)
	val selectedLineStrokePx = (1.3f + zoomFactor * 0.5f + widthFactor * 0.45f) * d

	return RulerMetrics(
		trackX = trackX,
		leftPad = leftPad,
		markStartX = markStartX,
		markEndX = markEndX,
		majorTickLen = majorTickLen,
		minorTickLen = minorTickLen,
		trackStrokePx = (1.0f + widthFactor * 0.35f) * d,
		majorTickStrokePx = (1.0f + widthFactor * 0.35f) * d,
		minorTickStrokePx = (0.75f + widthFactor * 0.25f) * d,
		markThicknessPx = markThicknessPx,
		selectedBarThicknessPx = selectedBarThicknessPx,
		selectedLineStrokePx = selectedLineStrokePx,
		labelRightX = labelRightX,
		labelAvailableWidthPx = labelAvailableWidthPx,
		targetLabelFontSp = targetLabelFontSp,
		widthFactor = widthFactor,
	)
}
