/** 1D track, 360-degree ring dial, and composited Skia drawing helpers for parameter controls. */
package io.github.psd2live.ui.views

import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import io.github.psd2live.render.WindowGpu
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import io.github.psd2live.ui.ParameterKeyMarks
import io.github.psd2live.ui.components.SliderKeyMark
import io.github.psd2live.ui.components.SliderKeyShape
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.ToolColors
import java.awt.Cursor
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.rig.model.Parameter

/**
 * Maps a raw slider fraction [rawFraction] (0 at min, 1 at max) to a parameter value.
 * For repeating parameters, values dragged strictly outside `[0, 1]` wrap continuously around the range
 * (e.g. `1.3` past the right end wraps to `0.3` from the left; `-0.3` wraps to `0.7`).
 */
internal fun mapParameterTrackPosition(
	rawFraction: Float,
	min: Float,
	max: Float,
	repeat: Boolean,
): Float {
	val span = max - min
	if (!rawFraction.isFinite() || !span.isFinite() || span <= 0f) return min
	val t = if (repeat && (rawFraction < 0f || rawFraction > 1f)) {
		val mod = rawFraction % 1f
		val wrapped = if (mod < 0f) mod + 1f else mod
		if (wrapped == 0f) 0f else wrapped
	} else {
		rawFraction.coerceIn(0f, 1f)
	}
	val result = (min + t * span).coerceIn(min, max)
	return if (result == 0f) 0f else result
}

/** Normalizes a typed numeric input value: wraps out-of-range values for repeating parameters, clamps otherwise. */
internal fun wrapParameterInputValue(
	value: Float,
	min: Float,
	max: Float,
	repeat: Boolean,
): Float {
	val span = max - min
	if (!value.isFinite() || !span.isFinite() || span <= 0f) return min
	if (!repeat || value in min..max) {
		val clamped = value.coerceIn(min, max)
		return if (clamped == 0f) 0f else clamped
	}
	val mod = (value - min) % span
	val wrapped = min + if (mod < 0f) mod + span else mod
	val bounded = wrapped.coerceIn(min, max)
	return if (bounded == 0f) 0f else bounded
}

/**
 * Cubism Parameter palette track: thin line + key dots (green when bound to selection, hollow otherwise) +
 * semantic current-value thumb (red for normal, purple for repeat; crisp square for blend shapes).
 * Left drag = free scrub (wraps past endpoints when [repeat]). Hover a key then right-click = snap to that key.
 * Middle-click = select bound object(s).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterTrack(
	/** Read where the track draws: a live value moves the thumb without composing the row again. */
	value: () -> Float,
	onValueChange: (Float) -> Unit,
	valueRange: ClosedFloatingPointRange<Float>,
	keyMarks: List<SliderKeyMark>,
    highlightedKeys: List<Float> = emptyList(),
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	repeat: Boolean = false,
	thumbShape: SliderKeyShape = SliderKeyShape.Circle,
	onMiddleClick: (() -> Unit)? = null,
	onHoverKey: ((key: Float?, trackCoords: LayoutCoordinates?, localY: Float) -> Unit)? = null,
	onGestureStart: () -> Unit = {},
	onGestureEnd: () -> Unit = {},
	holeGpu: WindowGpu? = null,
	holeViewId: String? = null,
	holeLayer: String? = null,
	holeEnabled: Boolean = false,
	holeBgArgb: Int = 0,
	drawAlpha: Float = 1f,
	slotVersion: (() -> Long)? = null,
	isResizing: Boolean = false,
) {
	val colors = LocalToolColors.current
	val changeValue by rememberUpdatedState(onValueChange)
	val hoverKeyCb by rememberUpdatedState(onHoverKey)
	val middleClickCb by rememberUpdatedState(onMiddleClick)
	val valueNow by rememberUpdatedState(value)
	val repeatNow by rememberUpdatedState(repeat)
	val span = (valueRange.endInclusive - valueRange.start).takeIf { it > 1e-6f } ?: 1f
	val marks = remember(keyMarks, valueRange) {
		keyMarks
			.filter { it.value >= valueRange.start - 1e-4f && it.value <= valueRange.endInclusive + 1e-4f }
			.distinctBy { it.value }
	}
	val markValues = remember(marks) { FloatArray(marks.size) { marks[it].value } }
	val marksState by rememberUpdatedState(marks)
	var hoverKey by remember { mutableStateOf<Float?>(null) }
	val trackCoords = remember { LayoutCoordsBox() }

	val insetDp = ParamTrackInsetHorizontal
	val keyRadiusDp = ParamKeyRadius
	val thumbRadiusDp = ParamThumbRadius

	fun xOf(width: Float, v: Float, inset: Float): Float {
		val usable = (width - 2f * inset).coerceAtLeast(1f)
		return inset + ((v - valueRange.start) / span).coerceIn(0f, 1f) * usable
	}

	fun valueOf(x: Float, width: Float, inset: Float): Float {
		val usable = (width - 2f * inset).coerceAtLeast(1f)
		return mapParameterTrackPosition((x - inset) / usable, valueRange.start, valueRange.endInclusive, repeatNow)
	}

	fun hitKey(x: Float, width: Float, inset: Float, radius: Float): Float? {
		var best: Float? = null
		var bestDist = radius
		for (mark in marksState) {
			val dist = abs(xOf(width, mark.value, inset) - x)
			if (dist <= bestDist) {
				bestDist = dist
				best = mark.value
			}
		}
		return best
	}

	val pointerModifier = modifier
		.height(28.dp)
		.onGloballyPositioned { trackCoords.value = it }
		.pointerHoverIcon(
			if (enabled) PointerIcon(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR))
			else PointerIcon.Default,
		)
		.onPointerEvent(PointerEventType.Move) { event ->
			if (!enabled) return@onPointerEvent
			if (event.changes.any { it.pressed }) {
				if (hoverKey != null) {
					hoverKey = null
					hoverKeyCb?.invoke(null, null, 0f)
				}
				return@onPointerEvent
			}
			val x = event.changes.firstOrNull()?.position?.x ?: return@onPointerEvent
			val inset = insetDp.toPx()
			val key = hitKey(x, size.width.toFloat(), inset, 10.dp.toPx())
			if (key != hoverKey) {
				hoverKey = key
				hoverKeyCb?.invoke(key, trackCoords.value, size.height * 0.62f)
			}
		}
		.onPointerEvent(PointerEventType.Exit) {
			hoverKey = null
			hoverKeyCb?.invoke(null, null, 0f)
		}
		.onPointerEvent(PointerEventType.Press) { event ->
			if (event.button == PointerButton.Tertiary) {
				middleClickCb?.invoke()
				event.changes.forEach { it.consume() }
				return@onPointerEvent
			}
			if (!enabled || event.button != PointerButton.Secondary) return@onPointerEvent
			val x = event.changes.firstOrNull()?.position?.x ?: return@onPointerEvent
			val inset = insetDp.toPx()
			val key = hitKey(x, size.width.toFloat(), inset, 10.dp.toPx()) ?: return@onPointerEvent
			changeValue(key)
			event.changes.forEach { it.consume() }
		}
		.pointerInput(valueRange, enabled) {
			if (!enabled) return@pointerInput
			val inset = insetDp.toPx()
			awaitEachGesture {
				val down = awaitPrimaryDownOrConsume() ?: return@awaitEachGesture
				try {
					onGestureStart()
					val clickedKey = hitKey(down.position.x, size.width.toFloat(), inset, 7.dp.toPx())
					changeValue(clickedKey ?: valueOf(down.position.x, size.width.toFloat(), inset))
					down.consume()
					drag(down.id) { change ->
						change.consume()
						changeValue(valueOf(change.position.x, size.width.toFloat(), inset))
					}
				} finally {
					onGestureEnd()
				}
			}
		}

	val markHighlighted = remember(marks, highlightedKeys) {
		BooleanArray(marks.size) { idx ->
			val mv = marks[idx].value
			highlightedKeys.any { abs(it - mv) < EPS_KEY }
		}
	}
	val preparedMarks = remember(marks, markHighlighted, hoverKey) {
		buildPreparedTrackAxisMarks(marks, markHighlighted, hoverKey)
	}
	val resources = remember { DirectTrackSkiaResources() }
	DisposableEffect(resources) {
		onDispose { resources.close() }
	}
	val palette = rememberParameterSkiaPalette(colors)
	val visualStamp = remember(
		marks, highlightedKeys, hoverKey, enabled, repeat, drawAlpha,
		valueRange, thumbShape, holeBgArgb, palette, isResizing,
	) { Any() }

	ParameterCompositedSurface1D(
		modifier = pointerModifier,
		holeGpu = holeGpu,
		holeViewId = holeViewId,
		holeLayer = holeLayer,
		holeEnabled = holeEnabled,
		drawAlpha = drawAlpha,
		visualStamp = visualStamp,
		slotVersion = slotVersion,
		valueNow = valueNow,
		fallbackValue = value,
	) { canvas, width, height, d, fs, fillBg, applyAlphaLayer, currentVal ->
		resources.drawTrack(
			canvas = canvas,
			width = width,
			height = height,
			density = d,
			fontScale = fs,
			valueStart = valueRange.start,
			valueEnd = valueRange.endInclusive,
			span = span,
			currentValue = currentVal,
			enabled = enabled,
			thumbShape = thumbShape,
			isRepeat = repeat,
			marks = marks,
			markValues = markValues,
			markHighlighted = markHighlighted,
			preparedMarks = preparedMarks,
			hoverKey = hoverKey,
			insetDpValue = insetDp.value,
			keyRadiusDpValue = keyRadiusDp.value,
			thumbRadiusDpValue = thumbRadiusDp.value,
			fillBg = fillBg,
			holeBgArgb = holeBgArgb,
			applyAlphaLayer = applyAlphaLayer,
			drawAlpha = drawAlpha,
			trackColorArgb = palette.trackColorArgb,
			keyStrokeArgb = palette.keyStrokeArgb,
			panelBgArgb = palette.panelBgArgb,
			keyFillArgb = palette.keyFillArgb,
			accentArgb = palette.accentArgb,
			accentHaloArgb = palette.accentHaloArgb,
			relatedKeyArgb = palette.relatedKeyArgb,
			relatedHaloArgb = palette.relatedHaloArgb,
			normalThumbArgb = palette.normalThumbArgb,
			repeatThumbArgb = palette.repeatThumbArgb,
			textMutedArgb = palette.textMutedArgb,
			disabledArgb = palette.disabledArgb,
			gpu = holeGpu,
			isResizing = isResizing,
		)
	}
}

internal data class ParameterSkiaPalette(
	val trackColorArgb: Int,
	val borderColorArgb: Int,
	val gridColorArgb: Int,
	val keyStrokeArgb: Int,
	val panelBgArgb: Int,
	val keyFillArgb: Int,
	val accentArgb: Int,
	val accentHaloArgb: Int,
	val relatedKeyArgb: Int,
	val relatedHaloArgb: Int,
	val normalThumbArgb: Int,
	val repeatThumbArgb: Int,
	val textMutedArgb: Int,
	val disabledArgb: Int,
)

@Composable
internal fun rememberParameterSkiaPalette(colors: ToolColors): ParameterSkiaPalette = remember(colors) {
	ParameterSkiaPalette(
		trackColorArgb = colors.textMuted.copy(alpha = 0.55f).toSkiaArgb(),
		borderColorArgb = colors.textMuted.copy(alpha = 0.50f).toSkiaArgb(),
		gridColorArgb = colors.textMuted.copy(alpha = 0.40f).toSkiaArgb(),
		keyStrokeArgb = parameterKeyStrokeArgb(colors),
		panelBgArgb = colors.panelBackground.toSkiaArgb(),
		keyFillArgb = parameterKeyFillArgb(colors),
		accentArgb = colors.accent.toSkiaArgb(),
		accentHaloArgb = colors.accent.copy(alpha = 0.22f).toSkiaArgb(),
		relatedKeyArgb = colors.paramRelatedKey.toSkiaArgb(),
		relatedHaloArgb = colors.paramRelatedKey.copy(alpha = 0.26f).toSkiaArgb(),
		normalThumbArgb = colors.paramThumb.toSkiaArgb(),
		repeatThumbArgb = colors.paramRepeatThumb.toSkiaArgb(),
		textMutedArgb = colors.textMuted.toSkiaArgb(),
		disabledArgb = colors.textDisabled.toSkiaArgb(),
	)
}

/** Awaits the first down event; if non-primary, swallows the gesture cleanly and returns null. */
@OptIn(ExperimentalComposeUiApi::class)
internal suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.awaitPrimaryDownOrConsume(): androidx.compose.ui.input.pointer.PointerInputChange? {
	val down = awaitFirstDown()
	if (currentEvent.button != null && currentEvent.button != PointerButton.Primary) {
		down.consume()
		do {
			val event = awaitPointerEvent()
			event.changes.forEach { it.consume() }
		} while (event.changes.any { it.pressed })
		return null
	}
	return down
}

@Composable
internal fun ParameterCompositedSurface1D(
	modifier: Modifier,
	holeGpu: WindowGpu?,
	holeViewId: String?,
	holeLayer: String?,
	holeEnabled: Boolean,
	drawAlpha: Float,
	visualStamp: Any,
	slotVersion: (() -> Long)?,
	valueNow: () -> Float,
	fallbackValue: () -> Float,
	paint: (
		canvas: org.jetbrains.skia.Canvas,
		width: Float,
		height: Float,
		d: Float,
		fs: Float,
		fillBg: Boolean,
		applyAlphaLayer: Boolean,
		currentVal: Float,
	) -> Unit,
) {
	if (holeGpu != null && holeViewId != null && holeGpu.composited.value) {
		val slotVersionNow by rememberUpdatedState(slotVersion)
		val dirtyState = remember {
			object {
				var lastSlotVersion = Long.MIN_VALUE
				var lastValueBits = Int.MIN_VALUE
				var lastVisual: Any? = null
			}
		}
		LaunchedEffect(holeGpu, visualStamp) {
			holeGpu.requestRedraw()
		}
		LiveCompositedHole(
			modifier = modifier,
			gpu = holeGpu,
			viewId = holeViewId,
			enabled = holeEnabled,
			layer = holeLayer,
			incrementalDirty = holeLayer != null,
			stale = if (holeLayer != null) {
				{
					val verGetter = slotVersionNow
					val valueChanged = if (verGetter != null) {
						verGetter() != dirtyState.lastSlotVersion
					} else {
						valueNow().toRawBits() != dirtyState.lastValueBits
					}
					valueChanged || visualStamp !== dirtyState.lastVisual
				}
			} else null,
			skipClipWhenUnclipped = true,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					paint(canvas.skiaCanvas, size.width, size.height, density, fontScale, false, true, valueNow())
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				val v = valueNow()
				dirtyState.lastSlotVersion = slotVersionNow?.invoke() ?: Long.MIN_VALUE
				dirtyState.lastValueBits = v.toRawBits()
				dirtyState.lastVisual = visualStamp
				paint(canvas, w, h, d, fs, true, true, v)
			},
		)
		return
	}
	Canvas(modifier = modifier.alpha(drawAlpha)) {
		drawIntoCanvas { canvas ->
			paint(canvas.skiaCanvas, size.width, size.height, density, fontScale, false, false, fallbackValue())
		}
	}
}

@Composable
internal fun ParameterCompositedSurface2D(
	modifier: Modifier,
	holeGpu: WindowGpu?,
	holeViewId: String?,
	holeLayer: String?,
	holeEnabled: Boolean,
	drawAlpha: Float,
	visualStamp: Any,
	xSlotVersion: (() -> Long)?,
	ySlotVersion: (() -> Long)?,
	xValueNow: () -> Float,
	yValueNow: () -> Float,
	fallbackX: () -> Float,
	fallbackY: () -> Float,
	paint: (
		canvas: org.jetbrains.skia.Canvas,
		width: Float,
		height: Float,
		d: Float,
		fs: Float,
		fillBg: Boolean,
		applyAlphaLayer: Boolean,
		curX: Float,
		curY: Float,
	) -> Unit,
) {
	if (holeGpu != null && holeViewId != null && holeGpu.composited.value) {
		val xSlotVerNow by rememberUpdatedState(xSlotVersion)
		val ySlotVerNow by rememberUpdatedState(ySlotVersion)
		val dirtyState = remember {
			object {
				var lastXVer = Long.MIN_VALUE
				var lastYVer = Long.MIN_VALUE
				var lastXBits = Int.MIN_VALUE
				var lastYBits = Int.MIN_VALUE
				var lastVisual: Any? = null
			}
		}
		LaunchedEffect(holeGpu, visualStamp) {
			holeGpu.requestRedraw()
		}
		LiveCompositedHole(
			modifier = modifier,
			gpu = holeGpu,
			viewId = holeViewId,
			enabled = holeEnabled,
			layer = holeLayer,
			incrementalDirty = holeLayer != null,
			stale = if (holeLayer != null) {
				{
					val xv = xSlotVerNow
					val yv = ySlotVerNow
					val changed = if (xv != null && yv != null) {
						xv() != dirtyState.lastXVer || yv() != dirtyState.lastYVer
					} else {
						xValueNow().toRawBits() != dirtyState.lastXBits || yValueNow().toRawBits() != dirtyState.lastYBits
					}
					changed || visualStamp !== dirtyState.lastVisual
				}
			} else null,
			skipClipWhenUnclipped = true,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					paint(canvas.skiaCanvas, size.width, size.height, density, fontScale, false, true, xValueNow(), yValueNow())
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				val cx = xValueNow()
				val cy = yValueNow()
				dirtyState.lastXVer = xSlotVerNow?.invoke() ?: Long.MIN_VALUE
				dirtyState.lastYVer = ySlotVerNow?.invoke() ?: Long.MIN_VALUE
				dirtyState.lastXBits = cx.toRawBits()
				dirtyState.lastYBits = cy.toRawBits()
				dirtyState.lastVisual = visualStamp
				paint(canvas, w, h, d, fs, true, true, cx, cy)
			},
		)
		return
	}
	Canvas(modifier = modifier.alpha(drawAlpha)) {
		drawIntoCanvas { canvas ->
			paint(canvas.skiaCanvas, size.width, size.height, density, fontScale, false, false, fallbackX(), fallbackY())
		}
	}
}

/**
 * Circular 360° dial control for a repeating parameter: 12 o'clock is the min/max seam, clockwise covers the range.
 * Left drag rotates continuously around the ring across the seam; hover + right-click snaps to a key; middle-click
 * selects bound object(s).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterRingTrack(
	value: () -> Float,
	onValueChange: (Float) -> Unit,
	valueRange: ClosedFloatingPointRange<Float>,
	keyMarks: List<SliderKeyMark>,
	highlightedKeys: List<Float> = emptyList(),
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	thumbShape: SliderKeyShape = SliderKeyShape.Circle,
	onMiddleClick: (() -> Unit)? = null,
	onHoverKey: ((key: Float?, trackCoords: LayoutCoordinates?, localY: Float) -> Unit)? = null,
	onGestureStart: () -> Unit = {},
	onGestureEnd: () -> Unit = {},
	holeGpu: WindowGpu? = null,
	holeViewId: String? = null,
	holeLayer: String? = null,
	holeEnabled: Boolean = false,
	holeBgArgb: Int = 0,
	drawAlpha: Float = 1f,
	slotVersion: (() -> Long)? = null,
	isResizing: Boolean = false,
) {
	val colors = LocalToolColors.current
	val changeValue by rememberUpdatedState(onValueChange)
	val hoverKeyCb by rememberUpdatedState(onHoverKey)
	val middleClickCb by rememberUpdatedState(onMiddleClick)
	val valueNow by rememberUpdatedState(value)
	val span = (valueRange.endInclusive - valueRange.start).takeIf { it > 1e-6f } ?: 1f
	val marks = remember(keyMarks, valueRange) {
		val filtered = keyMarks
			.filter { it.value >= valueRange.start - 1e-4f && it.value <= valueRange.endInclusive + 1e-4f }
			.sortedBy { it.value }
		val dedup = ArrayList<SliderKeyMark>(filtered.size)
		for (mark in filtered) {
			if (dedup.none { parameterRingKeysMatch(it.value, mark.value, span) }) {
				dedup.add(mark)
			}
		}
		dedup
	}
	val markValues = remember(marks) { FloatArray(marks.size) { marks[it].value } }
	val marksState by rememberUpdatedState(marks)
	var hoverKey by remember { mutableStateOf<Float?>(null) }
	val ringCoords = remember { LayoutCoordsBox() }
	val keyRadiusDp = ParamKeyRadius
	val thumbRadiusDp = ParamThumbRadius

	fun hitKey(pos: Offset, width: Float, height: Float, density: Float, radiusPx: Float): Pair<Float, Float>? {
		val geom = computeParameterRingGeometry(width, height, density)
		var best: Pair<Float, Float>? = null
		var bestDist = radiusPx
		for (mark in marksState) {
			val theta = parameterRingAngle(mark.value, valueRange.start, valueRange.endInclusive)
			val mx = geom.cx + (cos(theta) * geom.radius).toFloat()
			val my = geom.cy + (sin(theta) * geom.radius).toFloat()
			val dist = hypot(mx - pos.x, my - pos.y)
			if (dist <= bestDist) {
				bestDist = dist
				best = mark.value to my
			}
		}
		return best
	}

	fun valueAt(pos: Offset, width: Float, height: Float, density: Float): Float? {
		val geom = computeParameterRingGeometry(width, height, density)
		val dx = pos.x - geom.cx
		val dy = pos.y - geom.cy
		if (hypot(dx, dy) < 2f * density) return null
		return parameterRingValueFromOffset(dx, dy, valueRange.start, valueRange.endInclusive)
	}

	val pointerModifier = modifier
		.onGloballyPositioned { ringCoords.value = it }
		.pointerHoverIcon(
			if (enabled) PointerIcon(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR))
			else PointerIcon.Default,
		)
		.onPointerEvent(PointerEventType.Move) { event ->
			if (!enabled) return@onPointerEvent
			if (event.changes.any { it.pressed }) {
				if (hoverKey != null) {
					hoverKey = null
					hoverKeyCb?.invoke(null, null, 0f)
				}
				return@onPointerEvent
			}
			val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
			val hit = hitKey(pos, size.width.toFloat(), size.height.toFloat(), density, 10.dp.toPx())
			val key = hit?.first
			if (key != hoverKey) {
				hoverKey = key
				hoverKeyCb?.invoke(key, ringCoords.value, hit?.second ?: (size.height * 0.5f))
			}
		}
		.onPointerEvent(PointerEventType.Exit) {
			hoverKey = null
			hoverKeyCb?.invoke(null, null, 0f)
		}
		.onPointerEvent(PointerEventType.Press) { event ->
			if (event.button == PointerButton.Tertiary) {
				middleClickCb?.invoke()
				event.changes.forEach { it.consume() }
				return@onPointerEvent
			}
			if (!enabled || event.button != PointerButton.Secondary) return@onPointerEvent
			val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
			val hit = hitKey(pos, size.width.toFloat(), size.height.toFloat(), density, 10.dp.toPx()) ?: return@onPointerEvent
			changeValue(hit.first)
			event.changes.forEach { it.consume() }
		}
		.pointerInput(valueRange, enabled) {
			if (!enabled) return@pointerInput
			awaitEachGesture {
				val down = awaitPrimaryDownOrConsume() ?: return@awaitEachGesture
				try {
					onGestureStart()
					val clickedKey = hitKey(down.position, size.width.toFloat(), size.height.toFloat(), density, 7.dp.toPx())?.first
					(clickedKey ?: valueAt(down.position, size.width.toFloat(), size.height.toFloat(), density))?.let(changeValue)
					down.consume()
					drag(down.id) { change ->
						change.consume()
						valueAt(change.position, size.width.toFloat(), size.height.toFloat(), density)?.let(changeValue)
					}
				} finally {
					onGestureEnd()
				}
			}
		}

	val markHighlighted = remember(marks, highlightedKeys, span) {
		BooleanArray(marks.size) { idx ->
			val mv = marks[idx].value
			highlightedKeys.any { parameterRingKeysMatch(it, mv, span) }
		}
	}
	val preparedMarks = remember(marks, markHighlighted, hoverKey) {
		buildPreparedTrackAxisMarks(marks, markHighlighted, hoverKey)
	}
	val resources = remember { DirectRingSkiaResources() }
	DisposableEffect(resources) {
		onDispose { resources.close() }
	}
	val palette = rememberParameterSkiaPalette(colors)
	val visualStamp = remember(
		marks, highlightedKeys, hoverKey, enabled, drawAlpha,
		valueRange, thumbShape, holeBgArgb, palette, isResizing,
	) { Any() }

	ParameterCompositedSurface1D(
		modifier = pointerModifier,
		holeGpu = holeGpu,
		holeViewId = holeViewId,
		holeLayer = holeLayer,
		holeEnabled = holeEnabled,
		drawAlpha = drawAlpha,
		visualStamp = visualStamp,
		slotVersion = slotVersion,
		valueNow = valueNow,
		fallbackValue = value,
	) { canvas, width, height, d, fs, fillBg, applyAlphaLayer, currentVal ->
		resources.drawRing(
			canvas = canvas,
			width = width,
			height = height,
			density = d,
			fontScale = fs,
			valueStart = valueRange.start,
			valueEnd = valueRange.endInclusive,
			span = span,
			currentValue = currentVal,
			enabled = enabled,
			thumbShape = thumbShape,
			marks = marks,
			markValues = markValues,
			markHighlighted = markHighlighted,
			preparedMarks = preparedMarks,
			hoverKey = hoverKey,
			keyRadiusDpValue = keyRadiusDp.value,
			thumbRadiusDpValue = thumbRadiusDp.value,
			fillBg = fillBg,
			holeBgArgb = holeBgArgb,
			applyAlphaLayer = applyAlphaLayer,
			drawAlpha = drawAlpha,
			trackColorArgb = palette.trackColorArgb,
			keyStrokeArgb = palette.keyStrokeArgb,
			panelBgArgb = palette.panelBgArgb,
			keyFillArgb = palette.keyFillArgb,
			accentArgb = palette.accentArgb,
			accentHaloArgb = palette.accentHaloArgb,
			relatedKeyArgb = palette.relatedKeyArgb,
			relatedHaloArgb = palette.relatedHaloArgb,
			repeatThumbArgb = palette.repeatThumbArgb,
			textMutedArgb = palette.textMutedArgb,
			disabledArgb = palette.disabledArgb,
			gpu = holeGpu,
			isResizing = isResizing,
		)
	}
}

internal fun ParameterKeyMarks?.toSliderMarks(): List<SliderKeyMark> {
	if (this == null) return emptyList()
	return buildList {
		gridKeys.forEach { add(SliderKeyMark(it, SliderKeyShape.Circle)) }
		blendKeys.forEach { add(SliderKeyMark(it, SliderKeyShape.Square)) }
	}
}

internal fun parameterKeyFillArgb(colors: ToolColors): Int = androidx.compose.ui.graphics.lerp(
	colors.panelBackground,
	if (colors.isDark) colors.textPrimary else Color.White,
	if (colors.isDark) 0.34f else 0.90f,
).toSkiaArgb()

internal fun parameterKeyStrokeArgb(colors: ToolColors): Int = if (colors.isDark) {
	androidx.compose.ui.graphics.lerp(colors.textMuted, colors.textPrimary, 0.30f).toSkiaArgb()
} else {
	colors.textMuted.copy(alpha = 0.88f).toSkiaArgb()
}
