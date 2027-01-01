/** Shared Skia paint helpers, shelf-atlas lifecycle base, and key/thumb drawing primitives for parameter controls. */
package io.github.psd2live.ui.views

import androidx.compose.ui.layout.LayoutCoordinates
import io.github.psd2live.render.SkiaShelfAtlas
import io.github.psd2live.render.SkiaShelfAtlasRegistry
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.ui.components.SliderKeyMark
import io.github.psd2live.ui.components.SliderKeyShape
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import kotlin.math.abs

private const val RESIZE_SETTLE_NS = 120_000_000L

internal const val PARAM_TRACK_ATLAS_NS = "param_tracks"
internal const val PARAM_PAD_ATLAS_NS = "param_pads"
internal const val PARAM_RING_ATLAS_NS = "param_rings"

internal fun mulArgbAlpha(argb: Int, factor: Float): Int {
	if (factor >= 0.99f) return argb
	val a = (((argb ushr 24) and 0xFF) * factor + 0.5f).toInt().coerceIn(0, 255)
	return (a shl 24) or (argb and 0x00FFFFFF)
}

/** Crisp small corner radius for blend-shape squares so they read distinctly from circular keyform dots. */
internal fun blendKeyCornerRadius(halfSize: Float, density: Float): Float =
	(halfSize * 0.14f).coerceAtMost(0.75f * density)

internal fun blendThumbCornerRadius(halfSize: Float, density: Float): Float =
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

/** Shared native Skia paints and resize-aware shelf-atlas lifecycle for parameter control painters. */
internal abstract class DirectParameterSkiaResources(
	private val atlasNamespace: String,
) : AutoCloseable {
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
	val strokePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
	val whitePaint = SkiaPaint().apply {
		isAntiAlias = true
		color = 0xFFFFFFFF.toInt()
	}
	val layerPaint = SkiaPaint()
	protected val atlasKey = Any()
	private var boundAtlas: SkiaShelfAtlas? = null
	private var lastObservedW = 0
	private var lastObservedH = 0
	private var lastSizeChangeNs = 0L

	protected fun invalidateAtlasEntry() {
		boundAtlas?.invalidate(atlasKey)
	}

	/**
	 * Tracks panel resize settling and binds the per-window shelf atlas when safe to bake.
	 * Returns `null` when GPU context is unavailable or while resizing is active.
	 */
	protected fun acquireAtlas(gpu: WindowGpu?, wPx: Int, hPx: Int, isResizing: Boolean): SkiaShelfAtlas? {
		val nowNs = System.nanoTime()
		if (lastObservedW != 0 && (wPx != lastObservedW || hPx != lastObservedH)) {
			lastSizeChangeNs = nowNs
		}
		lastObservedW = wPx
		lastObservedH = hPx
		val activeResize = isResizing || (lastSizeChangeNs != 0L && (nowNs - lastSizeChangeNs) < RESIZE_SETTLE_NS)
		val skia = gpu?.activeSkiaContext ?: return null
		if (activeResize) return null
		val atlas = SkiaShelfAtlasRegistry.forWindow(gpu, atlasNamespace)
		atlas.beginFrame(skia, gpu.renderTurnCount.get())
		if (boundAtlas !== atlas) {
			boundAtlas?.invalidate(atlasKey)
			boundAtlas = atlas
		}
		return atlas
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

/** Optional opaque background fill and group alpha layer wrapper for static parameter backdrops. */
internal inline fun drawParameterBackdropSurface(
	canvas: SkiaCanvas,
	width: Float,
	height: Float,
	fillBg: Boolean,
	holeBgArgb: Int,
	needAlphaLayer: Boolean,
	drawAlpha: Float,
	bgPaint: SkiaPaint,
	layerPaint: SkiaPaint,
	drawContent: () -> Unit,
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
		drawContent()
	} finally {
		if (needAlphaLayer) canvas.restore()
	}
}

/** Draws a single parameter keyform dot or blend-shape rounded square with optional hover halo and highlight ring. */
internal fun drawParameterKeyMark(
	canvas: SkiaCanvas,
	cx: Float,
	cy: Float,
	keyR: Float,
	density: Float,
	shape: SliderKeyShape,
	highlighted: Boolean,
	hovered: Boolean,
	fillPaint: SkiaPaint,
	strokePaint: SkiaPaint,
	panelBgArgb: Int,
	keyFillArgb: Int,
	keyStrokeArgb: Int,
	accentHaloArgb: Int,
	relatedKeyArgb: Int,
	relatedHaloArgb: Int,
) {
	val r = if (hovered) keyR * 1.35f else keyR
	if (hovered) {
		fillPaint.color = if (highlighted) relatedHaloArgb else accentHaloArgb
		canvas.drawCircle(cx, cy, r * 1.8f, fillPaint)
	}
	when (shape) {
		SliderKeyShape.Circle -> {
			if (highlighted) {
				fillPaint.color = panelBgArgb
				canvas.drawCircle(cx, cy, r + density, fillPaint)
				fillPaint.color = relatedKeyArgb
				canvas.drawCircle(cx, cy, r, fillPaint)
			} else {
				fillPaint.color = keyFillArgb
				canvas.drawCircle(cx, cy, r, fillPaint)
				strokePaint.color = keyStrokeArgb
				canvas.drawCircle(cx, cy, r, strokePaint)
			}
		}
		SliderKeyShape.Square -> {
			val cr = blendKeyCornerRadius(r, density)
			val rr = SkiaRRect.makeXYWH(cx - r, cy - r, r * 2f, r * 2f, cr)
			if (highlighted) {
				val outer = r + density
				fillPaint.color = panelBgArgb
				canvas.drawRRect(SkiaRRect.makeXYWH(cx - outer, cy - outer, outer * 2f, outer * 2f, cr), fillPaint)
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

/** Draws the live parameter thumb (circle or rounded square) with inner dot when resting on a keyed value. */
internal fun drawParameterThumb(
	canvas: SkiaCanvas,
	cx: Float,
	cy: Float,
	keyR: Float,
	density: Float,
	thumbShape: SliderKeyShape,
	enabled: Boolean,
	onKey: Boolean,
	onHighlightedKey: Boolean,
	isRepeat: Boolean,
	fillPaint: SkiaPaint,
	whitePaint: SkiaPaint,
	keyFillArgb: Int,
	relatedKeyArgb: Int,
	normalThumbArgb: Int,
	repeatThumbArgb: Int,
	disabledArgb: Int,
	alphaFactor: Float,
) {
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
			canvas.drawCircle(cx, cy, outerR, fillPaint)
			if (enabled && onKey) {
				whitePaint.color = innerColor
				canvas.drawCircle(cx, cy, keyR, whitePaint)
			}
		}
		SliderKeyShape.Square -> {
			val cr = blendThumbCornerRadius(outerR, density)
			canvas.drawRRect(SkiaRRect.makeXYWH(cx - outerR, cy - outerR, outerR * 2f, outerR * 2f, cr), fillPaint)
			if (enabled && onKey) {
				val icr = blendKeyCornerRadius(keyR, density)
				whitePaint.color = innerColor
				canvas.drawRRect(SkiaRRect.makeXYWH(cx - keyR, cy - keyR, keyR * 2f, keyR * 2f, icr), whitePaint)
			}
		}
	}
}
