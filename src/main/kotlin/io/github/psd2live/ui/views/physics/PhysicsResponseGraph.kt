/**
 * Off-UI-thread physics step-response curve computation and composited Skia/Canvas graph rendering.
 */
package io.github.psd2live.ui.views.physics

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.PhysicsEngine
import io.github.psd2live.core.PhysicsResponse
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.LiveSkiaFonts
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.toSkiaArgb
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Font as SkiaFont
import org.jetbrains.skia.FontEdging as SkiaFontEdging
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.Path as SkiaPath
import org.jetbrains.skia.PathBuilder as SkiaPathBuilder
import org.jetbrains.skia.PathEffect as SkiaPathEffect
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.TextLine as SkiaTextLine

internal data class ResponseTraceSnapshot(
	val setting: RigPhysicsEdit,
	val trace: PhysicsResponse.Trace,
)

private class ResponseTraceHolder {
	@Volatile var snapshot: ResponseTraceSnapshot? = null
	@Volatile var version: Long = 0L
}

private val responseHoleSeq = AtomicLong(0L)

private class ResponseGraphSkiaResources : AutoCloseable {
	val bgPaint = SkiaPaint()
	val strokePaint = SkiaPaint().apply {
		isAntiAlias = true
		mode = SkiaPaintMode.STROKE
	}
	val dashEffect = SkiaPathEffect.makeDash(floatArrayOf(3f, 3f), 0f)
	private val pathBuilder = SkiaPathBuilder()
	private var cachedVersion = -1L
	private var cachedW = -1f
	private var cachedH = -1f
	var paintedVersion = Long.MIN_VALUE
	var paintedThemeArgb = 0
	private var cachedDragPath: SkiaPath? = null
	private val cachedOutputPaths = ArrayList<Pair<Int, SkiaPath>>(4)

	fun ensureCurves(version: Long, snap: ResponseTraceSnapshot, w: Float, h: Float): Pair<SkiaPath?, List<Pair<Int, SkiaPath>>> {
		if (cachedVersion == version && cachedW == w && cachedH == h) {
			return cachedDragPath to cachedOutputPaths
		}
		clearPaths()
		val trace = snap.trace
		val times = trace.times
		if (times.isNotEmpty()) {
			val end = times.last().coerceAtLeast(0.01f)
			fun x(t: Float) = t / end * w
			fun y(v: Float) = h / 2f - v.coerceIn(-1.1f, 1.1f) * (h / 2f - 4f)
			fun build(values: FloatArray): SkiaPath? {
				val count = minOf(values.size, times.size)
				if (count == 0) return null
				pathBuilder.reset()
				pathBuilder.moveTo(x(times[0]), y(values[0]))
				for (i in 1 until count) {
					pathBuilder.lineTo(x(times[i]), y(values[i]))
				}
				return pathBuilder.snapshot()
			}
			cachedDragPath = build(trace.drag)
			snap.setting.outputs.forEachIndexed { j, o ->
				trace.outputs[o.parameter]?.let { values ->
					build(values)?.let { path -> cachedOutputPaths.add(outputColor(j).toSkiaArgb() to path) }
				}
			}
		}
		cachedVersion = version
		cachedW = w
		cachedH = h
		return cachedDragPath to cachedOutputPaths
	}

	private fun clearPaths() {
		cachedDragPath?.close()
		cachedDragPath = null
		for ((_, p) in cachedOutputPaths) p.close()
		cachedOutputPaths.clear()
	}

	override fun close() {
		clearPaths()
		pathBuilder.close()
		dashEffect.close()
		strokePaint.close()
		bgPaint.close()
	}
}

private class ResponseSummarySkiaResources : AutoCloseable {
	val bgPaint = SkiaPaint()
	val textPaint = SkiaPaint().apply { isAntiAlias = true }
	private var font: SkiaFont? = null
	private var fontSizePx = -1f
	private var baselineOffset = 0f
	private var line: SkiaTextLine? = null
	private var lastVersion = -1L
	private var lastText: String? = null
	private var lastMaxWidth = -1f
	var paintedVersion = Long.MIN_VALUE
	var paintedThemeArgb = 0

	fun ensureFont(sizePx: Float): Pair<SkiaFont, Float> {
		val existing = font
		if (existing != null && abs(sizePx - fontSizePx) < 0.05f) return existing to baselineOffset
		existing?.close()
		val created = SkiaFont(LiveSkiaFonts.uiTypeface, sizePx).apply {
			edging = SkiaFontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
		}
		val metrics = created.metrics
		baselineOffset = -(metrics.ascent + metrics.descent) * 0.5f
		font = created
		fontSizePx = sizePx
		line?.close()
		line = null
		lastText = null
		return created to baselineOffset
	}

	fun ensureLine(version: Long, maxWidth: Float, font: SkiaFont, buildText: () -> String): SkiaTextLine? {
		if (line != null && version == lastVersion && abs(maxWidth - lastMaxWidth) < 0.5f) {
			return line
		}
		val text = buildText()
		if (line != null && text == lastText && abs(maxWidth - lastMaxWidth) < 0.5f) {
			lastVersion = version
			return line
		}
		line?.close()
		val shown = ellipsizeToWidth(text, maxWidth, font)
		val created = if (shown.isEmpty()) null else SkiaTextLine.make(shown, font)
		line = created
		lastVersion = version
		lastText = text
		lastMaxWidth = maxWidth
		return created
	}

	private fun ellipsizeToWidth(text: String, maxWidth: Float, font: SkiaFont): String {
		if (text.isEmpty() || maxWidth <= 1f || font.measureTextWidth(text) <= maxWidth) return text
		val ellipsis = "…"
		val ellipsisW = font.measureTextWidth(ellipsis)
		if (ellipsisW >= maxWidth) return ""
		var end = text.length - 1
		while (end > 0 && font.measureTextWidth(text.substring(0, end)) + ellipsisW > maxWidth) {
			end--
		}
		return if (end <= 0) ellipsis else text.substring(0, end) + ellipsis
	}

	override fun close() {
		line?.close(); line = null
		font?.close(); font = null
		textPaint.close()
		bgPaint.close()
	}
}

/**
 * Computes [PhysicsResponse.trace] on [Dispatchers.Default], cancelling cleanly if superseded.
 */
internal suspend fun computeResponseTraceOffUi(
	setting: RigPhysicsEdit,
	ranges: Map<String, PhysicsEngine.Range>,
	fps: Int,
): PhysicsResponse.Trace? = withContext(Dispatchers.Default) {
	try {
		PhysicsResponse.trace(setting, ranges, fps, cancelled = { !isActive })
	} catch (c: CancellationException) {
		throw c
	} catch (_: java.util.concurrent.CancellationException) {
		coroutineContext.ensureActive()
		null
	} catch (_: Exception) {
		null
	}
}

/**
 * How the group answers a standard pull (fully right for a second, then let go), one curve per output as a
 * fraction of its range, evaluated off the UI thread and redrawn as the group changes. The faint curve is
 * the pull itself.
 */
@Composable
internal fun ResponseGraph(
	runtime: PendulumRuntime,
	setting: RigPhysicsEdit,
	ranges: Map<String, PhysicsEngine.Range>,
	fps: Int,
	label: (String) -> String,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val windowGpu = rememberWindowGpu()
	val composited = windowGpu != null && windowGpu.composited.value
	val holder = remember(runtime) { ResponseTraceHolder() }
	var fallbackSnapshot by remember(runtime) { mutableStateOf<ResponseTraceSnapshot?>(null) }
	val latestLabel by rememberUpdatedState(label)

	remember(runtime, setting) {
		if (runtime.liveSettingFlow.value == null) runtime.liveSettingFlow.value = setting
	}

	LaunchedEffect(runtime, ranges, fps, windowGpu, composited) {
		runtime.liveSettingFlow.collectLatest { candidate ->
			val active = candidate ?: return@collectLatest
			val key = Triple(active, ranges, fps)
			val existingKey = runtime.latestResponseKey
			val existingTrace = runtime.latestResponseTrace
			val trace = if (existingTrace != null && existingKey == key) {
				existingTrace
			} else {
				computeResponseTraceOffUi(active, ranges, fps) ?: return@collectLatest
			}
			runtime.latestResponseKey = key
			runtime.latestResponseTrace = trace
			val snap = ResponseTraceSnapshot(active, trace)
			holder.snapshot = snap
			holder.version++
			if (composited) {
				windowGpu.requestRedraw()
			} else {
				fallbackSnapshot = snap
			}
		}
	}

	Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
		Text(tr("physics.response"), style = typography.caption.copy(fontSize = 9.5.sp), color = colors.textMuted)
		if (composited) {
			val graphViewId = remember { "physics-response@${responseHoleSeq.incrementAndGet()}" }
			val graphResources = remember { ResponseGraphSkiaResources() }
			val inputBgArgb = colors.inputBackground.toSkiaArgb()
			val borderArgb = colors.border.toSkiaArgb()
			val borderHalfArgb = colors.border.copy(alpha = 0.5f).toSkiaArgb()
			val borderDashArgb = colors.border.copy(alpha = 0.6f).toSkiaArgb()
			val mutedHoldArgb = colors.textMuted.copy(alpha = 0.6f).toSkiaArgb()
			val mutedDragArgb = colors.textMuted.copy(alpha = 0.45f).toSkiaArgb()
			val panelBgArgb = colors.panelBackground.toSkiaArgb()
			val textMutedArgb = colors.textMuted.toSkiaArgb()

			fun paintGraph(canvas: SkiaCanvas, w: Float, h: Float, fillBg: Boolean) {
				graphResources.paintedVersion = holder.version
				graphResources.paintedThemeArgb = inputBgArgb
				if (fillBg) {
					graphResources.bgPaint.color = inputBgArgb
					canvas.drawRect(SkiaRect.makeWH(w, h), graphResources.bgPaint)
				}
				val snap = holder.snapshot ?: return
				val trace = snap.trace
				val times = trace.times
				if (times.isEmpty()) return
				val end = times.last().coerceAtLeast(0.01f)
				fun x(t: Float) = t / end * w
				fun y(v: Float) = h / 2f - v.coerceIn(-1.1f, 1.1f) * (h / 2f - 4f)

				graphResources.strokePaint.pathEffect = null
				graphResources.strokePaint.color = borderHalfArgb
				graphResources.strokePaint.strokeWidth = 0.8f
				val gridCount = (end * 2f).toInt()
				for (t in 1..gridCount) {
					val gx = x(t / 2f)
					canvas.drawLine(gx, 0f, gx, h, graphResources.strokePaint)
				}

				graphResources.strokePaint.color = borderArgb
				graphResources.strokePaint.strokeWidth = 1f
				val y0 = y(0f)
				canvas.drawLine(0f, y0, w, y0, graphResources.strokePaint)

				graphResources.strokePaint.color = borderDashArgb
				graphResources.strokePaint.strokeWidth = 0.8f
				graphResources.strokePaint.pathEffect = graphResources.dashEffect
				val yNeg = y(-1f)
				val yPos = y(1f)
				canvas.drawLine(0f, yNeg, w, yNeg, graphResources.strokePaint)
				canvas.drawLine(0f, yPos, w, yPos, graphResources.strokePaint)
				graphResources.strokePaint.pathEffect = null

				graphResources.strokePaint.color = mutedHoldArgb
				graphResources.strokePaint.strokeWidth = 1f
				val holdX = x(trace.hold)
				canvas.drawLine(holdX, 0f, holdX, h, graphResources.strokePaint)

				val (dragPath, outputPaths) = graphResources.ensureCurves(holder.version, snap, w, h)
				if (dragPath != null) {
					graphResources.strokePaint.color = mutedDragArgb
					graphResources.strokePaint.strokeWidth = 1f
					canvas.drawPath(dragPath, graphResources.strokePaint)
				}
				graphResources.strokePaint.strokeWidth = 1.6f
				for ((argb, path) in outputPaths) {
					graphResources.strokePaint.color = argb
					canvas.drawPath(path, graphResources.strokePaint)
				}
			}

			Box(
				Modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(3.dp)).background(colors.inputBackground)
					.border(BorderStroke(1.dp, colors.border), RoundedCornerShape(3.dp)),
			) {
				LiveCompositedHole(
					modifier = Modifier.fillMaxSize().padding(1.dp),
					gpu = windowGpu,
					viewId = graphViewId,
					enabled = true,
					layer = graphViewId,
					stale = {
						graphResources.paintedVersion != holder.version ||
							graphResources.paintedThemeArgb != inputBgArgb
					},
					closeables = graphResources,
					onFallbackDraw = {
						drawIntoCanvas { canvas ->
							paintGraph(canvas.skiaCanvas, size.width, size.height, fillBg = false)
						}
					},
					onSkiaDraw = { canvas, w, h, _, _ ->
						paintGraph(canvas, w, h, fillBg = true)
					},
				)
			}

			setting.outputs.forEachIndexed { j, o ->
				if (o.parameter !in ranges) return@forEachIndexed
				val lineViewId = remember(o.parameter, j) { "physics-response-line@${responseHoleSeq.incrementAndGet()}" }
				val lineResources = remember(o.parameter, j) { ResponseSummarySkiaResources() }
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
					Box(Modifier.size(6.dp).clip(CircleShape).background(outputColor(j)))
					LiveCompositedHole(
						modifier = Modifier.weight(1f).height(14.dp),
						gpu = windowGpu,
						viewId = lineViewId,
						enabled = true,
						layer = lineViewId,
						stale = {
							lineResources.paintedVersion != holder.version ||
								lineResources.paintedThemeArgb != panelBgArgb
						},
						closeables = lineResources,
						onFallbackDraw = {
							drawIntoCanvas { canvas ->
								val snap = holder.snapshot ?: return@drawIntoCanvas
								val trace = snap.trace
								if (o.parameter !in trace.outputs) return@drawIntoCanvas
								val (font, baseOffset) = lineResources.ensureFont(9f * density * fontScale)
								val line = lineResources.ensureLine(holder.version, size.width, font) {
									tr(
										"physics.responseLine",
										latestLabel(o.parameter),
										String.format(Locale.US, "%.0f", trace.peak(o.parameter) * 100f),
										String.format(Locale.US, "%.1f", (trace.settleTime(o.parameter) - trace.hold).coerceAtLeast(0f)),
									)
								}
								if (line != null) {
									lineResources.textPaint.color = textMutedArgb
									canvas.skiaCanvas.drawTextLine(line, 0f, size.height * 0.5f + baseOffset, lineResources.textPaint)
								}
							}
						},
						onSkiaDraw = { canvas, w, h, d, fs ->
							lineResources.paintedVersion = holder.version
							lineResources.paintedThemeArgb = panelBgArgb
							lineResources.bgPaint.color = panelBgArgb
							canvas.drawRect(SkiaRect.makeWH(w, h), lineResources.bgPaint)
							val snap = holder.snapshot ?: return@LiveCompositedHole
							val trace = snap.trace
							if (o.parameter !in trace.outputs) return@LiveCompositedHole
							val (font, baseOffset) = lineResources.ensureFont(9f * d * fs)
							val line = lineResources.ensureLine(holder.version, w, font) {
								tr(
									"physics.responseLine",
									latestLabel(o.parameter),
									String.format(Locale.US, "%.0f", trace.peak(o.parameter) * 100f),
									String.format(Locale.US, "%.1f", (trace.settleTime(o.parameter) - trace.hold).coerceAtLeast(0f)),
								)
							}
							if (line != null) {
								lineResources.textPaint.color = textMutedArgb
								canvas.drawTextLine(line, 0f, h * 0.5f + baseOffset, lineResources.textPaint)
							}
						},
					)
				}
			}
		} else {
			val snap = fallbackSnapshot
			val trace = snap?.trace
			val fallbackPath = remember { Path() }
			val dash = remember { PathEffect.dashPathEffect(floatArrayOf(3f, 3f)) }
			Canvas(
				Modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(3.dp)).background(colors.inputBackground)
					.border(BorderStroke(1.dp, colors.border), RoundedCornerShape(3.dp)),
			) {
				if (trace == null || trace.times.isEmpty()) return@Canvas
				val w = size.width
				val h = size.height
				val end = trace.times.last().coerceAtLeast(0.01f)
				fun x(t: Float) = t / end * w
				fun y(v: Float) = h / 2f - v.coerceIn(-1.1f, 1.1f) * (h / 2f - 4f)
				for (t in 1..(end * 2).toInt()) drawLine(colors.border.copy(alpha = 0.5f), Offset(x(t / 2f), 0f), Offset(x(t / 2f), h), 0.8f)
				drawLine(colors.border, Offset(0f, y(0f)), Offset(w, y(0f)), 1f)
				for (v in listOf(-1f, 1f)) drawLine(colors.border.copy(alpha = 0.6f), Offset(0f, y(v)), Offset(w, y(v)), 0.8f, pathEffect = dash)
				drawLine(colors.textMuted.copy(alpha = 0.6f), Offset(x(trace.hold), 0f), Offset(x(trace.hold), h), 1f)
				fun curve(values: FloatArray, color: Color, width: Float) {
					fallbackPath.reset()
					values.forEachIndexed { i, v -> if (i == 0) fallbackPath.moveTo(x(trace.times[i]), y(v)) else fallbackPath.lineTo(x(trace.times[i]), y(v)) }
					drawPath(fallbackPath, color, style = Stroke(width))
				}
				curve(trace.drag, colors.textMuted.copy(alpha = 0.45f), 1f)
				snap.setting.outputs.forEachIndexed { j, o -> trace.outputs[o.parameter]?.let { curve(it, outputColor(j), 1.6f) } }
			}
			if (trace != null) {
				setting.outputs.forEachIndexed { j, o ->
					if (o.parameter !in trace.outputs) return@forEachIndexed
					Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
						Box(Modifier.size(6.dp).clip(CircleShape).background(outputColor(j)))
						Text(
							tr("physics.responseLine", label(o.parameter), String.format(Locale.US, "%.0f", trace.peak(o.parameter) * 100f),
								String.format(Locale.US, "%.1f", (trace.settleTime(o.parameter) - trace.hold).coerceAtLeast(0f))),
							style = typography.caption.copy(fontSize = 9.sp), color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis,
						)
					}
				}
			}
		}
	}
}
