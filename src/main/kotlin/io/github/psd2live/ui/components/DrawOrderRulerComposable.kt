package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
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
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.SkiaStaticLayerCache
import io.github.psd2live.ui.views.compositeOverArgb
import io.github.psd2live.ui.views.rememberMeshThumbnail
import io.github.psd2live.ui.views.rememberWindowGpu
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
	onRequestSetOrder: ((targetId: String, name: String, currentOrder: Float, defaultOrder: Float, isOverridden: Boolean) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val textMeasurer = rememberTextMeasurer()
	val windowGpu = rememberWindowGpu()
	val composited = windowGpu != null && windowGpu.composited.value
	val holeViewId = remember { "~draworder@${drawOrderRulerHoleSeq.incrementAndGet()}" }

	val padTop = 18f
	val padBottom = 18f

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
	// 0 = default, 1 = hand, 2 = left-drag resize, 3 = right-drag move
	var cursorMode by remember { mutableIntStateOf(0) }
	var fallbackVersion by remember { mutableIntStateOf(0) }

	fun requestRulerRedraw() {
		if (composited) windowGpu?.requestRedraw() else fallbackVersion++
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
	val onRequestSetOrderNow by rememberUpdatedState(onRequestSetOrder)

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
		val marksLeft = rulerTrackX(live.rulerWidthPx) - rulerMarkLength(live.rulerWidthPx)
		val onSelected = pos.x < marksLeft || selectedDist <= closestDist + OVERLAP_PX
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
			if (abs(y - hitY) <= OVERLAP_PX) {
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
		val trackX = rulerTrackX(w)
		val usable = (h - padTop - padBottom).coerceAtLeast(1f)
		val safeSpan = viewSpan.coerceAtLeast(0.01f)
		val visibleMin = viewCenter - safeSpan * 0.5f
		val visibleMax = viewCenter + safeSpan * 0.5f
		fun localOrderToY(order: Float): Float = h - padBottom - ((order - visibleMin) / safeSpan) * usable

		drawLine(
			color = colors.divider,
			start = Offset(trackX, padTop),
			end = Offset(trackX, h - padBottom),
			strokeWidth = 1f,
		)

		val pixelsPerUnit = usable / safeSpan
		val idealUnitStep = (46f / pixelsPerUnit).coerceAtLeast(0.01f)
		val majorStep = computeNiceStep(idealUnitStep).coerceAtLeast(1f)
		val minorStep = (majorStep / 2f).coerceAtLeast(0.5f)
		val firstMinor = kotlin.math.floor(visibleMin / minorStep).toInt()
		val lastMinor = kotlin.math.ceil(visibleMax / minorStep).toInt()

		val majorColor = colors.borderHover.copy(alpha = 0.6f)
		val minorColor = colors.border.copy(alpha = 0.35f)
		val labelStyle = TextStyle(
			fontSize = 7.5.sp,
			fontFamily = FontFamily.Monospace,
			fontWeight = FontWeight.Normal,
			color = colors.textMuted.copy(alpha = 0.55f),
		)

		for (i in firstMinor..lastMinor) {
			val order = i * minorStep
			val y = localOrderToY(order)
			if (y < padTop - 2f || y > h - padBottom + 2f) continue

			val mod = order % majorStep
			val isMajor = abs(mod) < (minorStep * 0.1f) || abs(mod - majorStep) < (minorStep * 0.1f) || abs(mod + majorStep) < (minorStep * 0.1f)

			if (isMajor) {
				val tickLen = minOf(5f, w * 0.25f)
				drawLine(
					color = majorColor,
					start = Offset((trackX - tickLen).coerceAtLeast(0f), y),
					end = Offset(trackX, y),
					strokeWidth = 1f,
				)
				if (w >= 30f) {
					val label = if (majorStep >= 1f) order.roundToInt().toString() else "%.1f".format(order)
					val textResult = textMeasurer.measure(text = label, style = labelStyle)
					val textX = trackX - 6f - textResult.size.width
					if (textX >= 1f) {
						drawText(
							textLayoutResult = textResult,
							topLeft = Offset(textX, y - textResult.size.height * 0.5f),
						)
					}
				}
			} else {
				val tickLen = minOf(2.5f, w * 0.15f)
				drawLine(
					color = minorColor,
					start = Offset((trackX - tickLen).coerceAtLeast(0f), y),
					end = Offset(trackX, y),
					strokeWidth = 1f,
				)
			}
		}

		val markLen = rulerMarkLength(w)
		val markStartX = (trackX - markLen).coerceAtLeast(0f)
		val markEndX = minOf(w, trackX + 2f)
		for (i in list.indices) {
			val entry = list[i]
			if (entry.isSelected) continue
			val y = localOrderToY(entry.effectiveOrder)
			if (y < padTop - 2f || y > h - padBottom + 2f) continue
			drawLine(
				color = entry.markColor,
				start = Offset(markStartX, y),
				end = Offset(markEndX, y),
				strokeWidth = 1.6f,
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
		if (fillBg) {
			resources.bgPaint.color = rulerBgArgb
			canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
		}
		val center = live.viewCenter
		val span = live.viewSpan
		val list = baseEntriesNow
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

		val sel = selectedBaseNow ?: return
		val selOrder = if (live.isLeftDragging && live.activeDragTargetId == sel.layerId && live.activeDragOrder.isFinite()) {
			live.activeDragOrder
		} else {
			sel.effectiveOrder
		}
		val safeSpan = span.coerceAtLeast(0.01f)
		val visibleMin = center - safeSpan * 0.5f
		val visibleMax = center + safeSpan * 0.5f
		val usable = (h - padTop - padBottom).coerceAtLeast(1f)
		val selY = h - padBottom - ((selOrder - visibleMin) / safeSpan) * usable
		val trackX = rulerTrackX(w)
		val isWithinViewport = selY in (padTop - 2f)..(h - padBottom + 2f)

		if (isWithinViewport) {
			resources.strokePaint.color = accentArgb
			resources.strokePaint.strokeWidth = 2.2f
			canvas.drawLine(1f, selY, w - 1f, selY, resources.strokePaint)

			val thumbW = minOf(4f, w * 0.22f)
			resources.arrowBuilder.reset()
			resources.arrowBuilder.moveTo(w, selY)
			resources.arrowBuilder.lineTo(w - thumbW, selY - 3.5f)
			resources.arrowBuilder.lineTo(w - thumbW, selY + 3.5f)
			resources.arrowBuilder.closePath()
			resources.fillPaint.color = accentArgb
			val arrowPath = resources.arrowBuilder.detach()
			try {
				canvas.drawPath(arrowPath, resources.fillPaint)
			} finally {
				arrowPath.close()
			}

			if (w >= 20f) {
				canvas.drawCircle(3f, selY, 2f, resources.fillPaint)
			}
		} else {
			val isAbove = selOrder > visibleMax
			val arrowY = if (isAbove) padTop + 2f else h - padBottom - 2f
			val arrowDir = if (isAbove) -1f else 1f
			val arrowW = minOf(4f, trackX)
			resources.arrowBuilder.reset()
			resources.arrowBuilder.moveTo(trackX, arrowY)
			resources.arrowBuilder.lineTo((trackX - arrowW).coerceAtLeast(0f), arrowY - 3.5f * arrowDir)
			resources.arrowBuilder.lineTo(minOf(w, trackX + 1f), arrowY - 3.5f * arrowDir)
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

					val picked = pickBaseEntry(pos, 8f)
					val hit = picked?.first
					val targetBase = hit ?: selectedBaseNow

					if (isDoubleClick) {
						if (targetBase != null) {
							onRequestSetOrderNow?.invoke(
								targetBase.layerId,
								targetBase.drawable.name,
								targetBase.effectiveOrder,
								targetBase.defaultOrder,
								targetBase.isOverridden,
							)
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
					val picked = pickBaseEntry(pos, 8f)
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
					val nextCursor = if (pickBaseEntry(pos, 8f) != null) 1 else 0
					if (cursorMode != nextCursor) cursorMode = nextCursor
					if (shouldCommit && targetId != null) {
						viewModel.beginEditorField("layer.draw_order.ruler")
						viewModel.setLayerDrawOrder(targetId, finalOrder)
						viewModel.endEditorField("layer.draw_order.ruler")
					}
					requestRulerRedraw()
				} else if (event.button == PointerButton.Secondary) {
					val press = live.rightPressPos
					live.isRightDragging = false
					live.rightPressPos = null
					val nextCursor = if (pickBaseEntry(pos, 8f) != null) 1 else 0
					if (cursorMode != nextCursor) cursorMode = nextCursor
					if (press != null && (pos - press).getDistance() < 5f) {
						val target = pickBaseEntry(pos, 12f)?.first ?: selectedBaseNow
						if (target != null) {
							onRequestSetOrderNow?.invoke(
								target.layerId,
								target.drawable.name,
								target.effectiveOrder,
								target.defaultOrder,
								target.isOverridden,
							)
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
			closeables = resources,
			onFallbackDraw = {
				@Suppress("UNUSED_EXPRESSION")
				fallbackVersion
				drawIntoCanvas { canvas ->
					drawRulerSkia(canvas.nativeCanvas, size.width, size.height, density, fontScale, fillBg = false)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				drawRulerSkia(canvas, w, h, d, fs, fillBg = true)
			},
		)

		// Hover card: the mesh of every mark under the pointer (only recomposes when hit group changes)
		val card = hoveredCard
		if (model != null && card != null && card.group.isNotEmpty()) {
			Popup(
				popupPositionProvider = object : PopupPositionProvider {
					override fun calculatePosition(
						anchorBounds: IntRect,
						windowSize: IntSize,
						layoutDirection: LayoutDirection,
						popupContentSize: IntSize,
					): IntOffset {
						val right = anchorBounds.right + 6
						val x = if (right + popupContentSize.width <= windowSize.width) right
							else (anchorBounds.left - 6 - popupContentSize.width).coerceAtLeast(0)
						val y = (anchorBounds.top + card.anchorY - popupContentSize.height / 2f).roundToInt()
							.coerceIn(8, (windowSize.height - popupContentSize.height - 8).coerceAtLeast(8))
						return IntOffset(x, y)
					}
				},
				properties = PopupProperties(focusable = false),
			) {
				DrawOrderHoverCard(model, card.group)
			}
		}
	}
}

private const val OVERLAP_PX = 2f
private const val HOVER_CARD_MAX_CELLS = 16

private fun rulerTrackX(width: Float): Float = (width - 4f).coerceAtLeast(3f)

private fun rulerMarkLength(width: Float): Float = (width * 0.45f).coerceIn(4f, 12f)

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
		modifier = Modifier
			.background(colors.panelElevated, RoundedCornerShape(3.dp))
			.border(BorderStroke(1.dp, colors.borderHover), RoundedCornerShape(3.dp))
			.padding(6.dp),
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
	val thumbnail = rememberMeshThumbnail(model, entry.drawable)
	val awtColor = ComponentPalette.strong(entry.layerId)
	val swatch = Color(awtColor.red, awtColor.green, awtColor.blue)
	Column(modifier = Modifier.width(side), verticalArrangement = Arrangement.spacedBy(2.dp)) {
		Canvas(
			modifier = Modifier
				.size(side)
				.background(colors.checkerDark, RoundedCornerShape(2.dp))
				.border(
					BorderStroke(if (entry.isSelected) 1.5.dp else 1.dp, if (entry.isSelected) colors.accent else colors.border),
					RoundedCornerShape(2.dp),
				),
		) {
			val image = thumbnail ?: return@Canvas
			val inset = 4.dp.toPx()
			val scale = (size.minDimension - inset * 2).coerceAtLeast(1f) / maxOf(image.width, image.height)
			val width = (image.width * scale).roundToInt().coerceAtLeast(1)
			val height = (image.height * scale).roundToInt().coerceAtLeast(1)
			drawImage(
				image,
				dstOffset = IntOffset(((size.width - width) / 2).roundToInt(), ((size.height - height) / 2).roundToInt()),
				dstSize = IntSize(width, height),
			)
		}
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

/**
 * Modal Dialog for precise numeric input of Draw Order (0..1000).
 */
@Composable
fun DrawOrderInputDialog(
	targetId: String,
	targetName: String,
	initialOrder: Float,
	defaultOrder: Float,
	isOverridden: Boolean,
	onConfirm: (Float) -> Unit,
	onReset: () -> Unit,
	onDismiss: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	var textValue by remember(initialOrder) { mutableStateOf(initialOrder.roundToInt().toString()) }
	val currentFloat = textValue.toFloatOrNull() ?: initialOrder
	val isValid = currentFloat in 0f..1000f

	val confirm = {
		if (isValid) {
			onConfirm(currentFloat)
			onDismiss()
		}
	}
	val awtColor = ComponentPalette.strong(targetId)
	ModalDialogFrame(
		title = tr("canvas.drawOrder.title"),
		subtitle = targetName,
		onDismiss = onDismiss,
		width = 340.dp,
		onConfirm = confirm,
		titleTrailing = {
			Box(Modifier.size(8.dp).background(Color(awtColor.red, awtColor.green, awtColor.blue), RoundedCornerShape(2.dp)))
		},
		footer = {
			CompactButton(text = tr("project.cancel"), onClick = onDismiss)
			CompactButton(text = tr("canvas.drawOrder.title"), onClick = confirm, enabled = isValid, isPrimary = true)
		},
	) {
		Text(
			text = tr("canvas.drawOrder.inputPrompt") + " · " + tr("canvas.drawOrder.default", defaultOrder.roundToInt()),
			style = typography.caption.copy(fontSize = 10.sp),
			color = colors.textMuted,
		)
		// Exact Numeric Input Field
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			CompactTextField(
				value = textValue,
				onValueChange = { input ->
					val filtered = input.filter { it.isDigit() || it == '.' }
					textValue = filtered
				},
				placeholder = "0..1000",
				isMono = true,
				modifier = Modifier.weight(1f),
				height = 28.dp,
			)

			if (isOverridden) {
				CompactButton(
					text = tr("canvas.drawOrder.reset"),
					onClick = {
						onReset()
						onDismiss()
					},
					height = 28.dp,
				)
			}
		}

		// Quick adjustment step buttons
		Row(
			modifier = Modifier.fillMaxWidth(),
			horizontalArrangement = Arrangement.spacedBy(4.dp),
		) {
			fun adjust(delta: Int) {
				val curr = textValue.toIntOrNull() ?: initialOrder.roundToInt()
				val updated = (curr + delta).coerceIn(0, 1000)
				textValue = updated.toString()
			}

			CompactButton(text = "-100", onClick = { adjust(-100) }, modifier = Modifier.weight(1f), height = 22.dp)
			CompactButton(text = "-10", onClick = { adjust(-10) }, modifier = Modifier.weight(1f), height = 22.dp)
			CompactButton(text = "-1", onClick = { adjust(-1) }, modifier = Modifier.weight(1f), height = 22.dp)
			CompactButton(text = "+1", onClick = { adjust(1) }, modifier = Modifier.weight(1f), height = 22.dp)
			CompactButton(text = "+10", onClick = { adjust(10) }, modifier = Modifier.weight(1f), height = 22.dp)
			CompactButton(text = "+100", onClick = { adjust(100) }, modifier = Modifier.weight(1f), height = 22.dp)
		}
	}
}
