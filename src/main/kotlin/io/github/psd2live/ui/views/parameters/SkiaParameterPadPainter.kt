/** Direct native Skia painter and shelf-atlas cache for 2D parameter pads. */
package io.github.psd2live.ui.views

import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.ui.components.SliderKeyShape
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PathEffect as SkiaPathEffect
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.SamplingMode
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Direct native Skia painter resources for [ParameterPad2D], reusing a density-cached dash [SkiaPathEffect] and
 * shared ASCII [SharedSkiaAxisLabels] `TextBlob`s with zero `PictureRecorder` rebuilds during width/height resizing.
 */
internal class DirectPadSkiaResources : DirectParameterSkiaResources(PARAM_PAD_ATLAS_NS) {
	val dashPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
	private var dashEffect: SkiaPathEffect? = null
	private var dashDensity = -1f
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
					val shape = if (isBlendX || yKeyBlendFlags[j]) SliderKeyShape.Square else SliderKeyShape.Circle
					val hovered = hoveredPair != null && abs(hoveredPair.first - kx) < 1e-4f && abs(hoveredPair.second - ky) < 1e-4f
					drawParameterKeyMark(
						canvas = canvas,
						cx = px,
						cy = py,
						keyR = keyR,
						density = density,
						shape = shape,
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
		drawParameterThumb(
			canvas = canvas,
			cx = hx,
			cy = hy,
			keyR = keyR,
			density = density,
			thumbShape = thumbShape,
			enabled = !(xLocked && yLocked),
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
		val atlas = acquireAtlas(gpu, wPx, hPx, isResizing)
		val skia = gpu?.activeSkiaContext
		if (atlas != null && skia != null) {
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
		dashPaint.pathEffect = null
		dashEffect?.close()
		dashEffect = null
		dashPaint.close()
		super.close()
	}
}
