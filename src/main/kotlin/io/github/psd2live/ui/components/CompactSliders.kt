/** Compact slider control with key-mark indicators and optional composited-hole GPU dragging. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.psd2live.ui.theme.HandPointer
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.toSkiaArgb
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect

/** Shape of a parameter key mark / thumb: circle = keyform grid, square = blend-shape. */
enum class SliderKeyShape { Circle, Square }

/** One key point drawn on a parameter slider track. */
data class SliderKeyMark(val value: Float, val shape: SliderKeyShape = SliderKeyShape.Circle)

private class CompactSliderSkiaResources : AutoCloseable {
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
	val strokePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }

	override fun close() {
		bgPaint.close()
		fillPaint.close()
		strokePaint.close()
	}
}

private class CompactSliderLiveState {
	@Volatile var dragging: Boolean = false
	@Volatile var dragValue: Float = 0f
	@Volatile var hovered: Boolean = false
}

private fun Modifier.sliderDrag(
	valueRange: ClosedFloatingPointRange<Float>,
	span: Float,
	enabled: Boolean,
	valueNow: () -> Float,
	onStart: () -> Unit,
	onSample: (Float) -> Unit,
	onFinish: (Float) -> Unit,
): Modifier = pointerInput(valueRange, enabled) {
	if (!enabled) return@pointerInput
	val inset = 5.dp.toPx()
	awaitEachGesture {
		val down = awaitFirstDown()
		onStart()
		var lastVal = valueNow()
		try {
			fun at(x: Float): Float {
				val usable = (size.width - 2f * inset).coerceAtLeast(1f)
				return valueRange.start + ((x - inset) / usable).coerceIn(0f, 1f) * span
			}
			fun emit(v: Float) {
				lastVal = v
				onSample(v)
			}
			emit(at(down.position.x))
			down.consume()
			do {
				val event = awaitPointerEvent()
				val change = event.changes.firstOrNull { it.id == down.id } ?: break
				if (change.pressed) emit(at(change.position.x))
				change.consume()
			} while (event.changes.any { it.pressed })
		} finally {
			onFinish(lastVal)
		}
	}
}

/** Simple compact slider for settings dialogs (parameter panel uses its own Cubism track). */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun CompactSlider(
	value: Float,
	onValueChange: (Float) -> Unit,
	onValueChangeStarted: () -> Unit = {},
	onValueChangeFinished: () -> Unit = {},
	modifier: Modifier = Modifier,
	valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
	steps: Int = 0,
	enabled: Boolean = true,
	height: Dp = 16.dp,
	keyMarks: List<SliderKeyMark> = emptyList(),
	thumbShape: SliderKeyShape = SliderKeyShape.Circle,
	/** Optional live value getter read directly by the compositor hole without Compose recomposition. */
	liveValue: (() -> Float)? = null,
	/** When non-null on a composited GPU window, renders through [LiveCompositedHole] over this background color. */
	liveBackground: Color? = null,
	/** Optional per-sample live callback invoked during drag without committing to Compose state. */
	onLiveValueChange: ((Float) -> Unit)? = null,
	/** Optional release commit callback; when set, [onValueChange] is skipped during drag and [onLiveValueCommit] fires once on release. */
	onLiveValueCommit: ((Float) -> Unit)? = null,
) {
	val changeValue by rememberUpdatedState(onValueChange)
	val startChange by rememberUpdatedState(onValueChangeStarted)
	val finishChange by rememberUpdatedState(onValueChangeFinished)
	val liveChange by rememberUpdatedState(onLiveValueChange)
	val liveCommit by rememberUpdatedState(onLiveValueCommit)
	val liveValueNow by rememberUpdatedState(liveValue)
	val valueNow by rememberUpdatedState(value)
	val enabledNow by rememberUpdatedState(enabled)
	val colors = LocalToolColors.current
	val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.0001f)
	val windowGpu = if (liveBackground != null) rememberWindowGpu() else null
	val useHole = liveBackground != null && windowGpu != null && windowGpu.composited.value

	if (useHole) {
		val liveState = remember { CompactSliderLiveState() }
		val resources = remember { CompactSliderSkiaResources() }
		val holeViewId = remember { "~slider@${compactLiveHoleSeq.incrementAndGet()}" }
		val keyMarkValues = remember(keyMarks) {
			if (keyMarks.isEmpty()) FloatArray(0) else FloatArray(keyMarks.size) { keyMarks[it].value }
		}
		val bgArgb = liveBackground.toSkiaArgb()
		val trackBgArgb = colors.inputBackground.toSkiaArgb()
		val accentArgb = colors.accent.toSkiaArgb()
		val accentHoverArgb = colors.accentHover.toSkiaArgb()
		val disabledArgb = colors.textDisabled.toSkiaArgb()
		val mutedArgb = colors.textMuted.toSkiaArgb()
		val thumbEnabledArgb = colors.controlThumb.toSkiaArgb()

		fun drawSliderSkia(
			canvas: SkiaCanvas,
			width: Float,
			heightPx: Float,
			density: Float,
			fillBg: Boolean,
		) {
			if (fillBg) {
				resources.bgPaint.color = bgArgb
				canvas.drawRect(SkiaRect.makeWH(width, heightPx), resources.bgPaint)
			}
			val trackH = 3f * density
			val thumbR = 5f * density
			val cy = heightPx * 0.5f
			val usable = (width - 2f * thumbR).coerceAtLeast(0f)
			val shownValue = liveValueNow?.invoke() ?: if (liveState.dragging) liveState.dragValue else valueNow
			val frac = ((shownValue - valueRange.start) / span).coerceIn(0f, 1f)
			val thumbX = thumbR + frac * usable
			val r = trackH * 0.5f

			resources.fillPaint.color = trackBgArgb
			canvas.drawRRect(SkiaRRect.makeXYWH(0f, cy - r, width, trackH, r), resources.fillPaint)

			resources.fillPaint.color = if (enabledNow) {
				if (liveState.hovered || liveState.dragging) accentHoverArgb else accentArgb
			} else {
				disabledArgb
			}
			canvas.drawRRect(SkiaRRect.makeXYWH(0f, cy - r, thumbX.coerceAtLeast(trackH), trackH, r), resources.fillPaint)

			if (keyMarkValues.isNotEmpty()) {
				resources.fillPaint.color = mutedArgb
				val markR = 2.5f * density
				for (i in keyMarkValues.indices) {
					val mx = thumbR + ((keyMarkValues[i] - valueRange.start) / span).coerceIn(0f, 1f) * usable
					canvas.drawCircle(mx, cy, markR, resources.fillPaint)
				}
			}

			val thumbColorArgb = if (enabledNow) thumbEnabledArgb else disabledArgb
			when (thumbShape) {
				SliderKeyShape.Circle -> {
					resources.fillPaint.color = thumbColorArgb
					canvas.drawCircle(thumbX, cy, thumbR, resources.fillPaint)
					resources.strokePaint.color = accentArgb
					resources.strokePaint.strokeWidth = 1.2f * density
					canvas.drawCircle(thumbX, cy, thumbR, resources.strokePaint)
				}
				SliderKeyShape.Square -> {
					resources.fillPaint.color = thumbColorArgb
					val cr = (thumbR * 0.14f).coerceAtMost(1.0f * density)
					canvas.drawRRect(
						SkiaRRect.makeXYWH(thumbX - thumbR, cy - thumbR, thumbR * 2f, thumbR * 2f, cr),
						resources.fillPaint,
					)
				}
			}
		}

		val holeModifier = modifier
			.height(height)
			.onPointerEvent(PointerEventType.Enter) {
				if (!liveState.hovered) {
					liveState.hovered = true
					windowGpu.requestRedraw()
				}
			}
			.onPointerEvent(PointerEventType.Exit) {
				if (liveState.hovered) {
					liveState.hovered = false
					windowGpu.requestRedraw()
				}
			}
			.pointerHoverIcon(if (enabled) HandPointer else PointerIcon.Default)
			.sliderDrag(
				valueRange = valueRange,
				span = span,
				enabled = enabled,
				valueNow = { valueNow },
				onStart = {
					startChange()
					liveState.dragging = true
				},
				onSample = { v ->
					liveState.dragValue = v
					val lc = liveChange
					if (lc != null) lc(v)
					else if (liveCommit == null) changeValue(v)
					windowGpu.requestRedraw()
				},
				onFinish = { lastVal ->
					liveState.dragging = false
					liveCommit?.invoke(lastVal)
					finishChange()
					windowGpu.requestRedraw()
				},
			)

		LiveCompositedHole(
			modifier = holeModifier,
			gpu = windowGpu,
			viewId = holeViewId,
			enabled = true,
			closeables = resources,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					drawSliderSkia(canvas.skiaCanvas, size.width, size.height, density, fillBg = false)
				}
			},
			onSkiaDraw = { canvas, w, h, d, _ ->
				drawSliderSkia(canvas, w, h, d, fillBg = true)
			},
		)
		return
	}

	var fallbackDragging by remember { mutableStateOf(false) }
	var fallbackDragValue by remember { mutableStateOf(value) }
	val shownValue = when {
		fallbackDragging -> fallbackDragValue
		liveValue != null -> liveValue()
		else -> value
	}
	val fraction = ((shownValue - valueRange.start) / span).coerceIn(0f, 1f)
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()
	val isPressed by interactionSource.collectIsPressedAsState()

	Canvas(
		modifier = modifier
			.height(height)
			.hoverable(interactionSource)
			.pointerHoverIcon(if (enabled) HandPointer else PointerIcon.Default)
			.sliderDrag(
				valueRange = valueRange,
				span = span,
				enabled = enabled,
				valueNow = { valueNow },
				onStart = {
					startChange()
					if (liveCommit != null) fallbackDragging = true
				},
				onSample = { v ->
					val deferred = liveCommit != null
					if (deferred) fallbackDragValue = v
					val lc = liveChange
					if (lc != null) lc(v)
					else if (!deferred) changeValue(v)
				},
				onFinish = { lastVal ->
					if (liveCommit != null) fallbackDragging = false
					liveCommit?.invoke(lastVal)
					finishChange()
				},
			),
	) {
		val trackH = 3.dp.toPx()
		val thumbR = 5.dp.toPx()
		val cy = size.height / 2f
		val usable = (size.width - 2f * thumbR).coerceAtLeast(0f)
		val thumbX = thumbR + fraction * usable
		drawRoundRect(
			colors.inputBackground,
			Offset(0f, cy - trackH / 2f),
			Size(size.width, trackH),
			CornerRadius(trackH / 2f),
		)
		drawRoundRect(
			if (enabled) (if (isHovered || isPressed) colors.accentHover else colors.accent) else colors.textDisabled,
			Offset(0f, cy - trackH / 2f),
			Size(thumbX.coerceAtLeast(trackH), trackH),
			CornerRadius(trackH / 2f),
		)
		for (mark in keyMarks) {
			val mx = thumbR + ((mark.value - valueRange.start) / span).coerceIn(0f, 1f) * usable
			drawCircle(colors.textMuted, 2.5.dp.toPx(), Offset(mx, cy))
		}
		val thumbColor = if (enabled) colors.controlThumb else colors.textDisabled
		when (thumbShape) {
			SliderKeyShape.Circle -> {
				drawCircle(thumbColor, thumbR, Offset(thumbX, cy))
				drawCircle(colors.accent, thumbR, Offset(thumbX, cy), style = Stroke(1.2.dp.toPx()))
			}
			SliderKeyShape.Square -> {
				val cr = (thumbR * 0.14f).coerceAtMost(1.0.dp.toPx())
				drawRoundRect(
					thumbColor,
					Offset(thumbX - thumbR, cy - thumbR),
					Size(thumbR * 2f, thumbR * 2f),
					CornerRadius(cr),
				)
			}
		}
	}
}
