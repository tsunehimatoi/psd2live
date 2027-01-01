/** ViewModel extensions for live pose publishing, motion playback loop ticking, and software/paused physics stepping. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.psd2live.core.RigPreviewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.putJsonObject
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.state.PSD2LiveViewModel.Companion.LIVE_POSE_SHOWN_INTERVAL_NANOS
import io.github.psd2live.ui.state.PSD2LiveViewModel.Companion.PUMP_IDLE_NANOS
import io.github.psd2live.ui.state.PSD2LiveViewModel.Companion.UNLIMITED_TICK_NANOS

/**
 * What every view shows for the active workspace: the authored pose (with changes still committing), the
 * evaluated frame and open motion over it ([livePose]), and the slider being dragged on top — the same order the
 * parameter sliders read it in.
 */
internal fun PSD2LiveViewModel.shownPose(current: PSD2LiveState, live: Map<ParameterId, Float> = livePose.value) : Map<ParameterId, Float> {
	val scrub = parameterScrub?.takeIf { it.generation == current.projectOpenGeneration && it.workspaceId == current.activeWorkspace.id }
	val base = if (live.isEmpty()) current.parameterValues else current.parameterValues + live
	return if (scrub == null || scrub.overrides.isEmpty()) base else base + scrub.overrides
}

internal fun PSD2LiveViewModel.setLivePose(next: Map<ParameterId, Float>) {
	liveFramePose = next
	emitLivePose()
}

@JvmName("updateMotionFramePose")
internal fun PSD2LiveViewModel.setMotionFramePose(next: Map<ParameterId, Float>) {
	if (next == motionFramePose) return
	motionFramePose = next
	emitLivePose()
}

/** Publish the frame and timeline poses to the StateFlow readers, and in time to what the panels show. */
internal fun PSD2LiveViewModel.emitLivePose() {
	val frame = liveFramePose; val motion = motionFramePose
	val next = if (motion.isEmpty()) frame else if (frame.isEmpty()) motion else motion + frame
	if (next == _livePose.value) return
	_livePose.value = next
	livePoseChannel.publishLivePose(next)
	if (compositedParameterPanels.get() > 0 && compositorActiveCheck()) {
		val activeWin = io.github.psd2live.render.SkiaGpu.currentRenderWindow
		if (activeWin != null) {
			// Current window is about to run WindowCompositor.render() right after drain();
			// only notify OTHER detached windows (zero redundant second present on single window).
			io.github.psd2live.render.SkiaGpu.requestOtherRedraws(activeWin)
		} else {
			io.github.psd2live.render.SkiaGpu.requestAllRedraws()
		}
	}
	showLivePose()
}

/** Shows [livePose] now, or once [LIVE_POSE_SHOWN_INTERVAL_NANOS] has passed since it was last shown. */
internal fun PSD2LiveViewModel.showLivePose() {
	val next = _livePose.value
	val activeNow = next.isNotEmpty()
	val needsActiveUpdate = _livePoseActiveState.value != activeNow
	val fastSameDrivenKeys = next is io.github.psd2live.rig.model.ParameterFloatMap &&
		lastDrivenKeyArray === next.keyArray &&
		_livePoseDrivenIdsState.value.size == next.size
	val needsDrivenUpdate = !fastSameDrivenKeys && run {
		val currentDriven = _livePoseDrivenIdsState.value
		next.size != currentDriven.size || !currentDriven.containsAll(next.keys)
	}
	if (needsActiveUpdate || needsDrivenUpdate) {
		val applySnapshotStates = {
			val latest = _livePose.value
			val latestActive = latest.isNotEmpty()
			if (_livePoseActiveState.value != latestActive) {
				_livePoseActiveState.value = latestActive
			}
			val curDriven = _livePoseDrivenIdsState.value
			if (latest.isEmpty()) {
				lastDrivenKeyArray = null
				if (curDriven.isNotEmpty()) _livePoseDrivenIdsState.value = emptySet()
			} else if (latest is io.github.psd2live.rig.model.ParameterFloatMap) {
				if (lastDrivenKeyArray !== latest.keyArray || curDriven.size != latest.size) {
					val set = HashSet<ParameterId>(latest.size * 2)
					val ka = latest.keyArray
					for (i in ka.indices) set.add(ka[i])
					_livePoseDrivenIdsState.value = set
					lastDrivenKeyArray = ka
				}
			} else if (latest.size != curDriven.size || !curDriven.containsAll(latest.keys)) {
				lastDrivenKeyArray = null
				_livePoseDrivenIdsState.value = latest.keys.toSet()
			}
		}
		if (io.github.psd2live.render.SkiaGpu.isInsideRenderTurn()) {
			javax.swing.SwingUtilities.invokeLater(applySnapshotStates)
		} else {
			applySnapshotStates()
		}
	}
	val wait = livePoseShownNanos + LIVE_POSE_SHOWN_INTERVAL_NANOS - System.nanoTime()
	if (wait > 0 && next.isNotEmpty()) {
		if (livePoseShowScheduled.compareAndSet(false, true)) scope.launch {
			delay((wait + 999_999) / 1_000_000)
			livePoseShowScheduled.set(false)
			showLivePose()
		}
		return
	}
	livePoseShownNanos = System.nanoTime()
	if (next == _livePoseShown.value) return
	_livePoseShown.value = next
	if (next.isEmpty()) {
		if (_livePoseSnapshot.isNotEmpty()) _livePoseSnapshot.clear()
		return
	}
	// Skip per-parameter Compose snapshot writes whenever the compositor is active; live UI reads LivePoseChannel.
	if (compositorActiveCheck()) {
		if (_livePoseSnapshot.isNotEmpty()) _livePoseSnapshot.clear()
		return
	}
	if (_livePoseSnapshot.isNotEmpty()) {
		val stale = _livePoseSnapshot.keys.filter { it !in next }
		for (id in stale) _livePoseSnapshot.remove(id)
	}
	for ((id, value) in next) {
		if (_livePoseSnapshot[id] != value) _livePoseSnapshot[id] = value
	}
}

/** Plays a one-shot or starts idle on the shared process clock. */
internal fun PSD2LiveViewModel.triggerMotionImpl(name: String) {
	configurePlayback("trigger", kotlinx.serialization.json.buildJsonObject { put("name", name) })
}

internal fun PSD2LiveViewModel.stopProcessMotion(name: String? = null) {
	if (name != null && !name.equals(processActiveMotion, true)) return
	if (processActiveMotion == null) return
	processActiveMotion = null
	scope.launch { configurePlayback("stop_motion", kotlinx.serialization.json.buildJsonObject { name?.let { put("name", it) } }) }
}

internal fun PSD2LiveViewModel.startMotionLoop() {
	// The preview's frame pump drives the clock (see [requestSdkFrame]), so motion, follow and physics
	// step with the frames the preview shows. This loop keeps them going when no pump runs.
	motionJob = scope.launch {
		while (isActive) {
			if (System.nanoTime() - lastPumpTickNanos > PUMP_IDLE_NANOS) tickMotion()
			delay((frameIntervalNanos(_state.value.rigEdits.physicsFps).takeIf { it > 0 } ?: UNLIMITED_TICK_NANOS) / 1_000_000L)
		}
	}
}

internal fun PSD2LiveViewModel.tickMotion() {
    val current = _state.value
    if (!previewFrameRecovery.shouldAttempt(
            model = current.previewModel,
            projectGen = current.projectOpenGeneration,
            workspaceId = current.activeWorkspace.id,
            workspaceState = currentWorkspaceState(),
            playbackCommands = motionController.playbackCommands,
            now = System.nanoTime(),
        )
    ) return
	try {
		advanceMotionFrame()
        previewFrameRecovery.succeeded()
	} catch (cancelled: kotlinx.coroutines.CancellationException) {
		throw cancelled
	} catch (failure: Throwable) {
        // A concurrent edit can invalidate one frame without breaking the preview.
        if (failure is io.github.psd2live.application.WorkspaceConflict ||
            failure is io.github.psd2live.application.WorkspaceProjectConflict) return
        if (!previewFrameRecovery.failed(failure, System.nanoTime())) return
		addLog(
			message = failure.message ?: failure.javaClass.simpleName,
			level = LogLevel.WARNING,
			tag = "Motion",
			detail = failure.stackTraceToString(),
		)
	}
}

internal fun PSD2LiveViewModel.mergeClampedCached(
	base: io.github.psd2live.rig.model.ParameterFloatMap,
	overlay: io.github.psd2live.rig.model.ParameterFloatMap,
	parameters: List<io.github.psd2live.rig.model.Parameter>,
) : io.github.psd2live.rig.model.ParameterFloatMap? {
	val slots = if (lastMergeBaseKeys === base.keyArray && lastMergeOverlayKeys === overlay.keyArray) {
		lastMergeSlots
	} else {
		val ovKeys = overlay.keyArray
		IntArray(ovKeys.size) { i -> base.indexOfRaw(ovKeys[i].raw) }.also {
			lastMergeBaseKeys = base.keyArray
			lastMergeOverlayKeys = ovKeys
			lastMergeSlots = it
		}
	}
	return io.github.psd2live.rig.model.ParameterFloatMap.mergeClampedWithSlots(base, overlay, slots, parameters)
}

internal fun PSD2LiveViewModel.advanceMotionFrame() {
	val now = System.nanoTime()
	val dt = ((now - lastTick) / 1_000_000_000.0).coerceIn(0.001, 0.08).toFloat()
	lastTick = now

	syncPlaybackSession()
	var current = _state.value
	// The timeline plays and poses the edit canvases too, with no preview on screen.
	val commandsSeen = motionController.playbackCommands
	if ((current.previewLive || motionEditor.clipId != null) && current.previewModel != null && processPlaybackActive) {
		val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort
		val directFrame = port?.playbackFrameDirect(dt)
		if (directFrame != null) {
			applyPlaybackFrameData(directFrame, commandsSeen)
		} else {
			val processFrame = port?.playbackFrame(dt)
			if (processFrame != null) applyPlaybackFrame(processFrame, commandsSeen)
		}
	}
	if (commandsSeen != motionController.playbackCommands) return
	current = _state.value
	val inPreview = current.previewLive
	val isMeshOnly = current.meshOnly
	val anim = inPreview && current.animationEnabled && !isMeshOnly
	val tracking = inPreview && current.mouseTrackingEnabled && !isMeshOnly && current.activeWorkspace.pose?.authoringPose != true

	val model = current.previewModel
	val pausedPhysicsOn = inPreview && !anim && current.previewPhysicsActive &&
		current.activeWorkspace.pose?.authoringPose != true
	if (model != null && inPreview && (anim || tracking)) {
		val parameters = model.rig.puppet.parameters
		val boundedLiveParams = if (isMeshOnly) {
			parameters.associate { it.id to it.default }
		} else {
			// 4. Physics reads the posed inputs and writes its outputs over them, as Cubism evaluates it.
			val boundedInputs: Map<ParameterId, Float> =
				if (processFrameValues is io.github.psd2live.rig.model.ParameterFloatMap && processFrameValues.size == parameters.size) {
					processFrameValues
				} else {
					io.github.psd2live.core.boundedPreviewPose(processFrameValues, parameters)
				}
			if (anim && current.previewPhysicsActive) {
				val physicsOut = stepSoftwarePhysics(true, current, model, boundedInputs, dt)
				if (physicsOut.isEmpty()) boundedInputs
				else {
					val fastMerged = if (boundedInputs is io.github.psd2live.rig.model.ParameterFloatMap &&
						physicsOut is io.github.psd2live.rig.model.ParameterFloatMap
					) {
						mergeClampedCached(boundedInputs, physicsOut, parameters)
					} else null
					fastMerged ?: run {
						val merged = HashMap<ParameterId, Float>((boundedInputs.size + physicsOut.size) * 2)
						merged.putAll(boundedInputs)
						merged.putAll(physicsOut)
						io.github.psd2live.core.boundPreviewPoseInPlace(merged, parameters)
						merged
					}
				}
			} else {
				boundedInputs
			}
		}
		latestLiveParameters = boundedLiveParams
		// Paused physics publishes the complete pose below. Publishing the bare pose here
		// first lets the software canvas alternate between resting and swinging parts.
		if (current.sdkStatus != "ready" && !pausedPhysicsOn) {
			updateState { latest ->
				// An SDK frame may have arrived since this tick read the state; it owns the live pose then.
				if (!latest.previewLive || latest.sdkStatus == "ready") latest
				else {
					val mergedValues = io.github.psd2live.core.boundedPreviewPose(
						parameterValuesAfterSoftwareFrame(latest, boundedLiveParams, pointerActive), model.rig.puppet.parameters)
					setLivePose(when {
						anim -> mergedValues
						pointerActive -> mergedValues.filterKeys { it in POINTER_POSE_PARAMETERS }
						else -> emptyMap()
					})
					if (mergedValues === latest.previewParameterValues) latest
					else latest.copy(previewParameterValues = mergedValues)
				}
			}
		}
	} else if (current.sdkStatus != "ready" && !pausedPhysicsOn && pausedPhysics.isEmpty()) {
		// Stopped and not following the pointer: the software preview shows the authored pose again, so the
		// sliders must not keep the last animated frame. An SDK frame may have arrived since this tick read
		// the state; it publishes its pose and the ready status under the lock, so check again there.
		synchronized(stateLock) { if (_state.value.sdkStatus != "ready") setLivePose(emptyMap()) }
	}
	// 5. Paused, physics still runs, on the pose the user sets: a slider or the pointer's look swings it.
	stepPausedPhysics(current, model, pausedPhysicsOn, tracking, dt)
	// 6. The live simulation follows whichever pose the preview now shows.
	if (inPreview) stepSimulationPreview(current, model, dt)
}

internal fun PSD2LiveViewModel.stepSoftwarePhysics(playing: Boolean, state: PSD2LiveState, model: RigPreviewModel,
	inputs: Map<ParameterId, Float>, dt: Float) : Map<ParameterId, Float> {
	val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return emptyMap()
	val expected = currentWorkspaceState() ?: return emptyMap()
	val direct = port.previewPhysicsDirect(expected, inputs, dt, playing)
	if (direct != null) {
		processPhysicsActive = true
		if (!playing) pausedPhysicsSettled = direct.settled
		return direct.outputs
	}
	val result = port.previewPhysics(kotlinx.serialization.json.buildJsonObject {
		put("state", expected); put("dt", dt); put("playing", playing)
		putJsonObject("values") { inputs.forEach { (id, value) -> put(id.raw, value) } }
	})
	processPhysicsActive = true
	if (!playing) pausedPhysicsSettled = result.getValue("settled").jsonPrimitive.boolean
	return result.getValue("outputs").jsonObject.map { (id, value) -> ParameterId(id) to value.jsonPrimitive.float }.toMap()
}

@Volatile private var processPhysicsActive = false
internal fun PSD2LiveViewModel.resetPreviewPhysics() {
	if (!processPhysicsActive) return
	processPhysicsActive = false
	val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return
	scope.launch {
		val expected = currentWorkspaceState() ?: return@launch
		try { port.previewPhysics(kotlinx.serialization.json.buildJsonObject { put("state", expected); put("dt", 0); put("reset", true) }) }
		catch (_: io.github.psd2live.application.WorkspaceConflict) { /* A replacement owns its own fresh clock. */ }
	}
}

internal fun PSD2LiveViewModel.stepPausedPhysics(current: PSD2LiveState, model: RigPreviewModel?, on: Boolean, tracking: Boolean, dt: Float) {
	if (!on || model == null || current.activeWorkspace.pose?.authoringPose == true) {
		// The software preview let go of the swing: back to the edit pose, unless the pointer holds a look.
		if (pausedPhysics.isNotEmpty() && current.sdkStatus != "ready" && !pointerActive) {
			updateState { latest ->
				// An SDK frame may have arrived since this tick read the state; it owns the live pose then.
				if (latest.sdkStatus == "ready") latest
				else {
					setLivePose(emptyMap())
					if (latest.previewParameterValues == latest.parameterValues) latest else latest.copy(previewParameterValues = latest.parameterValues)
				}
			}
		}
		pausedPhysics = emptyMap()
		pausedPhysicsSettled = true
		return
	}
	val panel = current.previewPanelState()
	val motionOverlay = if (motionEditor.clipId != null && motionFramePose.isNotEmpty()) {
		motionFramePose.filterKeys { it !in panel.lockedParameters }
	} else emptyMap()
	val pointerOverlay = if (tracking && (pointerActive || processPointerActive) && processFrameValues.isNotEmpty()) {
		processFrameValues.filterKeys { it in POINTER_POSE_PARAMETERS && it !in panel.lockedParameters }
	} else emptyMap()
	val posed = when {
		motionOverlay.isEmpty() && pointerOverlay.isEmpty() -> panel.parameterValues
		pointerOverlay.isEmpty() -> panel.parameterValues + motionOverlay
		motionOverlay.isEmpty() -> panel.parameterValues + pointerOverlay
		else -> panel.parameterValues + motionOverlay + pointerOverlay
	}
	val pose = parameterScrubPose(current, posed)
	val out = stepSoftwarePhysics(false, current, model, pose, dt)
	pausedPhysics = out
	if (current.sdkStatus != "ready") {
		val shown = io.github.psd2live.core.boundedPreviewPose(pose + out, model.rig.puppet.parameters)
		updateState { latest ->
			// An SDK frame may have arrived since this tick read the state; it owns the live pose then.
			if (latest.sdkStatus == "ready") latest
			else {
				setLivePose((if (tracking && pointerActive) pose.filterKeys { it in POINTER_POSE_PARAMETERS } else emptyMap()) + out)
				if (!latest.previewLive || latest.previewParameterValues == shown) latest else latest.copy(previewParameterValues = shown)
			}
		}
	}
}

internal fun PSD2LiveViewModel.findPreviewCanvasByViewId(snapshot: PSD2LiveState, viewId: String) : CanvasWindowState? {
	if (viewId.isEmpty() || !viewId.endsWith("/PREVIEW")) return null
	val firstSlash = viewId.indexOf('/')
	if (firstSlash <= 0) return null
	val secondSlash = viewId.indexOf('/', firstSlash + 1)
	if (secondSlash <= firstSlash + 1) return null
	val thirdSlash = viewId.length - "/PREVIEW".length
	if (thirdSlash <= secondSlash + 1) return null
	var gen = 0L
	for (i in 0 until firstSlash) {
		val d = viewId[i] - '0'
		if (d !in 0..9) return null
		gen = gen * 10L + d
	}
	if (gen != snapshot.projectOpenGeneration) return null
	val wsId = snapshot.activeWorkspace.id
	if (secondSlash - firstSlash - 1 != wsId.length || !viewId.regionMatches(firstSlash + 1, wsId, 0, wsId.length)) {
		return null
	}
	val canvasIdLen = thirdSlash - secondSlash - 1
	val canvases = snapshot.activeWorkspace.canvases
	for (i in canvases.indices) {
		val c = canvases[i]
		if (c.mode == CanvasMode.PREVIEW && c.id.length == canvasIdLen &&
			viewId.regionMatches(secondSlash + 1, c.id, 0, canvasIdLen)
		) {
			return c
		}
	}
	return null
}
