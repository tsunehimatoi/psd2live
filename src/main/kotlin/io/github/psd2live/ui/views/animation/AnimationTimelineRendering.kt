/**
 * Dopesheet/curve plotting, static timeline layer rendering, hit-point projection,
 * and marker editor popup for the animation timeline canvas.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionInterpolation
import io.github.psd2live.core.MotionClips
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MotionTimelineAids
import io.github.psd2live.project.TimelineAidsEdits
import io.github.psd2live.project.TimelineMarker
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.MotionTimelineGeometry
import io.github.psd2live.ui.ParameterKeyMarks
import io.github.psd2live.ui.TimelineViewport
import io.github.psd2live.ui.ValueViewport
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.TreeContextMenu
import io.github.psd2live.ui.state.MotionKeyRef
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.theme.ToolTypography
import io.github.psd2live.ui.theme.handCursor
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round
import kotlinx.coroutines.delay

/** A frozen track's keys stay where they are: they cannot be picked. */
internal fun computeTimelineKeyPoints(
	vp: TimelineViewport,
	vvp: ValueViewport,
	activeRows: List<MotionCurve>,
	activeVisible: List<MotionCurve>,
	frozenMap: Map<String, Float>,
	ranges: Map<String, ClosedFloatingPointRange<Float>>,
	rulerPx: Float,
	rowPx: Float,
	plotTop: Float,
	plotHeight: Float,
	scrollY: Float,
	inCurvesMode: Boolean,
): List<Pair<MotionKeyRef, Offset>> = if (inCurvesMode) {
	activeVisible.filter { it.parameterId !in frozenMap }.flatMap { curve ->
		val range = ranges[curve.parameterId]
		curve.keys.map { key ->
			MotionKeyRef(curve.parameterId, key.time) to Offset(
				vp.x(key.time),
				vvp.y(MotionTimelineGeometry.normalize(key.value, range), plotTop, plotHeight),
			)
		}
	}
} else {
	activeRows.flatMapIndexed { index, curve ->
		if (curve.parameterId in frozenMap) return@flatMapIndexed emptyList()
		val y = rulerPx + index * rowPx + rowPx / 2f - scrollY
		curve.keys.map { key -> MotionKeyRef(curve.parameterId, key.time) to Offset(vp.x(key.time), y) }
	}
}

/** Bezier handles of the selected keys, as (ref, outgoing) to position. */
internal fun computeTimelineHandlePoints(
	vp: TimelineViewport,
	vvp: ValueViewport,
	activeVisible: List<MotionCurve>,
	frozenMap: Map<String, Float>,
	selection: Set<MotionKeyRef>,
	ranges: Map<String, ClosedFloatingPointRange<Float>>,
	plotTop: Float,
	plotHeight: Float,
	inCurvesMode: Boolean,
): List<Pair<Pair<MotionKeyRef, Boolean>, Offset>> {
	if (!inCurvesMode) return emptyList()
	return activeVisible.filter { it.parameterId !in frozenMap }.flatMap { curve ->
		val range = ranges[curve.parameterId]
		fun point(time: Float, value: Float) = Offset(
			vp.x(time),
			vvp.y(MotionTimelineGeometry.normalize(value, range), plotTop, plotHeight),
		)
		curve.keys.withIndex().flatMap { (i, key) ->
			val ref = MotionKeyRef(curve.parameterId, key.time)
			if (selection.none { it == ref || (it.parameterId == ref.parameterId && it.matches(key)) }) return@flatMap emptyList()
			buildList {
				val next = curve.keys.getOrNull(i + 1)
				if (next != null && key.interpolation == MotionInterpolation.BEZIER) {
					val (c1, _) = MotionClips.controlPoints(key, next)
					add((ref to true) to point(c1.first, c1.second))
				}
				val prev = curve.keys.getOrNull(i - 1)
				if (prev != null && prev.interpolation == MotionInterpolation.BEZIER) {
					val (_, c2) = MotionClips.controlPoints(prev, key)
					add((ref to false) to point(c2.first, c2.second))
				}
			}
		}
	}
}

internal fun DrawScope.drawTimelineStaticLayer(
	activeClip: MotionClip,
	activeRows: List<MotionCurve>,
	activeAids: MotionTimelineAids,
	activeSeams: Set<String>,
	vp: TimelineViewport,
	vvp: ValueViewport,
	activeSelection: Set<MotionKeyRef>,
	focusedCurve: String?,
	inCurvesMode: Boolean,
	scrollY: Float,
	activeBox: Pair<Offset, Offset>?,
	activeMarkerDrag: TimelineMarker?,
	activeLoopEndDrag: Float?,
	activeParameters: List<Parameter>,
	activeKeyMarks: Map<ParameterId, ParameterKeyMarks>,
	ranges: Map<String, ClosedFloatingPointRange<Float>>,
	rulerPx: Float,
	rowPx: Float,
	plotTop: Float,
	plotHeight: Float,
	textMeasurer: TextMeasurer,
	typography: ToolTypography,
	drawColors: ToolColors,
) {
	val activeVisible = if (inCurvesMode) {
		focusedCurve?.let { id -> activeRows.filter { it.parameterId == id } }?.ifEmpty { null } ?: activeRows
	} else activeRows
	val curveIdx = activeClip.curves.withIndex().associate { it.value.parameterId to it.index }
	val activeFrozen = activeAids.frozen
	val activeMarkers = activeAids.markers.map { marker -> activeMarkerDrag?.takeIf { it.id == marker.id } ?: marker }
	val endX = vp.x(activeLoopEndDrag ?: activeClip.duration)
	val zeroX = vp.x(0f)
	// Outside the clip's span.
	if (zeroX > 0f) drawRect(drawColors.windowBackground.copy(alpha = 0.55f), Offset(0f, rulerPx), Size(zeroX, size.height))
	if (endX < size.width) drawRect(drawColors.windowBackground.copy(alpha = 0.55f), Offset(endX, rulerPx), Size(size.width - endX, size.height))

	val major = MotionTimelineGeometry.majorStep(vp.pxPerSecond)
	val minor = MotionTimelineGeometry.minorStep(major)
	val t0 = vp.time(0f)
	val t1 = vp.time(size.width)
	// Frame grid once frames are far enough apart to see.
	val framePx = vp.pxPerSecond / activeClip.fps
	if (framePx >= 8f) for (t in MotionTimelineGeometry.ticks(t0, t1, 1f / activeClip.fps)) {
		val x = vp.x(t)
		drawLine(drawColors.divider.copy(alpha = 0.35f), Offset(x, rulerPx), Offset(x, size.height), 1f)
	}
	for (t in MotionTimelineGeometry.ticks(t0, t1, major)) {
		val x = vp.x(t)
		drawLine(drawColors.divider, Offset(x, rulerPx), Offset(x, size.height), 1f)
	}

	clipRect(top = rulerPx) {
		val ghost = activeClip.duration.takeIf { activeClip.loop }
		if (inCurvesMode) drawCurves(
			activeClip, activeVisible, curveIdx, ranges, vp, vvp, plotTop, plotHeight, activeSelection, drawColors.textPrimary, drawColors.divider,
			activeFrozen, ghost, activeParameters.filter { it.repeat && ranges.containsKey(it.id.raw) }.mapTo(HashSet()) { it.id.raw },
		)
		else drawDopesheet(
			activeRows, curveIdx, vp, rulerPx, rowPx, scrollY, activeSelection, focusedCurve, drawColors.textPrimary, drawColors.textMuted, drawColors.selection,
			activeFrozen.keys, activeSeams, ghost, drawColors.warning,
		)
		// Markers run down the plot as faint rules.
		for (marker in activeMarkers) {
			val x = vp.x(marker.time)
			if (x in 0f..size.width) drawLine(
				motionCurveColor(marker.color).copy(alpha = 0.45f), Offset(x, rulerPx), Offset(x, size.height), 1f,
				pathEffect = PathEffect.dashPathEffect(floatArrayOf(2f, 3f)),
			)
		}
		if (inCurvesMode) for (curve in activeVisible) {
			val marks = activeKeyMarks[ParameterId(curve.parameterId)]?.allKeys.orEmpty()
			val color = motionCurveColor(curveIdx[curve.parameterId] ?: 0)
			for (value in marks) {
				val y = vvp.y(MotionTimelineGeometry.normalize(value, ranges[curve.parameterId]), plotTop, plotHeight)
				drawLine(
					color.copy(alpha = 0.35f), Offset(0f, y), Offset(size.width, y), 1f,
					pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 5f)),
				)
				val label = textMeasurer.measure(
					"${curve.parameterId}: ${"%.2f".format(value)}",
					typography.monoSmall.copy(fontSize = 9.sp, color = color),
				)
				drawText(label, topLeft = Offset(4.dp.toPx(), y - label.size.height))
			}
		}
		if (inCurvesMode) for ((pair, point) in computeTimelineHandlePoints(vp, vvp, activeVisible, activeFrozen, activeSelection, ranges, plotTop, plotHeight, true)) {
			val (ref, _) = pair
			val curve = activeClip.curve(ref.parameterId) ?: continue
			val key = curve.keys.firstOrNull(ref::matches) ?: continue
			val anchor = Offset(vp.x(key.time), vvp.y(MotionTimelineGeometry.normalize(key.value, ranges[ref.parameterId]), plotTop, plotHeight))
			drawLine(drawColors.textMuted, anchor, point, 1f)
			drawCircle(drawColors.panelBackground, 3.5.dp.toPx(), point)
			drawCircle(drawColors.accent, 3.5.dp.toPx(), point, style = Stroke(1.2.dp.toPx()))
		}
		activeBox?.let { (a, b) ->
			val topLeft = Offset(minOf(a.x, b.x), minOf(a.y, b.y))
			val boxSize = Size(abs(a.x - b.x), abs(a.y - b.y))
			drawRect(drawColors.accent.copy(alpha = 0.12f), topLeft, boxSize)
			drawRect(drawColors.accent, topLeft, boxSize, style = Stroke(1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f))))
		}
	}

	// Ruler.
	drawRect(drawColors.panelElevated, Offset.Zero, Size(size.width, rulerPx))
	drawLine(drawColors.divider, Offset(0f, rulerPx), Offset(size.width, rulerPx), 1f)
	for (t in MotionTimelineGeometry.ticks(t0, t1, minor)) {
		val x = vp.x(t)
		drawLine(drawColors.textMuted.copy(alpha = 0.5f), Offset(x, rulerPx - 4.dp.toPx()), Offset(x, rulerPx), 1f)
	}
	val labelStyle = typography.monoSmall.copy(fontSize = 9.sp, color = drawColors.textMuted)
	for (t in MotionTimelineGeometry.ticks(t0, t1, major)) {
		val x = vp.x(t)
		drawLine(drawColors.textMuted, Offset(x, rulerPx - 8.dp.toPx()), Offset(x, rulerPx), 1f)
		val layout = textMeasurer.measure(MotionTimelineGeometry.formatTime(t, major), labelStyle)
		drawText(layout, topLeft = Offset(x + 3.dp.toPx(), 1.dp.toPx()))
	}
	// A loop's span: a band along the ruler's foot from the start to the end it wraps at.
	if (activeClip.loop) drawRect(
		drawColors.accent.copy(alpha = 0.26f),
		Offset(zeroX.coerceAtLeast(0f), rulerPx - 3.dp.toPx()),
		Size((endX.coerceAtMost(size.width) - zeroX.coerceAtLeast(0f)).coerceAtLeast(0f), 3.dp.toPx()),
	)
	if (endX in 0f..size.width) {
		drawLine(drawColors.warning, Offset(endX, 0f), Offset(endX, size.height), if (activeLoopEndDrag != null) 2.5f else 1.5f)
		// The grip that drags the end.
		drawRect(drawColors.warning, Offset(endX - 2.dp.toPx(), 2.dp.toPx()), Size(4.dp.toPx(), rulerPx - 6.dp.toPx()))
	}
	// Markers: a flag on the ruler, its label beside it.
	for (marker in activeMarkers) {
		val x = vp.x(marker.time)
		if (x < -40f || x > size.width) continue
		val tint = motionCurveColor(marker.color)
		val flag = Path().apply {
			moveTo(x, 2.dp.toPx()); lineTo(x + 7.dp.toPx(), 5.dp.toPx()); lineTo(x, 8.dp.toPx()); close()
		}
		drawLine(tint, Offset(x, 2.dp.toPx()), Offset(x, rulerPx), 1.5f)
		drawPath(flag, tint)
		if (marker.label.isNotEmpty()) {
			val layout = textMeasurer.measure(marker.label, typography.monoSmall.copy(fontSize = 9.sp, color = drawColors.textPrimary), maxLines = 1)
			drawRect(drawColors.panelElevated, Offset(x + 8.dp.toPx(), 1.dp.toPx()), Size(layout.size.width + 2f, layout.size.height.toFloat()))
			drawText(layout, topLeft = Offset(x + 9.dp.toPx(), 1.dp.toPx()))
		}
	}
}

/** A marker's label, colour and time, and its deletion; each change saves at once. */
@Composable
internal fun MarkerEditor(viewModel: PSD2LiveViewModel, marker: TimelineMarker, clip: MotionClip, onDismiss: () -> Unit) {
	val colors = LocalToolColors.current
	var label by remember(marker.id) { mutableStateOf(marker.label) }
	var shown by remember(marker.id) { mutableStateOf(marker) }
	fun save(next: TimelineMarker) {
		shown = next
		viewModel.updateMotionMarker(next)
	}
	// Stepping the time writes once it settles, not once per step: each write is a saved-data edit.
	var time by remember(marker.id) { mutableStateOf(marker.time) }
	LaunchedEffect(time) {
		if (time == shown.time) return@LaunchedEffect
		delay(350)
		save(shown.copy(time = time))
	}
	TreeContextMenu(
		expanded = true,
		onDismissRequest = {
			if (label != shown.label || time != shown.time) save(shown.copy(label = label, time = time))
			onDismiss()
		},
		minWidth = 200.dp,
		maxWidth = 240.dp,
	) {
		Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
				ToolbarLabel(tr("animation.editor.marker.label"))
				CompactTextField(
					value = label,
					onValueChange = { label = it.take(TimelineAidsEdits.MAX_LABEL).filterNot(Char::isISOControl) },
					placeholder = tr("animation.editor.marker.untitled"),
					onCommit = { save(shown.copy(label = label)) },
					modifier = Modifier.weight(1f),
					height = 22.dp,
				)
			}
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
				ToolbarLabel(tr("animation.editor.time"))
				CompactNumberSpinner(
					value = time.toDouble(),
					onValueChange = { time = it.toFloat().coerceIn(0f, clip.duration) },
					min = 0.0,
					max = clip.duration.toDouble(),
					step = 1.0 / clip.fps,
					decimals = 3,
					unit = "s",
					height = 22.dp,
					modifier = Modifier.width(88.dp),
				)
			}
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
				ToolbarLabel(tr("animation.editor.marker.color"))
				for (index in 0 until TimelineAidsEdits.COLORS) {
					val chosen = index == shown.color
					Box(
						Modifier.size(14.dp).clip(CircleShape).background(motionCurveColor(index))
							.border(BorderStroke(if (chosen) 2.dp else 0.dp, if (chosen) colors.textPrimary else Color.Transparent), CircleShape)
							.handCursor()
							.clickable(interactionSource = null, indication = null) { save(shown.copy(color = index)) },
					)
				}
			}
			CompactButton(
				text = tr("animation.editor.marker.delete"),
				onClick = { viewModel.deleteMotionMarker(marker.id); onDismiss() },
				danger = true,
				height = 22.dp,
			)
		}
	}
}

private fun DrawScope.drawDopesheet(
	curves: List<MotionCurve>,
	curveIndex: Map<String, Int>,
	vp: TimelineViewport,
	rulerPx: Float,
	rowPx: Float,
	scroll: Float,
	selection: Set<MotionKeyRef>,
	focused: String?,
	selectedColor: Color,
	idleColor: Color,
	focusFill: Color,
	frozen: Set<String>,
	seams: Set<String>,
	/** A looping clip's duration: the keys of the cycles either side show faintly. */
	ghost: Float?,
	warning: Color,
) {
	val radius = 5.dp.toPx()
	curves.forEachIndexed { index, curve ->
		val top = rulerPx + index * rowPx - scroll
		if (top > size.height || top + rowPx < rulerPx) return@forEachIndexed
		if (curve.parameterId == focused) drawRect(focusFill.copy(alpha = 0.45f), Offset(0f, top), Size(size.width, rowPx))
		else if (index % 2 == 1) drawRect(Color.Black.copy(alpha = 0.06f), Offset(0f, top), Size(size.width, rowPx))
		drawLine(Color.Black.copy(alpha = 0.12f), Offset(0f, top + rowPx), Offset(size.width, top + rowPx), 1f)
		val y = top + rowPx / 2f
		val isFrozen = curve.parameterId in frozen
		val color = motionCurveColor(curveIndex[curve.parameterId] ?: index).let { if (isFrozen) it.copy(alpha = 0.4f) else it }
		// A frozen track is hatched: it holds one value whatever its keys say.
		if (isFrozen) {
			var x = -rowPx
			while (x < size.width) {
				drawLine(idleColor.copy(alpha = 0.18f), Offset(x, top + rowPx), Offset(x + rowPx, top), 1f)
				x += 6.dp.toPx()
			}
		}
		// A bar where the value changes between keys, none where it holds.
		for ((a, b) in curve.keys.zipWithNext()) {
			if (a.value == b.value) continue
			drawLine(color.copy(alpha = color.alpha * 0.45f), Offset(vp.x(a.time), y), Offset(vp.x(b.time), y), 3.dp.toPx())
		}
		if (ghost != null) for (shift in listOf(-ghost, ghost)) for (key in curve.keys) {
			val at = key.time + shift
			// The clip's own span shows its own keys.
			if (at > -1e-4f && at < ghost + 1e-4f) continue
			drawKey(key.interpolation, Offset(vp.x(at), y), radius * 0.8f, color.copy(alpha = color.alpha * 0.3f), null)
		}
		for (key in curve.keys) {
			val selected = selection.any { it.parameterId == curve.parameterId && it.matches(key) }
			drawKey(key.interpolation, Offset(vp.x(key.time), y), radius, if (selected) selectedColor else color, if (selected) color else idleColor.copy(alpha = 0.6f))
		}
		// A loop that jumps at its seam: a warning tick where it wraps.
		if (ghost != null && curve.parameterId in seams) {
			val x = vp.x(ghost)
			drawLine(warning, Offset(x - 3.dp.toPx(), y - 4.dp.toPx()), Offset(x + 3.dp.toPx(), y + 4.dp.toPx()), 2.dp.toPx())
		}
	}
}

private fun DrawScope.drawCurves(
	clip: MotionClip,
	curves: List<MotionCurve>,
	curveIndex: Map<String, Int>,
	ranges: Map<String, ClosedFloatingPointRange<Float>>,
	vp: TimelineViewport,
	values: ValueViewport,
	top: Float,
	height: Float,
	selection: Set<MotionKeyRef>,
	selectedColor: Color,
	gridColor: Color,
	frozen: Map<String, Float>,
	/** A looping clip's duration: the cycles either side show faintly. */
	ghost: Float?,
	/** Repeating parameters: each whole turn of a shown one's range gets a rule, and its cycles go on by their turns. */
	repeating: Set<String>,
) {
	val turns = curves.any { it.parameterId in repeating }
	// Parameter minimum, middle and maximum.
	for (level in listOf(0f, 0.5f, 1f)) {
		val y = values.y(level, top, height)
		drawLine(
			gridColor, Offset(0f, y), Offset(size.width, y), 1f,
			pathEffect = if (level == 0.5f) PathEffect.dashPathEffect(floatArrayOf(4f, 4f)) else null,
		)
	}
	if (turns) for (level in floor(values.low).toInt()..ceil(values.high).toInt()) {
		if (level == 0 || level == 1) continue
		val y = values.y(level.toFloat(), top, height)
		drawLine(gridColor.copy(alpha = 0.6f), Offset(0f, y), Offset(size.width, y), 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(2f, 4f)))
	}
	val step = 2f
	for (curve in curves) {
		val range = ranges[curve.parameterId]
		val frozenValue = frozen[curve.parameterId]
		val color = motionCurveColor(curveIndex[curve.parameterId] ?: 0).let { if (frozenValue != null) it.copy(alpha = 0.4f) else it }
		if (frozenValue != null) {
			val y = values.y(MotionTimelineGeometry.normalize(frozenValue, range), top, height)
			drawLine(color.copy(alpha = 1f), Offset(0f, y), Offset(size.width, y), 1.4.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 3f)))
		}
		if (ghost != null) {
			// The neighbouring cycles, where the loop wraps; a spin's cycles each start the turns on its last ended.
			val spun = if (curve.parameterId in repeating && range != null && range.endInclusive > range.start) {
				val span = range.endInclusive - range.start
				round((MotionClips.sample(curve, ghost) - MotionClips.sample(curve, 0f)) / span) * span
			} else 0f
			val ghostPath = Path()
			var x = 0f
			var pen = false
			while (x <= size.width + step) {
				val t = vp.time(x)
				if (t < 0f || t > ghost) {
					val wrapped = ((t % ghost) + ghost) % ghost
					val cycle = floor(t / ghost)
					val y = values.y(MotionTimelineGeometry.normalize(MotionClips.sample(curve, wrapped) + cycle * spun, range), top, height)
					if (pen) ghostPath.lineTo(x, y) else ghostPath.moveTo(x, y)
					pen = true
				} else pen = false
				x += step
			}
			drawPath(ghostPath, color.copy(alpha = color.alpha * 0.3f), style = Stroke(1.2.dp.toPx()))
		}
		val path = Path()
		val from = vp.time(0f).coerceAtLeast(0f)
		val to = vp.time(size.width).coerceAtMost(clip.duration)
		var x = vp.x(from)
		var first = true
		while (x <= vp.x(to) + step) {
			val t = vp.time(x).coerceIn(from, to)
			val y = values.y(MotionTimelineGeometry.normalize(MotionClips.sample(curve, t), range), top, height)
			if (first) path.moveTo(x, y) else path.lineTo(x, y)
			first = false
			x += step
		}
		val hasSelection = selection.any { it.parameterId == curve.parameterId }
		drawPath(path, color, style = Stroke(if (hasSelection) 2.dp.toPx() else 1.4.dp.toPx()))
		for (key in curve.keys) {
			val selected = selection.any { it.parameterId == curve.parameterId && it.matches(key) }
			val at = Offset(vp.x(key.time), values.y(MotionTimelineGeometry.normalize(key.value, range), top, height))
			drawKey(key.interpolation, at, 4.5.dp.toPx(), if (selected) selectedColor else color, if (selected) color else null)
		}
	}
}
