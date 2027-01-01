/** Combined 2D parameter pad composable with key grid, right-click snapping, and Skia rendering. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import io.github.psd2live.ui.components.SliderKeyShape
import io.github.psd2live.ui.theme.LocalToolColors
import java.awt.Cursor
import kotlin.math.abs
import kotlin.math.hypot
import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.document.ParameterKind

/**
 * Cubism combined-parameter pad: dashed border, key grid, hollow key dots, live2d handle (blue with white core on-key).
 * Left drag free; hover key + right-click snaps to that intersection.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterPad2D(
	horizontal: Parameter,
	vertical: Parameter,
	/** Read where the pad draws and when a gesture needs them, like [ParameterTrack]'s value. */
	xValue: () -> Float,
	yValue: () -> Float,
	xLocked: Boolean,
	yLocked: Boolean,
	horizontalKeys: ParameterKeyMarks?,
    highlightedX: List<Float>,
    highlightedY: List<Float>,
	verticalKeys: ParameterKeyMarks?,
	modifier: Modifier,
	onChange: (Float, Float) -> Unit,
	onMiddleClick: (() -> Unit)? = null,
	onHoverKey: ((xKey: Float?, yKey: Float?, trackCoords: LayoutCoordinates?, localY: Float) -> Unit)? = null,
	onGestureStart: () -> Unit = {},
	onGestureEnd: () -> Unit = {},
    reverseY: Boolean = false,
	holeGpu: WindowGpu? = null,
	holeViewId: String? = null,
	holeLayer: String? = null,
	holeEnabled: Boolean = false,
	holeBgArgb: Int = 0,
	drawAlpha: Float = 1f,
	xSlotVersion: (() -> Long)? = null,
	ySlotVersion: (() -> Long)? = null,
	isResizing: Boolean = false,
) {
	val colors = LocalToolColors.current
    val reverseYNow by rememberUpdatedState(reverseY)
	val xKeyList = remember(horizontal, horizontalKeys, verticalKeys) {
		val rawX = horizontalKeys?.allKeys.orEmpty()
			.filter { it >= horizontal.min - 1e-4f && it <= horizontal.max + 1e-4f }
			.distinct().sorted()
		val hasY = verticalKeys?.allKeys.orEmpty().any { it >= vertical.min - 1e-4f && it <= vertical.max + 1e-4f }
		if (rawX.isEmpty() && hasY) listOf(horizontal.default.coerceIn(horizontal.min, horizontal.max)) else rawX
	}
	val yKeyList = remember(vertical, horizontalKeys, verticalKeys) {
		val rawY = verticalKeys?.allKeys.orEmpty()
			.filter { it >= vertical.min - 1e-4f && it <= vertical.max + 1e-4f }
			.distinct().sorted()
		val hasX = horizontalKeys?.allKeys.orEmpty().any { it >= horizontal.min - 1e-4f && it <= horizontal.max + 1e-4f }
		if (rawY.isEmpty() && hasX) listOf(vertical.default.coerceIn(vertical.min, vertical.max)) else rawY
	}
	val xKeyArray = remember(xKeyList) { xKeyList.toFloatArray() }
	val yKeyArray = remember(yKeyList) { yKeyList.toFloatArray() }
	val blendX = remember(horizontalKeys) { horizontalKeys?.blendKeys.orEmpty().toSet() }
	val blendY = remember(verticalKeys) { verticalKeys?.blendKeys.orEmpty().toSet() }

	val onChangeState by rememberUpdatedState(onChange)
	val hoverKeyCb by rememberUpdatedState(onHoverKey)
	val middleClickCb by rememberUpdatedState(onMiddleClick)
	val xLockedState by rememberUpdatedState(xLocked)
	val yLockedState by rememberUpdatedState(yLocked)
	val xRepeatNow by rememberUpdatedState(horizontal.repeat)
	val yRepeatNow by rememberUpdatedState(vertical.repeat)
	val xValueNow by rememberUpdatedState(xValue)
	val yValueNow by rememberUpdatedState(yValue)
	val xKeysState by rememberUpdatedState(xKeyList)
	val yKeysState by rememberUpdatedState(yKeyList)
	val hMin by rememberUpdatedState(horizontal.min)
	val hMax by rememberUpdatedState(horizontal.max)
	val vMin by rememberUpdatedState(vertical.min)
	val vMax by rememberUpdatedState(vertical.max)
	val padIsRepeat = horizontal.repeat || vertical.repeat
	val padThumbShape = if (horizontal.kind == ParameterKind.BLEND_SHAPE || vertical.kind == ParameterKind.BLEND_SHAPE) {
		SliderKeyShape.Square
	} else {
		SliderKeyShape.Circle
	}

	var hoverKey by remember { mutableStateOf<Pair<Float, Float>?>(null) }
	val padCoords = remember { LayoutCoordsBox() }

	// Same horizontal inset as ParameterTrack so the pad's x range lines up with the sliders above and below.
	val insetHorizontalDp = ParamTrackInsetHorizontal
	val insetVerticalDp = ParamPadInsetVertical
	val keyRadiusDp = ParamKeyRadius
	val thumbRadiusDp = ParamThumbRadius

	val padModifier = modifier
		.onGloballyPositioned { padCoords.value = it }
		.pointerHoverIcon(if (xLocked && yLocked) PointerIcon.Default
			else PointerIcon(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)))
		.onPointerEvent(PointerEventType.Move) { event ->
			if (event.changes.any { it.pressed }) {
				if (hoverKey != null) {
					hoverKey = null
					hoverKeyCb?.invoke(null, null, null, 0f)
				}
				return@onPointerEvent
			}
			val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
			val insetX = insetHorizontalDp.toPx()
			val insetY = insetVerticalDp.toPx()
			val w = (size.width - 2f * insetX).coerceAtLeast(1f)
			val h = (size.height - 2f * insetY).coerceAtLeast(1f)
			val spanX = (hMax - hMin).takeIf { it > 1e-4f } ?: 1f
			val spanY = (vMax - vMin).takeIf { it > 1e-4f } ?: 1f
			val hitR = 10.dp.toPx()
			var best: Pair<Float, Float>? = null
			var bestDist = hitR
			for (kx in xKeysState) for (ky in yKeysState) {
				val px = insetX + ((kx - hMin) / spanX).coerceIn(0f, 1f) * w
				val py = insetY + ((if(reverseYNow)ky-vMin else vMax-ky) / spanY).coerceIn(0f, 1f) * h
				val dist = hypot(px - pos.x, py - pos.y)
				if (dist <= bestDist) {
					bestDist = dist
					best = kx to ky
				}
			}
			if (best != hoverKey) {
				hoverKey = best
				if (best != null) {
					val py = insetY + ((if(reverseYNow)best.second-vMin else vMax-best.second) / spanY).coerceIn(0f, 1f) * h
					hoverKeyCb?.invoke(best.first, best.second, padCoords.value, py)
				} else {
					hoverKeyCb?.invoke(null, null, null, 0f)
				}
			}
		}
		.onPointerEvent(PointerEventType.Exit) {
			hoverKey = null
			hoverKeyCb?.invoke(null, null, null, 0f)
		}
		.onPointerEvent(PointerEventType.Press) { event ->
			if (event.button == PointerButton.Tertiary) {
				middleClickCb?.invoke()
				event.changes.forEach { it.consume() }
				return@onPointerEvent
			}
			if ((xLockedState && yLockedState) || event.button != PointerButton.Secondary) return@onPointerEvent
			val hit = hoverKey ?: return@onPointerEvent
			onChangeState(
				if (!xLockedState) hit.first else xValueNow(),
				if (!yLockedState) hit.second else yValueNow(),
			)
			event.changes.forEach { it.consume() }
		}
		.pointerInput(horizontal.id, vertical.id, xLocked && yLocked) {
			if (xLocked && yLocked) return@pointerInput
			val insetX = insetHorizontalDp.toPx()
			val insetY = insetVerticalDp.toPx()
			awaitEachGesture {
				val down = awaitPrimaryDownOrConsume() ?: return@awaitEachGesture
				fun freeAt(pos: Offset) {
					val w = (size.width - 2f * insetX).coerceAtLeast(1f)
					val h = (size.height - 2f * insetY).coerceAtLeast(1f)
					val rawNx = (pos.x - insetX) / w
					val rawNy = (pos.y - insetY) / h
					val mappedX = mapParameterTrackPosition(rawNx, hMin, hMax, xRepeatNow)
					val mappedY = if (reverseYNow) {
						mapParameterTrackPosition(rawNy, vMin, vMax, yRepeatNow)
					} else {
						mapParameterTrackPosition(1f - rawNy, vMin, vMax, yRepeatNow)
					}
					onChangeState(
						if (!xLockedState) mappedX else xValueNow(),
						if (!yLockedState) mappedY else yValueNow(),
					)
				}
				try {
					onGestureStart()
					freeAt(down.position)
					down.consume()
					drag(down.id) { change ->
						change.consume()
						freeAt(change.position)
					}
				} finally {
					onGestureEnd()
				}
			}
		}

	val xLabelTexts = remember(xKeyArray) { Array(xKeyArray.size) { formatAxisValue(xKeyArray[it]) } }
	val yLabelTexts = remember(yKeyArray) { Array(yKeyArray.size) { formatAxisValue(yKeyArray[it]) } }
	val xKeyBlendFlags = remember(xKeyArray, blendX) { BooleanArray(xKeyArray.size) { xKeyArray[it] in blendX } }
	val yKeyBlendFlags = remember(yKeyArray, blendY) { BooleanArray(yKeyArray.size) { yKeyArray[it] in blendY } }
	val xKeyMatches = remember(xKeyArray, highlightedX) {
		BooleanArray(xKeyArray.size) { idx ->
			val kx = xKeyArray[idx]
			highlightedX.any { abs(it - kx) < EPS_KEY }
		}
	}
	val yKeyMatches = remember(yKeyArray, highlightedY) {
		BooleanArray(yKeyArray.size) { idx ->
			val ky = yKeyArray[idx]
			highlightedY.any { abs(it - ky) < EPS_KEY }
		}
	}
	val neutralX = remember(xKeyList, horizontal.default) { xKeyList.minByOrNull { abs(it - horizontal.default) } }
	val neutralY = remember(yKeyList, vertical.default) { yKeyList.minByOrNull { abs(it - vertical.default) } }

	val resources = remember { DirectPadSkiaResources() }
	DisposableEffect(resources) {
		onDispose { resources.close() }
	}
	val palette = rememberParameterSkiaPalette(colors)
	val visualStamp = remember(
		xKeyList, yKeyList, highlightedX, highlightedY, hoverKey,
		xLocked, yLocked, padIsRepeat, padThumbShape, reverseY,
		drawAlpha, holeBgArgb, palette, isResizing,
	) { Any() }

	ParameterCompositedSurface2D(
		modifier = padModifier,
		holeGpu = holeGpu,
		holeViewId = holeViewId,
		holeLayer = holeLayer,
		holeEnabled = holeEnabled,
		drawAlpha = drawAlpha,
		visualStamp = visualStamp,
		xSlotVersion = xSlotVersion,
		ySlotVersion = ySlotVersion,
		xValueNow = xValueNow,
		yValueNow = yValueNow,
		fallbackX = xValue,
		fallbackY = yValue,
	) { canvas, width, height, d, fs, fillBg, applyAlphaLayer, curX, curY ->
		resources.drawPad(
			canvas = canvas,
			width = width,
			height = height,
			density = d,
			fontScale = fs,
			hMin = horizontal.min,
			hMax = horizontal.max,
			vMin = vertical.min,
			vMax = vertical.max,
			xVal = curX,
			yVal = curY,
			xLocked = xLocked,
			yLocked = yLocked,
			isRepeat = padIsRepeat,
			thumbShape = padThumbShape,
			reverseY = reverseY,
			xKeyArray = xKeyArray,
			yKeyArray = yKeyArray,
			xLabelTexts = xLabelTexts,
			yLabelTexts = yLabelTexts,
			xKeyBlendFlags = xKeyBlendFlags,
			yKeyBlendFlags = yKeyBlendFlags,
			xKeyMatches = xKeyMatches,
			yKeyMatches = yKeyMatches,
			hasHiX = highlightedX.isNotEmpty(),
			hasHiY = highlightedY.isNotEmpty(),
			neutralX = neutralX,
			neutralY = neutralY,
			hoveredPair = hoverKey,
			insetHorizontalDpValue = insetHorizontalDp.value,
			insetVerticalDpValue = insetVerticalDp.value,
			keyRadiusDpValue = keyRadiusDp.value,
			thumbRadiusDpValue = thumbRadiusDp.value,
			fillBg = fillBg,
			holeBgArgb = holeBgArgb,
			applyAlphaLayer = applyAlphaLayer,
			drawAlpha = drawAlpha,
			borderColorArgb = palette.borderColorArgb,
			gridColorArgb = palette.gridColorArgb,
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
