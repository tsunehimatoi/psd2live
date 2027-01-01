/**
 * Shared layout constants, palette helpers, key glyphs, Skia resource holders,
 * and non-snapshot live viewport state for the animation timeline editor.
 */
package io.github.psd2live.ui.views

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionInterpolation
import io.github.psd2live.core.MotionClips
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MotionTimelineAids
import io.github.psd2live.project.TimelineMarker
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.ui.TimelineViewport
import io.github.psd2live.ui.ValueViewport
import io.github.psd2live.ui.state.MotionEditorView
import io.github.psd2live.ui.state.MotionKeyRef
import io.github.psd2live.ui.theme.ToolColors
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.Path as SkiaPath
import org.jetbrains.skia.PathBuilder as SkiaPathBuilder

internal val ROW_HEIGHT = 22.dp
internal val RULER_HEIGHT = 20.dp

/** Distinct hues for curves, cycled by track index. */
private val CURVE_COLORS = listOf(
	Color(0xFF5B9BF0), Color(0xFFE8A33D), Color(0xFF5DBB7A), Color(0xFFE0648A),
	Color(0xFF9B7FE0), Color(0xFF44B8C4), Color(0xFFD7C44A), Color(0xFFE07A52),
)

internal fun motionCurveColor(index: Int): Color = CURVE_COLORS[index.mod(CURVE_COLORS.size)]

internal fun builtinMotionTitle(name: String): String = tr("export.motion.${name.replaceFirstChar(Char::lowercase)}")

/** A key's mark: a diamond for linear, a circle for Bezier, a square for stepped (hollow when inverse). */
internal fun DrawScope.drawKey(interpolation: MotionInterpolation, at: Offset, radius: Float, fill: Color, outline: Color?) {
	when (interpolation) {
		MotionInterpolation.LINEAR -> {
			val path = Path().apply {
				moveTo(at.x, at.y - radius); lineTo(at.x + radius, at.y); lineTo(at.x, at.y + radius); lineTo(at.x - radius, at.y); close()
			}
			drawPath(path, fill)
			if (outline != null) drawPath(path, outline, style = Stroke(1.dp.toPx()))
		}
		MotionInterpolation.BEZIER -> {
			drawCircle(fill, radius * 0.9f, at)
			if (outline != null) drawCircle(outline, radius * 0.9f, at, style = Stroke(1.dp.toPx()))
		}
		MotionInterpolation.STEPPED, MotionInterpolation.INVERSE_STEPPED -> {
			val side = radius * 1.5f
			val topLeft = Offset(at.x - side / 2f, at.y - side / 2f)
			if (interpolation == MotionInterpolation.STEPPED) drawRect(fill, topLeft, Size(side, side))
			else drawRect(fill, topLeft, Size(side, side), style = Stroke(1.5.dp.toPx()))
			if (outline != null) drawRect(outline, topLeft, Size(side, side), style = Stroke(1.dp.toPx()))
		}
	}
}

/** Selection helpers the view needs beyond the view model's edits. */
internal object MotionKeyEditsView {
	/** (parameter, value) of the selected keys, or of every key of [visible] when none is selected. */
	fun selectedOrAll(clip: MotionClip, selection: Set<MotionKeyRef>, visible: List<MotionCurve>): List<Pair<String, Float>> {
		val picked = clip.curves.flatMap { curve ->
			curve.keys.filter { key -> selection.any { it.parameterId == curve.parameterId && it.matches(key) } }.map { curve.parameterId to it.value }
		}
		if (picked.isNotEmpty()) return picked
		return visible.flatMap { curve ->
			val sampled = (0..40).map { i -> curve.parameterId to MotionClips.sample(curve, clip.duration * i / 40f) }
			curve.keys.map { curve.parameterId to it.value } + sampled
		}
	}
}

/**
 * Non-snapshot live timeline viewport and pointer-overlay state.
 *
 * Pan, zoom, marquee box selection, marker drag, and loop-end drag mutate volatile fields here and
 * request a GPU redraw directly so the surrounding Compose window stays idle (zero recomposition).
 */
internal class TimelineLiveState(
	initialViewport: TimelineViewport,
	initialValueViewport: ValueViewport = ValueViewport(),
) {
	@Volatile var viewport: TimelineViewport = initialViewport
	@Volatile var valueViewport: ValueViewport = initialValueViewport
	@Volatile var box: Pair<Offset, Offset>? = null
	@Volatile var markerDrag: TimelineMarker? = null
	@Volatile var loopEndDrag: Float? = null
	@Volatile var version: Long = 0L
		private set
	var fallbackVersion: Long by mutableLongStateOf(0L)
		private set

	fun notifyChanged(gpu: WindowGpu?, composited: Boolean) {
		version++
		if (composited && gpu != null) {
			gpu.requestRedraw()
		} else {
			fallbackVersion++
		}
	}
}

/** Reusable Skia background paint and monospace numeric value painter for live-composited readouts. */
internal class MonoValueSkiaResources(fontSizeSp: Float) : AutoCloseable {
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val painter = SkiaMonoValuePainter(fontSizeSp = fontSizeSp, fixedDecimals = 2, alignEnd = true)

	override fun close() {
		painter.close()
		bgPaint.close()
	}
}

internal data class TimelineStaticKey(
	val clip: MotionClip,
	val rows: List<MotionCurve>,
	val aids: MotionTimelineAids,
	val seams: Set<String>,
	val viewport: TimelineViewport,
	val valueViewport: ValueViewport,
	val selection: Set<MotionKeyRef>,
	val focusedCurve: String?,
	val view: MotionEditorView,
	val trackScroll: Int,
	val box: Pair<Offset, Offset>?,
	val markerDrag: TimelineMarker?,
	val loopEndDrag: Float?,
	val curvesMode: Boolean,
	val keyMarks: Any?,
	val colors: ToolColors,
)

internal class TimelineSkiaResources : AutoCloseable {
	val staticCache = SkiaStaticLayerCache()
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val playheadStrokePaint = SkiaPaint().apply {
		isAntiAlias = true
		mode = SkiaPaintMode.STROKE
	}
	val playheadFillPaint = SkiaPaint().apply { isAntiAlias = true }
	private val playheadBuilder = SkiaPathBuilder()
	private var cachedPlayheadPath: SkiaPath? = null
	private var lastPx = Float.NaN
	private var lastHalfW = Float.NaN
	private var lastShoulderY = Float.NaN
	private var lastRulerPx = Float.NaN

	fun ensurePlayheadPath(px: Float, headHalfW: Float, headShoulderY: Float, rulerPx: Float): SkiaPath {
		val existing = cachedPlayheadPath
		if (existing != null &&
			px == lastPx &&
			headHalfW == lastHalfW &&
			headShoulderY == lastShoulderY &&
			rulerPx == lastRulerPx
		) {
			return existing
		}
		existing?.close()
		playheadBuilder.reset()
		playheadBuilder.moveTo(px - headHalfW, 0f)
		playheadBuilder.lineTo(px + headHalfW, 0f)
		playheadBuilder.lineTo(px + headHalfW, headShoulderY)
		playheadBuilder.lineTo(px, rulerPx)
		playheadBuilder.lineTo(px - headHalfW, headShoulderY)
		playheadBuilder.closePath()
		return playheadBuilder.snapshot().also {
			cachedPlayheadPath = it
			lastPx = px
			lastHalfW = headHalfW
			lastShoulderY = headShoulderY
			lastRulerPx = rulerPx
		}
	}

	override fun close() {
		staticCache.close()
		cachedPlayheadPath?.close()
		cachedPlayheadPath = null
		playheadBuilder.close()
		playheadFillPaint.close()
		playheadStrokePaint.close()
		bgPaint.close()
	}
}
