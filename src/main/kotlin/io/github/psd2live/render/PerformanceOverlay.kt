/**
 * Frame timing ring buffer and Skia-drawn performance overlay rendered directly over the window canvas.
 */
package io.github.psd2live.render

import io.github.psd2live.i18n.tr
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.Paint
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.paragraph.FontCollection
import org.jetbrains.skia.paragraph.Paragraph
import org.jetbrains.skia.paragraph.ParagraphBuilder
import org.jetbrains.skia.paragraph.ParagraphStyle
import org.jetbrains.skia.paragraph.TextStyle

/**
 * A window's last frames as the performance overlay shows them: the time between frame starts and how long the
 * UI thread spent rendering each (Compose's recording and its replay; the buffer swap and the GPU's own work come
 * after). Touched only on the thread that renders the window.
 */
internal class FrameStats(private val capacity: Int = 120) {
	private val intervals = FloatArray(capacity)
	private val renders = FloatArray(capacity)
	private var next = 0
	private var lastStart = 0L
	/** How many of the slots hold a frame. */
	var count = 0
		private set

	/** A frame that started rendering at [start] and finished at [end] ([System.nanoTime]). */
	fun record(start: Long, end: Long) {
		if (lastStart != 0L) {
			val gap = (start - lastStart) / 1e6f
			// A pause (nothing to draw) is not a slow frame: the window draws only when something changed.
			if (gap < 250f) {
				intervals[next] = gap
				renders[next] = (end - start) / 1e6f
				next = (next + 1) % capacity
				if (count < capacity) count++
			}
		}
		lastStart = start
	}

	/** The frame intervals, oldest first. */
	fun intervals(): FloatArray = ordered(intervals)

	fun renders(): FloatArray = ordered(renders)

	/** Zero-allocation oldest-first read of slot [index] (`0 until count`). */
	fun intervalAt(index: Int): Float = intervals[(next - count + index + capacity) % capacity]

	/** Zero-allocation oldest-first render duration at slot [index] (`0 until count`). */
	fun renderAt(index: Int): Float = renders[(next - count + index + capacity) % capacity]

	/** Copies active intervals into [scratch] (must have size >= [count]) and returns [count]. */
	fun copyIntervalsInto(scratch: FloatArray): Int {
		val n = count
		for (i in 0 until n) scratch[i] = intervals[(next - n + i + capacity) % capacity]
		return n
	}

	private fun ordered(values: FloatArray) = FloatArray(count) { values[(next - count + it + capacity) % capacity] }
}

/**
 * The frame rate and frame times drawn over a window's top right corner when the graphics settings ask for it
 * ([GraphicsOptions.performanceOverlay]). Drawn by the window's render delegate straight onto its canvas after
 * everything else, not through Compose: showing it adds no recomposition and no redraw, and a window with nothing
 * changing keeps its last numbers.
 */
internal object PerformanceOverlay {
	/** Colours from the theme ([ui.theme.ToolColors]), handed over by the UI as it changes; ARGB. */
	class Palette(val background: Int, val border: Int, val text: Int, val muted: Int, val accent: Int, val warning: Int)

	@Volatile var palette = Palette(0xE6323438.toInt(), 0xFF3E4147.toInt(), 0xFFDFE1E5.toInt(), 0xFF868A91.toInt(), 0xFF4B7EE8.toInt(), 0xFFD69D36.toInt())

	private const val TEXT_REFRESH_INTERVAL_NANOS = 250_000_000L

	private val OVERLAY_FONT_FAMILIES = arrayOf(
		"Microsoft YaHei UI",
		"Segoe UI",
		"PingFang SC",
		"Hiragino Sans GB",
		"Noto Sans CJK SC",
		"sans-serif",
	)

	/** The system's fonts with per-glyph fallback, as Compose lays text out: the labels draw in every language. */
	private val fonts: FontCollection by lazy { FontCollection().setDefaultFontManager(FontMgr.default) }

	private val sharedPaint = Paint().apply { isAntiAlias = true }
	private var sortScratch = FloatArray(128)
	private val cachedTexts = arrayOfNulls<String>(4)
	private val cachedColors = IntArray(4)
	private val cachedParagraphs = arrayOfNulls<Paragraph>(4)
	private var cachedFontSizePx = -1f
	private var cachedMaxParagraphWidth = 0f
	private var lastTextUpdateNanos = 0L

	private fun buildParagraph(text: String, sizePx: Float, color: Int): Paragraph =
		ParagraphBuilder(ParagraphStyle(), fonts).use { builder ->
			builder.pushStyle(TextStyle().setFontSize(sizePx).setColor(color).setFontFamilies(OVERLAY_FONT_FAMILIES))
			builder.addText(text)
			builder.build()
		}.apply { layout(Float.POSITIVE_INFINITY) }

	private fun updateLine(slot: Int, text: String, sizePx: Float, color: Int) {
		if (cachedParagraphs[slot] != null &&
			cachedFontSizePx == sizePx &&
			cachedColors[slot] == color &&
			cachedTexts[slot] == text
		) {
			return
		}
		cachedParagraphs[slot]?.close()
		cachedParagraphs[slot] = buildParagraph(text, sizePx, color)
		cachedTexts[slot] = text
		cachedColors[slot] = color
	}

	fun draw(canvas: Canvas, width: Int, stats: FrameStats, scale: Float, renderer: String) {
		val n = stats.count
		if (n <= 0) return
		if (sortScratch.size < n) sortScratch = FloatArray(maxOf(n, sortScratch.size * 2))
		stats.copyIntervalsInto(sortScratch)
		java.util.Arrays.sort(sortScratch, 0, n)
		val median = sortScratch[n / 2]
		val maxInterval = sortScratch[n - 1]

		var intervalSum = 0.0
		var renderSum = 0.0
		var maxRender = 0f
		for (i in 0 until n) {
			intervalSum += stats.intervalAt(i)
			val r = stats.renderAt(i)
			renderSum += r
			if (r > maxRender) maxRender = r
		}
		val avgInterval = (intervalSum / n).toFloat()
		val avgRender = (renderSum / n).toFloat()

		val colors = palette
		val fontSizePx = kotlin.math.round(11f * scale).coerceAtLeast(10f)
		val now = System.nanoTime()
		val rendererShort = renderer.substringBefore(" | ")
		val forceTextRebuild = cachedParagraphs[0] == null ||
			cachedFontSizePx != fontSizePx ||
			cachedColors[0] != colors.text ||
			cachedColors[1] != colors.muted ||
			cachedTexts[3] != rendererShort
		if (forceTextRebuild || now - lastTextUpdateNanos >= TEXT_REFRESH_INTERVAL_NANOS) {
			if (cachedFontSizePx != fontSizePx) {
				for (i in cachedParagraphs.indices) {
					cachedParagraphs[i]?.close()
					cachedParagraphs[i] = null
				}
			}
			updateLine(0, tr("settings.graphics.fps", "%.0f".format(1000f / avgInterval.coerceAtLeast(0.01f))), fontSizePx, colors.text)
			updateLine(1, tr("overlay.frameTime", "%.1f".format(avgInterval), "%.1f".format(maxInterval)), fontSizePx, colors.muted)
			updateLine(2, tr("overlay.uiThread", "%.1f".format(avgRender), "%.1f".format(maxRender)), fontSizePx, colors.muted)
			updateLine(3, rendererShort, fontSizePx, colors.muted)
			cachedFontSizePx = fontSizePx
			var maxW = 0f
			for (p in cachedParagraphs) {
				if (p != null && p.maxIntrinsicWidth > maxW) maxW = p.maxIntrinsicWidth
			}
			cachedMaxParagraphWidth = kotlin.math.ceil(maxW)
			lastTextUpdateNanos = now
		}

		// Snap every coordinate and stroke to physical device pixels for crisp HiDPI rendering.
		val pad = kotlin.math.round(8f * scale)
		val lineHeight = kotlin.math.round(15f * scale)
		val graphGap = kotlin.math.round(4f * scale)
		val graphHeight = kotlin.math.round(28f * scale)
		val panelWidth = kotlin.math.ceil(maxOf(kotlin.math.round(190f * scale), cachedMaxParagraphWidth + pad * 2f))
		val panelHeight = pad * 2f + lineHeight * 4f + graphHeight + graphGap
		val margin = kotlin.math.round(10f * scale)
		val left = kotlin.math.round(width - panelWidth - margin)
		val top = margin
		val strokePx = kotlin.math.round(scale).coerceAtLeast(1f)
		val halfStroke = strokePx * 0.5f
		val radius = kotlin.math.round(6f * scale)

		val paint = sharedPaint
		paint.mode = org.jetbrains.skia.PaintMode.FILL
		paint.color = colors.background
		canvas.drawRRect(RRect.makeXYWH(left, top, panelWidth, panelHeight, radius), paint)

		paint.mode = org.jetbrains.skia.PaintMode.STROKE
		paint.strokeWidth = strokePx
		paint.color = colors.border
		canvas.drawRRect(
			RRect.makeXYWH(left + halfStroke, top + halfStroke, (panelWidth - strokePx).coerceAtLeast(1f), (panelHeight - strokePx).coerceAtLeast(1f), radius),
			paint,
		)

		paint.mode = org.jetbrains.skia.PaintMode.FILL
		val textX = left + pad
		for (i in 0 until 4) {
			cachedParagraphs[i]?.paint(canvas, textX, top + pad + lineHeight * i)
		}

		val graphTop = top + pad + lineHeight * 4f + graphGap
		val barStep = (panelWidth - pad * 2f) / n.coerceAtLeast(60)
		val barDrawW = maxOf(barStep - scale * 0.5f, scale * 0.5f)
		val ceiling = (median * 2f).coerceAtLeast(0.01f)
		val warnThreshold = median * 1.5f
		val graphBaseX = left + pad
		for (i in 0 until n) {
			val value = stats.intervalAt(i)
			val h = (value / ceiling).coerceIn(0.04f, 1f) * graphHeight
			paint.color = if (value > warnThreshold) colors.warning else colors.accent
			canvas.drawRect(Rect.makeXYWH(graphBaseX + i * barStep, graphTop + graphHeight - h, barDrawW, h), paint)
		}
	}
}
