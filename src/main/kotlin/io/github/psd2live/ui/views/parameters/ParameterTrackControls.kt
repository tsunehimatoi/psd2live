/** 1D track, 360-degree ring dial, and composited Skia drawing helpers for parameter controls. */
package io.github.psd2live.ui.views

import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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

private data class TrackKeyHit(val value: Float, val localY: Float)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun rememberParameterTrackPointerModifier(
	baseModifier: Modifier,
	enabled: Boolean,
	valueRange: ClosedFloatingPointRange<Float>,
	coords: LayoutCoordsBox,
	hoverKey: Float?,
	onHoverKeyChange: (Float?) -> Unit,
	onHoverKey: ((key: Float?, trackCoords: LayoutCoordinates?, localY: Float) -> Unit)?,
	onMiddleClick: (() -> Unit)?,
	onValueChange: (Float) -> Unit,
	onGestureStart: () -> Unit,
	onGestureEnd: () -> Unit,
	hitKey: (pos: Offset, width: Float, height: Float, density: Float, radiusPx: Float) -> TrackKeyHit?,
	valueAt: (pos: Offset, width: Float, height: Float, density: Float) -> Float?,
	defaultHoverY: (height: Float) -> Float,
): Modifier {
	val changeValue by rememberUpdatedState(onValueChange)
	val hoverKeyCb by rememberUpdatedState(onHoverKey)
	val middleClickCb by rememberUpdatedState(onMiddleClick)
	val gestureStartCb by rememberUpdatedState(onGestureStart)
	val gestureEndCb by rememberUpdatedState(onGestureEnd)
	val hitKeyFn by rememberUpdatedState(hitKey)
	val valueAtFn by rememberUpdatedState(valueAt)
	val hoverKeyNow by rememberUpdatedState(hoverKey)
	val setHoverKey by rememberUpdatedState(onHoverKeyChange)
	val defaultHoverYFn by rememberUpdatedState(defaultHoverY)

	return baseModifier
		.onGloballyPositioned { coords.value = it }
		.pointerHoverIcon(
			if (enabled) PointerIcon(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR))
			else PointerIcon.Default,
		)
		.onPointerEvent(PointerEventType.Move) { event ->
			if (!enabled) return@onPointerEvent
			if (event.changes.any { it.pressed }) {
				if (hoverKeyNow != null) {
					setHoverKey(null)
					hoverKeyCb?.invoke(null, null, 0f)
				}
				return@onPointerEvent
			}
			val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
			val w = size.width.toFloat()
			val h = size.height.toFloat()
			val hit = hitKeyFn(pos, w, h, density, 10.dp.toPx())
			val key = hit?.value
			if (key != hoverKeyNow) {
				setHoverKey(key)
				hoverKeyCb?.invoke(key, coords.value, hit?.localY ?: defaultHoverYFn(h))
			}
		}
		.onPointerEvent(PointerEventType.Exit) {
			setHoverKey(null)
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
			val hit = hitKeyFn(pos, size.width.toFloat(), size.height.toFloat(), density, 10.dp.toPx())
				?: return@onPointerEvent
			changeValue(hit.value)
			event.changes.forEach { it.consume() }
		}
		.pointerInput(valueRange, enabled) {
			if (!enabled) return@pointerInput
			awaitEachGesture {
				val down = awaitPrimaryDownOrConsume() ?: return@awaitEachGesture
				try {
					gestureStartCb()
					val w = size.width.toFloat()
					val h = size.height.toFloat()
					val clickedKey = hitKeyFn(down.position, w, h, density, 7.dp.toPx())?.value
					(clickedKey ?: valueAtFn(down.position, w, h, density))?.let(changeValue)
					down.consume()
					drag(down.id) { change ->
						change.consume()
						valueAtFn(change.position, size.width.toFloat(), size.height.toFloat(), density)?.let(changeValue)
					}
				} finally {
					gestureEndCb()
				}
			}
		}
}

/**
 * Cubism Parameter palette track: thin line + key dots (green when bound to selection, hollow otherwise) +
 * semantic current-value thumb (red for normal, purple for repeat; crisp square for blend shapes).
 * Left drag = free scrub (wraps past endpoints when [repeat]). Hover a key then right-click = snap to that key.
 * Middle-click = select bound object(s).
 */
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

	val pointerModifier = rememberParameterTrackPointerModifier(
		baseModifier = modifier.height(28.dp),
		enabled = enabled,
		valueRange = valueRange,
		coords = trackCoords,
		hoverKey = hoverKey,
		onHoverKeyChange = { hoverKey = it },
		onHoverKey = onHoverKey,
		onMiddleClick = onMiddleClick,
		onValueChange = onValueChange,
		onGestureStart = onGestureStart,
		onGestureEnd = onGestureEnd,
		hitKey = { pos, width, height, density, radiusPx ->
			val inset = insetDp.value * density
			var best: Float? = null
			var bestDist = radiusPx
			for (mark in marksState) {
				val dist = abs(xOf(width, mark.value, inset) - pos.x)
				if (dist <= bestDist) {
					bestDist = dist
					best = mark.value
				}
			}
			best?.let { TrackKeyHit(it, height * 0.62f) }
		},
		valueAt = { pos, width, _, density ->
			val inset = insetDp.value * density
			val usable = (width - 2f * inset).coerceAtLeast(1f)
			mapParameterTrackPosition((pos.x - inset) / usable, valueRange.start, valueRange.endInclusive, repeatNow)
		},
		defaultHoverY = { height -> height * 0.62f },
	)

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
private fun ParameterCompositedSurface(
	modifier: Modifier,
	holeGpu: WindowGpu?,
	holeViewId: String?,
	holeLayer: String?,
	holeEnabled: Boolean,
	drawAlpha: Float,
	visualStamp: Any,
	isValueStale: () -> Boolean,
	onSkiaDraw: (
		canvas: org.jetbrains.skia.Canvas,
		width: Float,
		height: Float,
		d: Float,
		fs: Float,
	) -> Unit,
	onFallbackDraw: (
		canvas: org.jetbrains.skia.Canvas,
		width: Float,
		height: Float,
		d: Float,
		fs: Float,
		applyAlphaLayer: Boolean,
	) -> Unit,
) {
	if (holeGpu != null && holeViewId != null && holeGpu.composited.value) {
		val lastVisual = remember { object { var value: Any? = null } }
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
				{ isValueStale() || visualStamp !== lastVisual.value }
			} else null,
			skipClipWhenUnclipped = true,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					onFallbackDraw(canvas.skiaCanvas, size.width, size.height, density, fontScale, true)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				lastVisual.value = visualStamp
				onSkiaDraw(canvas, w, h, d, fs)
			},
		)
		return
	}
	Canvas(modifier = modifier.alpha(drawAlpha)) {
		drawIntoCanvas { canvas ->
			onFallbackDraw(canvas.skiaCanvas, size.width, size.height, density, fontScale, false)
		}
	}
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
	val slotVersionNow by rememberUpdatedState(slotVersion)
	val dirtyState = remember {
		object {
			var lastSlotVersion = Long.MIN_VALUE
			var lastValueBits = Int.MIN_VALUE
		}
	}
	ParameterCompositedSurface(
		modifier = modifier,
		holeGpu = holeGpu,
		holeViewId = holeViewId,
		holeLayer = holeLayer,
		holeEnabled = holeEnabled,
		drawAlpha = drawAlpha,
		visualStamp = visualStamp,
		isValueStale = {
			val verGetter = slotVersionNow
			if (verGetter != null) verGetter() != dirtyState.lastSlotVersion
			else valueNow().toRawBits() != dirtyState.lastValueBits
		},
		onSkiaDraw = { canvas, w, h, d, fs ->
			val v = valueNow()
			dirtyState.lastSlotVersion = slotVersionNow?.invoke() ?: Long.MIN_VALUE
			dirtyState.lastValueBits = v.toRawBits()
			paint(canvas, w, h, d, fs, true, true, v)
		},
		onFallbackDraw = { canvas, w, h, d, fs, applyAlphaLayer ->
			val v = if (applyAlphaLayer) valueNow() else fallbackValue()
			paint(canvas, w, h, d, fs, false, applyAlphaLayer, v)
		},
	)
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
	val xSlotVerNow by rememberUpdatedState(xSlotVersion)
	val ySlotVerNow by rememberUpdatedState(ySlotVersion)
	val dirtyState = remember {
		object {
			var lastXVer = Long.MIN_VALUE
			var lastYVer = Long.MIN_VALUE
			var lastXBits = Int.MIN_VALUE
			var lastYBits = Int.MIN_VALUE
		}
	}
	ParameterCompositedSurface(
		modifier = modifier,
		holeGpu = holeGpu,
		holeViewId = holeViewId,
		holeLayer = holeLayer,
		holeEnabled = holeEnabled,
		drawAlpha = drawAlpha,
		visualStamp = visualStamp,
		isValueStale = {
			val xv = xSlotVerNow
			val yv = ySlotVerNow
			if (xv != null && yv != null) {
				xv() != dirtyState.lastXVer || yv() != dirtyState.lastYVer
			} else {
				xValueNow().toRawBits() != dirtyState.lastXBits || yValueNow().toRawBits() != dirtyState.lastYBits
			}
		},
		onSkiaDraw = { canvas, w, h, d, fs ->
			val cx = xValueNow()
			val cy = yValueNow()
			dirtyState.lastXVer = xSlotVerNow?.invoke() ?: Long.MIN_VALUE
			dirtyState.lastYVer = ySlotVerNow?.invoke() ?: Long.MIN_VALUE
			dirtyState.lastXBits = cx.toRawBits()
			dirtyState.lastYBits = cy.toRawBits()
			paint(canvas, w, h, d, fs, true, true, cx, cy)
		},
		onFallbackDraw = { canvas, w, h, d, fs, applyAlphaLayer ->
			val cx = if (applyAlphaLayer) xValueNow() else fallbackX()
			val cy = if (applyAlphaLayer) yValueNow() else fallbackY()
			paint(canvas, w, h, d, fs, false, applyAlphaLayer, cx, cy)
		},
	)
}

/**
 * Circular 360° dial control for a repeating parameter: 12 o'clock is the min/max seam, clockwise covers the range.
 * Left drag rotates continuously around the ring across the seam; hover + right-click snaps to a key; middle-click
 * selects bound object(s).
 */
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

	val pointerModifier = rememberParameterTrackPointerModifier(
		baseModifier = modifier,
		enabled = enabled,
		valueRange = valueRange,
		coords = ringCoords,
		hoverKey = hoverKey,
		onHoverKeyChange = { hoverKey = it },
		onHoverKey = onHoverKey,
		onMiddleClick = onMiddleClick,
		onValueChange = onValueChange,
		onGestureStart = onGestureStart,
		onGestureEnd = onGestureEnd,
		hitKey = { pos, width, height, density, radiusPx ->
			val geom = computeParameterRingGeometry(width, height, density)
			var best: TrackKeyHit? = null
			var bestDist = radiusPx
			for (mark in marksState) {
				val theta = parameterRingAngle(mark.value, valueRange.start, valueRange.endInclusive)
				val mx = geom.cx + (cos(theta) * geom.radius).toFloat()
				val my = geom.cy + (sin(theta) * geom.radius).toFloat()
				val dist = hypot(mx - pos.x, my - pos.y)
				if (dist <= bestDist) {
					bestDist = dist
					best = TrackKeyHit(mark.value, my)
				}
			}
			best
		},
		valueAt = { pos, width, height, density ->
			val geom = computeParameterRingGeometry(width, height, density)
			val dx = pos.x - geom.cx
			val dy = pos.y - geom.cy
			if (hypot(dx, dy) < 2f * density) null
			else parameterRingValueFromOffset(dx, dy, valueRange.start, valueRange.endInclusive)
		},
		defaultHoverY = { height -> height * 0.5f },
	)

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
