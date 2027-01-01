/** Interactive pendulum editor canvas and runtime state for live physics auditioning and tuning. */
package io.github.psd2live.ui.views.physics

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.PhysicsEngine
import io.github.psd2live.core.PhysicsAudition
import io.github.psd2live.core.PhysicsAuditionFrame
import io.github.psd2live.core.PhysicsResponse
import io.github.psd2live.algorithms.physics.PhysicsSourceType
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.previewPanelState
import io.github.psd2live.ui.state.FramePacer
import io.github.psd2live.ui.state.frameIntervalNanos
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.LiveSkiaFonts
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.toSkiaArgb
import io.github.psd2live.util.runBestEffort
import java.awt.Cursor
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import org.jetbrains.skia.Font as SkiaFont
import org.jetbrains.skia.FontEdging as SkiaFontEdging
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PathEffect as SkiaPathEffect
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.TextLine as SkiaTextLine

/** What a press on the pendulum grabs. */
internal sealed interface PendulumHandle {
	/** A vertex of the rest pose: drag it up or down for its segment's length. */
	data class Length(val segment: Int) : PendulumHandle
	/** An output's label at the side: drop it level with another vertex to read that segment. */
	data class Label(val output: Int) : PendulumHandle
	/** The edge of the selected output's range fan: drag it to widen or narrow the range. */
	data class Range(val output: Int) : PendulumHandle
}

/** What the pendulum canvas keeps between frames. */
internal class PendulumRuntime {
	/** The same selected-group audition the physics_audition tools run, so both swing and fit alike. */
	val audition = PhysicsAudition()
	@Volatile var outputs: Map<String, Float> = emptyMap()
	/** Where each handle was last drawn, for hit testing, in drawing order (last on top). */
	@Volatile var handles: List<Pair<PendulumHandle, Offset>> = emptyList()
	/** Rest vertices as last drawn, root first. */
	@Volatile var rest: List<Offset> = emptyList()
	/** Each output's pivot and the direction its angle is measured from, as last drawn. */
	@Volatile var pivots: Map<Int, Pair<Offset, Offset>> = emptyMap()
	@Volatile var active: PendulumHandle? = null
	@Volatile var hovered: PendulumHandle? = null
	/** The scale kept while anything is dragged, so the pendulum does not rescale under the pointer. */
	@Volatile var frozenScale = 0f
	@Volatile var pointer = Offset.Zero
	/** The vertex a dragged output label would read if dropped now. */
	@Volatile var dropVertex: Int? = null
	/**
	 * Per output index, how far its swing has reached toward the parameter's end since the last reset
	 * (1 = exactly), refreshed without Compose snapshot churn: Cubism Editor's maximum output.
	 */
	@Volatile var peaks: Map<Int, Float> = emptyMap()
		private set
	@Volatile var peaksVersion: Long = 0L
		private set
	private var peaksAt = 0L

	/** Non-composited / software fallback Compose invalidation ticks (never written when composited). */
	internal var fallbackPeaksTick by mutableLongStateOf(0L)
	internal var fallbackHoverTick by mutableLongStateOf(0L)
	internal var fallbackDraftTick by mutableLongStateOf(0L)

	/**
	 * Live draft edited during pendulum Length/Range drags and physics slider drags so [audition],
	 * sliders, and [ResponseGraph] update at full frame rate without committing on every pointer move.
	 */
	@Volatile private var groupId: String? = null
	@Volatile private var committedSetting: RigPhysicsEdit? = null
	@Volatile private var draftStartSetting: RigPhysicsEdit? = null
	@Volatile var draftSetting: RigPhysicsEdit? = null
		private set
	@Volatile private var pendingCommit: RigPhysicsEdit? = null
	@Volatile private var pendingCommitAtNanos: Long = 0L
	@Volatile var isDrafting: Boolean = false
		private set
	@Volatile var draftVersion: Long = 0L
		private set
	@Volatile private var auditionRanges: Map<String, PhysicsEngine.Range> = emptyMap()
	@Volatile private var auditionFps: Int = 60

	/** Non-snapshot stream of the active setting (committed or live draft) for background [ResponseGraph] evaluation. */
	internal val liveSettingFlow = MutableStateFlow<RigPhysicsEdit?>(null)

	@Volatile internal var latestResponseKey: Triple<RigPhysicsEdit, Map<String, PhysicsEngine.Range>, Int>? = null
	@Volatile internal var latestResponseTrace: PhysicsResponse.Trace? = null

	fun currentSetting(fallback: RigPhysicsEdit): RigPhysicsEdit =
		draftSetting?.takeIf { it.id == fallback.id }
			?: pendingCommit?.takeIf { it.id == fallback.id }
			?: fallback

	fun syncCommitted(setting: RigPhysicsEdit, ranges: Map<String, PhysicsEngine.Range>, fps: Int) {
		auditionRanges = ranges
		auditionFps = fps
		if (groupId != setting.id) {
			groupId = setting.id
			committedSetting = setting
			draftStartSetting = null
			draftSetting = null
			pendingCommit = null
			pendingCommitAtNanos = 0L
			isDrafting = false
			latestResponseKey = null
			latestResponseTrace = null
			peaks = emptyMap()
			peaksVersion++
			peaksAt = 0L
			draftVersion++
		} else if (!isDrafting) {
			if (pendingCommit != null && (setting == pendingCommit || setting != committedSetting)) {
				pendingCommit = null
				draftSetting = null
				draftVersion++
			}
			committedSetting = setting
		}
		val activeSetting = currentSetting(setting)
		runCatching { audition.configure(activeSetting, ranges, fps) }.onFailure { audition.clear() }
		if (liveSettingFlow.value != activeSetting) liveSettingFlow.value = activeSetting
	}

	fun beginDraft(base: RigPhysicsEdit) {
		val start = pendingCommit?.takeIf {
			it.id == base.id && System.nanoTime() - pendingCommitAtNanos < 500_000_000L
		} ?: base
		draftStartSetting = start
		draftSetting = start
		isDrafting = true
		draftVersion++
	}

	fun updateDraft(composited: Boolean = SkiaGpu.hasActiveCompositor(), change: (RigPhysicsEdit) -> RigPhysicsEdit): Boolean {
		val current = draftSetting ?: committedSetting ?: return false
		val next = runCatching { change(current) }.getOrNull() ?: return false
		if (next == current) return false
		draftSetting = next
		draftVersion++
		val ranges = auditionRanges
		if (ranges.isNotEmpty()) {
			runBestEffort("PendulumRuntime.updateDraft") { audition.configure(next, ranges, auditionFps) }
		}
		liveSettingFlow.value = next
		if (composited) SkiaGpu.requestAllRedraws() else fallbackDraftTick++
		return true
	}

	fun finishDraft(commit: (RigPhysicsEdit) -> Unit, composited: Boolean = SkiaGpu.hasActiveCompositor()) {
		val finalDraft = draftSetting
		val start = draftStartSetting
		isDrafting = false
		draftStartSetting = null
		if (finalDraft != null && start != null && finalDraft != start) {
			pendingCommit = finalDraft
			pendingCommitAtNanos = System.nanoTime()
			draftSetting = null
			draftVersion++
			commit(finalDraft)
		} else {
			draftSetting = null
			draftVersion++
			val base = pendingCommit ?: committedSetting
			if (base != null && liveSettingFlow.value != base) liveSettingFlow.value = base
		}
		if (composited) SkiaGpu.requestAllRedraws() else fallbackDraftTick++
	}

	fun cachedResponseReach(setting: RigPhysicsEdit, ranges: Map<String, PhysicsEngine.Range>, fps: Int): Map<Int, Float>? {
		val key = latestResponseKey ?: return null
		val trace = latestResponseTrace ?: return null
		return if (key.first == setting && key.second == ranges && key.third == fps) trace.reach else null
	}

	fun resetPeaks(composited: Boolean = SkiaGpu.hasActiveCompositor()) {
		audition.resetPeaks()
		peaks = emptyMap()
		peaksVersion++
		if (composited) SkiaGpu.requestAllRedraws() else fallbackPeaksTick++
	}

	/** Reads the audition's peaks into [peaks] without Compose snapshot churn, at most every 100 ms. */
	fun publishPeaks(now: Long, frame: PhysicsAuditionFrame, composited: Boolean = true) {
		if (now - peaksAt < 100_000_000L) return
		peaksAt = now
		if (frame.peaks != peaks) {
			peaks = frame.peaks
			peaksVersion++
			if (!composited) fallbackPeaksTick++
		}
	}

	val setting: RigPhysicsEdit? get() = draftSetting ?: audition.frameOrNull()?.setting
}

/** Where the pendulum hangs in a canvas of [width] x [height]: pixels per unit and the plumb line. */
internal fun pendulumScale(setting: RigPhysicsEdit, width: Float, height: Float): Float {
	val total = setting.totalLength.coerceAtLeast(0.01f)
	// Leave room for the root's travel at a full-range sideways input, and for the swing itself.
	val travel = setting.normalization.positionMax * setting.inputs.filter { it.type == PhysicsSourceType.X }.sumOf { it.weight.toDouble() }.toFloat() / 100f
	val byHeight = (height - PENDULUM_TOP - PENDULUM_BOTTOM) / total
	val byWidth = (width * PENDULUM_AREA / 2f - 10f) / (abs(travel) + total * 0.45f)
	return minOf(byHeight, byWidth).coerceAtLeast(0.5f)
}

internal const val PENDULUM_TOP = 22f

internal const val PENDULUM_BOTTOM = 24f

/** The share of the canvas width the pendulum swings in; the output labels take the rest. */
internal const val PENDULUM_AREA = 0.6f

internal const val MIN_ARC = 0.035f

internal const val MAX_ARC = 2.9f

/**
 * The selected pendulum. Solid is the live strand under the model's inputs; dashed is its rest pose,
 * hanging from the live root, with a ring per vertex. Dragging a ring sets that segment's length; each
 * output's label at the side shows its live value and can be dropped level with another vertex; a selected
 * output shows the fan of angles over which its parameter runs end to end, with a handle on its edge.
 * Dragging anywhere else pulls the model the way Cubism's viewer does, and letting go eases it back. The
 * view is mirrored so the root follows the pointer.
 */
@Composable
internal fun PendulumEditor(
	viewModel: PSD2LiveViewModel,
	state: PSD2LiveState,
	runtime: PendulumRuntime,
	setting: RigPhysicsEdit,
	ranges: Map<String, PhysicsEngine.Range>,
	selectedSegment: Int?,
	selectedOutput: Int?,
	label: (String) -> String,
	onSelectSegment: (Int?) -> Unit,
	onSelectOutput: (Int?) -> Unit,
	edit: ((RigPhysicsEdit) -> RigPhysicsEdit) -> Unit,
	commitSetting: (RigPhysicsEdit) -> Unit = { viewModel.putPhysicsGroup(it) },
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val measurer = rememberTextMeasurer(cacheSize = 32)
	val fps = state.rigEdits.physicsFps
	val windowGpu = rememberWindowGpu()
	val compositedPanel = windowGpu != null && windowGpu.composited.value
	val holeViewId = remember { "pendulum@${pendulumHoleSeq.incrementAndGet()}" }
	// A retuned pendulum keeps swinging from where it is; a group the audition cannot run shows nothing.
	remember(setting, ranges, fps) {
		runtime.syncCommitted(setting, ranges, fps)
	}
	// The inputs are the pose the preview shows, frame for frame; the edit pose while it holds still.
	val previewState = state.previewPanelState()
	val staticValues = previewState.parameterValues
	val inputScratch = remember { HashMap<String, Float>(32) }
	val inputs by rememberUpdatedState {
		// The frame and open motion the sliders show; authoring clears the frame part, never the motion's curves.
		inputScratch.clear()
		for ((id, v) in staticValues) {
			val r = ranges[id.raw] ?: continue
			if (v.isFinite()) inputScratch[id.raw] = v.coerceIn(minOf(r.min, r.max), maxOf(r.min, r.max))
		}
		val live = viewModel.livePose.value
		// The audition applies the drag itself and takes only values within a known parameter's range.
		for ((id, v) in live) {
			val r = ranges[id.raw] ?: continue
			if (v.isFinite()) inputScratch[id.raw] = v.coerceIn(minOf(r.min, r.max), maxOf(r.min, r.max))
		}
		if (viewModel.hasActiveParameterScrub()) {
			viewModel.forEachScrubValue { id, v ->
				val r = ranges[id.raw] ?: return@forEachScrubValue
				if (v.isFinite()) inputScratch[id.raw] = v.coerceIn(minOf(r.min, r.max), maxOf(r.min, r.max))
			}
		}
		inputScratch
	}
	val editBy by rememberUpdatedState(edit)
	val commitBy by rememberUpdatedState(commitSetting)
	val latestRanges by rememberUpdatedState(ranges)
	val latestWindowGpu by rememberUpdatedState(windowGpu)
	val latestComposited by rememberUpdatedState(compositedPanel)
	val selectSegment by rememberUpdatedState(onSelectSegment)
	val selectOutput by rememberUpdatedState(onSelectOutput)
	val segmentSelected by rememberUpdatedState(selectedSegment)
	val outputSelected by rememberUpdatedState(selectedOutput)
	var tick by remember { mutableLongStateOf(0L) }
	var cursorId by remember { mutableIntStateOf(Cursor.HAND_CURSOR) }
	fun cursorFor(handle: PendulumHandle?): Int = when (handle) {
		is PendulumHandle.Length -> Cursor.N_RESIZE_CURSOR
		is PendulumHandle.Label -> Cursor.MOVE_CURSOR
		is PendulumHandle.Range -> Cursor.CROSSHAIR_CURSOR
		null -> Cursor.HAND_CURSOR
	}
	fun syncCursor(handle: PendulumHandle?) {
		val next = cursorFor(handle)
		if (cursorId != next) cursorId = next
	}

	LaunchedEffect(fps, windowGpu, compositedPanel) {
		var last = 0L
		val pacer = FramePacer(frameIntervalNanos(fps))
		if (compositedPanel) {
			kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
				while (true) {
					val now = windowGpu.awaitFrame()
					if (!pacer.due(now)) continue
					val dt = if (last == 0L) 0f else ((now - last) / 1e9f).coerceAtMost(0.1f)
					last = now
					if (dt > 0f && runtime.audition.frameOrNull() != null) {
						val frame = runtime.audition.step(inputs(), dt)
						runtime.outputs = frame.outputs
						runtime.publishPeaks(now, frame, composited = true)
					}
					windowGpu.requestRedraw()
				}
			}
		} else {
			while (true) withFrameNanos { now ->
				if (!pacer.due(now)) return@withFrameNanos
				val dt = if (last == 0L) 0f else ((now - last) / 1e9f).coerceAtMost(0.1f)
				last = now
				if (dt > 0f && runtime.audition.frameOrNull() != null) {
					val frame = runtime.audition.step(inputs(), dt)
					runtime.outputs = frame.outputs
					runtime.publishPeaks(now, frame, composited = false)
				}
				tick = now
			}
		}
	}

	fun hit(p: Offset, radius: Float): PendulumHandle? =
		runtime.handles.lastOrNull { (handle, at) -> handle !is PendulumHandle.Label && (at - p).getDistance() < radius }?.first
			?: runtime.handles.lastOrNull { (handle, at) -> handle is PendulumHandle.Label && p.x >= at.x - 8f && abs(p.y - at.y) < 9f }?.first

	Box(
		modifier = Modifier.fillMaxWidth().height(230.dp).clip(RoundedCornerShape(3.dp)).background(colors.inputBackground)
			.border(BorderStroke(1.dp, colors.border), RoundedCornerShape(3.dp)),
	) {
		val pointerModifier = Modifier.fillMaxSize().padding(1.dp)
			.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(cursorId)))
			.pointerInput(Unit) {
				awaitEachGesture {
					val down = awaitFirstDown()
					val start = runtime.setting ?: return@awaitEachGesture
					val handle = hit(down.position, 10.dp.toPx())
					val slop = viewConfiguration.touchSlop
					val w = size.width.toFloat()
					val h = size.height.toFloat()
					runtime.frozenScale = pendulumScale(start, w, h)
					runtime.pointer = down.position
					var moved = false
					var startedDraft = false
					try {
						do {
							val event = awaitPointerEvent()
							val change = event.changes.firstOrNull { it.id == down.id } ?: break
							if (!change.pressed) break
							val p = change.position
							runtime.pointer = p
							if (!moved && (p - down.position).getDistance() > slop) {
								moved = true
								// A drag edits the handle it began on; a drag from empty space pulls the model.
								if (handle != null) {
									runtime.active = handle
									syncCursor(handle)
									if (handle is PendulumHandle.Length || handle is PendulumHandle.Range) {
										runtime.beginDraft(start)
										startedDraft = true
									}
									latestWindowGpu?.requestRedraw()
									if (!latestComposited) runtime.fallbackHoverTick++
								}
							}
							if (moved) when (handle) {
								// Only sideways: the pull turns the head and body, as a horizontal drag in Cubism's viewer.
								null -> runtime.audition.target(((p.x - down.position.x) / (w * 0.35f)).coerceIn(-1f, 1f), 0f)
								is PendulumHandle.Length -> {
									val above = runtime.rest.getOrNull(handle.segment) ?: break
									val length = round1(((p.y - above.y) / runtime.frozenScale).coerceIn(0.2f, 200f))
									runtime.updateDraft(composited = latestComposited) { s ->
										if (s.segments.getOrNull(handle.segment)?.length == length) s
										else s.copy(segments = s.segments.mapIndexed { i, g -> if (i == handle.segment) g.copy(length = length) else g })
									}
								}
								is PendulumHandle.Range -> {
									val o = start.outputs.getOrNull(handle.output) ?: break
									val (pivot, along) = runtime.pivots[handle.output] ?: break
									val v = p - pivot
									val angle = abs(atan2(along.x * v.y - along.y * v.x, along.x * v.x + along.y * v.y)).coerceIn(MIN_ARC, MAX_ARC)
									val scale = round2(halfRange(latestRanges[o.parameter]) / angle)
									runtime.updateDraft(composited = latestComposited) { s ->
										if (s.outputs.getOrNull(handle.output)?.scale == scale) s
										else s.copy(outputs = s.outputs.mapIndexed { i, x -> if (i == handle.output) x.copy(scale = scale) else x })
									}
								}
								is PendulumHandle.Label -> {
									val nextDrop = nearestVertex(runtime.rest, p.y)
									if (runtime.dropVertex != nextDrop) {
										runtime.dropVertex = nextDrop
										if (!latestComposited) runtime.fallbackHoverTick++
									}
									latestWindowGpu?.requestRedraw()
								}
							}
							change.consume()
						} while (true)
					} finally {
						when {
							!moved -> when (handle) {
								// A click selects: a vertex (again for all), an output (again for none), or nothing.
								is PendulumHandle.Length -> selectSegment(if (segmentSelected == handle.segment) null else handle.segment)
								is PendulumHandle.Label -> selectOutput(if (outputSelected == handle.output) null else handle.output)
								is PendulumHandle.Range -> Unit
								null -> selectOutput(null)
							}
							startedDraft -> runtime.finishDraft(commitBy, composited = latestComposited)
							handle is PendulumHandle.Label -> {
								// Dropped: the output reads the vertex it was level with from now on.
								val vertex = runtime.dropVertex
								if (vertex != null) editBy { s -> s.copy(outputs = s.outputs.mapIndexed { i, x -> if (i == handle.output) x.copy(vertex = vertex) else x }) }
							}
						}
						runtime.active = null
						runtime.dropVertex = null
						syncCursor(runtime.hovered)
						runtime.audition.release()
						latestWindowGpu?.requestRedraw()
						if (!latestComposited) runtime.fallbackHoverTick++
					}
				}
			}
			.pointerInput(Unit) {
				awaitPointerEventScope {
					while (true) {
						val event = awaitPointerEvent()
						if (event.type == PointerEventType.Exit) {
							if (runtime.hovered != null) {
								runtime.hovered = null
								syncCursor(runtime.active)
								latestWindowGpu?.requestRedraw()
								if (!latestComposited) runtime.fallbackHoverTick++
							}
							continue
						}
						if (event.type != PointerEventType.Move || runtime.active != null) continue
						val next = hit(event.changes.first().position, 10.dp.toPx())
						if (next != runtime.hovered) {
							runtime.hovered = next
							syncCursor(next)
							latestWindowGpu?.requestRedraw()
							if (!latestComposited) runtime.fallbackHoverTick++
						}
					}
				}
			}

		if (compositedPanel) {
			val resources = remember { PendulumSkiaResources() }
			val labelBy = { paramId: String -> label(paramId) }
			val latestLabel by rememberUpdatedState(labelBy)
			val inputBgArgb = colors.inputBackground.toSkiaArgb()
			val borderArgb = colors.border.toSkiaArgb()
			val borderFadeArgb = colors.border.copy(alpha = 0.6f).toSkiaArgb()
			val restDashArgb = colors.textMuted.copy(alpha = 0.5f).toSkiaArgb()
			val accentArgb = colors.accent.toSkiaArgb()
			val accentFadeArgb = colors.accent.copy(alpha = 0.5f).toSkiaArgb()
			val textPrimaryArgb = colors.textPrimary.toSkiaArgb()
			val textMutedArgb = colors.textMuted.toSkiaArgb()
			val windowBgArgb = colors.windowBackground.copy(alpha = 0.85f).toSkiaArgb()

			fun paintPendulumSkia(canvas: org.jetbrains.skia.Canvas, w: Float, h: Float, d: Float, fs: Float, fillBg: Boolean) {
				if (fillBg) {
					resources.fillPaint.color = inputBgArgb
					canvas.drawRect(SkiaRect.makeWH(w, h), resources.fillPaint)
				}
				val strand = runtime.audition.frameOrNull() ?: return
				val s = strand.setting
				val k = if (runtime.active != null && runtime.frozenScale > 0f) runtime.frozenScale else pendulumScale(s, w, h)
				val cx = w * PENDULUM_AREA / 2f
				val handles = ArrayList<Pair<PendulumHandle, Offset>>(8)
				val focus = runtime.active ?: runtime.hovered
				val segSel = segmentSelected
				val outSel = outputSelected
				val rangeMap = latestRanges

				fun live(i: Int) = Offset(cx - strand.x[i] * k, PENDULUM_TOP + (strand.y[i] - strand.y[0]) * k)
				val root = live(0)

				resources.strokePaint.pathEffect = null
				resources.strokePaint.strokeWidth = 1f
				resources.strokePaint.color = borderArgb
				canvas.drawLine(cx, 0f, cx, h, resources.strokePaint)
				resources.strokePaint.color = borderFadeArgb
				canvas.drawLine(0f, PENDULUM_TOP, w * PENDULUM_AREA, PENDULUM_TOP, resources.strokePaint)

				var y = root.y
				val rest = ArrayList<Offset>(s.segments.size + 1)
				rest.add(root)
				for (g in s.segments) {
					y += g.length * k
					rest.add(Offset(root.x, y))
				}
				runtime.rest = rest

				resources.strokePaint.color = restDashArgb
				resources.strokePaint.strokeWidth = 1.2f
				resources.strokePaint.pathEffect = resources.dashEffect
				canvas.drawLine(rest.first().x, rest.first().y, rest.last().x, rest.last().y, resources.strokePaint)
				resources.strokePaint.pathEffect = null

				if (segSel != null && segSel + 1 < rest.size) {
					resources.strokePaint.color = accentFadeArgb
					resources.strokePaint.strokeWidth = 3f
					canvas.drawLine(rest[segSel].x, rest[segSel].y, rest[segSel + 1].x, rest[segSel + 1].y, resources.strokePaint)
				}

				val pivots = HashMap<Int, Pair<Offset, Offset>>()
				s.outputs.forEachIndexed { j, o ->
					if (o.vertex !in 1 until strand.size) return@forEachIndexed
					val pivot = live(o.vertex - 1)
					val along = if (o.vertex >= 2) (pivot - live(o.vertex - 2)).let { it / it.getDistance().coerceAtLeast(1e-3f) } else Offset(0f, 1f)
					pivots[j] = pivot to along
					if (j != outSel || o.type != PhysicsSourceType.ANGLE) return@forEachIndexed
					val angle = (halfRange(rangeMap[o.parameter]) / abs(o.scale).coerceAtLeast(1e-3f)).coerceIn(MIN_ARC, MAX_ARC)
					val radius = s.segments[o.vertex - 1].length * k * 0.85f
					val alongAngle = atan2(along.y, along.x)
					val base = Math.toDegrees(alongAngle.toDouble()).toFloat()
					val degrees = Math.toDegrees(angle.toDouble()).toFloat()
					val color = outputColor(j)
					resources.fillPaint.color = color.copy(alpha = 0.16f).toSkiaArgb()
					canvas.drawArc(
						pivot.x - radius, pivot.y - radius,
						pivot.x + radius, pivot.y + radius,
						base - degrees, degrees * 2f, true, resources.fillPaint,
					)
					resources.strokePaint.color = color.copy(alpha = 0.8f).toSkiaArgb()
					resources.strokePaint.strokeWidth = 1.2f
					for (side in -1..1 step 2) {
						val a = alongAngle + side * angle
						canvas.drawLine(pivot.x, pivot.y, pivot.x + cos(a) * radius, pivot.y + sin(a) * radius, resources.strokePaint)
					}
					val edge = Offset(pivot.x + cos(alongAngle - angle) * radius, pivot.y + sin(alongAngle - angle) * radius)
					resources.fillPaint.color = color.toSkiaArgb()
					canvas.drawCircle(edge.x, edge.y, if (focus == PendulumHandle.Range(j)) 6f else 4.5f, resources.fillPaint)
					handles += PendulumHandle.Range(j) to edge
				}
				runtime.pivots = pivots

				// Live strand.
				resources.strokePaint.color = textPrimaryArgb
				resources.strokePaint.strokeWidth = 2f
				for (i in 1 until strand.size) {
					val a = live(i - 1)
					val b = live(i)
					canvas.drawLine(a.x, a.y, b.x, b.y, resources.strokePaint)
				}
				resources.fillPaint.color = accentArgb
				for (i in 1 until strand.size) {
					val p = live(i)
					canvas.drawCircle(p.x, p.y, 4.5f, resources.fillPaint)
				}
				resources.fillPaint.color = textPrimaryArgb
				canvas.drawCircle(root.x, root.y, 4f, resources.fillPaint)

				// Rings on the rest pose.
				for (i in 1 until rest.size) {
					val segIndex = i - 1
					val at = rest[i]
					val handle = PendulumHandle.Length(segIndex)
					val on = focus == handle || segSel == segIndex
					resources.strokePaint.color = if (on) accentArgb else textMutedArgb
					resources.strokePaint.strokeWidth = if (on) 2f else 1.3f
					canvas.drawCircle(at.x, at.y, if (focus == handle) 7f else 5.5f, resources.strokePaint)
					handles += handle to at
				}

				// Output labels at the side.
				val labelLeft = w * PENDULUM_AREA + 6f
				val labelWidth = (w - labelLeft - 6f).coerceAtLeast(20f)
				val maxTextW = (labelWidth - 14f).coerceAtLeast(1f)
				val labelFont = resources.ensureLabelFont(9.5f * d * fs)
				resources.textPaint.color = textPrimaryArgb
				val stacked = resources.stackedScratch
				stacked.clear()
				s.outputs.forEachIndexed { j, o ->
					if (o.vertex >= strand.size) return@forEachIndexed
					val handle = PendulumHandle.Label(j)
					val dragging = runtime.active == handle
					val row = (stacked[o.vertex] ?: 0).also { stacked[o.vertex] = it + 1 }
					val anchorY = if (dragging) runtime.pointer.y else rest[o.vertex].y + row * 26f
					val color = outputColor(j)
					val colorArgb = color.toSkiaArgb()
					val chosen = j == outSel
					if (!dragging) {
						val lv = live(o.vertex)
						resources.strokePaint.color = color.copy(alpha = 0.5f).toSkiaArgb()
						resources.strokePaint.strokeWidth = 1f
						canvas.drawLine(lv.x, lv.y, labelLeft, anchorY, resources.strokePaint)
					}
					val boxTop = anchorY - 11f
					resources.fillPaint.color = if (chosen || focus == handle) color.copy(alpha = 0.22f).toSkiaArgb() else windowBgArgb
					canvas.drawRRect(SkiaRRect.makeXYWH(labelLeft, boxTop, labelWidth, 22f, 3f), resources.fillPaint)
					resources.fillPaint.color = colorArgb
					canvas.drawCircle(labelLeft + 6f, boxTop + 6f, 3.5f, resources.fillPaint)

					val rawText = latestLabel(o.parameter)
					val line = resources.labelLine(rawText, maxTextW, labelFont)
					if (line != null) {
						canvas.drawTextLine(line, labelLeft + 12f, boxTop - labelFont.metrics.ascent - 0.5f, resources.textPaint)
					}

					val range = rangeMap[o.parameter]
					val v = runtime.outputs[o.parameter] ?: range?.default ?: 0f
					val f = ((v - (range?.default ?: 0f)) / halfRange(range)).coerceIn(-1f, 1f)
					val mid = labelLeft + labelWidth / 2f
					resources.strokePaint.strokeWidth = 2f
					resources.strokePaint.color = borderArgb
					canvas.drawLine(labelLeft + 4f, boxTop + 18f, labelLeft + labelWidth - 4f, boxTop + 18f, resources.strokePaint)
					resources.strokePaint.color = colorArgb
					canvas.drawLine(mid, boxTop + 18f, mid + f * (labelWidth / 2f - 4f), boxTop + 18f, resources.strokePaint)
					if (!dragging) handles += handle to Offset(labelLeft, anchorY)
				}

				runtime.dropVertex?.let { v ->
					rest.getOrNull(v)?.let { at ->
						resources.strokePaint.color = accentArgb
						resources.strokePaint.strokeWidth = 1.6f
						canvas.drawCircle(at.x, at.y, 10f, resources.strokePaint)
					}
				}
				runtime.handles = handles

				val caption = when (val f = focus) {
					is PendulumHandle.Length -> s.segments.getOrNull(f.segment)?.let {
						tr("physics.segmentLength", f.segment + 1, String.format(Locale.US, "%.1f", it.length))
					}
					is PendulumHandle.Range -> s.outputs.getOrNull(f.output)?.let { o ->
						val degrees = Math.toDegrees((halfRange(rangeMap[o.parameter]) / abs(o.scale).coerceAtLeast(1e-3f)).toDouble())
						tr("physics.scaleHandle", latestLabel(o.parameter), String.format(Locale.US, "%.0f", degrees), String.format(Locale.US, "%.2f", o.scale))
					}
					is PendulumHandle.Label -> tr("physics.badgeHandle")
					null -> null
				}
				if (caption != null) {
					val capFont = resources.ensureCaptionFont(10f * d * fs)
					val capLine = resources.captionLine(caption, capFont)
					if (capLine != null) {
						resources.textPaint.color = accentArgb
						canvas.drawTextLine(capLine, 6f, 3f - capFont.metrics.ascent, resources.textPaint)
					}
				}
			}

			LiveCompositedHole(
				modifier = pointerModifier,
				gpu = windowGpu,
				viewId = holeViewId,
				enabled = true,
				closeables = resources,
				onFallbackDraw = {
					drawIntoCanvas { canvas ->
						paintPendulumSkia(canvas.skiaCanvas, size.width, size.height, density, fontScale, fillBg = false)
					}
				},
				onSkiaDraw = { canvas, w, h, d, fs ->
					paintPendulumSkia(canvas, w, h, d, fs, fillBg = true)
				},
			)
		} else {
			Canvas(modifier = pointerModifier) {
			if (tick < 0L || runtime.fallbackHoverTick < 0L || runtime.fallbackDraftTick < 0L) return@Canvas // Reading the frame tick redraws only the canvas.
			val strand = runtime.audition.frameOrNull() ?: return@Canvas
			val s = strand.setting
			val k = if (runtime.active != null && runtime.frozenScale > 0f) runtime.frozenScale else pendulumScale(s, size.width, size.height)
			val cx = size.width * PENDULUM_AREA / 2f
			val handles = mutableListOf<Pair<PendulumHandle, Offset>>()
			val focus = runtime.active ?: runtime.hovered

			// Mirrored, so a pull to the right moves the root to the right; the root stays on the top line.
			fun live(i: Int) = Offset(cx - strand.x[i] * k, PENDULUM_TOP + (strand.y[i] - strand.y[0]) * k)
			val root = live(0)
			drawLine(colors.border, Offset(cx, 0f), Offset(cx, size.height), 1f)
			drawLine(colors.border.copy(alpha = 0.6f), Offset(0f, PENDULUM_TOP), Offset(size.width * PENDULUM_AREA, PENDULUM_TOP), 1f)

			// Rest pose, hanging from the live root.
			var y = root.y
			val rest = listOf(root) + s.segments.map { g -> y += g.length * k; Offset(root.x, y) }
			runtime.rest = rest
			drawLine(colors.textMuted.copy(alpha = 0.5f), rest.first(), rest.last(), 1.2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
			selectedSegment?.let { i -> if (i + 1 < rest.size) drawLine(colors.accent.copy(alpha = 0.5f), rest[i], rest[i + 1], 3f) }

			// The selected output's fan: its segment swinging across it runs the parameter end to end.
			val pivots = HashMap<Int, Pair<Offset, Offset>>()
			s.outputs.forEachIndexed { j, o ->
				if (o.vertex !in 1 until strand.size) return@forEachIndexed
				val pivot = live(o.vertex - 1)
				val along = if (o.vertex >= 2) (pivot - live(o.vertex - 2)).let { it / it.getDistance().coerceAtLeast(1e-3f) } else Offset(0f, 1f)
				pivots[j] = pivot to along
				if (j != selectedOutput || o.type != PhysicsSourceType.ANGLE) return@forEachIndexed
				val angle = (halfRange(ranges[o.parameter]) / abs(o.scale).coerceAtLeast(1e-3f)).coerceIn(MIN_ARC, MAX_ARC)
				val radius = s.segments[o.vertex - 1].length * k * 0.85f
				val base = Math.toDegrees(atan2(along.y, along.x).toDouble()).toFloat()
				val degrees = Math.toDegrees(angle.toDouble()).toFloat()
				val color = outputColor(j)
				drawArc(color.copy(alpha = 0.16f), base - degrees, degrees * 2f, true,
					topLeft = pivot - Offset(radius, radius), size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f))
				for (side in listOf(-1f, 1f)) {
					val a = atan2(along.y, along.x) + side * angle
					drawLine(color.copy(alpha = 0.8f), pivot, pivot + Offset(cos(a), sin(a)) * radius, 1.2f)
				}
				val edge = pivot + Offset(cos(atan2(along.y, along.x) - angle), sin(atan2(along.y, along.x) - angle)) * radius
				drawCircle(color, if (focus == PendulumHandle.Range(j)) 6f else 4.5f, edge)
				handles += PendulumHandle.Range(j) to edge
			}
			runtime.pivots = pivots

			// Live strand.
			for (i in 1 until strand.size) drawLine(colors.textPrimary, live(i - 1), live(i), 2f)
			for (i in 1 until strand.size) drawCircle(colors.accent, 4.5f, live(i))
			drawCircle(colors.textPrimary, 4f, root)

			// Rings on the rest pose; drawn after the strand so they stay grabbable over it.
			rest.drop(1).forEachIndexed { i, at ->
				val handle = PendulumHandle.Length(i)
				val on = focus == handle || selectedSegment == i
				drawCircle(if (on) colors.accent else colors.textMuted, if (focus == handle) 7f else 5.5f, at, style = Stroke(if (on) 2f else 1.3f))
				handles += handle to at
			}

			// Output labels at the side, level with the vertex each reads, tied to its live position.
			val labelLeft = size.width * PENDULUM_AREA + 6f
			val labelWidth = (size.width - labelLeft - 6f).coerceAtLeast(20f)
			val stacked = HashMap<Int, Int>()
			s.outputs.forEachIndexed { j, o ->
				if (o.vertex >= strand.size) return@forEachIndexed
				val handle = PendulumHandle.Label(j)
				val dragging = runtime.active == handle
				val row = stacked.merge(o.vertex, 1, Int::plus)!! - 1
				val anchorY = if (dragging) runtime.pointer.y else rest[o.vertex].y + row * 26f
				val color = outputColor(j)
				val chosen = j == selectedOutput
				if (!dragging) drawLine(color.copy(alpha = 0.5f), live(o.vertex), Offset(labelLeft, anchorY), 1f)
				val text = measurer.measure(label(o.parameter), TextStyle(fontSize = 9.5.sp, color = colors.textPrimary),
					overflow = TextOverflow.Ellipsis, maxLines = 1,
					constraints = androidx.compose.ui.unit.Constraints(maxWidth = (labelWidth - 14f).toInt().coerceAtLeast(1)))
				val boxTop = anchorY - 11f
				drawRoundRect(if (chosen || focus == handle) color.copy(alpha = 0.22f) else colors.windowBackground.copy(alpha = 0.85f),
					Offset(labelLeft, boxTop), androidx.compose.ui.geometry.Size(labelWidth, 22f), androidx.compose.ui.geometry.CornerRadius(3f))
				drawCircle(color, 3.5f, Offset(labelLeft + 6f, boxTop + 6f))
				drawText(text, topLeft = Offset(labelLeft + 12f, boxTop))
				// The live value as a bar across the label: the middle is the default, the edges the ends.
				val range = ranges[o.parameter]
				val v = runtime.outputs[o.parameter] ?: range?.default ?: 0f
				val f = ((v - (range?.default ?: 0f)) / halfRange(range)).coerceIn(-1f, 1f)
				val mid = labelLeft + labelWidth / 2f
				drawLine(colors.border, Offset(labelLeft + 4f, boxTop + 18f), Offset(labelLeft + labelWidth - 4f, boxTop + 18f), 2f)
				drawLine(color, Offset(mid, boxTop + 18f), Offset(mid + f * (labelWidth / 2f - 4f), boxTop + 18f), 2f)
				if (!dragging) handles += handle to Offset(labelLeft, anchorY)
			}
			runtime.dropVertex?.let { v -> rest.getOrNull(v)?.let { drawCircle(colors.accent, 10f, it, style = Stroke(1.6f)) } }
			runtime.handles = handles

			// What the focused handle does, and its value.
			val caption = when (val f = focus) {
				is PendulumHandle.Length -> s.segments.getOrNull(f.segment)?.let {
					tr("physics.segmentLength", f.segment + 1, String.format(Locale.US, "%.1f", it.length))
				}
				is PendulumHandle.Range -> s.outputs.getOrNull(f.output)?.let { o ->
					val degrees = Math.toDegrees((halfRange(ranges[o.parameter]) / abs(o.scale).coerceAtLeast(1e-3f)).toDouble())
					tr("physics.scaleHandle", label(o.parameter), String.format(Locale.US, "%.0f", degrees), String.format(Locale.US, "%.2f", o.scale))
				}
				is PendulumHandle.Label -> tr("physics.badgeHandle")
				null -> null
			}
			if (caption != null) drawText(measurer.measure(caption, TextStyle(fontSize = 10.sp, color = colors.accent)), topLeft = Offset(6f, 3f))
			}
		}
		Text(
			tr("physics.canvasHint"), style = typography.caption.copy(fontSize = 9.sp), color = colors.textMuted,
			modifier = Modifier.align(Alignment.BottomStart).padding(horizontal = 6.dp, vertical = 4.dp),
		)
		CompactIconButton(
			onClick = { runtime.audition.reset() }, size = 18.dp, tooltip = tr("physics.resetSimulation"),
			modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp),
		) { IconReset(modifier = Modifier.size(10.dp), tint = colors.textMuted) }
	}
}

/** The vertex (1..) of [rest] nearest the height [y]. */
internal fun nearestVertex(rest: List<Offset>, y: Float): Int? =
	(1 until rest.size).minByOrNull { abs(rest[it].y - y) }

internal fun round1(v: Float) = kotlin.math.round(v * 10f) / 10f

internal fun round2(v: Float) = kotlin.math.round(v * 100f) / 100f

private val pendulumHoleSeq = AtomicLong(0L)

private class PendulumSkiaResources : AutoCloseable {
	val fillPaint = SkiaPaint().apply { isAntiAlias = true }
	val strokePaint = SkiaPaint().apply {
		isAntiAlias = true
		mode = SkiaPaintMode.STROKE
	}
	val textPaint = SkiaPaint().apply { isAntiAlias = true }
	val dashEffect = SkiaPathEffect.makeDash(floatArrayOf(4f, 4f), 0f)
	val stackedScratch = HashMap<Int, Int>(8)

	private var labelFont: SkiaFont? = null
	private var labelFontPx = -1f
	private var captionFont: SkiaFont? = null
	private var captionFontPx = -1f
	private val labelLines = HashMap<String, CachedLine>()
	private var captionText: String? = null
	private var captionSizePx = -1f
	private var captionLine: SkiaTextLine? = null

	private class CachedLine(val maxWidth: Float, val fontSizePx: Float, var line: SkiaTextLine?)

	fun ensureLabelFont(sizePx: Float): SkiaFont {
		val existing = labelFont
		if (existing != null && abs(sizePx - labelFontPx) < 0.05f) return existing
		existing?.close()
		val created = SkiaFont(LiveSkiaFonts.uiTypeface, sizePx).apply {
			edging = SkiaFontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
		}
		labelFont = created
		labelFontPx = sizePx
		clearLabelLines()
		return created
	}

	fun ensureCaptionFont(sizePx: Float): SkiaFont {
		val existing = captionFont
		if (existing != null && abs(sizePx - captionFontPx) < 0.05f) return existing
		existing?.close()
		val created = SkiaFont(LiveSkiaFonts.uiTypeface, sizePx).apply {
			edging = SkiaFontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
		}
		captionFont = created
		captionFontPx = sizePx
		captionLine?.close()
		captionLine = null
		captionText = null
		return created
	}

	fun labelLine(text: String, maxWidth: Float, font: SkiaFont): SkiaTextLine? {
		val cached = labelLines[text]
		if (cached != null && abs(cached.maxWidth - maxWidth) < 0.5f && abs(cached.fontSizePx - labelFontPx) < 0.05f) {
			return cached.line
		}
		cached?.line?.close()
		val shown = ellipsizeToWidth(text, maxWidth, font)
		val created = if (shown.isEmpty()) null else SkiaTextLine.make(shown, font)
		labelLines[text] = CachedLine(maxWidth, labelFontPx, created)
		return created
	}

	fun captionLine(text: String, font: SkiaFont): SkiaTextLine? {
		if (captionLine != null && text == captionText && abs(captionSizePx - captionFontPx) < 0.05f) {
			return captionLine
		}
		captionLine?.close()
		captionText = text
		captionSizePx = captionFontPx
		captionLine = if (text.isEmpty()) null else SkiaTextLine.make(text, font)
		return captionLine
	}

	private fun ellipsizeToWidth(text: String, maxWidth: Float, font: SkiaFont): String {
		if (text.isEmpty() || font.measureTextWidth(text) <= maxWidth) return text
		val ellipsis = "…"
		val ellipsisW = font.measureTextWidth(ellipsis)
		if (ellipsisW >= maxWidth) return ""
		var end = text.length - 1
		while (end > 0 && font.measureTextWidth(text.substring(0, end)) + ellipsisW > maxWidth) {
			end--
		}
		return if (end <= 0) ellipsis else text.substring(0, end) + ellipsis
	}

	private fun clearLabelLines() {
		for (entry in labelLines.values) entry.line?.close()
		labelLines.clear()
	}

	override fun close() {
		clearLabelLines()
		captionLine?.close(); captionLine = null
		labelFont?.close(); labelFont = null
		captionFont?.close(); captionFont = null
		dashEffect.close()
		textPaint.close()
		strokePaint.close()
		fillPaint.close()
	}
}
