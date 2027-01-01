/**
 * Interactive timeline canvas for the animation editor handling shortcut commands,
 * wheel zoom/pan, pointer gestures, and GPU-composited playhead presentation.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionHandle
import io.github.psd2live.project.MotionTimelineAids
import io.github.psd2live.project.TimelineMarker
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.MotionTimelineGeometry
import io.github.psd2live.ui.ParameterKeyMarks
import io.github.psd2live.ui.TimelineViewport
import io.github.psd2live.ui.ValueViewport
import io.github.psd2live.ui.state.MotionEditorView
import io.github.psd2live.ui.state.MotionKeyRef
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.buttonBindingOf
import io.github.psd2live.ui.state.wheelBindingOf
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlin.math.abs
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Rect as SkiaRect

/** Where a press on the timeline started, so its drag knows what it is moving. */
private sealed interface TimelinePress {
	data object Ruler : TimelinePress
	data class Key(val ref: MotionKeyRef) : TimelinePress
	data class Handle(val ref: MotionKeyRef, val outgoing: Boolean) : TimelinePress
	data object Empty : TimelinePress
	/** A marker on the ruler: a drag moves it, a click edits it. */
	data class Marker(val marker: TimelineMarker) : TimelinePress
	/** The clip's end on the ruler: a drag sets the loop length. */
	data object LoopEnd : TimelinePress
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Timeline(
	viewModel: PSD2LiveViewModel,
	clip: MotionClip,
	rows: List<MotionCurve>,
	aids: MotionTimelineAids,
	seams: Set<String>,
	parameters: List<Parameter>,
	keyMarks: Map<ParameterId, ParameterKeyMarks>,
	trackScroll: ScrollState,
	windowGpu: WindowGpu?,
	holePrefix: String,
	modifier: Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	val editor = viewModel.motionEditor
	val textMeasurer = rememberTextMeasurer()
	val focusRequester = remember { FocusRequester() }
	val ranges = remember(parameters) { parameters.associate { it.id.raw to it.min..it.max } }
	val compositedTimeline = windowGpu != null && windowGpu.composited.value

	BoxWithConstraints(modifier.background(colors.inputBackground).clip(RoundedCornerShape(0.dp))) {
		val widthPx = constraints.maxWidth.toFloat()
		val heightPx = constraints.maxHeight.toFloat()
		val rulerPx = with(density) { RULER_HEIGHT.toPx() }
		val rowPx = with(density) { ROW_HEIGHT.toPx() }
		val live = remember(clip.id) { TimelineLiveState(TimelineViewport.fit(clip.duration, widthPx)) }
		LaunchedEffect(clip.id, widthPx > 0f) {
			if (widthPx > 0f) {
				live.viewport = TimelineViewport.fit(clip.duration, widthPx)
				live.notifyChanged(windowGpu, compositedTimeline)
			}
		}

		val curvesMode = editor.view == MotionEditorView.CURVES
		val visibleCurves = if (curvesMode) {
			editor.focusedCurve?.let { id -> rows.filter { it.parameterId == id } }?.ifEmpty { null } ?: rows
		} else rows
		val plotTop = rulerPx
		val plotHeight = (heightPx - rulerPx).coerceAtLeast(1f)
		val frozen = aids.frozen
		var editingMarker by remember(clip.id) { mutableStateOf<TimelineMarker?>(null) }

		fun projectRows(activeClip: MotionClip, baseClip: MotionClip, baseRows: List<MotionCurve>): List<MotionCurve> {
			if (activeClip === baseClip) return baseRows
			val byParam = activeClip.curves.associateBy { it.parameterId }
			return baseRows.map { byParam[it.parameterId] ?: it }
		}

		val latestClip by rememberUpdatedState(clip)
		val latestCurvesMode by rememberUpdatedState(curvesMode)
		val latestVisible by rememberUpdatedState(visibleCurves)
		val latestRows by rememberUpdatedState(rows)
		val latestAids by rememberUpdatedState(aids)
		val latestSeams by rememberUpdatedState(seams)
		val latestParameters by rememberUpdatedState(parameters)
		val latestKeyMarks by rememberUpdatedState(keyMarks)
		val latestColors by rememberUpdatedState(colors)
		val latestFrozen by rememberUpdatedState(frozen)
		val latestMarkers by rememberUpdatedState(aids.markers)
		val latestComposited by rememberUpdatedState(compositedTimeline)
		var lastClickNanos by remember { mutableStateOf(0L) }
		var lastClickPosition by remember { mutableStateOf(Offset.Zero) }

		fun snapTime(time: Float) = MotionTimelineGeometry.snap(time, latestClip.fps, editor.snapToFrames)

		fun fitView() {
			live.viewport = TimelineViewport.fit(latestClip.duration, widthPx)
			if (latestCurvesMode) {
				val activeClip = editor.effectiveClip(latestClip)
				val activeVisible = projectRows(activeClip, latestClip, latestVisible)
				val chosen = MotionKeyEditsView.selectedOrAll(activeClip, editor.effectiveSelection(), activeVisible)
				live.valueViewport = ValueViewport.fit(chosen.map { (id, value) -> MotionTimelineGeometry.normalize(value, ranges[id]) })
			}
			live.notifyChanged(windowGpu, latestComposited)
		}

		// The timeline's commands, from a key, a wheel notch or a button click; all of them rebindable in
		// Settings -> Shortcuts (ShortcutScope.TIMELINE). False lets the input through.
		fun runTimelineCommand(action: ShortcutAction?): Boolean {
			when (action) {
				ShortcutAction.MOTION_DELETE_KEYS -> viewModel.deleteSelectedMotionKeys()
				ShortcutAction.MOTION_COPY_KEYS -> viewModel.copySelectedMotionKeys()
				ShortcutAction.MOTION_PASTE_KEYS -> viewModel.pasteMotionKeys()
				ShortcutAction.MOTION_SELECT_ALL -> editor.selection = latestRows.filter { it.parameterId !in latestFrozen }
					.flatMapTo(HashSet()) { curve -> curve.keys.map { MotionKeyRef(curve.parameterId, it.time) } }
				ShortcutAction.MOTION_PLAY_PAUSE -> viewModel.setMotionEditorPlaying(!editor.playing)
				ShortcutAction.MOTION_TOGGLE_AUTO_KEY -> viewModel.toggleMotionAutoKey()
				ShortcutAction.MOTION_KEY_POSE -> viewModel.keyCurrentPose()
				ShortcutAction.MOTION_FIT_VIEW -> fitView()
				ShortcutAction.MOTION_GO_START -> viewModel.setMotionPlayhead(0f)
				ShortcutAction.MOTION_GO_END -> viewModel.setMotionPlayhead(latestClip.duration)
				ShortcutAction.MOTION_PREV_FRAME -> viewModel.setMotionPlayhead(editor.livePlayhead - 1f / latestClip.fps)
				ShortcutAction.MOTION_NEXT_FRAME -> viewModel.setMotionPlayhead(editor.livePlayhead + 1f / latestClip.fps)
				ShortcutAction.MOTION_ADD_MARKER -> viewModel.addMotionMarker()
				ShortcutAction.MOTION_PREV_MARKER -> viewModel.jumpToMotionMarker(forward = false)
				ShortcutAction.MOTION_NEXT_MARKER -> viewModel.jumpToMotionMarker(forward = true)
				ShortcutAction.MOTION_HIDE_SHY -> editor.hideShy = !editor.hideShy
				ShortcutAction.MOTION_CLOSE_LOOP -> viewModel.closeMotionLoop()
				// The track commands act on the focused track.
				ShortcutAction.MOTION_TOGGLE_BOOKMARK -> editor.focusedCurve?.let(viewModel::toggleMotionBookmark)
				ShortcutAction.MOTION_TOGGLE_SHY -> editor.focusedCurve?.let(viewModel::toggleMotionShy)
				ShortcutAction.MOTION_TOGGLE_FREEZE -> editor.focusedCurve?.let(viewModel::toggleMotionFreeze)
				else -> return false
			}
			return true
		}

		val timelineModifier = Modifier.fillMaxSize()
			.focusRequester(focusRequester)
			.focusable()
			.onPreviewKeyEvent { event ->
				if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
				val state = viewModel.state.value
				if (state.keyCapture != null) return@onPreviewKeyEvent false
				runTimelineCommand(state.keymap.match(event, ShortcutScope.TIMELINE))
			}
			// A middle or side button bound to a timeline command fires it.
			.onPointerEvent(PointerEventType.Press) { event ->
				val state = viewModel.state.value
				if (state.keyCapture != null) return@onPointerEvent
				val action = state.keymap.mouseCommand(buttonBindingOf(event.button, event.keyboardModifiers), ShortcutScope.TIMELINE)
				if (runTimelineCommand(action)) event.changes.forEach { it.consume() }
			}
			.onPointerEvent(PointerEventType.Scroll) { event ->
				val change = event.changes.firstOrNull() ?: return@onPointerEvent
				val state = viewModel.state.value
				if (state.keyCapture == null && runTimelineCommand(
						state.keymap.mouseCommand(wheelBindingOf(change.scrollDelta, event.keyboardModifiers), ShortcutScope.TIMELINE),
					)
				) {
					change.consume()
					return@onPointerEvent
				}
				val delta = change.scrollDelta.y
				val mods = event.keyboardModifiers
				when {
					mods.isCtrlPressed || mods.isMetaPressed -> {
						val factor = if (delta < 0) 1.15f else 1f / 1.15f
						if (mods.isShiftPressed && latestCurvesMode) {
							val anchor = live.valueViewport.normalized(change.position.y, plotTop, plotHeight)
							live.valueViewport = live.valueViewport.zoomed(factor, anchor)
						} else live.viewport = live.viewport.zoomed(factor, change.position.x)
						live.notifyChanged(windowGpu, latestComposited)
					}
					mods.isShiftPressed || change.scrollDelta.x != 0f -> {
						live.viewport = live.viewport.panned((if (change.scrollDelta.x != 0f) change.scrollDelta.x else delta) * 40f)
						live.notifyChanged(windowGpu, latestComposited)
					}
					latestCurvesMode -> {
						val shift = delta * 24f * live.valueViewport.perPixel(plotHeight)
						live.valueViewport = ValueViewport(live.valueViewport.low - shift, live.valueViewport.high - shift)
						live.notifyChanged(windowGpu, latestComposited)
					}
					else -> {
						trackScroll.dispatchRawDelta(delta * 40f)
						live.notifyChanged(windowGpu, latestComposited)
					}
				}
				change.consume()
			}
			.pointerInput(rulerPx, rowPx, plotHeight, ranges) {
				awaitEachGesture {
					val down = awaitFirstDown(requireUnconsumed = false)
					focusRequester.requestFocus()
					val mods = currentEvent.keyboardModifiers
					val additive = mods.isShiftPressed
					val toggle = mods.isCtrlPressed || mods.isMetaPressed
					val start = down.position
					val slop = viewConfiguration.touchSlop
					val clipAtPress = latestClip
					val activeClipAtPress = editor.effectiveClip(clipAtPress)
					val activeRowsAtPress = projectRows(activeClipAtPress, clipAtPress, latestRows)
					val activeVisibleAtPress = projectRows(activeClipAtPress, clipAtPress, latestVisible)
					val viewportAtPress = live.viewport
					val valueAtPress = live.valueViewport
					val keyPointsAtPress = computeTimelineKeyPoints(
						viewportAtPress, valueAtPress, activeRowsAtPress, activeVisibleAtPress, latestFrozen,
						ranges, rulerPx, rowPx, plotTop, plotHeight, trackScroll.value.toFloat(), latestCurvesMode,
					)
					val handlesAtPress = computeTimelineHandlePoints(
						viewportAtPress, valueAtPress, activeVisibleAtPress, latestFrozen, editor.effectiveSelection(),
						ranges, plotTop, plotHeight, latestCurvesMode,
					)
					val press = when {
						start.y < rulerPx -> {
							val reach = 5.dp.toPx()
							val marker = latestMarkers.filter { abs(viewportAtPress.x(it.time) - start.x) <= reach }
								.minByOrNull { abs(viewportAtPress.x(it.time) - start.x) }
							when {
								marker != null -> TimelinePress.Marker(marker)
								abs(viewportAtPress.x(clipAtPress.duration) - start.x) <= reach -> TimelinePress.LoopEnd
								else -> TimelinePress.Ruler
							}
						}
						else -> MotionTimelineGeometry.hit(handlesAtPress, start, 7.dp.toPx())
							?.let { (ref, outgoing) -> TimelinePress.Handle(ref, outgoing) }
							?: MotionTimelineGeometry.hit(keyPointsAtPress, start, 7.dp.toPx())?.let { TimelinePress.Key(it) }
							?: TimelinePress.Empty
					}
					var dragging = false
					var anchorTime = 0f

					when (press) {
						TimelinePress.Ruler -> {
							viewModel.beginMotionPlayheadScrub()
							viewModel.scrubMotionPlayhead(snapTime(viewportAtPress.time(start.x)))
						}
						is TimelinePress.Key -> {
							anchorTime = press.ref.time
							val selected = editor.selection.any { it.parameterId == press.ref.parameterId && it.time == press.ref.time }
							editor.selection = when {
								toggle -> if (selected) editor.selection - press.ref else editor.selection + press.ref
								additive -> editor.selection + press.ref
								selected -> editor.selection
								else -> setOf(press.ref)
							}
							editor.focusedCurve = if (latestCurvesMode) editor.focusedCurve else press.ref.parameterId
						}
						else -> Unit
					}

					var released = false
					try {
						while (true) {
							val event = awaitPointerEvent()
							val change = event.changes.firstOrNull { it.id == down.id } ?: break
							if (!change.pressed) { released = true; break }
							val position = change.position
							if (!dragging && MotionTimelineGeometry.isDrag(start, position, slop)) {
								dragging = true
								when (press) {
									is TimelinePress.Key -> if (!toggle) viewModel.beginMotionKeyDrag()
									is TimelinePress.Handle -> viewModel.beginMotionKeyDrag()
									else -> Unit
								}
							}
							if (!dragging && press != TimelinePress.Ruler) continue
							change.consume()
							when (press) {
								TimelinePress.Ruler -> viewModel.scrubMotionPlayhead(snapTime(viewportAtPress.time(position.x)))
								is TimelinePress.Key -> if (!toggle) {
									val dt = snapTime(anchorTime + (position.x - start.x) / viewportAtPress.pxPerSecond) - anchorTime
									val dv = if (latestCurvesMode) -(position.y - start.y) * valueAtPress.perPixel(plotHeight) else 0f
									viewModel.dragMotionKeys(dt, dv, normalized = true)
								}
								is TimelinePress.Handle -> {
									val curve = clipAtPress.curve(press.ref.parameterId) ?: continue
									val index = curve.keys.indexOfFirst(press.ref::matches).takeIf { it >= 0 } ?: continue
									val key = curve.keys[index]
									val other = curve.keys.getOrNull(if (press.outgoing) index + 1 else index - 1) ?: continue
									val span = abs(other.time - key.time).coerceAtLeast(1e-4f)
									val range = ranges[press.ref.parameterId]
									val time = viewportAtPress.time(position.x)
									val value = MotionTimelineGeometry.denormalize(valueAtPress.normalized(position.y, plotTop, plotHeight), range)
									val x = if (press.outgoing) (time - key.time) / span else (key.time - time) / span
									viewModel.dragMotionHandle(press.ref, press.outgoing, MotionHandle(x.coerceIn(0f, 1f), value - key.value))
								}
								TimelinePress.Empty -> {
									live.box = start to position
									live.notifyChanged(windowGpu, latestComposited)
								}
								is TimelinePress.Marker -> {
									live.markerDrag = press.marker.copy(
										time = snapTime(viewportAtPress.time(position.x)).coerceIn(0f, clipAtPress.duration),
									)
									live.notifyChanged(windowGpu, latestComposited)
								}
								TimelinePress.LoopEnd -> {
									live.loopEndDrag = snapTime(viewportAtPress.time(position.x)).coerceIn(0.1f, 600f)
									live.notifyChanged(windowGpu, latestComposited)
								}
							}
						}

						if (!released) return@awaitEachGesture

						when (press) {
							is TimelinePress.Key, is TimelinePress.Handle -> if (dragging) viewModel.endMotionKeyDrag()
							else if (press is TimelinePress.Key && !toggle && !additive) editor.selection = setOf(press.ref)
							TimelinePress.Empty -> {
								val area = live.box
								if (area != null) {
									live.box = null
									live.notifyChanged(windowGpu, latestComposited)
									val picked = MotionTimelineGeometry.boxSelect(keyPointsAtPress, area.first, area.second)
									editor.selection = if (additive || toggle) editor.selection + picked else picked
								} else {
									val now = System.nanoTime()
									val doubleClick = now - lastClickNanos < 400_000_000L && (start - lastClickPosition).getDistance() < 6.dp.toPx()
									lastClickNanos = now
									lastClickPosition = start
									val rowCurve = if (latestCurvesMode) {
										editor.focusedCurve ?: latestVisible.singleOrNull()?.parameterId
									} else {
										val row = ((start.y - rulerPx + trackScroll.value) / rowPx).toInt()
										latestRows.getOrNull(row)?.parameterId
									}
									if (doubleClick && rowCurve != null) {
										val time = snapTime(viewportAtPress.time(start.x))
										val value = if (latestCurvesMode) MotionTimelineGeometry.denormalize(
											valueAtPress.normalized(start.y, plotTop, plotHeight), ranges[rowCurve],
										) else null
										viewModel.setMotionKey(rowCurve, time, value)
									} else if (!additive && !toggle) {
										editor.selection = emptySet()
										if (!latestCurvesMode) editor.focusedCurve = rowCurve
									}
								}
							}
							TimelinePress.Ruler -> Unit
							is TimelinePress.Marker -> {
								val moved = live.markerDrag
								live.markerDrag = null
								live.notifyChanged(windowGpu, latestComposited)
								if (dragging && moved != null) viewModel.updateMotionMarker(moved)
								else {
									viewModel.setMotionPlayhead(press.marker.time)
									editingMarker = press.marker
								}
							}
							TimelinePress.LoopEnd -> {
								val length = live.loopEndDrag
								live.loopEndDrag = null
								live.notifyChanged(windowGpu, latestComposited)
								if (dragging && length != null && length != clipAtPress.duration)
									viewModel.updateMotionClipProperties(clipAtPress.id) { it.copy(duration = length) }
							}
						}
					} finally {
						if (press == TimelinePress.Ruler) viewModel.endMotionPlayheadScrub()
						viewModel.cancelMotionKeyDrag()
						val clearedOverlay = live.box != null || live.markerDrag != null || live.loopEndDrag != null
						live.box = null
						live.markerDrag = null
						live.loopEndDrag = null
						if (clearedOverlay) live.notifyChanged(windowGpu, latestComposited)
					}
				}
			}

		if (compositedTimeline) {
			val resources = remember { TimelineSkiaResources() }
			val latestFocusedCurve by rememberUpdatedState(editor.focusedCurve)
			val latestView by rememberUpdatedState(editor.view)
			fun drawTimelineWithPlayhead(canvas: SkiaCanvas, width: Float, height: Float, d: Float, fs: Float, fillBg: Boolean) {
				val drawColors = latestColors
				if (fillBg) {
					resources.bgPaint.color = drawColors.inputBackground.toSkiaArgb()
					canvas.drawRect(SkiaRect.makeWH(width, height), resources.bgPaint)
				}
				val baseClip = latestClip
				val activeClip = editor.effectiveClip(baseClip)
				val activeRows = projectRows(activeClip, baseClip, latestRows)
				val activeSelection = editor.effectiveSelection()
				val vp = live.viewport
				val vvp = live.valueViewport
				val activeBox = live.box
				val activeMarkerDrag = live.markerDrag
				val activeLoopEndDrag = live.loopEndDrag
				val scrollVal = trackScroll.value
				val inCurves = latestCurvesMode
				val activeAids = latestAids
				val activeSeams = latestSeams
				val focused = latestFocusedCurve
				val viewMode = latestView
				val activeKeyMarks = latestKeyMarks
				val activeParameters = latestParameters
				val staticKey = TimelineStaticKey(
					activeClip, activeRows, activeAids, activeSeams, vp, vvp, activeSelection, focused,
					viewMode, scrollVal, activeBox, activeMarkerDrag, activeLoopEndDrag, inCurves, activeKeyMarks, drawColors,
				)
				resources.staticCache.draw(canvas, width, height, d, fs, staticKey) {
					drawTimelineStaticLayer(
						activeClip, activeRows, activeAids, activeSeams, vp, vvp, activeSelection, focused,
						inCurves, scrollVal.toFloat(), activeBox, activeMarkerDrag, activeLoopEndDrag,
						activeParameters, activeKeyMarks, ranges, rulerPx, rowPx, plotTop, plotHeight,
						textMeasurer, typography, drawColors,
					)
				}
				val px = vp.x(editor.livePlayhead)
				if (px in -2f..width + 2f) {
					val accentArgb = drawColors.accent.toSkiaArgb()
					resources.playheadStrokePaint.color = accentArgb
					resources.playheadStrokePaint.strokeWidth = 1.5f * d
					canvas.drawLine(px, 0f, px, height, resources.playheadStrokePaint)
					val headHalfW = 5f * d
					val headShoulderY = rulerPx - 7f * d
					val path = resources.ensurePlayheadPath(px, headHalfW, headShoulderY, rulerPx)
					resources.playheadFillPaint.color = accentArgb
					canvas.drawPath(path, resources.playheadFillPaint)
				}
			}
			LiveCompositedHole(
				modifier = timelineModifier,
				gpu = windowGpu,
				viewId = "$holePrefix:timeline",
				enabled = true,
				closeables = resources,
				onFallbackDraw = {
					drawIntoCanvas { canvas ->
						drawTimelineWithPlayhead(canvas.skiaCanvas, size.width, size.height, this.density, fontScale, fillBg = false)
					}
				},
				onSkiaDraw = { canvas, w, h, d, fs ->
					drawTimelineWithPlayhead(canvas, w, h, d, fs, fillBg = true)
				},
			)
		} else {
			Canvas(timelineModifier) {
				// Subscribe software fallback draw to live viewport/drag/draft versions without recomposing Timeline.
				val ignoredLive = live.fallbackVersion + editor.liveDraftFallbackTick
				if (ignoredLive < 0L) return@Canvas
				val activeClip = editor.effectiveClip(clip)
				val activeRows = projectRows(activeClip, clip, rows)
				val vp = live.viewport
				drawTimelineStaticLayer(
					activeClip, activeRows, aids, seams, vp, live.valueViewport, editor.effectiveSelection(),
					editor.focusedCurve, curvesMode, trackScroll.value.toFloat(), live.box, live.markerDrag,
					live.loopEndDrag, parameters, keyMarks, ranges, rulerPx, rowPx, plotTop, plotHeight,
					textMeasurer, typography, colors,
				)
				// Playhead.
				val px = vp.x(editor.playhead)
				if (px in -2f..size.width + 2f) {
					drawLine(colors.accent, Offset(px, 0f), Offset(px, size.height), 1.5.dp.toPx())
					val head = Path().apply {
						moveTo(px - 5.dp.toPx(), 0f); lineTo(px + 5.dp.toPx(), 0f)
						lineTo(px + 5.dp.toPx(), rulerPx - 7.dp.toPx()); lineTo(px, rulerPx); lineTo(px - 5.dp.toPx(), rulerPx - 7.dp.toPx()); close()
					}
					drawPath(head, colors.accent)
				}
			}
		}
		editingMarker?.let { marker ->
			Box(Modifier.offset { IntOffset(live.viewport.x(marker.time).toInt(), rulerPx.toInt()) }) {
				MarkerEditor(viewModel, marker, clip) {
					editingMarker = null
					focusRequester.requestFocus()
				}
			}
		}
	}
}
