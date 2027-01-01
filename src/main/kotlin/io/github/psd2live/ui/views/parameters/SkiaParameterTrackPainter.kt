/** Direct native Skia painter and shelf-atlas cache for linear parameter tracks. */
package io.github.psd2live.ui.views

import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.ui.components.SliderKeyMark
import io.github.psd2live.ui.components.SliderKeyShape
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.PaintStrokeCap as SkiaPaintStrokeCap
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.SamplingMode
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Direct native Skia painter resources for [ParameterTrack].
 *
 * Replaces per-row `rememberTextMeasurer()` + `SkiaStaticLayerCache` (`PictureRecorder` + `CanvasDrawScope`) so both
 * list scrolling and continuous panel/column width resizing allocate zero `Picture`s and zero `Paragraph`s on any GPU
 * or software backend.
 */
internal class DirectTrackSkiaResources : DirectParameterSkiaResources(PARAM_TRACK_ATLAS_NS) {
	private var placedStarts = FloatArray(8)
	private var placedEnds = FloatArray(8)
	private var bgW = 0
	private var bgH = 0
	private var bgFillBg = false
	private var bgDensityBits = 0
	private var bgFontScaleBits = 0
	private var bgStartBits = 0
	private var bgEndBits = 0
	private var bgMarksRef: List<SliderKeyMark>? = null
	private var bgMarkHiRef: BooleanArray? = null
	private var bgPreparedRef: Array<PreparedTrackAxisMark>? = null
	private var bgHoverBits = Int.MIN_VALUE
	private var bgInsetBits = 0
	private var bgKeyRBits = 0
	private var bgThumbRBits = 0
	private var bgHoleBgArgb = 0
	private var bgAlphaBits = 0
	private var bgTrackArgb = 0
	private var bgKeyStrokeArgb = 0
	private var bgPanelBgArgb = 0
	private var bgKeyFillArgb = 0
	private var bgAccentArgb = 0
	private var bgAccentHaloArgb = 0
	private var bgRelatedKeyArgb = 0
	private var bgRelatedHaloArgb = 0
	private var bgTextMutedArgb = 0

	private fun ensureSpanCapacity(required: Int) {
		if (placedStarts.size < required) {
			val nextSize = maxOf(required, placedStarts.size * 2)
			placedStarts = FloatArray(nextSize)
			placedEnds = FloatArray(nextSize)
		}
	}

	private fun drawStaticTrackBackdrop(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		valueStart: Float,
		span: Float,
		marks: List<SliderKeyMark>,
		markHighlighted: BooleanArray,
		preparedMarks: Array<PreparedTrackAxisMark>,
		hoverKey: Float?,
		insetDpValue: Float,
		keyRadiusDpValue: Float,
		thumbRadiusDpValue: Float,
		fillBg: Boolean,
		holeBgArgb: Int,
		needAlphaLayer: Boolean,
		drawAlpha: Float,
		trackColorArgb: Int,
		keyStrokeArgb: Int,
		panelBgArgb: Int,
		keyFillArgb: Int,
		accentArgb: Int,
		accentHaloArgb: Int,
		relatedKeyArgb: Int,
		relatedHaloArgb: Int,
		textMutedArgb: Int,
	) {
		drawParameterBackdropSurface(
			canvas = canvas,
			width = width,
			height = height,
			fillBg = fillBg,
			holeBgArgb = holeBgArgb,
			needAlphaLayer = needAlphaLayer,
			drawAlpha = drawAlpha,
			bgPaint = bgPaint,
			layerPaint = layerPaint,
		) {
			val inset = insetDpValue * density
			val keyR = keyRadiusDpValue * density
			val thumbR = thumbRadiusDpValue * density
			val cy = height - thumbR - density
			val usable = (width - 2f * inset).coerceAtLeast(1f)
			fun xOf(v: Float): Float = inset + ((v - valueStart) / span).coerceIn(0f, 1f) * usable

			strokePaint.color = trackColorArgb
			strokePaint.strokeWidth = 1.2f * density
			strokePaint.strokeCap = SkiaPaintStrokeCap.ROUND
			canvas.drawLine(inset, cy, width - inset, cy, strokePaint)

			strokePaint.strokeCap = SkiaPaintStrokeCap.BUTT
			strokePaint.strokeWidth = 1.15f * density
			for (drawHighlightedPass in 0..1) {
				val wantHighlighted = drawHighlightedPass == 1
				for (idx in marks.indices) {
					val highlighted = idx < markHighlighted.size && markHighlighted[idx]
					if (highlighted != wantHighlighted) continue
					val mark = marks[idx]
					val hovered = hoverKey != null && abs(hoverKey - mark.value) < 1e-4f
					drawParameterKeyMark(
						canvas = canvas,
						cx = xOf(mark.value),
						cy = cy,
						keyR = keyR,
						density = density,
						shape = mark.shape,
						highlighted = highlighted,
						hovered = hovered,
						fillPaint = fillPaint,
						strokePaint = strokePaint,
						panelBgArgb = panelBgArgb,
						keyFillArgb = keyFillArgb,
						keyStrokeArgb = keyStrokeArgb,
						accentHaloArgb = accentHaloArgb,
						relatedKeyArgb = relatedKeyArgb,
						relatedHaloArgb = relatedHaloArgb,
					)
				}
			}

			if (preparedMarks.isNotEmpty()) {
				val fontSizePx = 8f * density * fontScale
				val minLabelGap = density
				ensureSpanCapacity(preparedMarks.size)
				val starts = placedStarts
				val ends = placedEnds
				var placedCount = 0
				for (item in preparedMarks) {
					val hi = item.highlighted || item.hovered
					val label = SharedSkiaAxisLabels.get(item.text, fontSizePx, hi)
					val w = label.width
					val x = xOf(item.value) - w * 0.5f
					val end = x + w
					if (!item.hovered) {
						var collides = false
						for (p in 0 until placedCount) {
							if (x < ends[p] + minLabelGap && end + minLabelGap > starts[p]) {
								collides = true
								break
							}
						}
						if (collides) continue
					}
					fillPaint.color = when {
						item.highlighted -> relatedKeyArgb
						item.hovered -> accentArgb
						else -> textMutedArgb
					}
					label.draw(canvas, x, 0f, fillPaint)
					starts[placedCount] = x
					ends[placedCount] = end
					placedCount++
				}
			}
		}
	}

	private fun drawTrackThumb(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		valueStart: Float,
		valueEnd: Float,
		span: Float,
		currentValue: Float,
		enabled: Boolean,
		thumbShape: SliderKeyShape,
		isRepeat: Boolean,
		markValues: FloatArray,
		markHighlighted: BooleanArray,
		insetDpValue: Float,
		keyRadiusDpValue: Float,
		thumbRadiusDpValue: Float,
		keyFillArgb: Int,
		relatedKeyArgb: Int,
		normalThumbArgb: Int,
		repeatThumbArgb: Int,
		disabledArgb: Int,
		alphaFactor: Float,
	) {
		val inset = insetDpValue * density
		val keyR = keyRadiusDpValue * density
		val thumbR = thumbRadiusDpValue * density
		val cy = height - thumbR - density
		val usable = (width - 2f * inset).coerceAtLeast(1f)
		val v = currentValue.coerceIn(valueStart, valueEnd)
		val thumbX = inset + ((v - valueStart) / span).coerceIn(0f, 1f) * usable
		var onKey = false
		var onHighlightedKey = false
		for (i in markValues.indices) {
			if (abs(markValues[i] - v) < EPS_KEY) {
				onKey = true
				if (i < markHighlighted.size && markHighlighted[i]) {
					onHighlightedKey = true
				}
				break
			}
		}
		drawParameterThumb(
			canvas = canvas,
			cx = thumbX,
			cy = cy,
			keyR = keyR,
			density = density,
			thumbShape = thumbShape,
			enabled = enabled,
			onKey = onKey,
			onHighlightedKey = onHighlightedKey,
			isRepeat = isRepeat,
			fillPaint = fillPaint,
			whitePaint = whitePaint,
			keyFillArgb = keyFillArgb,
			relatedKeyArgb = relatedKeyArgb,
			normalThumbArgb = normalThumbArgb,
			repeatThumbArgb = repeatThumbArgb,
			disabledArgb = disabledArgb,
			alphaFactor = alphaFactor,
		)
	}

	fun drawTrack(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		valueStart: Float,
		valueEnd: Float,
		span: Float,
		currentValue: Float,
		enabled: Boolean,
		thumbShape: SliderKeyShape,
		isRepeat: Boolean = false,
		marks: List<SliderKeyMark>,
		markValues: FloatArray,
		markHighlighted: BooleanArray,
		preparedMarks: Array<PreparedTrackAxisMark>,
		hoverKey: Float?,
		insetDpValue: Float,
		keyRadiusDpValue: Float,
		thumbRadiusDpValue: Float,
		fillBg: Boolean,
		holeBgArgb: Int,
		applyAlphaLayer: Boolean,
		drawAlpha: Float,
		trackColorArgb: Int,
		keyStrokeArgb: Int,
		panelBgArgb: Int,
		keyFillArgb: Int = panelBgArgb,
		accentArgb: Int,
		accentHaloArgb: Int,
		relatedKeyArgb: Int = accentArgb,
		relatedHaloArgb: Int = accentHaloArgb,
		normalThumbArgb: Int = accentArgb,
		repeatThumbArgb: Int = accentArgb,
		textMutedArgb: Int,
		disabledArgb: Int,
		gpu: WindowGpu? = null,
		isResizing: Boolean = false,
	) {
		if (width <= 0f || height <= 0f) return
		val needAlphaLayer = applyAlphaLayer && drawAlpha < 0.99f
		val wPx = ceil(width).toInt().coerceAtLeast(1)
		val hPx = ceil(height).toInt().coerceAtLeast(1)
		val atlas = acquireAtlas(gpu, wPx, hPx, isResizing)
		val skia = gpu?.activeSkiaContext
		if (atlas != null && skia != null) {
			val dBits = density.toRawBits()
			val fsBits = fontScale.toRawBits()
			val sBits = valueStart.toRawBits()
			val eBits = valueEnd.toRawBits()
			val hBits = hoverKey?.toRawBits() ?: Int.MIN_VALUE
			val inBits = insetDpValue.toRawBits()
			val krBits = keyRadiusDpValue.toRawBits()
			val trBits = thumbRadiusDpValue.toRawBits()
			val aBits = if (needAlphaLayer) drawAlpha.toRawBits() else 1f.toRawBits()
			val validMeta =
				bgW == wPx &&
				bgH == hPx &&
				bgFillBg == fillBg &&
				bgDensityBits == dBits &&
				bgFontScaleBits == fsBits &&
				bgStartBits == sBits &&
				bgEndBits == eBits &&
				bgMarksRef === marks &&
				bgMarkHiRef === markHighlighted &&
				bgPreparedRef === preparedMarks &&
				bgHoverBits == hBits &&
				bgInsetBits == inBits &&
				bgKeyRBits == krBits &&
				bgThumbRBits == trBits &&
				bgHoleBgArgb == holeBgArgb &&
				bgAlphaBits == aBits &&
				bgTrackArgb == trackColorArgb &&
				bgKeyStrokeArgb == keyStrokeArgb &&
				bgPanelBgArgb == panelBgArgb &&
				bgKeyFillArgb == keyFillArgb &&
				bgAccentArgb == accentArgb &&
				bgAccentHaloArgb == accentHaloArgb &&
				bgRelatedKeyArgb == relatedKeyArgb &&
				bgRelatedHaloArgb == relatedHaloArgb &&
				bgTextMutedArgb == textMutedArgb
			if (!validMeta) {
				atlas.invalidate(atlasKey)
			}
			val slice = atlas.peek(atlasKey)
			if (slice != null) {
				canvas.drawImageRect(
					slice.image,
					slice.srcRect,
					SkiaRect.makeWH(wPx.toFloat(), hPx.toFloat()),
					SamplingMode.DEFAULT,
					null,
					true,
				)
				drawTrackThumb(
					canvas = canvas,
					width = width,
					height = height,
					density = density,
					valueStart = valueStart,
					valueEnd = valueEnd,
					span = span,
					currentValue = currentValue,
					enabled = enabled,
					thumbShape = thumbShape,
					isRepeat = isRepeat,
					markValues = markValues,
					markHighlighted = markHighlighted,
					insetDpValue = insetDpValue,
					keyRadiusDpValue = keyRadiusDpValue,
					thumbRadiusDpValue = thumbRadiusDpValue,
					keyFillArgb = keyFillArgb,
					relatedKeyArgb = relatedKeyArgb,
					normalThumbArgb = normalThumbArgb,
					repeatThumbArgb = repeatThumbArgb,
					disabledArgb = disabledArgb,
					alphaFactor = if (needAlphaLayer) drawAlpha else 1f,
				)
				return
			}
			// Batch misses onto the mutable page without taking per-widget makeImageSnapshot() COW clones;
			// WindowGpu flushes dirty shelf atlas pages once at the end of the render turn.
			val baked = atlas.ensureBaked(skia, atlasKey, wPx, hPx) { bgCanvas ->
				drawStaticTrackBackdrop(
					canvas = bgCanvas,
					width = width,
					height = height,
					density = density,
					fontScale = fontScale,
					valueStart = valueStart,
					span = span,
					marks = marks,
					markHighlighted = markHighlighted,
					preparedMarks = preparedMarks,
					hoverKey = hoverKey,
					insetDpValue = insetDpValue,
					keyRadiusDpValue = keyRadiusDpValue,
					thumbRadiusDpValue = thumbRadiusDpValue,
					fillBg = fillBg,
					holeBgArgb = holeBgArgb,
					needAlphaLayer = needAlphaLayer,
					drawAlpha = drawAlpha,
					trackColorArgb = trackColorArgb,
					keyStrokeArgb = keyStrokeArgb,
					panelBgArgb = panelBgArgb,
					keyFillArgb = keyFillArgb,
					accentArgb = accentArgb,
					accentHaloArgb = accentHaloArgb,
					relatedKeyArgb = relatedKeyArgb,
					relatedHaloArgb = relatedHaloArgb,
					textMutedArgb = textMutedArgb,
				)
			}
			if (baked) {
				bgW = wPx
				bgH = hPx
				bgFillBg = fillBg
				bgDensityBits = dBits
				bgFontScaleBits = fsBits
				bgStartBits = sBits
				bgEndBits = eBits
				bgMarksRef = marks
				bgMarkHiRef = markHighlighted
				bgPreparedRef = preparedMarks
				bgHoverBits = hBits
				bgInsetBits = inBits
				bgKeyRBits = krBits
				bgThumbRBits = trBits
				bgHoleBgArgb = holeBgArgb
				bgAlphaBits = aBits
				bgTrackArgb = trackColorArgb
				bgKeyStrokeArgb = keyStrokeArgb
				bgPanelBgArgb = panelBgArgb
				bgKeyFillArgb = keyFillArgb
				bgAccentArgb = accentArgb
				bgAccentHaloArgb = accentHaloArgb
				bgRelatedKeyArgb = relatedKeyArgb
				bgRelatedHaloArgb = relatedHaloArgb
				bgTextMutedArgb = textMutedArgb
			}
		}

		drawStaticTrackBackdrop(
			canvas = canvas,
			width = width,
			height = height,
			density = density,
			fontScale = fontScale,
			valueStart = valueStart,
			span = span,
			marks = marks,
			markHighlighted = markHighlighted,
			preparedMarks = preparedMarks,
			hoverKey = hoverKey,
			insetDpValue = insetDpValue,
			keyRadiusDpValue = keyRadiusDpValue,
			thumbRadiusDpValue = thumbRadiusDpValue,
			fillBg = fillBg,
			holeBgArgb = holeBgArgb,
			needAlphaLayer = needAlphaLayer,
			drawAlpha = drawAlpha,
			trackColorArgb = trackColorArgb,
			keyStrokeArgb = keyStrokeArgb,
			panelBgArgb = panelBgArgb,
			keyFillArgb = keyFillArgb,
			accentArgb = accentArgb,
			accentHaloArgb = accentHaloArgb,
			relatedKeyArgb = relatedKeyArgb,
			relatedHaloArgb = relatedHaloArgb,
			textMutedArgb = textMutedArgb,
		)
		drawTrackThumb(
			canvas = canvas,
			width = width,
			height = height,
			density = density,
			valueStart = valueStart,
			valueEnd = valueEnd,
			span = span,
			currentValue = currentValue,
			enabled = enabled,
			thumbShape = thumbShape,
			isRepeat = isRepeat,
			markValues = markValues,
			markHighlighted = markHighlighted,
			insetDpValue = insetDpValue,
			keyRadiusDpValue = keyRadiusDpValue,
			thumbRadiusDpValue = thumbRadiusDpValue,
			keyFillArgb = keyFillArgb,
			relatedKeyArgb = relatedKeyArgb,
			normalThumbArgb = normalThumbArgb,
			repeatThumbArgb = repeatThumbArgb,
			disabledArgb = disabledArgb,
			alphaFactor = if (needAlphaLayer) drawAlpha else 1f,
		)
	}
}
