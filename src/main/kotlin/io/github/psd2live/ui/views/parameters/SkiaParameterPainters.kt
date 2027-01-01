/** Direct native Skia painters and shelf-atlas caches for parameter tracks, 2D pads, and rings. */
package io.github.psd2live.ui.views

import androidx.compose.ui.layout.LayoutCoordinates
import io.github.psd2live.render.SkiaShelfAtlas
import io.github.psd2live.render.SkiaShelfAtlasRegistry
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.ui.components.SliderKeyMark
import io.github.psd2live.ui.components.SliderKeyShape
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PaintStrokeCap as SkiaPaintStrokeCap
import org.jetbrains.skia.PathEffect as SkiaPathEffect
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.SamplingMode
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

private const val RESIZE_SETTLE_NS = 120_000_000L
private const val PARAM_TRACK_ATLAS_NS = "param_tracks"
private const val PARAM_PAD_ATLAS_NS = "param_pads"
private const val PARAM_RING_ATLAS_NS = "param_rings"

private fun mulArgbAlpha(argb: Int, factor: Float): Int {
	if (factor >= 0.99f) return argb
	val a = (((argb ushr 24) and 0xFF) * factor + 0.5f).toInt().coerceIn(0, 255)
	return (a shl 24) or (argb and 0x00FFFFFF)
}

/** Crisp small corner radius for blend-shape squares so they read distinctly from circular keyform dots. */
private fun blendKeyCornerRadius(halfSize: Float, density: Float): Float =
	(halfSize * 0.14f).coerceAtMost(0.75f * density)

private fun blendThumbCornerRadius(halfSize: Float, density: Float): Float =
	(halfSize * 0.14f).coerceAtMost(1.0f * density)

/**
 * Non-snapshot mutable holder for imperative [LayoutCoordinates] reads (context menus, drag press hit-testing).
 * Avoids mutating Compose `SnapshotState` inside `onGloballyPositioned` during `LazyColumn` scrolling, which would
 * otherwise trigger a second `doMeasureAndLayout()` pass inside `BaseComposeScene.render`.
 */
internal class LayoutCoordsBox(var value: LayoutCoordinates? = null)

/** Lightweight pre-sorted axis tick descriptor without `TextMeasurer` or `Paragraph` allocations. */
internal class PreparedTrackAxisMark(
	val value: Float,
	val text: String,
	val hovered: Boolean,
	val highlighted: Boolean,
	val priority: Int,
) {
	companion object {
		fun build(marks: List<SliderKeyMark>, markHighlighted: BooleanArray, hoverKey: Float?): Array<PreparedTrackAxisMark> =
			buildPreparedTrackAxisMarks(marks, markHighlighted, hoverKey)
	}
}

internal fun buildPreparedTrackAxisMarks(
	marks: List<SliderKeyMark>,
	markHighlighted: BooleanArray,
	hoverKey: Float?,
): Array<PreparedTrackAxisMark> {
	if (marks.isEmpty()) return emptyArray()
	return marks.mapIndexed { idx, mark ->
		val hovered = hoverKey != null && abs(hoverKey - mark.value) < 1e-4f
		val highlighted = idx < markHighlighted.size && markHighlighted[idx]
		val priority = when {
			hovered -> 2
			highlighted -> 1
			else -> 0
		}
		PreparedTrackAxisMark(mark.value, formatAxisValue(mark.value), hovered, highlighted, priority)
	}.sortedWith(compareByDescending<PreparedTrackAxisMark> { it.priority }.thenBy { it.value }).toTypedArray()
}

/**
 * Direct native Skia painter resources for [ParameterTrack].
 *
 * Replaces per-row `rememberTextMeasurer()` + `SkiaStaticLayerCache` (`PictureRecorder` + `CanvasDrawScope`) so both
 * list scrolling and continuous panel/column width resizing allocate zero `Picture`s and zero `Paragraph`s on any GPU
 * or software backend.
 */
internal class DirectTrackSkiaResources : AutoCloseable {
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
	val strokePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
	val whitePaint = SkiaPaint().apply {
		isAntiAlias = true
		color = 0xFFFFFFFF.toInt()
	}
	val layerPaint = SkiaPaint()
	private var placedStarts = FloatArray(8)
	private var placedEnds = FloatArray(8)
	private val atlasKey = Any()
	private var boundAtlas: SkiaShelfAtlas? = null
	private var lastObservedW = 0
	private var lastObservedH = 0
	private var lastSizeChangeNs = 0L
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

	private fun invalidateAtlasEntry() {
		boundAtlas?.invalidate(atlasKey)
	}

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
		if (fillBg) {
			bgPaint.color = holeBgArgb
			canvas.drawRect(SkiaRect.makeWH(width, height), bgPaint)
		}
		if (needAlphaLayer) {
			layerPaint.alpha = (drawAlpha * 255f + 0.5f).toInt().coerceIn(0, 255)
			canvas.saveLayer(0f, 0f, width, height, layerPaint)
		}
		try {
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
					val mx = xOf(mark.value)
					val hovered = hoverKey != null && abs(hoverKey - mark.value) < 1e-4f
					val r = if (hovered) keyR * 1.35f else keyR

					if (hovered) {
						fillPaint.color = if (highlighted) relatedHaloArgb else accentHaloArgb
						canvas.drawCircle(mx, cy, r * 1.8f, fillPaint)
					}
					when (mark.shape) {
						SliderKeyShape.Circle -> {
							if (highlighted) {
								fillPaint.color = panelBgArgb
								canvas.drawCircle(mx, cy, r + density, fillPaint)
								fillPaint.color = relatedKeyArgb
								canvas.drawCircle(mx, cy, r, fillPaint)
							} else {
								fillPaint.color = keyFillArgb
								canvas.drawCircle(mx, cy, r, fillPaint)
								strokePaint.color = keyStrokeArgb
								canvas.drawCircle(mx, cy, r, strokePaint)
							}
						}
						SliderKeyShape.Square -> {
							val cr = blendKeyCornerRadius(r, density)
							val rr = SkiaRRect.makeXYWH(mx - r, cy - r, r * 2f, r * 2f, cr)
							if (highlighted) {
								val outer = r + density
								fillPaint.color = panelBgArgb
								canvas.drawRRect(SkiaRRect.makeXYWH(mx - outer, cy - outer, outer * 2f, outer * 2f, cr), fillPaint)
								fillPaint.color = relatedKeyArgb
								canvas.drawRRect(rr, fillPaint)
							} else {
								fillPaint.color = keyFillArgb
								canvas.drawRRect(rr, fillPaint)
								strokePaint.color = keyStrokeArgb
								canvas.drawRRect(rr, strokePaint)
							}
						}
					}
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
		} finally {
			if (needAlphaLayer) canvas.restore()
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
		val outerArgb = when {
			!enabled -> disabledArgb
			isRepeat -> repeatThumbArgb
			else -> normalThumbArgb
		}
		val outerR = if (enabled && onKey) keyR + 1.95f * density else (keyR + 1.35f * density)
		fillPaint.color = mulArgbAlpha(outerArgb, alphaFactor)
		val innerColor = if (onHighlightedKey) {
			mulArgbAlpha(relatedKeyArgb, alphaFactor)
		} else {
			mulArgbAlpha(keyFillArgb, alphaFactor)
		}
		when (thumbShape) {
			SliderKeyShape.Circle -> {
				canvas.drawCircle(thumbX, cy, outerR, fillPaint)
				if (enabled && onKey) {
					whitePaint.color = innerColor
					canvas.drawCircle(thumbX, cy, keyR, whitePaint)
				}
			}
			SliderKeyShape.Square -> {
				val cr = blendThumbCornerRadius(outerR, density)
				canvas.drawRRect(SkiaRRect.makeXYWH(thumbX - outerR, cy - outerR, outerR * 2f, outerR * 2f, cr), fillPaint)
				if (enabled && onKey) {
					val icr = blendKeyCornerRadius(keyR, density)
					whitePaint.color = innerColor
					canvas.drawRRect(SkiaRRect.makeXYWH(thumbX - keyR, cy - keyR, keyR * 2f, keyR * 2f, icr), whitePaint)
				}
			}
		}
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
		val nowNs = System.nanoTime()
		if (lastObservedW != 0 && (wPx != lastObservedW || hPx != lastObservedH)) {
			lastSizeChangeNs = nowNs
		}
		lastObservedW = wPx
		lastObservedH = hPx
		val activeResize = isResizing || (lastSizeChangeNs != 0L && (nowNs - lastSizeChangeNs) < RESIZE_SETTLE_NS)
		val skia = gpu?.activeSkiaContext
		if (skia != null && !activeResize) {
			val atlas = SkiaShelfAtlasRegistry.forWindow(gpu, PARAM_TRACK_ATLAS_NS)
			atlas.beginFrame(skia, gpu.renderTurnCount.get())
			if (boundAtlas !== atlas) {
				boundAtlas?.invalidate(atlasKey)
				boundAtlas = atlas
			}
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

	override fun close() {
		invalidateAtlasEntry()
		boundAtlas = null
		bgPaint.close()
		fillPaint.close()
		strokePaint.close()
		whitePaint.close()
		layerPaint.close()
	}
}

/**
 * Direct native Skia painter resources for [ParameterPad2D], reusing a density-cached dash [SkiaPathEffect] and
 * shared ASCII [SharedSkiaAxisLabels] `TextBlob`s with zero `PictureRecorder` rebuilds during width/height resizing.
 */
internal class DirectPadSkiaResources : AutoCloseable {
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
	val strokePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
	val dashPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
	val whitePaint = SkiaPaint().apply {
		isAntiAlias = true
		color = 0xFFFFFFFF.toInt()
	}
	val layerPaint = SkiaPaint()
	private var dashEffect: SkiaPathEffect? = null
	private var dashDensity = -1f
	private val atlasKey = Any()
	private var boundAtlas: SkiaShelfAtlas? = null
	private var lastObservedW = 0
	private var lastObservedH = 0
	private var lastSizeChangeNs = 0L
	private var bgW = 0
	private var bgH = 0
	private var bgFillBg = false
	private var bgDensityBits = 0
	private var bgFontScaleBits = 0
	private var bgHMinBits = 0
	private var bgHMaxBits = 0
	private var bgVMinBits = 0
	private var bgVMaxBits = 0
	private var bgReverseY = false
	private var bgXKeysRef: FloatArray? = null
	private var bgYKeysRef: FloatArray? = null
	private var bgXLabelsRef: Array<String>? = null
	private var bgYLabelsRef: Array<String>? = null
	private var bgXBlendRef: BooleanArray? = null
	private var bgYBlendRef: BooleanArray? = null
	private var bgXMatchRef: BooleanArray? = null
	private var bgYMatchRef: BooleanArray? = null
	private var bgHasHiX = false
	private var bgHasHiY = false
	private var bgNeutralXBits = Int.MIN_VALUE
	private var bgNeutralYBits = Int.MIN_VALUE
	private var bgHoveredPair: Pair<Float, Float>? = null
	private var bgInsetHBits = 0
	private var bgInsetVBits = 0
	private var bgKeyRBits = 0
	private var bgHoleBgArgb = 0
	private var bgAlphaBits = 0
	private var bgBorderArgb = 0
	private var bgGridArgb = 0
	private var bgKeyStrokeArgb = 0
	private var bgPanelBgArgb = 0
	private var bgKeyFillArgb = 0
	private var bgAccentArgb = 0
	private var bgAccentHaloArgb = 0
	private var bgRelatedKeyArgb = 0
	private var bgRelatedHaloArgb = 0
	private var bgTextMutedArgb = 0

	private fun invalidateAtlasEntry() {
		boundAtlas?.invalidate(atlasKey)
	}

	private fun prepareDashPaint(density: Float): SkiaPaint {
		if (dashEffect == null || abs(density - dashDensity) > 0.01f) {
			dashPaint.pathEffect = null
			dashEffect?.close()
			val created = SkiaPathEffect.makeDash(floatArrayOf(4f * density, 2f * density), 0f)
			dashEffect = created
			dashPaint.pathEffect = created
			dashDensity = density
		}
		dashPaint.strokeWidth = density
		return dashPaint
	}

	private fun drawStaticPadBackdrop(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		hMin: Float,
		hMax: Float,
		vMin: Float,
		vMax: Float,
		reverseY: Boolean,
		xKeyArray: FloatArray,
		yKeyArray: FloatArray,
		xLabelTexts: Array<String>,
		yLabelTexts: Array<String>,
		xKeyBlendFlags: BooleanArray,
		yKeyBlendFlags: BooleanArray,
		xKeyMatches: BooleanArray,
		yKeyMatches: BooleanArray,
		hasHiX: Boolean,
		hasHiY: Boolean,
		neutralX: Float?,
		neutralY: Float?,
		hoveredPair: Pair<Float, Float>?,
		insetHorizontalDpValue: Float,
		insetVerticalDpValue: Float,
		keyRadiusDpValue: Float,
		fillBg: Boolean,
		holeBgArgb: Int,
		needAlphaLayer: Boolean,
		drawAlpha: Float,
		borderColorArgb: Int,
		gridColorArgb: Int,
		keyStrokeArgb: Int,
		panelBgArgb: Int,
		keyFillArgb: Int,
		accentArgb: Int,
		accentHaloArgb: Int,
		relatedKeyArgb: Int,
		relatedHaloArgb: Int,
		textMutedArgb: Int,
	) {
		if (fillBg) {
			bgPaint.color = holeBgArgb
			canvas.drawRect(SkiaRect.makeWH(width, height), bgPaint)
		}
		if (needAlphaLayer) {
			layerPaint.alpha = (drawAlpha * 255f + 0.5f).toInt().coerceIn(0, 255)
			canvas.saveLayer(0f, 0f, width, height, layerPaint)
		}
		try {
			val insetX = insetHorizontalDpValue * density
			val insetY = insetVerticalDpValue * density
			val padW = (width - 2f * insetX).coerceAtLeast(1f)
			val padH = (height - 2f * insetY).coerceAtLeast(1f)
			val spanX = (hMax - hMin).takeIf { it > 1e-4f } ?: 1f
			val spanY = (vMax - vMin).takeIf { it > 1e-4f } ?: 1f
			val keyR = keyRadiusDpValue * density

			fun xPx(v: Float) = insetX + ((v - hMin) / spanX).coerceIn(0f, 1f) * padW
			fun yPx(v: Float) = insetY + ((if (reverseY) v - vMin else vMax - v) / spanY).coerceIn(0f, 1f) * padH

			val dp = prepareDashPaint(density)
			dp.color = borderColorArgb
			canvas.drawRect(SkiaRect.makeXYWH(insetX, insetY, padW, padH), dp)

			dp.color = gridColorArgb
			for (i in xKeyArray.indices) {
				val x = xPx(xKeyArray[i])
				if (abs(x - insetX) > 2.5f && abs(x - (insetX + padW)) > 2.5f) {
					canvas.drawLine(x, insetY, x, insetY + padH, dp)
				}
			}
			for (j in yKeyArray.indices) {
				val y = yPx(yKeyArray[j])
				if (abs(y - insetY) > 2.5f && abs(y - (insetY + padH)) > 2.5f) {
					canvas.drawLine(insetX, y, insetX + padW, y, dp)
				}
			}

			val fontSizePx = 8f * density * fontScale
			val topY = density
			for (i in xKeyArray.indices) {
				val kx = xKeyArray[i]
				val hoveredX = hoveredPair != null && abs(hoveredPair.first - kx) < 1e-4f
				val hi = xKeyMatches[i] || hoveredX
				val label = SharedSkiaAxisLabels.get(xLabelTexts[i], fontSizePx, hi)
				fillPaint.color = when {
					xKeyMatches[i] -> relatedKeyArgb
					hoveredX -> accentArgb
					else -> textMutedArgb
				}
				label.draw(canvas, xPx(kx) - label.width * 0.5f, topY, fillPaint)
			}
			val leftX = insetX + keyR + 2f * density
			for (j in yKeyArray.indices) {
				val ky = yKeyArray[j]
				val hoveredY = hoveredPair != null && abs(hoveredPair.second - ky) < 1e-4f
				val hi = yKeyMatches[j] || hoveredY
				val label = SharedSkiaAxisLabels.get(yLabelTexts[j], fontSizePx, hi)
				fillPaint.color = when {
					yKeyMatches[j] -> relatedKeyArgb
					hoveredY -> accentArgb
					else -> textMutedArgb
				}
				label.draw(canvas, leftX, yPx(ky) - label.height * 0.5f, fillPaint)
			}

			strokePaint.color = keyStrokeArgb
			strokePaint.strokeWidth = 1.15f * density
			for (i in xKeyArray.indices) {
				val kx = xKeyArray[i]
				val isBlendX = xKeyBlendFlags[i]
				val matchX = xKeyMatches[i]
				val px = xPx(kx)
				for (j in yKeyArray.indices) {
					val ky = yKeyArray[j]
					val matchY = yKeyMatches[j]
					val highlighted = when {
						hasHiX && hasHiY -> matchX && matchY
						hasHiX -> matchX && neutralY != null && abs(ky - neutralY) < EPS_KEY
						hasHiY -> neutralX != null && abs(kx - neutralX) < EPS_KEY && matchY
						else -> false
					}
					val py = yPx(ky)
					val isBlend = isBlendX || yKeyBlendFlags[j]
					val hovered = hoveredPair != null && abs(hoveredPair.first - kx) < 1e-4f && abs(hoveredPair.second - ky) < 1e-4f
					val r = if (hovered) keyR * 1.35f else keyR

					if (hovered) {
						fillPaint.color = if (highlighted) relatedHaloArgb else accentHaloArgb
						canvas.drawCircle(px, py, r * 1.8f, fillPaint)
					}
					if (isBlend) {
						val cr = blendKeyCornerRadius(r, density)
						val rr = SkiaRRect.makeXYWH(px - r, py - r, r * 2f, r * 2f, cr)
						if (highlighted) {
							val outer = r + density
							fillPaint.color = panelBgArgb
							canvas.drawRRect(SkiaRRect.makeXYWH(px - outer, py - outer, outer * 2f, outer * 2f, cr), fillPaint)
							fillPaint.color = relatedKeyArgb
							canvas.drawRRect(rr, fillPaint)
						} else {
							fillPaint.color = keyFillArgb
							canvas.drawRRect(rr, fillPaint)
							strokePaint.color = keyStrokeArgb
							canvas.drawRRect(rr, strokePaint)
						}
					} else {
						if (highlighted) {
							fillPaint.color = panelBgArgb
							canvas.drawCircle(px, py, r + density, fillPaint)
							fillPaint.color = relatedKeyArgb
							canvas.drawCircle(px, py, r, fillPaint)
						} else {
							fillPaint.color = keyFillArgb
							canvas.drawCircle(px, py, r, fillPaint)
							strokePaint.color = keyStrokeArgb
							canvas.drawCircle(px, py, r, strokePaint)
						}
					}
				}
			}
		} finally {
			if (needAlphaLayer) canvas.restore()
		}
	}

	private fun drawPadThumb(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		hMin: Float,
		hMax: Float,
		vMin: Float,
		vMax: Float,
		xVal: Float,
		yVal: Float,
		xLocked: Boolean,
		yLocked: Boolean,
		isRepeat: Boolean,
		thumbShape: SliderKeyShape,
		reverseY: Boolean,
		xKeyArray: FloatArray,
		yKeyArray: FloatArray,
		xKeyMatches: BooleanArray,
		yKeyMatches: BooleanArray,
		hasHiX: Boolean,
		hasHiY: Boolean,
		neutralX: Float?,
		neutralY: Float?,
		insetHorizontalDpValue: Float,
		insetVerticalDpValue: Float,
		keyRadiusDpValue: Float,
		keyFillArgb: Int,
		relatedKeyArgb: Int,
		normalThumbArgb: Int,
		repeatThumbArgb: Int,
		disabledArgb: Int,
		alphaFactor: Float,
	) {
		val insetX = insetHorizontalDpValue * density
		val insetY = insetVerticalDpValue * density
		val padW = (width - 2f * insetX).coerceAtLeast(1f)
		val padH = (height - 2f * insetY).coerceAtLeast(1f)
		val spanX = (hMax - hMin).takeIf { it > 1e-4f } ?: 1f
		val spanY = (vMax - vMin).takeIf { it > 1e-4f } ?: 1f
		val keyR = keyRadiusDpValue * density
		val hx = insetX + ((xVal - hMin) / spanX).coerceIn(0f, 1f) * padW
		val hy = insetY + ((if (reverseY) yVal - vMin else vMax - yVal) / spanY).coerceIn(0f, 1f) * padH
		var keyXIndex = -1
		for (i in xKeyArray.indices) {
			if (abs(xKeyArray[i] - xVal) < EPS_KEY) {
				keyXIndex = i
				break
			}
		}
		var keyYIndex = -1
		if (keyXIndex >= 0) {
			for (j in yKeyArray.indices) {
				if (abs(yKeyArray[j] - yVal) < EPS_KEY) {
					keyYIndex = j
					break
				}
			}
		}
		val onKey = keyXIndex >= 0 && keyYIndex >= 0
		val onHighlightedKey = if (onKey) {
			val matchX = keyXIndex < xKeyMatches.size && xKeyMatches[keyXIndex]
			val matchY = keyYIndex < yKeyMatches.size && yKeyMatches[keyYIndex]
			when {
				hasHiX && hasHiY -> matchX && matchY
				hasHiX -> matchX && neutralY != null && abs(yKeyArray[keyYIndex] - neutralY) < EPS_KEY
				hasHiY -> neutralX != null && abs(xKeyArray[keyXIndex] - neutralX) < EPS_KEY && matchY
				else -> false
			}
		} else false
		val enabled = !(xLocked && yLocked)
		val outerArgb = when {
			!enabled -> disabledArgb
			isRepeat -> repeatThumbArgb
			else -> normalThumbArgb
		}
		val outerR = if (enabled && onKey) keyR + 1.95f * density else (keyR + 1.35f * density)
		fillPaint.color = mulArgbAlpha(outerArgb, alphaFactor)
		val innerColor = if (onHighlightedKey) {
			mulArgbAlpha(relatedKeyArgb, alphaFactor)
		} else {
			mulArgbAlpha(keyFillArgb, alphaFactor)
		}
		when (thumbShape) {
			SliderKeyShape.Circle -> {
				canvas.drawCircle(hx, hy, outerR, fillPaint)
				if (enabled && onKey) {
					whitePaint.color = innerColor
					canvas.drawCircle(hx, hy, keyR, whitePaint)
				}
			}
			SliderKeyShape.Square -> {
				val cr = blendThumbCornerRadius(outerR, density)
				canvas.drawRRect(SkiaRRect.makeXYWH(hx - outerR, hy - outerR, outerR * 2f, outerR * 2f, cr), fillPaint)
				if (enabled && onKey) {
					val icr = blendKeyCornerRadius(keyR, density)
					whitePaint.color = innerColor
					canvas.drawRRect(SkiaRRect.makeXYWH(hx - keyR, hy - keyR, keyR * 2f, keyR * 2f, icr), whitePaint)
				}
			}
		}
	}

	fun drawPad(
		canvas: SkiaCanvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		hMin: Float,
		hMax: Float,
		vMin: Float,
		vMax: Float,
		xVal: Float,
		yVal: Float,
		xLocked: Boolean,
		yLocked: Boolean,
		isRepeat: Boolean = false,
		thumbShape: SliderKeyShape = SliderKeyShape.Circle,
		reverseY: Boolean,
		xKeyArray: FloatArray,
		yKeyArray: FloatArray,
		xLabelTexts: Array<String>,
		yLabelTexts: Array<String>,
		xKeyBlendFlags: BooleanArray,
		yKeyBlendFlags: BooleanArray,
		xKeyMatches: BooleanArray,
		yKeyMatches: BooleanArray,
		hasHiX: Boolean,
		hasHiY: Boolean,
		neutralX: Float?,
		neutralY: Float?,
		hoveredPair: Pair<Float, Float>?,
		insetHorizontalDpValue: Float,
		insetVerticalDpValue: Float,
		keyRadiusDpValue: Float,
		thumbRadiusDpValue: Float,
		fillBg: Boolean,
		holeBgArgb: Int,
		applyAlphaLayer: Boolean,
		drawAlpha: Float,
		borderColorArgb: Int,
		gridColorArgb: Int,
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
		val nowNs = System.nanoTime()
		if (lastObservedW != 0 && (wPx != lastObservedW || hPx != lastObservedH)) {
			lastSizeChangeNs = nowNs
		}
		lastObservedW = wPx
		lastObservedH = hPx
		val activeResize = isResizing || (lastSizeChangeNs != 0L && (nowNs - lastSizeChangeNs) < RESIZE_SETTLE_NS)
		val skia = gpu?.activeSkiaContext
		if (skia != null && !activeResize) {
			val atlas = SkiaShelfAtlasRegistry.forWindow(gpu, PARAM_PAD_ATLAS_NS)
			atlas.beginFrame(skia, gpu.renderTurnCount.get())
			if (boundAtlas !== atlas) {
				boundAtlas?.invalidate(atlasKey)
				boundAtlas = atlas
			}
			val dBits = density.toRawBits()
			val fsBits = fontScale.toRawBits()
			val hMinB = hMin.toRawBits()
			val hMaxB = hMax.toRawBits()
			val vMinB = vMin.toRawBits()
			val vMaxB = vMax.toRawBits()
			val nxB = neutralX?.toRawBits() ?: Int.MIN_VALUE
			val nyB = neutralY?.toRawBits() ?: Int.MIN_VALUE
			val inHB = insetHorizontalDpValue.toRawBits()
			val inVB = insetVerticalDpValue.toRawBits()
			val krB = keyRadiusDpValue.toRawBits()
			val aBits = if (needAlphaLayer) drawAlpha.toRawBits() else 1f.toRawBits()
			val validMeta =
				bgW == wPx &&
				bgH == hPx &&
				bgFillBg == fillBg &&
				bgDensityBits == dBits &&
				bgFontScaleBits == fsBits &&
				bgHMinBits == hMinB &&
				bgHMaxBits == hMaxB &&
				bgVMinBits == vMinB &&
				bgVMaxBits == vMaxB &&
				bgReverseY == reverseY &&
				bgXKeysRef === xKeyArray &&
				bgYKeysRef === yKeyArray &&
				bgXLabelsRef === xLabelTexts &&
				bgYLabelsRef === yLabelTexts &&
				bgXBlendRef === xKeyBlendFlags &&
				bgYBlendRef === yKeyBlendFlags &&
				bgXMatchRef === xKeyMatches &&
				bgYMatchRef === yKeyMatches &&
				bgHasHiX == hasHiX &&
				bgHasHiY == hasHiY &&
				bgNeutralXBits == nxB &&
				bgNeutralYBits == nyB &&
				bgHoveredPair == hoveredPair &&
				bgInsetHBits == inHB &&
				bgInsetVBits == inVB &&
				bgKeyRBits == krB &&
				bgHoleBgArgb == holeBgArgb &&
				bgAlphaBits == aBits &&
				bgBorderArgb == borderColorArgb &&
				bgGridArgb == gridColorArgb &&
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
				drawPadThumb(
					canvas = canvas,
					width = width,
					height = height,
					density = density,
					hMin = hMin,
					hMax = hMax,
					vMin = vMin,
					vMax = vMax,
					xVal = xVal,
					yVal = yVal,
					xLocked = xLocked,
					yLocked = yLocked,
					isRepeat = isRepeat,
					thumbShape = thumbShape,
					reverseY = reverseY,
					xKeyArray = xKeyArray,
					yKeyArray = yKeyArray,
					xKeyMatches = xKeyMatches,
					yKeyMatches = yKeyMatches,
					hasHiX = hasHiX,
					hasHiY = hasHiY,
					neutralX = neutralX,
					neutralY = neutralY,
					insetHorizontalDpValue = insetHorizontalDpValue,
					insetVerticalDpValue = insetVerticalDpValue,
					keyRadiusDpValue = keyRadiusDpValue,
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
				drawStaticPadBackdrop(
					canvas = bgCanvas,
					width = width,
					height = height,
					density = density,
					fontScale = fontScale,
					hMin = hMin,
					hMax = hMax,
					vMin = vMin,
					vMax = vMax,
					reverseY = reverseY,
					xKeyArray = xKeyArray,
					yKeyArray = yKeyArray,
					xLabelTexts = xLabelTexts,
					yLabelTexts = yLabelTexts,
					xKeyBlendFlags = xKeyBlendFlags,
					yKeyBlendFlags = yKeyBlendFlags,
					xKeyMatches = xKeyMatches,
					yKeyMatches = yKeyMatches,
					hasHiX = hasHiX,
					hasHiY = hasHiY,
					neutralX = neutralX,
					neutralY = neutralY,
					hoveredPair = hoveredPair,
					insetHorizontalDpValue = insetHorizontalDpValue,
					insetVerticalDpValue = insetVerticalDpValue,
					keyRadiusDpValue = keyRadiusDpValue,
					fillBg = fillBg,
					holeBgArgb = holeBgArgb,
					needAlphaLayer = needAlphaLayer,
					drawAlpha = drawAlpha,
					borderColorArgb = borderColorArgb,
					gridColorArgb = gridColorArgb,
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
				bgHMinBits = hMinB
				bgHMaxBits = hMaxB
				bgVMinBits = vMinB
				bgVMaxBits = vMaxB
				bgReverseY = reverseY
				bgXKeysRef = xKeyArray
				bgYKeysRef = yKeyArray
				bgXLabelsRef = xLabelTexts
				bgYLabelsRef = yLabelTexts
				bgXBlendRef = xKeyBlendFlags
				bgYBlendRef = yKeyBlendFlags
				bgXMatchRef = xKeyMatches
				bgYMatchRef = yKeyMatches
				bgHasHiX = hasHiX
				bgHasHiY = hasHiY
				bgNeutralXBits = nxB
				bgNeutralYBits = nyB
				bgHoveredPair = hoveredPair
				bgInsetHBits = inHB
				bgInsetVBits = inVB
				bgKeyRBits = krB
				bgHoleBgArgb = holeBgArgb
				bgAlphaBits = aBits
				bgBorderArgb = borderColorArgb
				bgGridArgb = gridColorArgb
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

		drawStaticPadBackdrop(
			canvas = canvas,
			width = width,
			height = height,
			density = density,
			fontScale = fontScale,
			hMin = hMin,
			hMax = hMax,
			vMin = vMin,
			vMax = vMax,
			reverseY = reverseY,
			xKeyArray = xKeyArray,
			yKeyArray = yKeyArray,
			xLabelTexts = xLabelTexts,
			yLabelTexts = yLabelTexts,
			xKeyBlendFlags = xKeyBlendFlags,
			yKeyBlendFlags = yKeyBlendFlags,
			xKeyMatches = xKeyMatches,
			yKeyMatches = yKeyMatches,
			hasHiX = hasHiX,
			hasHiY = hasHiY,
			neutralX = neutralX,
			neutralY = neutralY,
			hoveredPair = hoveredPair,
			insetHorizontalDpValue = insetHorizontalDpValue,
			insetVerticalDpValue = insetVerticalDpValue,
			keyRadiusDpValue = keyRadiusDpValue,
			fillBg = fillBg,
			holeBgArgb = holeBgArgb,
			needAlphaLayer = needAlphaLayer,
			drawAlpha = drawAlpha,
			borderColorArgb = borderColorArgb,
			gridColorArgb = gridColorArgb,
			keyStrokeArgb = keyStrokeArgb,
			panelBgArgb = panelBgArgb,
			keyFillArgb = keyFillArgb,
			accentArgb = accentArgb,
			accentHaloArgb = accentHaloArgb,
			relatedKeyArgb = relatedKeyArgb,
			relatedHaloArgb = relatedHaloArgb,
			textMutedArgb = textMutedArgb,
		)
		drawPadThumb(
			canvas = canvas,
			width = width,
			height = height,
			density = density,
			hMin = hMin,
			hMax = hMax,
			vMin = vMin,
			vMax = vMax,
			xVal = xVal,
			yVal = yVal,
			xLocked = xLocked,
			yLocked = yLocked,
			isRepeat = isRepeat,
			thumbShape = thumbShape,
			reverseY = reverseY,
			xKeyArray = xKeyArray,
			yKeyArray = yKeyArray,
			xKeyMatches = xKeyMatches,
			yKeyMatches = yKeyMatches,
			hasHiX = hasHiX,
			hasHiY = hasHiY,
			neutralX = neutralX,
			neutralY = neutralY,
			insetHorizontalDpValue = insetHorizontalDpValue,
			insetVerticalDpValue = insetVerticalDpValue,
			keyRadiusDpValue = keyRadiusDpValue,
			keyFillArgb = keyFillArgb,
			relatedKeyArgb = relatedKeyArgb,
			normalThumbArgb = normalThumbArgb,
			repeatThumbArgb = repeatThumbArgb,
			disabledArgb = disabledArgb,
			alphaFactor = if (needAlphaLayer) drawAlpha else 1f,
		)
	}

	override fun close() {
		invalidateAtlasEntry()
		boundAtlas = null
		dashPaint.pathEffect = null
		dashEffect?.close()
		dashEffect = null
		bgPaint.close()
		fillPaint.close()
		strokePaint.close()
		dashPaint.close()
		whitePaint.close()
		layerPaint.close()
	}
}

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
internal class DirectRingSkiaResources : AutoCloseable {
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
	val strokePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
	val whitePaint = SkiaPaint().apply {
		isAntiAlias = true
		color = 0xFFFFFFFF.toInt()
	}
	val layerPaint = SkiaPaint()
	private val atlasKey = Any()
	private var boundAtlas: SkiaShelfAtlas? = null
	private var lastObservedW = 0
	private var lastObservedH = 0
	private var lastSizeChangeNs = 0L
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

	private fun invalidateAtlasEntry() {
		boundAtlas?.invalidate(atlasKey)
	}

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
		if (fillBg) {
			bgPaint.color = holeBgArgb
			canvas.drawRect(SkiaRect.makeWH(width, height), bgPaint)
		}
		if (needAlphaLayer) {
			layerPaint.alpha = (drawAlpha * 255f + 0.5f).toInt().coerceIn(0, 255)
			canvas.saveLayer(0f, 0f, width, height, layerPaint)
		}
		try {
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
					val r = if (hovered) keyR * 1.35f else keyR

					if (hovered) {
						fillPaint.color = if (highlighted) relatedHaloArgb else accentHaloArgb
						canvas.drawCircle(mx, my, r * 1.8f, fillPaint)
					}
					when (mark.shape) {
						SliderKeyShape.Circle -> {
							if (highlighted) {
								fillPaint.color = panelBgArgb
								canvas.drawCircle(mx, my, r + density, fillPaint)
								fillPaint.color = relatedKeyArgb
								canvas.drawCircle(mx, my, r, fillPaint)
							} else {
								fillPaint.color = keyFillArgb
								canvas.drawCircle(mx, my, r, fillPaint)
								strokePaint.color = keyStrokeArgb
								canvas.drawCircle(mx, my, r, strokePaint)
							}
						}
						SliderKeyShape.Square -> {
							val cr = blendKeyCornerRadius(r, density)
							val rr = SkiaRRect.makeXYWH(mx - r, my - r, r * 2f, r * 2f, cr)
							if (highlighted) {
								val outer = r + density
								fillPaint.color = panelBgArgb
								canvas.drawRRect(SkiaRRect.makeXYWH(mx - outer, my - outer, outer * 2f, outer * 2f, cr), fillPaint)
								fillPaint.color = relatedKeyArgb
								canvas.drawRRect(rr, fillPaint)
							} else {
								fillPaint.color = keyFillArgb
								canvas.drawRRect(rr, fillPaint)
								strokePaint.color = keyStrokeArgb
								canvas.drawRRect(rr, strokePaint)
							}
						}
					}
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
		} finally {
			if (needAlphaLayer) canvas.restore()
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

		val outerR = if (enabled && onKey) keyR + 1.95f * density else (keyR + 1.35f * density)
		fillPaint.color = mulArgbAlpha(outerArgb, alphaFactor)
		val innerColor = if (onHighlightedKey) {
			mulArgbAlpha(relatedKeyArgb, alphaFactor)
		} else {
			mulArgbAlpha(keyFillArgb, alphaFactor)
		}
		when (thumbShape) {
			SliderKeyShape.Circle -> {
				canvas.drawCircle(tx, ty, outerR, fillPaint)
				if (enabled && onKey) {
					whitePaint.color = innerColor
					canvas.drawCircle(tx, ty, keyR, whitePaint)
				}
			}
			SliderKeyShape.Square -> {
				val cr = blendThumbCornerRadius(outerR, density)
				canvas.drawRRect(SkiaRRect.makeXYWH(tx - outerR, ty - outerR, outerR * 2f, outerR * 2f, cr), fillPaint)
				if (enabled && onKey) {
					val icr = blendKeyCornerRadius(keyR, density)
					whitePaint.color = innerColor
					canvas.drawRRect(SkiaRRect.makeXYWH(tx - keyR, ty - keyR, keyR * 2f, keyR * 2f, icr), whitePaint)
				}
			}
		}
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
		val nowNs = System.nanoTime()
		if (lastObservedW != 0 && (wPx != lastObservedW || hPx != lastObservedH)) {
			lastSizeChangeNs = nowNs
		}
		lastObservedW = wPx
		lastObservedH = hPx
		val activeResize = isResizing || (lastSizeChangeNs != 0L && (nowNs - lastSizeChangeNs) < RESIZE_SETTLE_NS)
		val skia = gpu?.activeSkiaContext
		if (skia != null && !activeResize) {
			val atlas = SkiaShelfAtlasRegistry.forWindow(gpu, PARAM_RING_ATLAS_NS)
			atlas.beginFrame(skia, gpu.renderTurnCount.get())
			if (boundAtlas !== atlas) {
				boundAtlas?.invalidate(atlasKey)
				boundAtlas = atlas
			}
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

	override fun close() {
		invalidateAtlasEntry()
		boundAtlas = null
		bgPaint.close()
		fillPaint.close()
		strokePaint.close()
		whitePaint.close()
		layerPaint.close()
	}
}
