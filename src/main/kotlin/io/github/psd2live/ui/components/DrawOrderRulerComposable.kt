/** Vertical draw-order ruler with Skia composited rendering, hover callout, and inline numeric editor. */
package io.github.psd2live.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed as isKeyShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import io.github.psd2live.ui.state.isPrimaryPressed
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.document.ComponentPalette
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.SkiaStaticLayerCache
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.ui.views.compositeOverArgb
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.texture.menuAppearance
import io.github.psd2live.ui.views.texture.menuPanel
import io.github.psd2live.ui.views.toSkiaArgb
import io.github.psd2live.rig.model.Drawable
import java.awt.Cursor
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PathBuilder as SkiaPathBuilder
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect

data class DrawableOrderEntry(
	val drawable: Drawable,
	val layerId: String,
	val effectiveOrder: Float,
	val defaultOrder: Float,
	val isOverridden: Boolean,
	val isSelected: Boolean,
	val y: Float,
)

private val drawOrderRulerHoleSeq = AtomicLong(0L)

private data class DrawOrderBaseEntry(
	val drawable: Drawable,
	val layerId: String,
	val effectiveOrder: Float,
	val defaultOrder: Float,
	val isOverridden: Boolean,
	val isSelected: Boolean,
	val markColor: Color,
)

private data class DrawOrderHoverCardState(
	val anchorY: Float,
	val hitLayerId: String,
	val group: List<DrawableOrderEntry>,
)

private data class DrawOrderStaticKey(
	val viewCenterBits: Int,
	val viewSpanBits: Int,
	val entries: List<DrawOrderBaseEntry>,
	val divider: Color,
	val borderHover: Color,
	val border: Color,
	val textMuted: Color,
)

private class DrawOrderRulerLiveState(initialCenter: Float, initialSpan: Float) {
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

private class DrawOrderRulerSkiaResources : AutoCloseable {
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

/**
 * Vertical Draw Order Ruler replicating Live2D Cubism Editor's vertical draw order slider.
 * - Auto-scales height to fit active layer orders instead of statically fixing 0..1000.
 * - Mouse Wheel: Zooms ruler scale in/out centered at mouse cursor with adaptive dynamic ticks.
 * - Left Mouse Drag: Adjusts selected layer's draw order value in real-time; the selected mark wins over marks it overlaps.
 * - Right Mouse Drag: Pans the ruler up/down along the scale.
 * - Right Click (or Double Click): Opens precision numeric input dialog.
 * - Hover Card: Shows the mesh of every mark under the pointer with its name and draw order.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun DrawOrderRuler(
	model: RigPreviewModel?,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	modifier: Modifier = Modifier,
	width: androidx.compose.ui.unit.Dp = state.drawOrderRulerWidth.dp,
) {
	val colors = LocalToolColors.current
	val localDensity = LocalDensity.current
	val densityPx = localDensity.density
	val textMeasurer = rememberTextMeasurer()
	val windowGpu = rememberWindowGpu()
	val composited = windowGpu != null && windowGpu.composited.value
	val holeViewId = remember { "~draworder@${drawOrderRulerHoleSeq.incrementAndGet()}" }

	val padTop = 14f * densityPx
	val padBottom = 14f * densityPx
	val hitThresholdPx = 8f * densityPx
	val overlapPx = OVERLAP_DP * densityPx

	val drawables = model?.rig?.puppet?.drawables.orEmpty()

	// Compute initial framing based on layer orders
	fun computeFittedRange(): Pair<Float, Float> {
		if (model == null || drawables.isEmpty()) return 500f to 1000f
		var minO = Float.POSITIVE_INFINITY
		var maxO = Float.NEGATIVE_INFINITY
		for (drawable in drawables) {
			val layerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: drawable.id.raw
			val o = state.getEffectiveDrawOrder(drawable.id.raw, layerId, drawable.drawOrder)
			if (o < minO) minO = o
			if (o > maxO) maxO = o
		}
		if (!minO.isFinite() || !maxO.isFinite()) return 500f to 1000f
		val span = (maxO - minO).coerceAtLeast(10f)
		val center = (minO + maxO) / 2f
		val paddedSpan = (span * 1.35f).coerceIn(15f, 1500f)
		return center to paddedSpan
	}

	val live = remember(model) {
		val (c, s) = computeFittedRange()
		DrawOrderRulerLiveState(c, s)
	}
	var hoveredCard by remember(model) { mutableStateOf<DrawOrderHoverCardState?>(null) }
	var activePopover by remember(model) { mutableStateOf<Pair<DrawOrderBaseEntry, Offset>?>(null) }
	// 0 = default, 1 = hand, 2 = left-drag resize, 3 = right-drag move
	var cursorMode by remember { mutableIntStateOf(0) }
	var fallbackVersion by remember { mutableIntStateOf(0) }

	fun requestRulerRedraw() {
		if (composited) windowGpu.requestRedraw() else fallbackVersion++
	}

	fun orderToY(order: Float, h: Float): Float {
		val usable = (h - padTop - padBottom).coerceAtLeast(1f)
		val span = live.viewSpan.coerceAtLeast(0.01f)
		val visibleMin = live.viewCenter - span * 0.5f
		val frac = (order - visibleMin) / span
		return h - padBottom - frac * usable
	}

	fun yToOrder(y: Float, h: Float): Float {
		val usable = (h - padTop - padBottom).coerceAtLeast(1f)
		val span = live.viewSpan
		val visibleMin = live.viewCenter - span * 0.5f
		val frac = (h - padBottom - y) / usable
		return visibleMin + frac * span
	}

	val baseEntries = remember(drawables, state.drawOrderOverrides, state.selectedLayerId) {
		drawables.map { drawable ->
			val layerId = model?.rig?.ownLayerIdByDrawableId?.get(drawable.id.raw) ?: drawable.id.raw
			val effective = state.getEffectiveDrawOrder(drawable.id.raw, layerId, drawable.drawOrder)
			val isOverridden = state.drawOrderOverrides.containsKey(layerId) || state.drawOrderOverrides.containsKey(drawable.id.raw)
			val isSelected = state.selectedLayerId != null && (state.selectedLayerId == layerId || state.selectedLayerId == drawable.id.raw)
			val awtColor = ComponentPalette.strong(layerId)
			DrawOrderBaseEntry(
				drawable = drawable,
				layerId = layerId,
				effectiveOrder = effective,
				defaultOrder = drawable.drawOrder,
				isOverridden = isOverridden,
				isSelected = isSelected,
				markColor = Color(awtColor.red, awtColor.green, awtColor.blue).copy(alpha = 0.85f),
			)
		}
	}
	val baseEntriesNow by rememberUpdatedState(baseEntries)
	val selectedBaseEntry = remember(baseEntries) { baseEntries.firstOrNull { it.isSelected } }
	val selectedBaseNow by rememberUpdatedState(selectedBaseEntry)
	val selectedLayerIdNow by rememberUpdatedState(state.selectedLayerId)

	fun toOrderEntry(base: DrawOrderBaseEntry, h: Float): DrawableOrderEntry {
		val eff = if (live.isLeftDragging && live.activeDragTargetId == base.layerId && live.activeDragOrder.isFinite()) {
			live.activeDragOrder
		} else {
			base.effectiveOrder
		}
		return DrawableOrderEntry(
			drawable = base.drawable,
			layerId = base.layerId,
			effectiveOrder = eff,
			defaultOrder = base.defaultOrder,
			isOverridden = base.isOverridden,
			isSelected = base.isSelected,
			y = orderToY(eff, h),
		)
	}

	// The selected mark spans the whole ruler; elsewhere only the short marks by the track can be hit.
	// A selected mark that overlaps another wins, so a drag on it moves the selection, not its neighbour.
	fun pickBaseEntry(pos: Offset, threshold: Float): Pair<DrawOrderBaseEntry, Float>? {
		val list = baseEntriesNow
		val h = live.rulerHeightPx
		var closest: DrawOrderBaseEntry? = null
		var closestY = 0f
		var closestDist = Float.POSITIVE_INFINITY
		var selectedHit: DrawOrderBaseEntry? = null
		var selectedY = 0f
		var selectedDist = Float.POSITIVE_INFINITY
		for (i in list.indices) {
			val item = list[i]
			val y = orderToY(item.effectiveOrder, h)
			val d = abs(y - pos.y)
			if (d <= threshold) {
				if (d < closestDist) {
					closestDist = d
					closest = item
					closestY = y
				}
				if (item.isSelected && d < selectedDist) {
					selectedDist = d
					selectedHit = item
					selectedY = y
				}
			}
		}
		val best = closest ?: return null
		val sel = selectedHit ?: return best to closestY
		val usable = (h - padTop - padBottom).coerceAtLeast(1f)
		val metrics = computeRulerMetrics(live.rulerWidthPx, densityPx, usable / live.viewSpan.coerceAtLeast(0.01f))
		val onSelected = pos.x < metrics.markStartX || selectedDist <= closestDist + overlapPx
		return if (onSelected) sel to selectedY else best to closestY
	}

	fun buildHoverGroup(hit: DrawOrderBaseEntry, hitY: Float): List<DrawableOrderEntry> {
		val h = live.rulerHeightPx
		val list = baseEntriesNow
		val hitEntry = toOrderEntry(hit, h)
		val others = ArrayList<DrawableOrderEntry>()
		for (i in list.indices) {
			val item = list[i]
			if (item === hit) continue
			val y = orderToY(item.effectiveOrder, h)
			if (abs(y - hitY) <= overlapPx) {
				others.add(toOrderEntry(item, h))
			}
		}
		if (others.size > 1) others.sortByDescending { it.effectiveOrder }
		val result = ArrayList<DrawableOrderEntry>(others.size + 1)
		result.add(hitEntry)
		result.addAll(others)
		return result
	}

	val resources = remember { DrawOrderRulerSkiaResources() }
	val rulerBgArgb = compositeOverArgb(colors.panelElevated.copy(alpha = 0.5f).toSkiaArgb(), colors.panelBackground.toSkiaArgb())
	val accentArgb = colors.accent.toSkiaArgb()
	val accentGuideArgb = colors.accent.copy(alpha = 0.55f).toSkiaArgb()
	val accentOffscreenArgb = colors.accent.copy(alpha = 0.85f).toSkiaArgb()

	fun computeNiceStep(raw: Float): Float {
		val exponent = kotlin.math.floor(kotlin.math.log10(raw.toDouble())).toInt()
		val base = 10.0.pow(exponent.toDouble()).toFloat()
		val fraction = raw / base
		val niceFraction = when {
			fraction <= 1.2f -> 1f
			fraction <= 2.5f -> 2f
			fraction <= 6.0f -> 5f
			else -> 10f
		}
		return niceFraction * base
	}

	fun DrawScope.drawRulerStaticLayer(
		viewCenter: Float,
		viewSpan: Float,
		list: List<DrawOrderBaseEntry>,
	) {
		val w = size.width
		val h = size.height
		val d = density
		val localPadTop = 14f * d
		val localPadBottom = 14f * d
		val usable = (h - localPadTop - localPadBottom).coerceAtLeast(1f)
		val safeSpan = viewSpan.coerceAtLeast(0.01f)
		val visibleMin = viewCenter - safeSpan * 0.5f
		val visibleMax = viewCenter + safeSpan * 0.5f
		val pixelsPerUnit = usable / safeSpan
		val metrics = computeRulerMetrics(w, d, pixelsPerUnit)
		val trackX = metrics.trackX
		fun localOrderToY(order: Float): Float = h - localPadBottom - ((order - visibleMin) / safeSpan) * usable

		drawLine(
			color = colors.divider,
			start = Offset(trackX, localPadTop),
			end = Offset(trackX, h - localPadBottom),
			strokeWidth = metrics.trackStrokePx,
		)

		val labelColor = colors.textMuted.copy(alpha = 0.78f)
		val minLabelSpacingPx = maxOf(34f * d, metrics.targetLabelFontSp * fontScale * d * 2.8f)
		val idealUnitStep = (minLabelSpacingPx / pixelsPerUnit).coerceAtLeast(0.01f)
		val majorStep = computeNiceStep(idealUnitStep).coerceAtLeast(1f)
		val minorStep = (majorStep / 2f).coerceAtLeast(0.5f)
		val firstMinor = kotlin.math.floor(visibleMin / minorStep).toInt()
		val lastMinor = kotlin.math.ceil(visibleMax / minorStep).toInt()

		// Fit label font size to the widest visible major tick label so numbers never clip or overlap marks.
		val fittedLabelStyle: TextStyle? = if (metrics.labelAvailableWidthPx > 0f) {
			val sampleText = listOf(
				kotlin.math.floor(visibleMin / majorStep).toInt() * majorStep,
				kotlin.math.ceil(visibleMax / majorStep).toInt() * majorStep,
			).maxByOrNull { order ->
				(if (majorStep >= 1f) order.roundToInt().toString() else "%.1f".format(order)).length
			}?.let { order ->
				if (majorStep >= 1f) order.roundToInt().toString() else "%.1f".format(order)
			} ?: "1000"

			val baseStyle = TextStyle(
				fontSize = metrics.targetLabelFontSp.sp,
				fontFamily = FontFamily.Monospace,
				fontWeight = FontWeight.Medium,
				color = labelColor,
			)
			val baseMeasured = textMeasurer.measure(text = sampleText, style = baseStyle)
			if (baseMeasured.size.width <= metrics.labelAvailableWidthPx) {
				baseStyle
			} else if (baseMeasured.size.width > 0) {
				val scaledSp = (metrics.targetLabelFontSp * (metrics.labelAvailableWidthPx / baseMeasured.size.width.toFloat()))
					.coerceIn(6.5f, metrics.targetLabelFontSp)
				val fitted = baseStyle.copy(fontSize = scaledSp.sp)
				val fittedMeasured = textMeasurer.measure(text = sampleText, style = fitted)
				if (fittedMeasured.size.width <= metrics.labelAvailableWidthPx + 0.5f) fitted else null
			} else {
				null
			}
		} else {
			null
		}

		val majorColor = colors.borderHover.copy(alpha = 0.65f)
		val minorColor = colors.border.copy(alpha = 0.38f)

		for (i in firstMinor..lastMinor) {
			val order = i * minorStep
			val y = localOrderToY(order)
			if (y < localPadTop - 2f * d || y > h - localPadBottom + 2f * d) continue

			val mod = order % majorStep
			val isMajor = abs(mod) < (minorStep * 0.1f) || abs(mod - majorStep) < (minorStep * 0.1f) || abs(mod + majorStep) < (minorStep * 0.1f)

			if (isMajor) {
				drawLine(
					color = majorColor,
					start = Offset((trackX - metrics.majorTickLen).coerceAtLeast(metrics.markStartX), y),
					end = Offset(trackX, y),
					strokeWidth = metrics.majorTickStrokePx,
				)
				if (fittedLabelStyle != null) {
					val label = if (majorStep >= 1f) order.roundToInt().toString() else "%.1f".format(order)
					val textResult = textMeasurer.measure(text = label, style = fittedLabelStyle)
					val textX = (metrics.labelRightX - textResult.size.width).coerceAtLeast(metrics.leftPad)
					if (textX + textResult.size.width <= metrics.labelRightX + 0.5f) {
						drawText(
							textLayoutResult = textResult,
							topLeft = Offset(textX, y - textResult.size.height * 0.5f),
						)
					}
				}
			} else {
				drawLine(
					color = minorColor,
					start = Offset((trackX - metrics.minorTickLen).coerceAtLeast(metrics.markStartX), y),
					end = Offset(trackX, y),
					strokeWidth = metrics.minorTickStrokePx,
				)
			}
		}

		val markWidth = (metrics.markEndX - metrics.markStartX).coerceAtLeast(2f * d)
		val markThickness = metrics.markThicknessPx
		val markCorner = CornerRadius(markThickness * 0.5f, markThickness * 0.5f)
		for (i in list.indices) {
			val entry = list[i]
			if (entry.isSelected) continue
			val y = localOrderToY(entry.effectiveOrder)
			if (y < localPadTop - 2f * d || y > h - localPadBottom + 2f * d) continue
			drawRoundRect(
				color = entry.markColor,
				topLeft = Offset(metrics.markStartX, y - markThickness * 0.5f),
				size = Size(markWidth, markThickness),
				cornerRadius = markCorner,
			)
		}
	}

	fun drawRulerSkia(
		canvas: SkiaCanvas,
		w: Float,
		h: Float,
		d: Float,
		fs: Float,
		fillBg: Boolean,
	) {
		if (w <= 0f || h <= 0f) return
		val center = live.viewCenter
		val span = live.viewSpan
		val list = baseEntriesNow
		val sel = selectedBaseNow
		resources.markPainted(
			center = center,
			span = span,
			entries = list,
			selected = sel,
			dragging = live.isLeftDragging,
			dragTargetId = live.activeDragTargetId,
			dragOrder = live.activeDragOrder,
			colors = colors,
			density = d,
			fontScale = fs,
		)
		if (fillBg) {
			resources.bgPaint.color = rulerBgArgb
			canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
		}
		val staticKey = DrawOrderStaticKey(
			viewCenterBits = center.toRawBits(),
			viewSpanBits = span.toRawBits(),
			entries = list,
			divider = colors.divider,
			borderHover = colors.borderHover,
			border = colors.border,
			textMuted = colors.textMuted,
		)
		resources.staticCache.draw(canvas, w, h, d, fs, staticKey) {
			drawRulerStaticLayer(center, span, list)
		}

		if (sel == null) return
		val selOrder = if (live.isLeftDragging && live.activeDragTargetId == sel.layerId && live.activeDragOrder.isFinite()) {
			live.activeDragOrder
		} else {
			sel.effectiveOrder
		}
		val localPadTop = 14f * d
		val localPadBottom = 14f * d
		val safeSpan = span.coerceAtLeast(0.01f)
		val visibleMin = center - safeSpan * 0.5f
		val visibleMax = center + safeSpan * 0.5f
		val usable = (h - localPadTop - localPadBottom).coerceAtLeast(1f)
		val selY = h - localPadBottom - ((selOrder - visibleMin) / safeSpan) * usable
		val metrics = computeRulerMetrics(w, d, usable / safeSpan)
		val trackX = metrics.trackX
		val isWithinViewport = selY in (localPadTop - 2f * d)..(h - localPadBottom + 2f * d)

		if (isWithinViewport) {
			// Subtle horizontal guide across the label zone so numbers remain legible,
			// paired with a bold adaptive accent bar across the mark zone.
			if (metrics.markStartX > metrics.leftPad) {
				resources.strokePaint.color = accentGuideArgb
				resources.strokePaint.strokeWidth = metrics.selectedLineStrokePx
				canvas.drawLine(metrics.leftPad, selY, metrics.markStartX, selY, resources.strokePaint)
			}

			val selBarH = metrics.selectedBarThicknessPx
			val selBarW = (metrics.markEndX - metrics.markStartX).coerceAtLeast(2f * d)
			resources.fillPaint.color = accentArgb
			canvas.drawRRect(
				SkiaRRect.makeXYWH(
					metrics.markStartX,
					selY - selBarH * 0.5f,
					selBarW,
					selBarH,
					selBarH * 0.5f,
					selBarH * 0.5f,
				),
				resources.fillPaint,
			)

			val thumbW = ((4f + metrics.widthFactor * 2f) * d).coerceAtMost(w * 0.25f)
			val thumbHalfH = (3.4f + metrics.widthFactor * 1.1f) * d
			resources.arrowBuilder.reset()
			resources.arrowBuilder.moveTo(w, selY)
			resources.arrowBuilder.lineTo(w - thumbW, selY - thumbHalfH)
			resources.arrowBuilder.lineTo(w - thumbW, selY + thumbHalfH)
			resources.arrowBuilder.closePath()
			val arrowPath = resources.arrowBuilder.detach()
			try {
				canvas.drawPath(arrowPath, resources.fillPaint)
			} finally {
				arrowPath.close()
			}

			if (w / d >= 22f) {
				val dotR = (1.6f + metrics.widthFactor * 0.7f) * d
				canvas.drawCircle(metrics.leftPad + dotR * 0.5f, selY, dotR, resources.fillPaint)
			}
		} else {
			val isAbove = selOrder > visibleMax
			val arrowY = if (isAbove) localPadTop + 2f * d else h - localPadBottom - 2f * d
			val arrowDir = if (isAbove) -1f else 1f
			val arrowW = ((4f + metrics.widthFactor * 1.5f) * d).coerceAtMost(trackX)
			val arrowH = (3.5f + metrics.widthFactor * 1.0f) * d
			resources.arrowBuilder.reset()
			resources.arrowBuilder.moveTo(trackX, arrowY)
			resources.arrowBuilder.lineTo((trackX - arrowW).coerceAtLeast(0f), arrowY - arrowH * arrowDir)
			resources.arrowBuilder.lineTo(minOf(w, trackX + 1.5f * d), arrowY - arrowH * arrowDir)
			resources.arrowBuilder.closePath()
			resources.fillPaint.color = accentOffscreenArgb
			val offscreenPath = resources.arrowBuilder.detach()
			try {
				canvas.drawPath(offscreenPath, resources.fillPaint)
			} finally {
				offscreenPath.close()
			}
		}
	}

	Box(
		modifier = modifier
			.tutorialTarget(TutorialTargetId.DRAW_ORDER_RULER)
			.width(width)
			.fillMaxHeight()
			.background(colors.panelElevated.copy(alpha = 0.5f))
			.border(BorderStroke(1.dp, colors.divider))
			.onGloballyPositioned {
				live.rulerHeightPx = it.size.height.toFloat().coerceAtLeast(1f)
				live.rulerWidthPx = it.size.width.toFloat().coerceAtLeast(1f)
			}
			.pointerHoverIcon(
				PointerIcon(
					when (cursorMode) {
						3 -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
						2 -> Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)
						1 -> Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
						else -> Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
					}
				)
			)
			// Mouse Wheel: Zoom scale in/out centered at mouse cursor
			.onPointerEvent(PointerEventType.Scroll) { event ->
				val change = event.changes.firstOrNull() ?: return@onPointerEvent
				val scrollDelta = change.scrollDelta.y
				if (scrollDelta == 0f) return@onPointerEvent

				val mouseOrder = yToOrder(change.position.y, live.rulerHeightPx)
				val zoomFactor = if (scrollDelta < 0f) 0.85f else 1.18f
				val newSpan = (live.viewSpan * zoomFactor).coerceIn(4f, 5000f)
				val actualFactor = newSpan / live.viewSpan
				live.viewSpan = newSpan
				live.viewCenter = mouseOrder + (live.viewCenter - mouseOrder) * actualFactor
				if (hoveredCard != null) hoveredCard = null
				requestRulerRedraw()
			}
			// Pointer Press: Left (select/drag value or double-click dialog) or Right (pan start)
			.onPointerEvent(PointerEventType.Press) { event ->
				val change = event.changes.firstOrNull() ?: return@onPointerEvent
				val pos = change.position
				live.lastMousePos = pos

				if (event.button == PointerButton.Primary) {
					val now = System.currentTimeMillis()
					val isDoubleClick = (now - live.lastClickTime) < 350L
					live.lastClickTime = now

					val picked = pickBaseEntry(pos, hitThresholdPx)
					val hit = picked?.first
					val targetBase = hit ?: selectedBaseNow

					if (isDoubleClick) {
						if (targetBase != null) {
							hoveredCard = null
							activePopover = targetBase to pos
						} else {
							val (c, s) = computeFittedRange()
							live.viewCenter = c
							live.viewSpan = s
							requestRulerRedraw()
						}
						return@onPointerEvent
					}

					if (hit != null && hit.layerId != selectedLayerIdNow) {
						viewModel.selectLayer(hit.layerId)
					}

					val targetId = hit?.layerId ?: selectedLayerIdNow
					if (targetId != null) {
						val newOrder = yToOrder(pos.y, live.rulerHeightPx).roundToInt().toFloat().coerceIn(0f, 1000f)
						val startOrder = targetBase?.effectiveOrder ?: newOrder
						live.isLeftDragging = true
						live.activeDragTargetId = targetId
						live.activeDragStartOrder = startOrder
						live.activeDragOrder = if (hit == null) newOrder else startOrder
						live.activeDragMoved = hit == null
						if (hoveredCard != null) hoveredCard = null
						if (cursorMode != 2) cursorMode = 2
						requestRulerRedraw()
					}
				} else if (event.button == PointerButton.Secondary) {
					live.isRightDragging = true
					live.rightPressPos = pos
					if (hoveredCard != null) hoveredCard = null
					if (cursorMode != 3) cursorMode = 3
				}
			}
			// Pointer Move: Left Drag (adjust order), Right Drag (pan ruler), or Hover (only updates when hit group changes)
			.onPointerEvent(PointerEventType.Move) { event ->
				val change = event.changes.firstOrNull() ?: return@onPointerEvent
				val pos = change.position
				val prev = live.lastMousePos ?: pos
				live.lastMousePos = pos

				if (live.isLeftDragging && live.activeDragTargetId != null) {
					val newOrder = yToOrder(pos.y, live.rulerHeightPx).roundToInt().toFloat().coerceIn(0f, 1000f)
					if (newOrder != live.activeDragOrder) {
						live.activeDragOrder = newOrder
						live.activeDragMoved = true
						requestRulerRedraw()
					}
				} else if (live.isRightDragging) {
					val deltaY = pos.y - prev.y
					if (deltaY != 0f) {
						val usable = (live.rulerHeightPx - padTop - padBottom).coerceAtLeast(1f)
						val deltaOrder = (deltaY / usable) * live.viewSpan
						live.viewCenter += deltaOrder
						requestRulerRedraw()
					}
				} else if (!change.pressed) {
					val picked = pickBaseEntry(pos, hitThresholdPx)
					val nextCursor = if (picked != null) 1 else 0
					if (cursorMode != nextCursor) cursorMode = nextCursor
					val currentCard = hoveredCard
					if (picked == null) {
						if (currentCard != null) hoveredCard = null
					} else if (currentCard == null || currentCard.hitLayerId != picked.first.layerId) {
						hoveredCard = DrawOrderHoverCardState(
							anchorY = picked.second,
							hitLayerId = picked.first.layerId,
							group = buildHoverGroup(picked.first, picked.second),
						)
					}
				}
			}
			// Pointer Release: End Left Drag (commit once), or End Right Drag (if moved < 5px, trigger dialog)
			.onPointerEvent(PointerEventType.Release) { event ->
				val change = event.changes.firstOrNull()
				val pos = change?.position ?: live.lastMousePos ?: Offset.Zero

				if (event.button == PointerButton.Primary) {
					val targetId = live.activeDragTargetId
					val finalOrder = live.activeDragOrder
					val shouldCommit = live.isLeftDragging && targetId != null && live.activeDragMoved && finalOrder.isFinite()
					live.isLeftDragging = false
					live.activeDragTargetId = null
					live.activeDragOrder = Float.NaN
					live.activeDragMoved = false
					val nextCursor = if (pickBaseEntry(pos, hitThresholdPx) != null) 1 else 0
					if (cursorMode != nextCursor) cursorMode = nextCursor
					if (shouldCommit) {
						viewModel.beginEditorField("layer.draw_order.ruler")
						viewModel.setLayerDrawOrder(targetId, finalOrder)
						viewModel.endEditorField("layer.draw_order.ruler")
					}
					requestRulerRedraw()
				} else if (event.button == PointerButton.Secondary) {
					val press = live.rightPressPos
					live.isRightDragging = false
					live.rightPressPos = null
					val nextCursor = if (pickBaseEntry(pos, hitThresholdPx) != null) 1 else 0
					if (cursorMode != nextCursor) cursorMode = nextCursor
					if (press != null && (pos - press).getDistance() < 5f * densityPx) {
						val target = pickBaseEntry(pos, 12f * densityPx)?.first ?: selectedBaseNow
						if (target != null) {
							hoveredCard = null
							activePopover = target to pos
						}
					}
				}
			}
			.onPointerEvent(PointerEventType.Exit) {
				if (!live.isLeftDragging && !live.isRightDragging) {
					if (hoveredCard != null) hoveredCard = null
					if (cursorMode != 0) cursorMode = 0
				}
			}
	) {
		LiveCompositedHole(
			modifier = Modifier.fillMaxSize().padding(1.dp),
			gpu = windowGpu,
			viewId = holeViewId,
			enabled = composited,
			layer = holeViewId,
			stale = {
				resources.isLayerStale(
					center = live.viewCenter,
					span = live.viewSpan,
					entries = baseEntriesNow,
					selected = selectedBaseNow,
					dragging = live.isLeftDragging,
					dragTargetId = live.activeDragTargetId,
					dragOrder = live.activeDragOrder,
					colors = colors,
					density = localDensity.density,
					fontScale = localDensity.fontScale,
				)
			},
			closeables = resources,
			onFallbackDraw = {
				@Suppress("UNUSED_EXPRESSION")
				fallbackVersion
				drawIntoCanvas { canvas ->
					drawRulerSkia(canvas.skiaCanvas, size.width, size.height, density, fontScale, fillBg = false)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				drawRulerSkia(canvas, w, h, d, fs, fillBg = true)
			},
		)

		// Hover card: unified outside callout with directional arrow
		val card = hoveredCard
		if (model != null && card != null && card.group.isNotEmpty() && activePopover == null) {
			PanelHoverCallout(anchorYInAnchor = card.anchorY) {
				DrawOrderHoverCard(model, card.group)
			}
		}

		// Lightweight anchored Draw Order popover (triggered by double-click or right-click on ruler)
		activePopover?.let { (entry, anchorPos) ->
			val liveEntry = baseEntries.firstOrNull { it.layerId == entry.layerId } ?: entry
			DrawOrderPopover(
				targetId = liveEntry.layerId,
				targetName = liveEntry.drawable.name,
				currentOrder = liveEntry.effectiveOrder,
				defaultOrder = liveEntry.defaultOrder,
				isOverridden = liveEntry.isOverridden,
				anchorOffset = anchorPos,
				onApply = { next -> viewModel.setLayerDrawOrder(liveEntry.layerId, next) },
				onReset = { viewModel.resetLayerDrawOrder(liveEntry.layerId) },
				onDismiss = { activePopover = null },
			)
		}
	}
}

private const val OVERLAP_DP = 2f
private const val HOVER_CARD_MAX_CELLS = 16

private data class RulerMetrics(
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

private fun computeRulerMetrics(widthPx: Float, density: Float, pixelsPerUnit: Float): RulerMetrics {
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

@Composable
private fun DrawOrderHoverCard(model: RigPreviewModel, group: List<DrawableOrderEntry>) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val shown = group.take(HOVER_CARD_MAX_CELLS)
	val columns = when {
		shown.size == 1 -> 1
		shown.size <= 4 -> 2
		shown.size <= 9 -> 3
		else -> 4
	}
	val cell = when (columns) {
		1 -> 150.dp
		2 -> 84.dp
		else -> 64.dp
	}
	val minOrder = group.minOf { it.effectiveOrder }.roundToInt()
	val maxOrder = group.maxOf { it.effectiveOrder }.roundToInt()
	Column(
		modifier = Modifier.padding(6.dp),
		verticalArrangement = Arrangement.spacedBy(5.dp),
	) {
		Text(
			text = buildString {
				append(tr("canvas.drawOrder.title"))
				append(": ")
				append(if (minOrder == maxOrder) "$minOrder" else "$minOrder – $maxOrder")
				if (group.size > 1) append(" · ").append(group.size)
			},
			style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		val showOrder = minOrder != maxOrder || group.any { it.isOverridden }
		shown.chunked(columns).forEach { row ->
			Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
				row.forEach { entry -> DrawOrderHoverCell(model, entry, cell, showOrder) }
			}
		}
		if (group.size > shown.size) {
			Text(
				text = "+${group.size - shown.size}",
				style = typography.caption.copy(fontSize = 10.sp),
				color = colors.textMuted,
			)
		}
	}
}

@Composable
private fun DrawOrderHoverCell(model: RigPreviewModel, entry: DrawableOrderEntry, side: Dp, showOrder: Boolean) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val awtColor = ComponentPalette.strong(entry.layerId)
	val swatch = Color(awtColor.red, awtColor.green, awtColor.blue)
	Column(modifier = Modifier.width(side), verticalArrangement = Arrangement.spacedBy(2.dp)) {
		ArtMeshPreview(
			model = model,
			drawable = entry.drawable,
			size = side,
			backdrop = ArtMeshPreviewBackdrop.Checkerboard,
			contentPadding = 4.dp,
			shape = RoundedCornerShape(2.dp),
			border = BorderStroke(if (entry.isSelected) 1.5.dp else 1.dp, if (entry.isSelected) colors.accent else colors.border),
		)
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
			Box(Modifier.size(6.dp).background(swatch, RoundedCornerShape(1.dp)))
			Text(
				text = entry.drawable.name,
				style = typography.caption.copy(fontSize = 9.sp, fontWeight = if (entry.isSelected) FontWeight.SemiBold else FontWeight.Normal),
				color = if (entry.isSelected) colors.accent else colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		}
		if (showOrder) {
			Text(
				text = buildString {
					append(entry.effectiveOrder.roundToInt())
					if (entry.isOverridden) append(" · ").append(tr("canvas.drawOrder.default", entry.defaultOrder.roundToInt()))
				},
				style = typography.caption.copy(fontSize = 9.sp, fontFamily = FontFamily.Monospace),
				color = colors.textMuted,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		}
	}
}

/** Steps a draw order integer (0..1000) from a mouse-wheel event: ±1 default, ±10 with Shift, ±100 with Ctrl/Cmd. */
internal fun stepDrawOrderByWheel(
	current: Int,
	scrollDeltaY: Float,
	shiftPressed: Boolean = false,
	primaryPressed: Boolean = false,
): Int {
	if (scrollDeltaY == 0f) return current.coerceIn(0, 1000)
	val step = when {
		primaryPressed -> 100
		shiftPressed -> 10
		else -> 1
	}
	val dir = if (scrollDeltaY < 0f) 1 else -1
	return (current + dir * step).coerceIn(0, 1000)
}

/**
 * Seamless single-line inline numeric input for Draw Order (0..1000) that blends natively into
 * [io.github.psd2live.ui.views.texture.FloatingMenuRow] and hierarchy tree rows.
 *
 * - Direct typing (auto-focused and fully selected on mount).
 * - Mouse wheel (±1 / Shift ±10 / Ctrl ±100) and Up/Down arrows edit the local draft ONLY.
 * - Changes are committed strictly on Enter or clicking the confirm check icon (`onApply` + `onDone`).
 * - Escape cancels without applying (`onCancel`).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun InlineDrawOrderInput(
	targetId: String,
	currentOrder: Float,
	defaultOrder: Float,
	isOverridden: Boolean,
	onApply: (Float) -> Unit,
	onReset: () -> Unit,
	onDone: () -> Unit,
	onCancel: () -> Unit,
	autoFocus: Boolean = true,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val inputFocus = remember { FocusRequester() }

	val initialInt = currentOrder.roundToInt().coerceIn(0, 1000)
	var field by remember(targetId, initialInt) {
		val text = initialInt.toString()
		mutableStateOf(TextFieldValue(text = text, selection = TextRange(0, text.length)))
	}
	LaunchedEffect(targetId, autoFocus) {
		if (autoFocus) runBestEffort("InlineDrawOrderInput.focus") { inputFocus.requestFocus() }
	}

	val parsedInt = field.text.toIntOrNull()
	val isValid = parsedInt != null && parsedInt in 0..1000

	fun setDraft(nextInt: Int) {
		val clamped = nextInt.coerceIn(0, 1000).toString()
		field = TextFieldValue(text = clamped, selection = TextRange(clamped.length))
	}

	fun commit() {
		val value = field.text.toIntOrNull()?.coerceIn(0, 1000) ?: return
		if (value != initialInt) onApply(value.toFloat())
		onDone()
	}

	Row(
		modifier = modifier
			.onPointerEvent(PointerEventType.Scroll) { event ->
				val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
				if (deltaY != 0f) {
					val base = field.text.toIntOrNull() ?: initialInt
					setDraft(
						stepDrawOrderByWheel(
							current = base,
							scrollDeltaY = deltaY,
							shiftPressed = event.keyboardModifiers.isShiftPressed,
							primaryPressed = event.keyboardModifiers.isPrimaryPressed,
						),
					)
					event.changes.forEach { it.consume() }
				}
			}
			.onPreviewKeyEvent { event ->
				if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
				when (event.key) {
					Key.Enter, Key.NumPadEnter -> {
						commit()
						true
					}
					Key.Escape -> {
						onCancel()
						true
					}
					Key.DirectionUp -> {
						val base = field.text.toIntOrNull() ?: initialInt
						setDraft(base + if (event.isKeyShiftPressed) 10 else 1)
						true
					}
					Key.DirectionDown -> {
						val base = field.text.toIntOrNull() ?: initialInt
						setDraft(base - if (event.isKeyShiftPressed) 10 else 1)
						true
					}
					else -> false
				}
			},
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(3.dp),
	) {
		// Recessed compact numeric capsule matching menu / tree surface tokens
		val borderColor = if (isValid) colors.accent else colors.error
		Box(
			modifier = Modifier
				.width(46.dp)
				.height(20.dp)
				.clip(RoundedCornerShape(Corners.Control))
				.background(colors.controlBackground.copy(alpha = 0.85f))
				.border(1.dp, borderColor, RoundedCornerShape(Corners.Control))
				.padding(horizontal = 5.dp),
			contentAlignment = Alignment.CenterEnd,
		) {
			BasicTextField(
				value = field,
				onValueChange = { next ->
					val filtered = next.text.filter { it.isDigit() }.take(4)
					field = if (filtered == next.text) next
					else TextFieldValue(filtered, TextRange(filtered.length))
				},
				singleLine = true,
				textStyle = typography.monoSmall.copy(
					fontSize = 10.5.sp,
					color = colors.textPrimary,
					textAlign = TextAlign.End,
				),
				cursorBrush = SolidColor(colors.accent),
				modifier = Modifier.fillMaxWidth().focusRequester(inputFocus),
			)
		}

		if (isOverridden) {
			InlineActionGlyphButton(
				tooltip = "${tr("canvas.drawOrder.reset")} (${defaultOrder.roundToInt()})",
				enabled = true,
				accent = false,
				onClick = {
					onReset()
					onDone()
				},
			) { tint ->
				IconReset(Modifier.size(11.dp), tint = tint)
			}
		}

		InlineActionGlyphButton(
			tooltip = tr("canvas.drawOrder.title"),
			enabled = isValid,
			accent = true,
			onClick = { commit() },
		) { tint ->
			IconCheck(Modifier.size(11.dp), tint = tint)
		}
	}
}

@Composable
private fun InlineActionGlyphButton(
	tooltip: String,
	enabled: Boolean,
	accent: Boolean,
	onClick: () -> Unit,
	icon: @Composable (Color) -> Unit,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val bg by animateColorAsState(
		when {
			!enabled -> Color.Transparent
			accent && hovered -> colors.accent.copy(alpha = 0.24f)
			accent -> colors.accent.copy(alpha = 0.14f)
			hovered -> colors.controlHover.copy(alpha = 0.75f)
			else -> Color.Transparent
		},
		tween(Motion.Instant),
	)
	val tint = when {
		!enabled -> colors.textDisabled
		accent -> colors.accent
		hovered -> colors.textPrimary
		else -> colors.textMuted
	}
	io.github.psd2live.ui.views.texture.BarTooltip(tooltip) {
		Box(
			modifier = Modifier
				.size(20.dp)
				.clip(RoundedCornerShape(Corners.Control))
				.background(bg)
				.hoverable(interaction)
				.handCursor(enabled)
				.clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
			contentAlignment = Alignment.Center,
		) {
			icon(tint)
		}
	}
}

/**
 * Lightweight in-place single-row pill anchored directly over the clicked draw order number in the hierarchy tree
 * (or beside a tick on [DrawOrderRuler]), with zero modal chrome.
 */
@Composable
fun DrawOrderPopover(
	targetId: String,
	targetName: String,
	currentOrder: Float,
	defaultOrder: Float,
	isOverridden: Boolean,
	anchorOffset: Offset,
	onApply: (Float) -> Unit,
	onReset: () -> Unit,
	onDismiss: () -> Unit,
) {
	val density = LocalDensity.current
	val visibility = remember { androidx.compose.animation.core.MutableTransitionState(false) }
	visibility.targetState = true
	val provider = remember(anchorOffset, density) {
		object : PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: IntRect,
				windowSize: IntSize,
				layoutDirection: LayoutDirection,
				popupContentSize: IntSize,
			): IntOffset {
				val margin = with(density) { 6.dp.roundToPx() }
				// Align the pill's right edge with the clicked draw-order number and center it on that exact row.
				val rawX = anchorBounds.left + anchorOffset.x.roundToInt() - popupContentSize.width
				val maxX = (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin)
				val x = rawX.coerceIn(margin, maxX)
				val rawY = anchorBounds.top + anchorOffset.y.roundToInt() - popupContentSize.height / 2
				val maxY = (windowSize.height - popupContentSize.height - margin).coerceAtLeast(margin)
				val y = rawY.coerceIn(margin, maxY)
				return IntOffset(x, y)
			}
		}
	}
	Popup(
		popupPositionProvider = provider,
		onDismissRequest = onDismiss,
		properties = PopupProperties(focusable = true),
	) {
		Box(
			Modifier
				.menuAppearance(visibility, TransformOrigin(1f, 0.5f), rise = false)
				.menuPanel()
				.padding(horizontal = 4.dp, vertical = 2.dp),
		) {
			InlineDrawOrderInput(
				targetId = targetId,
				currentOrder = currentOrder,
				defaultOrder = defaultOrder,
				isOverridden = isOverridden,
				onApply = onApply,
				onReset = onReset,
				onDone = onDismiss,
				onCancel = onDismiss,
				autoFocus = true,
			)
		}
	}
}
