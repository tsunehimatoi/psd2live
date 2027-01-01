/** Queued pose commits, parameter scrubbing, snap animations, and canvas pose projection for [PSD2LiveViewModel]. */
package io.github.psd2live.ui.state

import io.github.psd2live.core.finished
import io.github.psd2live.application.PendingPoseCommit
import io.github.psd2live.application.WorkspacePoseQueue.Pending as PendingPose
import io.github.psd2live.project.MutationAuthor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.ui.selectedParameterOwner
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.putJsonObject
import io.github.psd2live.ui.state.PSD2LiveViewModel.Companion.SLIDER_SESSION
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel

internal fun PSD2LiveViewModel.beginEditorSession(token: String) {
    if (!editorSessions.anyOpen) {
        synchronized(stateLock) {
            editorSettingsIntents.clear(); editorSettingsEffects.clear(); editorDraftHasDocumentEdits = false
            editorYieldedSettings.clear(); editorTouchedSettings.clear()
        }
    }
    editorSessions.begin(token)
}

/**
 * A slider or pose drag. Its samples are the authored pose every view shows at once, held as one pending
 * change; release commits that change once, cancel withdraws it.
 */
internal data class ParameterScrub(
	val generation: Long,
	val workspaceId: String,
	val expectedState: String,
	val pending: PendingPose,
	val overrides: Map<ParameterId, Float> = emptyMap(),
	val autoKey: kotlinx.serialization.json.JsonObject? = null,
	val poseTarget: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
)

/** [workspaceId]'s pending changes in order; [after] skips those up to the commit being projected. */
internal fun PSD2LiveViewModel.pendingPoseValues(generation: Long, workspaceId: String, after: Long? = null) : Map<ParameterId, Float> =
	poseQueue.values(generation, workspaceId, after)

internal fun PSD2LiveViewModel.pendingPoseValues(current: PSD2LiveState) = pendingPoseValues(current.projectOpenGeneration, current.activeWorkspace.id)

/** Removes [commit]'s change once it is projected and returns what stays shown over the committed pose. */
internal fun PSD2LiveViewModel.consumePendingPose(generation: Long, workspaceId: String, commit: Long?) : Map<ParameterId, Float> =
	poseQueue.consume(generation, workspaceId, commit)

/**
 * [state] advanced through the editor drafts queued before the pose (a settings switch committing, say): those
 * are the user's own earlier edits, so the pose follows them rather than conflicting. Anything else since then
 * leaves [state] as it is, and the commit conflicts as before.
 */
internal suspend fun PSD2LiveViewModel.settledPoseState(state: String) : String {
	val projectId = _state.value.projectId ?: return state
	val drafts = workspaceBackend as? io.github.psd2live.application.WorkspaceEditorDraftPort ?: return state
	return try { drafts.settleEditorDrafts(projectId, state) }
	catch (failure: Exception) { if (failure is kotlinx.coroutines.CancellationException) throw failure; state }
}

internal fun PSD2LiveViewModel.ownPoseLineage(expected: String) : String = poseQueue.lineage(expected)

internal fun PSD2LiveViewModel.publishPoseCommitBusy() {
	val busy = poseQueue.busy
	updateState { if (it.poseCommitBusy == busy) it else it.copy(poseCommitBusy = busy) }
	if (!busy && !_state.value.canvasEditBusy) runQueuedProjectSave()
}

/** Registers a change that a gesture fills in sample by sample before it is submitted. */
internal fun PSD2LiveViewModel.openPendingPose() : PendingPose = synchronized(stateLock) {
	val current = _state.value
	poseQueue.open(current.projectOpenGeneration, current.activeWorkspace.id, emptyMap(), registerEmpty = true)
}

/** Shows [values] at once as the authored pose of the active workspace and holds them until their commit lands. */
internal fun PSD2LiveViewModel.showPendingPose(values: Map<ParameterId, Float>) : PendingPose = synchronized(stateLock) {
	val current = _state.value
	val pending = poseQueue.open(current.projectOpenGeneration, current.activeWorkspace.id, values)
	if (values.isNotEmpty()) {
		updateState { it.copy(animationEnabled = false, parameterValues = it.parameterValues + values)
			.authoringPose(it.activeCanvas.mode == CanvasMode.EDIT) }
	}
	pending
}

/**
 * Commits one authored pose change after every change queued before it. [expected] is the state the gesture
 * started from; the queue's own earlier commits are followed, anything else since then still conflicts. A
 * failure puts the panels back on the committed pose instead of leaving a value the project never got.
 */
internal fun PSD2LiveViewModel.commitPose(pending: PendingPose, expected: String,
	commit: suspend (String) -> kotlinx.serialization.json.JsonObject,
	onCommitted: (kotlinx.serialization.json.JsonObject) -> Unit = {}) : kotlinx.coroutines.Deferred<Boolean> {
	poseQueue.enqueued()
	publishPoseCommitBusy()
	return scope.async {
		try {
			poseQueue.serialized {
				check(_state.value.projectOpenGeneration == pending.generation) { "The project changed before its pose was saved" }
				val state = settledPoseState(ownPoseLineage(expected))
				val result = withContext(Dispatchers.Default + PendingPoseCommit(pending.id, pending.workspaceId)) { commit(state) }
				val committed = result["state"]?.jsonPrimitive?.content
				synchronized(stateLock) {
					poseQueue.committed(state, committed)
					// A commit that changed nothing is never projected; settle its pending values here.
					if (poseQueue.remove(pending.id)) {
						val values = result["values"]?.jsonObject?.mapNotNull { (id, value) ->
							value.jsonPrimitive.floatOrNull?.let { ParameterId(id) to it } }?.toMap()
						if (values != null) projectWorkspacePose(pending.generation, pending.workspaceId, values, null)
					}
				}
				onCommitted(result)
			}
			true
		} catch (failure: Exception) {
			if (failure is kotlinx.coroutines.CancellationException) throw failure
			restoreCommittedPose(pending, failure.message ?: "Could not save the pose")
			false
		} finally {
			poseQueue.finished()
			publishPoseCommitBusy()
		}
	}
}

/**
 * Shows [values] (and [locked], when given) as [workspaceId]'s authored pose with its still-pending changes on
 * top. Another workspace keeps it as its stored pose until it is focused again.
 */
internal fun PSD2LiveViewModel.projectWorkspacePose(generation: Long, workspaceId: String, values: Map<ParameterId, Float>,
	locked: Set<ParameterId>?) = synchronized(stateLock) {
	updateState { latest ->
		val shown = values + pendingPoseValues(generation, workspaceId)
		if (latest.projectOpenGeneration != generation) latest
		else if (latest.activeWorkspace.id == workspaceId)
			latest.copy(parameterValues = shown, lockedParameters = locked ?: latest.lockedParameters)
		else latest.updateWorkspace(workspaceId) { workspace ->
			val stored = workspace.pose ?: WorkspacePose.capture(workspace.activeCanvas.presentation)
			workspace.withPose(stored.copy(parameterValues = shown, lockedParameters = locked ?: stored.lockedParameters,
				previewParameterValues = emptyMap()))
		}
	}
}

/** Withdraws one change that will never be committed, such as a cancelled snap. */
internal fun PSD2LiveViewModel.discardPendingPose(pending: PendingPose) {
	if (!poseQueue.contains(pending.id)) return
	val committed = runCatching { workspaceBackend?.authoredPose(pending.workspaceId) }.getOrNull()
	synchronized(stateLock) {
		poseQueue.remove(pending.id)
		if (committed != null) projectWorkspacePose(pending.generation, pending.workspaceId, committed.values, null)
	}
}

/**
 * Drops every pending change of [pending]'s workspace and shows the pose that workspace actually committed. A
 * project opened since then owns its own pose, so the stale change is dropped without a message.
 */
internal fun PSD2LiveViewModel.restoreCommittedPose(pending: PendingPose, message: String) {
	val reopened = _state.value.projectOpenGeneration != pending.generation
	val committed = if (reopened) null else runCatching { workspaceBackend?.authoredPose(pending.workspaceId) }.getOrNull()
	synchronized(stateLock) {
		poseQueue.discard(pending.generation, pending.workspaceId)
		if (reopened) return
		if (committed != null) projectWorkspacePose(pending.generation, pending.workspaceId, committed.values, committed.locked)
		updateState { it.copy(statusText = message) }
	}
}

internal fun PSD2LiveViewModel.beginParameterScrubImpl() {
	beginEditorSession(SLIDER_SESSION)
	val current = _state.value
	if (current.previewModel == null) return
	if (parameterScrub != null) return
	if (pointerActive || processPointerActive || canvasPointers.isNotEmpty()) clearPointer()
	if (processActiveMotion != null) {
		processActiveMotion = null
		configurePlayback("stop_motion")
	}
	stopPlaybackForAuthoring()
	motionEditor.playing = false
	motionEditor.syncPlayheadSnapshot()
	// One state change pauses motion; each sample after it only moves the authored pose.
	val suppressPreviewEffects = current.activeCanvas.mode == CanvasMode.EDIT
	if (current.animationEnabled || current.previewParameterValues.isNotEmpty() ||
		current.activeWorkspace.pose?.authoringPose != suppressPreviewEffects) {
		updateState { it.copy(animationEnabled = false, previewParameterValues = emptyMap())
			.authoringPose(suppressPreviewEffects) }
	}
	val started = _state.value
	val expected = currentWorkspaceState() ?: return
	parameterScrub = ParameterScrub(started.projectOpenGeneration, started.activeWorkspace.id, expected,
		openPendingPose(), autoKey = currentAutoKey())
	_parameterScrubActive = true
}

internal fun PSD2LiveViewModel.endParameterScrubImpl() {
	commitParameterScrub()
	editorSessions.end(SLIDER_SESSION)
}

internal fun PSD2LiveViewModel.endIkTargetScrubImpl(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) {
	commitParameterScrub(kotlinx.serialization.json.buildJsonObject { put("ik_target", ikTargetRequest(id, target)) })
	editorSessions.end(SLIDER_SESSION)
}

internal fun PSD2LiveViewModel.cancelParameterScrubImpl() {
	parameterScrub?.let { discardPendingPose(it.pending) }
	parameterScrub = null; parameterScrubValues.clear(); _parameterScrubActive = false
	livePoseChannel.clearScrubValues()
	io.github.psd2live.render.SkiaGpu.requestAllRedraws()
	flushScrubDurableChange()
	editorSessions.end(SLIDER_SESSION)
}

/** Tells the workspace of the durable change a finished scrub held back, with the state as it is now. */
internal fun PSD2LiveViewModel.flushScrubDurableChange() {
	val state = synchronized(stateLock) {
		if (!scrubDurableChange) return
		scrubDurableChange = false
		_state.value
	}
	(workspaceBackend as? DesktopWorkspace)?.projectPresentationChanged(state)
}

internal fun PSD2LiveViewModel.ikTargetRequest(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) = kotlinx.serialization.json.buildJsonObject {
	put("bone_id", id)
	put("point", target?.let { kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(it.x), kotlinx.serialization.json.JsonPrimitive(it.y))) } ?: kotlinx.serialization.json.JsonNull)
	target?.let { put("enabled", it.enabled) }
}

internal fun PSD2LiveViewModel.editIkTargetImpl(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) {
	submitParameterValues(emptyMap(), currentWorkspaceState() ?: return,
		kotlinx.serialization.json.buildJsonObject { put("ik_target", ikTargetRequest(id, target)) })
}

internal fun PSD2LiveViewModel.editBoneIkImpl(id: String, settings: io.github.psd2live.document.SkeletonIkSettings) {
	submitParameterValues(emptyMap(), currentWorkspaceState() ?: return,
		kotlinx.serialization.json.buildJsonObject { putJsonObject("bone_ik") { put("bone_id", id); put("settings", settings.toJson()) } })
}

internal fun PSD2LiveViewModel.poseGestureTargetImpl(id: String, x: Float, y: Float, ik: Boolean) {
	parameterScrub = parameterScrub?.copy(poseTarget = kotlinx.serialization.json.buildJsonObject {
		put("bone_id", id); put("target", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(x), kotlinx.serialization.json.JsonPrimitive(y)))); put("ik", ik)
	})
}

internal fun PSD2LiveViewModel.commitParameterScrub(extras: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())) {
	val scrub = parameterScrub ?: return
	val current = _state.value
	val submitted = current.projectOpenGeneration == scrub.generation &&
		current.activeWorkspace.id == scrub.workspaceId &&
		(scrub.overrides.isNotEmpty() || scrub.poseTarget.isNotEmpty() || extras.isNotEmpty())
	if (submitted) {
		var syncedAuthored: Map<ParameterId, Float>? = null
		synchronized(stateLock) {
			scrub.pending.values = scrub.overrides
			if (scrub.overrides.isNotEmpty()) {
				updateState { latest ->
					if (latest.projectOpenGeneration != scrub.generation || latest.activeWorkspace.id != scrub.workspaceId) latest
					else {
						val nextValues = latest.parameterValues + scrub.overrides
						if (nextValues == latest.parameterValues) latest else latest.copy(parameterValues = nextValues)
					}
				}
				syncedAuthored = _state.value.parameterValues
			}
		}
		if (scrub.overrides.isNotEmpty()) {
			livePoseChannel.commitScrubValues(scrub.overrides, syncedAuthored)
		} else {
			livePoseChannel.clearScrubValues()
		}
		parameterScrub = null
		parameterScrubValues.clear()
		_parameterScrubActive = false
		synchronized(stateLock) { scrubDurableChange = false }
		submitParameterValues(scrub.pending, scrub.expectedState, kotlinx.serialization.json.JsonObject(scrub.poseTarget + extras), scrub.autoKey)
	} else {
		parameterScrub = null
		parameterScrubValues.clear()
		livePoseChannel.clearScrubValues()
		_parameterScrubActive = false
		discardPendingPose(scrub.pending)
		flushScrubDurableChange()
	}
	io.github.psd2live.render.SkiaGpu.requestAllRedraws()
}

internal fun PSD2LiveViewModel.toggleParameterLockImpl(id: ParameterId, currentValue: Float?) {
	val current = _state.value
	val parameter = current.previewModel?.rig?.puppet?.parameters?.firstOrNull { it.id == id } ?: return
	val locked = id !in current.lockedParameters
	editPreviewSession(kotlinx.serialization.json.buildJsonObject {
		put("mode", "set"); putJsonObject("locks") { put(id.raw, locked) }
		if (locked) putJsonObject("values") { put(id.raw, (currentValue ?: current.parameterValues[id] ?: parameter.default).coerceIn(parameter.min, parameter.max)) }
	})
}

/** Locks and resets queue behind the authored values already shown, so neither can overtake the other. */
internal fun PSD2LiveViewModel.editPreviewSession(request: kotlinx.serialization.json.JsonObject) {
	val state = currentWorkspaceState() ?: return
	val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return
	commitPose(showPendingPose(emptyMap()), state, { expected ->
		port.setPreviewSession(kotlinx.serialization.json.JsonObject(request + ("state" to kotlinx.serialization.json.JsonPrimitive(expected))))
	})
}

/** Panel input selects the destination axis even when its value already equals the shown key. */
internal fun PSD2LiveViewModel.setParameterValuesFromPanelImpl(values: Map<ParameterId, Float>) {
    val selected = values.filterValues(Float::isFinite).keys
    if (selected.isEmpty()) return
    for (canvas in uiState.value.activeWorkspace.canvases) {
        if (canvas.mode == CanvasMode.EDIT) canvasEditorFor(canvas.id).selectDeformationParameters(selected)
    }
    setParameterValues(values)
}

internal fun PSD2LiveViewModel.parametersById(model: RigPreviewModel?) : Map<ParameterId, io.github.psd2live.rig.model.Parameter> {
	val params = model?.rig?.puppet?.parameters ?: return emptyMap()
	if (params !== cachedParametersSource) {
		cachedParametersById = params.associateBy { it.id }
		cachedParametersSource = params
	}
	return cachedParametersById
}

/**
 * Every panel, canvas and the physics preview show the change at once, with the skeleton's constrained
 * parameters following it as they will after the commit. Scrub samples stay transient until release; a
 * finished change commits through the pose queue from the state captured now.
 */
internal fun PSD2LiveViewModel.setParameterValuesImpl(values: Map<ParameterId, Float>) = setParameterValues(values, currentAutoKey())

internal fun PSD2LiveViewModel.setParameterValuesImpl(values: Map<ParameterId, Float>, autoKey: kotlinx.serialization.json.JsonObject?) {
	if (canvasEditors[_state.value.activeWorkspace.id to _state.value.activeCanvas.id]?.capturedEditPose != null) return
	if (values.isEmpty()) return
	val current = _state.value
	val model = current.previewModel
	val parameters = parametersById(model)
	val clamped = values.filterValues(Float::isFinite).mapValues { (id, value) ->
		val bounded = parameters[id]?.let { value.coerceIn(it.min, it.max) } ?: value
		if (bounded == 0f) 0f else bounded
	}
	if (clamped.isEmpty()) return
	val skeleton = model?.config?.rigEdits?.skeleton
	val constrained = if (skeleton?.enabled == true && skeleton.ikTargets.isNotEmpty()) {
		io.github.psd2live.core.SkeletonPoseSolver.solveTargets(
			model.rig.puppet,
			skeleton,
			parameterScrubPose(current, current.parameterValues) + clamped,
		)
	} else {
		emptyMap()
	}
	val changed = if (constrained.isEmpty()) clamped else clamped + constrained.filterKeys { it !in clamped }
	if (updateParameterScrub(changed)) return
	submitParameterValues(changed, currentWorkspaceState() ?: return, autoKey = autoKey)
}

internal fun PSD2LiveViewModel.currentAutoKey() : kotlinx.serialization.json.JsonObject? = editingMotionClip().takeIf { motionEditor.autoKey }?.let { clip ->
	kotlinx.serialization.json.buildJsonObject { put("clip_id", clip.id); put("time", motionEditor.livePlayhead.coerceIn(0f, clip.duration)); put("snap", motionEditor.snapToFrames) }
}

internal fun PSD2LiveViewModel.submitParameterValues(values: Map<ParameterId, Float>, expectedState: String,
	extras: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()), autoKey: kotlinx.serialization.json.JsonObject? = currentAutoKey()) {
	if (values.isNotEmpty()) stopPlaybackForAuthoring()
	submitParameterValues(showPendingPose(values), expectedState, extras, autoKey)
}

internal fun PSD2LiveViewModel.submitParameterValues(pending: PendingPose, expectedState: String,
	extras: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
	autoKey: kotlinx.serialization.json.JsonObject? = currentAutoKey()) : kotlinx.coroutines.Deferred<Boolean>? {
	val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: run { discardPendingPose(pending); return null }
	return commitPose(pending, expectedState, { state ->
		port.authorPose(kotlinx.serialization.json.buildJsonObject {
			extras.forEach { (key, value) -> put(key, value) }
			put("state", state)
			putJsonObject("values") { pending.values.forEach { (id, value) -> put(id.raw, value) } }
			autoKey?.let { put("auto_key", it) }
		}, io.github.psd2live.project.MutationAuthor.USER)
	}) { result ->
		motionEditor.selection = result.getValue("keyed").jsonArray.mapTo(linkedSetOf()) { item ->
			val key = item.jsonObject; MotionKeyRef(key.getValue("parameter").jsonPrimitive.content, key.getValue("time").jsonPrimitive.float)
		}
	}
}

internal fun PSD2LiveViewModel.updateParameterScrub(values: Map<ParameterId, Float>) : Boolean {
	val scrub = parameterScrub ?: return false
	val current = _state.value
	if (current.projectOpenGeneration != scrub.generation || current.activeWorkspace.id != scrub.workspaceId) return false
	var overrides = scrub.overrides
	val changed = HashMap<ParameterId, Float>(values.size * 2)
	val composited = io.github.psd2live.render.SkiaGpu.hasActiveCompositor()
	for ((id, value) in values) {
		if (overrides[id] == value) continue
		overrides = overrides + (id to value)
		if (!composited) parameterScrubValues[id] = value
		changed[id] = value
	}
	if (changed.isEmpty()) return true
	livePoseChannel.setScrubValues(changed, overrides)
	parameterScrub = scrub.copy(overrides = overrides)
	synchronized(stateLock) {
		scrub.pending.values = overrides
		if (!composited) {
			// Software/headless fallback keeps reading state.parameterValues until the scrub finishes.
			updateState { latest ->
				if (latest.projectOpenGeneration != scrub.generation || latest.activeWorkspace.id != scrub.workspaceId) latest
				else latest.copy(parameterValues = latest.parameterValues + changed)
			}
		}
	}
	io.github.psd2live.render.SkiaGpu.requestAllRedraws()
	return true
}

/**
 * The authored pose every view resolves at: [values] (the authored pose, or an evaluated frame built from the
 * committed one), then the changes still waiting for their commits, then the slider being dragged.
 */
internal fun PSD2LiveViewModel.parameterScrubPoseImpl(current: PSD2LiveState, values: Map<ParameterId, Float>) : Map<ParameterId, Float> {
	val pending = pendingPoseValues(current)
	val shown = if (pending.isEmpty()) values else values + pending
	val scrub = parameterScrub ?: return shown
	return if (scrub.generation == current.projectOpenGeneration && scrub.workspaceId == current.activeWorkspace.id && scrub.overrides.isNotEmpty())
		shown + scrub.overrides else shown
}

internal fun PSD2LiveViewModel.showParameterSnapNotice(targets: Map<ParameterId, Float>, puppet: io.github.psd2live.rig.model.PuppetModel) {
	val items = targets.entries.map { (id, value) ->
		val name = puppet.parameters.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } ?: id.raw
		val formatted = if (kotlin.math.abs(value - kotlin.math.round(value)) < 1e-4f) kotlin.math.round(value).toInt().toString()
			else "%.2f".format(java.util.Locale.ROOT, value).trimEnd('0').trimEnd('.')
		name to formatted
	}
	val text = when (items.size) {
		0 -> return
		1 -> tr("canvas.snap.notice.one", items[0].first, items[0].second)
		2 -> tr("canvas.snap.notice.two", items[0].first, items[0].second, items[1].first, items[1].second)
		else -> tr("canvas.snap.notice.many", items[0].first, items[0].second, items.size)
	}
	_parameterSnapNotice.value = text
	parameterSnapNoticeJob?.cancel()
	parameterSnapNoticeJob = scope.launch {
		delay(1800L)
		if (_parameterSnapNotice.value == text) _parameterSnapNotice.value = null
	}
}

internal fun PSD2LiveViewModel.launchParameterSnap(targets: Map<ParameterId, Float>, expectedState: String, onReady: () -> Unit) : Boolean {
	parameterSnapJob?.cancel()
	parameterSnapJob = scope.launch {
		try {
			animateParameterValues(targets, durationMs = 220L, expectedState)
			onReady()
		} catch (failure: Exception) {
			if (failure is kotlinx.coroutines.CancellationException) throw failure
			updateState { it.copy(statusText = failure.message ?: "Could not snap pose") }
		}
	}
	return true
}

/**
 * Glue welds where the meshes rest, as Cubism's glue: when the pose is off its defaults, animates every parameter
 * back to its default, then invokes [onReady]. Returns true when an animation started;
 * false when the pose already rests.
 */
internal fun PSD2LiveViewModel.snapPoseToDefaultsImpl(onReady: () -> Unit) : Boolean {
	val puppet = _state.value.previewModel?.rig?.puppet ?: return false
	val pose = _state.value.parameterValues
	val targets = puppet.parameters.filter { parameter ->
		pose[parameter.id]?.let { kotlin.math.abs(it - parameter.default) >= io.github.psd2live.rig.model.EPS_KEY } == true
	}.associate { it.id to it.default }
	if (targets.isEmpty()) return false
	val expectedState = currentWorkspaceState() ?: return false
	return launchParameterSnap(targets, expectedState, onReady)
}

internal fun PSD2LiveViewModel.snapAxesToNearestKeysImpl(axes: List<io.github.psd2live.rig.model.KeyformAxis>, onReady: () -> Unit) : Boolean {
	val puppet = _state.value.previewModel?.rig?.puppet ?: return false
    return snapAxesToNearestKeysOnModel(axes, puppet, onReady)
}

internal fun PSD2LiveViewModel.snapAxesToNearestKeysOnModelImpl(axes: List<io.github.psd2live.rig.model.KeyformAxis>, puppet: io.github.psd2live.rig.model.PuppetModel, onReady: () -> Unit) : Boolean {
	if (axes.isEmpty()) return false
	val pose = _state.value.parameterValues
	val defaults = puppet.parameters.associate { it.id to it.default }
	val targets = io.github.psd2live.core.nearestKeyPose(axes, pose, defaults)
	if (targets.isEmpty()) return false
	val expectedState = currentWorkspaceState() ?: return false
	showParameterSnapNotice(targets, puppet)
	return launchParameterSnap(targets, expectedState, onReady)
}

/**
 * Eases [targets] in as the authored pose every view shows, then commits them once. The frames are a pending
 * change, so a commit landing meanwhile keeps them; a cancelled snap returns to the committed pose.
 */
internal suspend fun PSD2LiveViewModel.animateParameterValues(targets: Map<ParameterId, Float>, durationMs: Long, state: String) {
	val initial = _state.value
	val from = targets.mapValues { (id, _) -> initial.parameterValues[id] ?: targets.getValue(id) }
	stopPlaybackForAuthoring()
	val pending = showPendingPose(from)
	var submitted = false
	try {
		val startedAt = System.nanoTime()
		while (true) {
			val t = ((System.nanoTime() - startedAt) / 1_000_000.0 / durationMs).toFloat().coerceIn(0f, 1f)
			val eased = t * t * (3f - 2f * t)
			val current = currentWorkspaceState()
			if (current != ownPoseLineage(state)) throw io.github.psd2live.application.WorkspaceConflict(state, current ?: "unloaded")
			val values = targets.mapValues { (id, to) -> from.getValue(id) + (to - from.getValue(id)) * eased }
			synchronized(stateLock) {
				pending.values = values
				updateState { latest ->
					if (latest.projectOpenGeneration != pending.generation || latest.activeWorkspace.id != pending.workspaceId) latest
					else latest.copy(parameterValues = latest.parameterValues + values).authoringPose(latest.activeCanvas.mode == CanvasMode.EDIT)
				}
			}
			if (t >= 1f) break
			delay(16L)
		}
		pending.values = targets
		submitted = true
		val committed = submitParameterValues(pending, state, autoKey = null) ?: return
		check(committed.await()) { "Could not snap pose" }
	} finally {
		if (!submitted) discardPendingPose(pending)
	}
}

/**
 * Removes [id]'s keyforms from the selected mesh or deformer, every track of it, collapsed at the parameter's
 * default: the object no longer follows the parameter. One history step; undo binds it again.
 */
internal fun PSD2LiveViewModel.unbindParameterFromSelectionImpl(id: ParameterId) {
	val current = _state.value
	val model = current.previewModel ?: return
	val puppet = model.rig.puppet
	val owner = puppet.selectedParameterOwner(current.selectedLayerId, current.selectedDeformerId, model.rig.ownLayerIdByDrawableId) ?: return
	val target = when (owner.kind) {
		"mesh" -> "mesh:${owner.id}"
		else -> when (puppet.deformers.firstOrNull { it.id.raw == owner.id }) {
			is Deformer.Warp -> "warp:${owner.id}"
			is Deformer.Rotation -> "rotation:${owner.id}"
			null -> return
		}
	}
	val name = puppet.drawables.firstOrNull { it.id.raw == owner.id }?.name
		?: puppet.deformers.firstOrNull { it.id.raw == owner.id }?.name ?: owner.id
	val parameter = puppet.parameters.firstOrNull { it.id == id }?.name ?: id.raw
	val expected = currentWorkspaceState() ?: return
	val command = kotlinx.serialization.json.buildJsonObject {
		put("op", "delete"); put("target", target); put("parameter", id.raw)
	}
	saveAuthoringEdits(expected, kotlinx.serialization.json.JsonArray(listOf(command))) { failure ->
		if (failure != null) setErrorMessage(failure)
		else updateState { it.withLog(tr("parameters.unbound", parameter, name), level = LogLevel.INFO, tag = "Parameters") }
	}
}

internal fun PSD2LiveViewModel.resetParameterImpl(id: ParameterId) {
	val model = _state.value.previewModel
	val param = model?.rig?.puppet?.parameters?.firstOrNull { it.id == id }
	val defaultVal = param?.default ?: 0f
	setParameterValue(id, defaultVal)
	if (id == StandardParameters.ANGLE_X || id == StandardParameters.EYE_BALL_X || id == StandardParameters.BODY_X) {
		pointerX = 0f
	}
	if (id == StandardParameters.ANGLE_Y || id == StandardParameters.EYE_BALL_Y || id == StandardParameters.BODY_Y) {
		pointerY = 0f
	}
}

internal fun PSD2LiveViewModel.samePoseValues(a: Map<ParameterId, Float>, b: Map<ParameterId, Float>) : Boolean {
	if (a === b) return true
	if (a.size != b.size) return false
	for ((id, av) in a) {
		val bv = b[id] ?: return false
		if (kotlin.math.abs(av - bv) > 1e-5f) return false
	}
	return true
}

internal fun PSD2LiveViewModel.resetMotionDynamics() {
	pointerActive = false
	processPointerActive = false
	pointerX = 0f
	pointerY = 0f
	resetPreviewPhysics()
	stopProcessMotion()
	lastTick = System.nanoTime()
}

/**
 * Both projections validate before publishing any authored pose or document candidate. The authored values
 * themselves are not compared: a change the panels already show while its own commit waits is kept over the
 * committed pose instead of failing an earlier commit.
 */
internal fun PSD2LiveViewModel.projectAuthoredPose(expected: PSD2LiveState, pose: io.github.psd2live.application.WorkspacePose,
                                changed: Boolean, commit: PendingPoseCommit? = null,
                                documentProjection: () -> Unit) = synchronized(stateLock) {
    checkPoseProjection(expected)
    documentProjection()
    applyPreviewSession(_state.value, pose, changed, commit)
}

internal fun PSD2LiveViewModel.checkPoseProjection(expected: PSD2LiveState) {
    val current = _state.value
    check(current.projectId == expected.projectId && current.activeWorkspace.id == expected.activeWorkspace.id &&
        current.projectOpenGeneration == expected.projectOpenGeneration && current.previewModel === expected.previewModel &&
        current.lockedParameters == expected.lockedParameters) {
        "Preview session changed while the operation was being prepared"
    }
}

/**
 * Explicit session application: unlike a slider gesture, this cannot invoke automatic keying. [commit] names the
 * queued GUI change this projects; the changes queued after it stay shown on top of [pose].
 */
internal fun PSD2LiveViewModel.applyPreviewSessionImpl(expected: PSD2LiveState, pose: io.github.psd2live.application.WorkspacePose, persistedChange: Boolean, commit: PendingPoseCommit?) = synchronized(stateLock) {
    checkPoseProjection(expected)
    val current = _state.value
    val workspaceId = commit?.workspaceId ?: current.activeWorkspace.id
    val shown = pose.values + consumePendingPose(current.projectOpenGeneration, workspaceId, commit?.id)
    if (workspaceId != current.activeWorkspace.id) {
        // Focus moved on while the change waited: it lands in the workspace it was made in.
        projectWorkspacePose(current.projectOpenGeneration, workspaceId, pose.values, pose.locked)
        if (persistedChange && current.analysis != null)
            updateState { it.copy(projectDirty = true, projectEditVersion = it.projectEditVersion + 1) }
        return@synchronized
    }
    val currentlyShown = parameterScrubPose(current, current.parameterValues)
    val alreadyShown = samePoseValues(currentlyShown, shown) && current.lockedParameters == pose.locked
    if (alreadyShown && !current.animationEnabled && !motionEditor.playing && !persistedChange) return@synchronized
    if (alreadyShown && commit != null) {
        // The GUI's own change landed exactly as the views already show it: a running swing keeps going
        // instead of restarting from rest when the commit arrives.
        if (persistedChange && current.analysis != null)
            updateState { it.copy(projectDirty = true, projectEditVersion = it.projectEditVersion + 1) }
        return@synchronized
    }
    resetMotionDynamics()
    motionEditor.playing = false
    updateState {
        it.copy(animationEnabled = false, parameterValues = shown, previewParameterValues = shown,
            lockedParameters = pose.locked, projectDirty = it.projectDirty || (persistedChange && it.analysis != null),
            projectEditVersion = it.projectEditVersion + if (persistedChange && it.analysis != null) 1 else 0)
            .authoringPose(it.activeCanvas.mode == CanvasMode.EDIT)
    }
}

/** Projects authored poses a settings commit released, in the same CAS that published them. */
internal fun PSD2LiveViewModel.projectWorkspacePoses(expected: PSD2LiveState, poses: Map<String, io.github.psd2live.application.WorkspacePose>) = synchronized(stateLock) {
    val current = _state.value
    check(current.projectId == expected.projectId && current.projectOpenGeneration == expected.projectOpenGeneration) {
        "Workspace changed while the operation was being prepared"
    }
    updateState { state ->
        val workspaces = state.workspaces.map { workspace ->
            val pose = poses[workspace.id]
            if (pose == null || workspace.id == state.activeWorkspace.id) workspace
            else workspace.withPose((workspace.pose ?: WorkspacePose.capture(workspace.activeCanvas.presentation))
                .copy(parameterValues = pose.values + pendingPoseValues(state.projectOpenGeneration, workspace.id),
                    lockedParameters = pose.locked, previewParameterValues = emptyMap()))
        }
        val active = poses[state.activeWorkspace.id]
        val next = state.copy(workspaces = workspaces)
        if (active == null) next else {
            val shown = active.values + pendingPoseValues(state)
            next.copy(parameterValues = shown, previewParameterValues = shown, lockedParameters = active.locked)
        }
    }
}

internal fun PSD2LiveViewModel.resetAllParametersImpl() {
	editPreviewSession(kotlinx.serialization.json.buildJsonObject { put("mode", "reset") })
}

internal fun PSD2LiveViewModel.knownParameterIds(parameters: List<io.github.psd2live.rig.model.Parameter>): Set<ParameterId> {
	if (cachedKnownParamsRef !== parameters) {
		val set = HashSet<ParameterId>(parameters.size * 2)
		for (i in parameters.indices) set.add(parameters[i].id)
		cachedKnownParamIds = set
		cachedKnownParamsRef = parameters
	}
	return cachedKnownParamIds
}

internal fun PSD2LiveViewModel.canvasPoseImpl(
	current: PSD2LiveState,
	live: Map<ParameterId, Float>,
): Map<ParameterId, Float> {
	canvasEditors[current.activeWorkspace.id to current.activeCanvas.id]?.capturedEditPose?.let { return it }
	val trial = interior.poseFor(current)
	val effectiveLive = if (motionEditor.scrubbing) livePose.value else live
	val shown = shownPose(current, effectiveLive)
	val pose = if (swingPreviewValues.isEmpty() && trial.isEmpty()) {
		shown
	} else {
		HashMap<ParameterId, Float>((shown.size + swingPreviewValues.size + trial.size) * 2).apply {
			putAll(shown)
			if (swingPreviewValues.isNotEmpty()) putAll(swingPreviewValues)
			if (trial.isNotEmpty()) putAll(trial)
		}
	}
	val parameters =
		interior.modelFor(current)?.parameters
			?: current.previewModel?.rig?.puppet?.parameters
			?: return pose
	val known = knownParameterIds(parameters)
	var allKnown = true
	for (key in pose.keys) {
		if (key !in known) {
			allKnown = false
			break
		}
	}
	val filtered = if (allKnown) pose else HashMap<ParameterId, Float>(pose.size * 2).apply {
		for ((k, v) in pose) if (k in known) put(k, v)
	}
	return io.github.psd2live.core.boundedPreviewPose(filtered, parameters)
}
