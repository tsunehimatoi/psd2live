/** Direct native Skia painter, ring geometry helpers, and shelf-atlas cache for repeating circular parameter dials. */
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
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** Clockwise angle in radians from 12 o'clock (-PI/2) for [value] in [min, max]. */
internal fun parameterRingAngle(value: Float, min: Float, max: Float): Double {
	val span = (max - min).toDouble()
	if (!value.isFinite() || !span.isFinite() || span <= 1e-9) return -Math.PI / 2.0
	val raw = ((value - min).toDouble() / span) % 1.0
	val frac = if (raw < 0.0) raw + 1.0 else raw
	return -Math.PI / 2.0 + frac * (2.0 * Math.PI)
}

/** Maps a pointer offset ([dx], [dy]) from ring center to a parameter value in `[min, max)`, clockwise from 12 o'clock. */
internal fun parameterRingValueFromOffset(dx: Float, dy: Float, min: Float, max: Float): Float {
	val span = max - min
	if (!dx.isFinite() || !dy.isFinite() || !span.isFinite() || span <= 0f) return min
	val theta = atan2(dy.toDouble(), dx.toDouble())
	val raw = (theta + Math.PI / 2.0) / (2.0 * Math.PI)
	val mod = raw % 1.0
	val frac = if (mod < 0.0) mod + 1.0 else mod
	val result = (min + frac.toFloat() * span).coerceIn(min, max)
	return if (result == 0f) 0f else result
}

/** True when [a] and [b] coincide on a repeating ring of span [span] (including the min/max seam). */
internal fun parameterRingKeysMatch(a: Float, b: Float, span: Float): Boolean {
	val d = abs(a - b)
	return d < EPS_KEY || (span > EPS_KEY && abs(d - span) < EPS_KEY)
}

/** Layout geometry of a circular parameter ring inside a `[width] x [height]` box. */
internal data class ParameterRingGeometry(val cx: Float, val cy: Float, val radius: Float)

internal fun computeParameterRingGeometry(width: Float, height: Float, density: Float): ParameterRingGeometry {
	val margin = 15f * density
	val r = (minOf(width, height) * 0.5f - margin).coerceAtLeast(12f * density)
	return ParameterRingGeometry(width * 0.5f, height * 0.5f, r)
}

/**
 * Direct native Skia painter resources for [ParameterRingTrack]: renders a repeating parameter as a 360° circular dial
 * with 12 o'clock as the min/max seam, semantic key dots/squares around the circumference, and a live purple pointer/thumb.
 */
internal class DirectRingSkiaResources : DirectParameterSkiaResources(PARAM_RING_ATLAS_NS) {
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
	private var bgKeyRBits = 0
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

	private fun drawStaticRingBackdrop(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		valueStart: Float,
		valueEnd: Float,
		span: Float,
		marks: List<SliderKeyMark>,
		markHighlighted: BooleanArray,
		preparedMarks: Array<PreparedTrackAxisMark>,
		hoverKey: Float?,
		keyRadiusDpValue: Float,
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
			val geom = computeParameterRingGeometry(width, height, density)
			val cx = geom.cx
			val cy = geom.cy
			val ringR = geom.radius
			val keyR = keyRadiusDpValue * density

			// Subtle cardinal guides + center pivot dot
			strokePaint.color = mulArgbAlpha(trackColorArgb, 0.35f)
			strokePaint.strokeWidth = 0.85f * density
			strokePaint.strokeCap = SkiaPaintStrokeCap.ROUND
			val innerTick = (ringR - 3.5f * density).coerceAtLeast(2f * density)
			val outerSeam = ringR + 3.2f * density
			// 12 o'clock seam tick
			canvas.drawLine(cx, cy - outerSeam, cx, cy - innerTick, strokePaint)
			// Center dot
			fillPaint.color = mulArgbAlpha(trackColorArgb, 0.7f)
			canvas.drawCircle(cx, cy, 1.8f * density, fillPaint)

			// Main circular track
			strokePaint.color = trackColorArgb
			strokePaint.strokeWidth = 1.2f * density
			canvas.drawCircle(cx, cy, ringR, strokePaint)

			// Key marks around circumference (highlighted pass on top)
			strokePaint.strokeCap = SkiaPaintStrokeCap.BUTT
			strokePaint.strokeWidth = 1.15f * density
			for (drawHighlightedPass in 0..1) {
				val wantHighlighted = drawHighlightedPass == 1
				for (idx in marks.indices) {
					val highlighted = idx < markHighlighted.size && markHighlighted[idx]
					if (highlighted != wantHighlighted) continue
					val mark = marks[idx]
					val theta = parameterRingAngle(mark.value, valueStart, valueEnd)
					val mx = cx + (cos(theta) * ringR).toFloat()
					val my = cy + (sin(theta) * ringR).toFloat()
					val hovered = hoverKey != null && parameterRingKeysMatch(hoverKey, mark.value, span)
					drawParameterKeyMark(
						canvas = canvas,
						cx = mx,
						cy = my,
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

			// Radial key labels placed outside the ring with 2D bounding-box collision avoidance
			if (preparedMarks.isNotEmpty()) {
				val fontSizePx = 7.5f * density * fontScale
				val padGap = 2f * density
				val labelRadius = ringR + keyR + 6.5f * density
				val placed = ArrayList<SkiaRect>(preparedMarks.size)
				for (item in preparedMarks) {
					val hi = item.highlighted || item.hovered
					val label = SharedSkiaAxisLabels.get(item.text, fontSizePx, hi)
					val theta = parameterRingAngle(item.value, valueStart, valueEnd)
					val cosT = cos(theta).toFloat()
					val sinT = sin(theta).toFloat()
					val anchorX = cx + cosT * labelRadius
					val anchorY = cy + sinT * labelRadius
					// Push label outward horizontally on left/right sides so text doesn't cross the ring
					val lx = (anchorX - label.width * (0.5f - cosT * 0.35f)).coerceIn(density, (width - label.width - density).coerceAtLeast(density))
					val ly = (anchorY - label.height * 0.5f).coerceIn(0f, (height - label.height).coerceAtLeast(0f))
					val box = SkiaRect.makeXYWH(lx - padGap, ly - padGap * 0.5f, label.width + padGap * 2f, label.height + padGap)
					if (!item.hovered) {
						var collides = false
						for (i in placed.indices) {
							val p = placed[i]
							if (box.left < p.right && box.right > p.left && box.top < p.bottom && box.bottom > p.top) {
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
					label.draw(canvas, lx, ly, fillPaint)
					placed.add(box)
				}
			}
		}
	}

	private fun drawRingThumb(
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
		markValues: FloatArray,
		markHighlighted: BooleanArray,
		keyRadiusDpValue: Float,
		keyFillArgb: Int,
		relatedKeyArgb: Int,
		repeatThumbArgb: Int,
		disabledArgb: Int,
		alphaFactor: Float,
	) {
		val geom = computeParameterRingGeometry(width, height, density)
		val cx = geom.cx
		val cy = geom.cy
		val ringR = geom.radius
		val keyR = keyRadiusDpValue * density
		val v = currentValue.coerceIn(valueStart, valueEnd)
		val theta = parameterRingAngle(v, valueStart, valueEnd)
		val tx = cx + (cos(theta) * ringR).toFloat()
		val ty = cy + (sin(theta) * ringR).toFloat()

		var onKey = false
		var onHighlightedKey = false
		for (i in markValues.indices) {
			if (parameterRingKeysMatch(markValues[i], v, span)) {
				onKey = true
				if (i < markHighlighted.size && markHighlighted[i]) {
					onHighlightedKey = true
				}
				break
			}
		}

		val outerArgb = if (enabled) repeatThumbArgb else disabledArgb
		// Radial dial needle from center to current value on ring
		strokePaint.color = mulArgbAlpha(outerArgb, alphaFactor * 0.42f)
		strokePaint.strokeWidth = 1.2f * density
		strokePaint.strokeCap = SkiaPaintStrokeCap.ROUND
		canvas.drawLine(cx, cy, tx, ty, strokePaint)

		drawParameterThumb(
			canvas = canvas,
			cx = tx,
			cy = ty,
			keyR = keyR,
			density = density,
			thumbShape = thumbShape,
			enabled = enabled,
			onKey = onKey,
			onHighlightedKey = onHighlightedKey,
			isRepeat = true,
			fillPaint = fillPaint,
			whitePaint = whitePaint,
			keyFillArgb = keyFillArgb,
			relatedKeyArgb = relatedKeyArgb,
			normalThumbArgb = repeatThumbArgb,
			repeatThumbArgb = repeatThumbArgb,
			disabledArgb = disabledArgb,
			alphaFactor = alphaFactor,
		)
	}

	fun drawRing(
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
		marks: List<SliderKeyMark>,
		markValues: FloatArray,
		markHighlighted: BooleanArray,
		preparedMarks: Array<PreparedTrackAxisMark>,
		hoverKey: Float?,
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
			val krBits = keyRadiusDpValue.toRawBits()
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
				bgKeyRBits == krBits &&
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
				drawRingThumb(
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
					markValues = markValues,
					markHighlighted = markHighlighted,
					keyRadiusDpValue = keyRadiusDpValue,
					keyFillArgb = keyFillArgb,
					relatedKeyArgb = relatedKeyArgb,
					repeatThumbArgb = repeatThumbArgb,
					disabledArgb = disabledArgb,
					alphaFactor = if (needAlphaLayer) drawAlpha else 1f,
				)
				return
			}
			// Batch misses onto the mutable page without taking per-widget makeImageSnapshot() COW clones;
			// WindowGpu flushes dirty shelf atlas pages once at the end of the render turn.
			val baked = atlas.ensureBaked(skia, atlasKey, wPx, hPx) { bgCanvas ->
				drawStaticRingBackdrop(
					canvas = bgCanvas,
					width = width,
					height = height,
					density = density,
					fontScale = fontScale,
					valueStart = valueStart,
					valueEnd = valueEnd,
					span = span,
					marks = marks,
					markHighlighted = markHighlighted,
					preparedMarks = preparedMarks,
					hoverKey = hoverKey,
					keyRadiusDpValue = keyRadiusDpValue,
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
				bgKeyRBits = krBits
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

		drawStaticRingBackdrop(
			canvas = canvas,
			width = width,
			height = height,
			density = density,
			fontScale = fontScale,
			valueStart = valueStart,
			valueEnd = valueEnd,
			span = span,
			marks = marks,
			markHighlighted = markHighlighted,
			preparedMarks = preparedMarks,
			hoverKey = hoverKey,
			keyRadiusDpValue = keyRadiusDpValue,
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
		drawRingThumb(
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
			markValues = markValues,
			markHighlighted = markHighlighted,
			keyRadiusDpValue = keyRadiusDpValue,
			keyFillArgb = keyFillArgb,
			relatedKeyArgb = relatedKeyArgb,
			repeatThumbArgb = repeatThumbArgb,
			disabledArgb = disabledArgb,
			alphaFactor = if (needAlphaLayer) drawAlpha else 1f,
		)
	}
}
