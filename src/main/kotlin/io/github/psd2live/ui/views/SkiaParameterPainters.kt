package io.github.psd2live.ui.views

import androidx.compose.ui.layout.LayoutCoordinates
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
import kotlin.math.abs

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

	private fun ensureSpanCapacity(required: Int) {
		if (placedStarts.size < required) {
			val nextSize = maxOf(required, placedStarts.size * 2)
			placedStarts = FloatArray(nextSize)
			placedEnds = FloatArray(nextSize)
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
		accentArgb: Int,
		accentHaloArgb: Int,
		textMutedArgb: Int,
		disabledArgb: Int,
	) {
		if (width <= 0f || height <= 0f) return
		if (fillBg) {
			bgPaint.color = holeBgArgb
			canvas.drawRect(SkiaRect.makeWH(width, height), bgPaint)
		}
		val needAlphaLayer = applyAlphaLayer && drawAlpha < 0.99f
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
			// Draw unbound hollow marks first, then bound highlighted marks on top so a newly added
			// keyform near an unbound parameter stop is never visually occluded by the hollow dot.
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
						fillPaint.color = accentHaloArgb
						canvas.drawCircle(mx, cy, r * 1.8f, fillPaint)
					}
					when (mark.shape) {
						SliderKeyShape.Circle -> {
							if (highlighted) {
								fillPaint.color = panelBgArgb
								canvas.drawCircle(mx, cy, r + density, fillPaint)
								fillPaint.color = accentArgb
								canvas.drawCircle(mx, cy, r, fillPaint)
							} else {
								fillPaint.color = panelBgArgb
								canvas.drawCircle(mx, cy, r, fillPaint)
								strokePaint.color = keyStrokeArgb
								canvas.drawCircle(mx, cy, r, strokePaint)
							}
						}
						SliderKeyShape.Square -> {
							val cr = r * 0.25f
							if (highlighted) {
								val outer = r + density
								fillPaint.color = panelBgArgb
								canvas.drawRRect(SkiaRRect.makeXYWH(mx - outer, cy - outer, outer * 2f, outer * 2f, cr), fillPaint)
								fillPaint.color = accentArgb
								canvas.drawRRect(SkiaRRect.makeXYWH(mx - r, cy - r, r * 2f, r * 2f, cr), fillPaint)
							} else {
								val rr = SkiaRRect.makeXYWH(mx - r, cy - r, r * 2f, r * 2f, cr)
								fillPaint.color = panelBgArgb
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
					fillPaint.color = if (hi) accentArgb else textMutedArgb
					label.draw(canvas, x, 0f, fillPaint)
					starts[placedCount] = x
					ends[placedCount] = end
					placedCount++
				}
			}

			val v = currentValue.coerceIn(valueStart, valueEnd)
			val thumbX = xOf(v)
			var onKey = false
			for (i in markValues.indices) {
				if (abs(markValues[i] - v) < EPS_KEY) {
					onKey = true
					break
				}
			}
			if (!enabled) {
				fillPaint.color = disabledArgb
				canvas.drawCircle(thumbX, cy, thumbR, fillPaint)
			} else {
				fillPaint.color = accentArgb
				when (thumbShape) {
					SliderKeyShape.Circle -> {
						canvas.drawCircle(thumbX, cy, thumbR, fillPaint)
						if (onKey) {
							canvas.drawCircle(thumbX, cy, thumbR * 0.42f, whitePaint)
						}
					}
					SliderKeyShape.Square -> {
						val cr = thumbR * 0.25f
						canvas.drawRRect(SkiaRRect.makeXYWH(thumbX - thumbR, cy - thumbR, thumbR * 2f, thumbR * 2f, cr), fillPaint)
						if (onKey) {
							val innerR = thumbR * 0.42f
							val icr = innerR * 0.25f
							canvas.drawRRect(SkiaRRect.makeXYWH(thumbX - innerR, cy - innerR, innerR * 2f, innerR * 2f, icr), whitePaint)
						}
					}
				}
			}
		} finally {
			if (needAlphaLayer) canvas.restore()
		}
	}

	override fun close() {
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
		accentArgb: Int,
		accentHaloArgb: Int,
		textMutedArgb: Int,
		disabledArgb: Int,
	) {
		if (width <= 0f || height <= 0f) return
		if (fillBg) {
			bgPaint.color = holeBgArgb
			canvas.drawRect(SkiaRect.makeWH(width, height), bgPaint)
		}
		val needAlphaLayer = applyAlphaLayer && drawAlpha < 0.99f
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
			val thumbR = thumbRadiusDpValue * density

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
				val hi = xKeyMatches[i] || (hoveredPair != null && abs(hoveredPair.first - kx) < 1e-4f)
				val label = SharedSkiaAxisLabels.get(xLabelTexts[i], fontSizePx, hi)
				fillPaint.color = if (hi) accentArgb else textMutedArgb
				label.draw(canvas, xPx(kx) - label.width * 0.5f, topY, fillPaint)
			}
			val leftX = insetX + keyR + 2f * density
			for (j in yKeyArray.indices) {
				val ky = yKeyArray[j]
				val hi = yKeyMatches[j] || (hoveredPair != null && abs(hoveredPair.second - ky) < 1e-4f)
				val label = SharedSkiaAxisLabels.get(yLabelTexts[j], fontSizePx, hi)
				fillPaint.color = if (hi) accentArgb else textMutedArgb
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
						fillPaint.color = accentHaloArgb
						canvas.drawCircle(px, py, r * 1.8f, fillPaint)
					}
					if (isBlend) {
						val cr = r * 0.25f
						if (highlighted) {
							val outer = r + density
							fillPaint.color = panelBgArgb
							canvas.drawRRect(SkiaRRect.makeXYWH(px - outer, py - outer, outer * 2f, outer * 2f, cr), fillPaint)
							fillPaint.color = accentArgb
							canvas.drawRRect(SkiaRRect.makeXYWH(px - r, py - r, r * 2f, r * 2f, cr), fillPaint)
						} else {
							val rr = SkiaRRect.makeXYWH(px - r, py - r, r * 2f, r * 2f, cr)
							fillPaint.color = panelBgArgb
							canvas.drawRRect(rr, fillPaint)
							strokePaint.color = keyStrokeArgb
							canvas.drawRRect(rr, strokePaint)
						}
					} else {
						if (highlighted) {
							fillPaint.color = panelBgArgb
							canvas.drawCircle(px, py, r + density, fillPaint)
							fillPaint.color = accentArgb
							canvas.drawCircle(px, py, r, fillPaint)
						} else {
							fillPaint.color = panelBgArgb
							canvas.drawCircle(px, py, r, fillPaint)
							strokePaint.color = keyStrokeArgb
							canvas.drawCircle(px, py, r, strokePaint)
						}
					}
				}
			}

			val hx = xPx(xVal)
			val hy = yPx(yVal)
			var onKeyX = false
			for (i in xKeyArray.indices) {
				if (abs(xKeyArray[i] - xVal) < EPS_KEY) {
					onKeyX = true
					break
				}
			}
			var onKeyY = false
			if (onKeyX) {
				for (j in yKeyArray.indices) {
					if (abs(yKeyArray[j] - yVal) < EPS_KEY) {
						onKeyY = true
						break
					}
				}
			}
			val onKey = onKeyX && onKeyY
			fillPaint.color = if (xLocked && yLocked) disabledArgb else accentArgb
			canvas.drawCircle(hx, hy, thumbR, fillPaint)
			if (onKey && (!xLocked || !yLocked)) {
				canvas.drawCircle(hx, hy, thumbR * 0.42f, whitePaint)
			}
		} finally {
			if (needAlphaLayer) canvas.restore()
		}
	}

	override fun close() {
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
