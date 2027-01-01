/**
 * Shared physics panel widgets including composited Skia sliders, output reach readouts, and labels.
 */
package io.github.psd2live.ui.views.physics

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.PhysicsEngine
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.LiveSkiaFonts
import io.github.psd2live.ui.views.SkiaMonoValuePainter
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.toSkiaArgb
import java.awt.Cursor
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import org.jetbrains.skia.Font as SkiaFont
import org.jetbrains.skia.FontEdging as SkiaFontEdging
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.TextLine as SkiaTextLine

internal const val PHYSICS_FIELD = "physics-field"

/** Output colors, shared by the pendulum, the response curve and the output rows. */
internal val OUTPUT_COLORS = listOf(Color(0xFF5C9CF5), Color(0xFFE5A04B), Color(0xFF5CC08A), Color(0xFFD27AD6), Color(0xFFE06C75), Color(0xFF56C2C9))

internal fun outputColor(index: Int) = OUTPUT_COLORS[index % OUTPUT_COLORS.size]

/** Half an output parameter's range: the most it moves either way from its default. */
internal fun halfRange(range: PhysicsEngine.Range?) =
	range?.let { maxOf(abs(it.max - it.default), abs(it.min - it.default)) }?.coerceAtLeast(1e-6f) ?: 1f

private val physicsWidgetHoleSeq = AtomicLong(0L)
private val handPointerIcon = PointerIcon(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR))
private const val SLIDER_THUMB_FILL_ARGB = 0xFFE0E6ED.toInt()

private fun parseSliderFormat(format: String): Pair<Int, String> {
	val dot = format.indexOf("%.")
	if (dot < 0) return 2 to ""
	val fIdx = format.indexOf('f', startIndex = dot + 2)
	if (fIdx < 0) return 2 to ""
	val decimals = format.substring(dot + 2, fIdx).toIntOrNull()?.coerceIn(0, 4) ?: 2
	val suffix = format.substring(fIdx + 1).replace("%%", "%")
	return decimals to suffix
}

private class PhysicsSliderTrackSkiaResources : AutoCloseable {
	val fillPaint = SkiaPaint().apply { isAntiAlias = true }
	val strokePaint = SkiaPaint().apply {
		isAntiAlias = true
		mode = SkiaPaintMode.STROKE
	}
	@Volatile var hovered = false
	@Volatile var pressed = false

	override fun close() {
		strokePaint.close()
		fillPaint.close()
	}
}

private class PhysicsSliderValueSkiaResources(decimals: Int, suffix: String) : AutoCloseable {
	val bgPaint = SkiaPaint()
	val painter = SkiaMonoValuePainter(fontSizeSp = 10.5f, fixedDecimals = decimals, suffix = suffix, alignEnd = false)

	override fun close() {
		painter.close()
		bgPaint.close()
	}
}

private class OutputReachSkiaResources : AutoCloseable {
	val bgPaint = SkiaPaint()
	val textPaint = SkiaPaint().apply { isAntiAlias = true }
	private var font: SkiaFont? = null
	private var fontSizePx = -1f
	private var fontAscii = true
	private var line: SkiaTextLine? = null
	private var lastPercent = Int.MIN_VALUE + 1
	private var lastTemplate: String? = null
	private var baselineOffset = 0f

	fun ensureLine(percent: Int, template: String, ascii: Boolean, sizePx: Float): Pair<SkiaTextLine, Float> {
		val fontChanged = font == null || fontAscii != ascii || abs(sizePx - fontSizePx) >= 0.05f
		if (fontChanged) {
			font?.close()
			val typeface = if (ascii) LiveSkiaFonts.monospaceTypeface else LiveSkiaFonts.uiTypeface
			val created = SkiaFont(typeface, sizePx).apply {
				edging = SkiaFontEdging.SUBPIXEL_ANTI_ALIAS
				isSubpixel = true
			}
			val metrics = created.metrics
			baselineOffset = -(metrics.ascent + metrics.descent) * 0.5f
			font = created
			fontSizePx = sizePx
			fontAscii = ascii
			line?.close()
			line = null
		}
		if (line == null || percent != lastPercent || template != lastTemplate) {
			line?.close()
			val formatted = if (percent == Int.MIN_VALUE) "–" else "$percent%"
			val text = tr("physics.reach", formatted)
			line = SkiaTextLine.make(text, font!!)
			lastPercent = percent
			lastTemplate = template
		}
		return line!! to baselineOffset
	}

	override fun close() {
		line?.close(); line = null
		font?.close(); font = null
		textPaint.close()
		bgPaint.close()
	}
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun SliderRow(
	title: String,
	value: Float,
	range: ClosedFloatingPointRange<Float>,
	format: String = "%.2f",
	runtime: PendulumRuntime? = null,
	liveValue: () -> Float = { value },
	onDragStart: () -> Unit = {},
	onDragChange: (Float) -> Unit,
	onDragFinish: () -> Unit = {},
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val windowGpu = rememberWindowGpu()
	val composited = windowGpu != null && windowGpu.composited.value
	val latestLiveValue by rememberUpdatedState(liveValue)
	val latestStart by rememberUpdatedState(onDragStart)
	val latestChange by rememberUpdatedState(onDragChange)
	val latestFinish by rememberUpdatedState(onDragFinish)
	val latestWindowGpu by rememberUpdatedState(windowGpu)

	Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
		FieldLabel(title)
		if (composited) {
			val trackViewId = remember { "physics-slider-track@${physicsWidgetHoleSeq.incrementAndGet()}" }
			val valueViewId = remember { "physics-slider-val@${physicsWidgetHoleSeq.incrementAndGet()}" }
			val trackResources = remember { PhysicsSliderTrackSkiaResources() }
			val (decimals, suffix) = remember(format) { parseSliderFormat(format) }
			val valueResources = remember(decimals, suffix) { PhysicsSliderValueSkiaResources(decimals, suffix) }
			val panelBgArgb = colors.panelBackground.toSkiaArgb()
			val inputBgArgb = colors.inputBackground.toSkiaArgb()
			val accentArgb = colors.accent.toSkiaArgb()
			val accentHoverArgb = colors.accentHover.toSkiaArgb()
			val textPrimaryArgb = colors.textPrimary.toSkiaArgb()
			val span = (range.endInclusive - range.start).coerceAtLeast(0.0001f)

			fun paintTrack(canvas: org.jetbrains.skia.Canvas, w: Float, h: Float, d: Float, fillBg: Boolean) {
				if (fillBg) {
					trackResources.fillPaint.color = panelBgArgb
					canvas.drawRect(SkiaRect.makeWH(w, h), trackResources.fillPaint)
				}
				val trackH = 3f * d
				val thumbR = 5f * d
				val cy = h * 0.5f
				val usable = (w - 2f * thumbR).coerceAtLeast(0f)
				val current = latestLiveValue()
				val fraction = ((current - range.start) / span).coerceIn(0f, 1f)
				val thumbX = thumbR + fraction * usable
				val trackTop = cy - trackH * 0.5f
				val radius = trackH * 0.5f

				trackResources.fillPaint.color = inputBgArgb
				canvas.drawRRect(SkiaRRect.makeXYWH(0f, trackTop, w, trackH, radius), trackResources.fillPaint)

				trackResources.fillPaint.color = if (trackResources.hovered || trackResources.pressed) accentHoverArgb else accentArgb
				canvas.drawRRect(SkiaRRect.makeXYWH(0f, trackTop, thumbX.coerceAtLeast(trackH), trackH, radius), trackResources.fillPaint)

				trackResources.fillPaint.color = SLIDER_THUMB_FILL_ARGB
				canvas.drawCircle(thumbX, cy, thumbR, trackResources.fillPaint)
				trackResources.strokePaint.color = accentArgb
				trackResources.strokePaint.strokeWidth = 1.2f * d
				canvas.drawCircle(thumbX, cy, thumbR, trackResources.strokePaint)
			}

			val trackModifier = Modifier
				.weight(1f)
				.height(16.dp)
				.pointerHoverIcon(handPointerIcon)
				.onPointerEvent(PointerEventType.Enter) {
					if (!trackResources.hovered) {
						trackResources.hovered = true
						latestWindowGpu?.requestRedraw()
					}
				}
				.onPointerEvent(PointerEventType.Exit) {
					if (trackResources.hovered) {
						trackResources.hovered = false
						latestWindowGpu?.requestRedraw()
					}
				}
				.pointerInput(range) {
					val inset = 5.dp.toPx()
					awaitEachGesture {
						val down = awaitFirstDown()
						trackResources.pressed = true
						latestStart()
						try {
							fun at(x: Float): Float {
								val usable = (size.width - 2f * inset).coerceAtLeast(1f)
								val raw = range.start + ((x - inset) / usable).coerceIn(0f, 1f) * span
								return (raw * 100f).toInt() / 100f
							}
							latestChange(at(down.position.x))
							latestWindowGpu?.requestRedraw()
							down.consume()
							do {
								val event = awaitPointerEvent()
								val change = event.changes.firstOrNull { it.id == down.id } ?: break
								if (change.pressed) {
									latestChange(at(change.position.x))
									latestWindowGpu?.requestRedraw()
								}
								change.consume()
							} while (event.changes.any { it.pressed })
						} finally {
							trackResources.pressed = false
							latestFinish()
							latestWindowGpu?.requestRedraw()
						}
					}
				}

			LiveCompositedHole(
				modifier = trackModifier,
				gpu = windowGpu,
				viewId = trackViewId,
				enabled = true,
				closeables = trackResources,
				onFallbackDraw = {
					drawIntoCanvas { canvas ->
						paintTrack(canvas.skiaCanvas, size.width, size.height, density, fillBg = false)
					}
				},
				onSkiaDraw = { canvas, w, h, d, _ ->
					paintTrack(canvas, w, h, d, fillBg = true)
				},
			)
			LiveCompositedHole(
				modifier = Modifier.width(34.dp).height(16.dp),
				gpu = windowGpu,
				viewId = valueViewId,
				enabled = true,
				closeables = valueResources,
				onFallbackDraw = {
					drawIntoCanvas { canvas ->
						valueResources.painter.draw(canvas.skiaCanvas, latestLiveValue(), textPrimaryArgb, 0f, size.width, size.height, density, fontScale)
					}
				},
				onSkiaDraw = { canvas, w, h, d, fs ->
					valueResources.bgPaint.color = panelBgArgb
					canvas.drawRect(SkiaRect.makeWH(w, h), valueResources.bgPaint)
					valueResources.painter.draw(canvas, latestLiveValue(), textPrimaryArgb, 0f, w, h, d, fs)
				},
			)
		} else {
			if (runtime != null) runtime.fallbackDraftTick
			val shown = liveValue()
			CompactSlider(
				shown,
				{ onDragChange((it * 100f).toInt() / 100f) },
				onValueChangeStarted = onDragStart,
				onValueChangeFinished = onDragFinish,
				modifier = Modifier.weight(1f),
				valueRange = range,
			)
			Text(String.format(Locale.US, format, shown), style = typography.monoSmall, color = colors.textPrimary, modifier = Modifier.width(34.dp))
		}
	}
}

/** Live output reach readout painted via [LiveCompositedHole] so 10 Hz peak updates cause zero Compose churn. */
@Composable
internal fun OutputReachReadout(runtime: PendulumRuntime, index: Int) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val windowGpu = rememberWindowGpu()
	val composited = windowGpu != null && windowGpu.composited.value
	if (composited) {
		val template = tr("physics.reach", "999%")
		val ascii = remember(template) { template.all { it.code in 32..126 } }
		val measurer = rememberTextMeasurer(cacheSize = 8)
		val localDensity = LocalDensity.current
		val widthDp = remember(template, typography.monoSmall, localDensity) {
			val px = measurer.measure(template, style = typography.monoSmall, maxLines = 1).size.width
			with(localDensity) { px.toDp() + 8.dp }
		}
		val viewId = remember { "physics-reach@${physicsWidgetHoleSeq.incrementAndGet()}" }
		val resources = remember { OutputReachSkiaResources() }
		val panelBgArgb = colors.panelBackground.toSkiaArgb()
		val warningArgb = colors.warning.toSkiaArgb()
		val mutedArgb = colors.textMuted.toSkiaArgb()
		LiveCompositedHole(
			modifier = Modifier.width(widthDp).height(16.dp),
			gpu = windowGpu,
			viewId = viewId,
			enabled = true,
			closeables = resources,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					val reach = runtime.peaks[index]
					val pct = reach?.let { (it * 100f).roundToInt() } ?: Int.MIN_VALUE
					val (line, baseOffset) = resources.ensureLine(pct, template, ascii, 10.5f * density * fontScale)
					resources.textPaint.color = if (reach != null && reach > 1.005f) warningArgb else mutedArgb
					val x = (size.width - line.width).coerceAtLeast(0f)
					canvas.skiaCanvas.drawTextLine(line, x, size.height * 0.5f + baseOffset, resources.textPaint)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				resources.bgPaint.color = panelBgArgb
				canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
				val reach = runtime.peaks[index]
				val pct = reach?.let { (it * 100f).roundToInt() } ?: Int.MIN_VALUE
				val (line, baseOffset) = resources.ensureLine(pct, template, ascii, 10.5f * d * fs)
				resources.textPaint.color = if (reach != null && reach > 1.005f) warningArgb else mutedArgb
				val x = (w - line.width).coerceAtLeast(0f)
				canvas.drawTextLine(line, x, h * 0.5f + baseOffset, resources.textPaint)
			},
		)
	} else {
		runtime.fallbackPeaksTick
		val reach = runtime.peaks[index]
		Text(
			tr("physics.reach", reach?.let { String.format(Locale.US, "%.0f%%", it * 100f) } ?: "–"),
			style = typography.monoSmall,
			color = if (reach != null && reach > 1.005f) colors.warning else colors.textMuted,
			maxLines = 1,
		)
	}
}

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun FieldLabel(text: String, width: Int = 64, tooltip: String? = null) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val label = @Composable {
		Text(
			text, style = typography.caption.copy(fontSize = 9.5.sp), color = colors.textMuted,
			modifier = Modifier.width(width.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
		)
	}
	if (tooltip == null) return label()
	TooltipArea(
		tooltip = {
			Surface(color = colors.panelElevated, shape = RoundedCornerShape(3.dp), border = BorderStroke(1.dp, colors.border), elevation = 4.dp) {
				Text(tooltip, style = typography.caption.copy(fontSize = 10.sp), color = colors.textPrimary,
					modifier = Modifier.widthIn(max = 260.dp).padding(horizontal = 6.dp, vertical = 3.dp))
			}
		},
		delayMillis = Motion.TooltipDelay,
	) { label() }
}

@Composable
internal fun Hint(text: String) {
	Text(text, style = LocalToolTypography.current.caption.copy(fontSize = 9.5.sp), color = LocalToolColors.current.warning)
}
