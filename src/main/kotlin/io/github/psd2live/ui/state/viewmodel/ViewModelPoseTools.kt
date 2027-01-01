/** Parameter snapshots, canvas ruler guides, onion skin, random pose, and pointer tracking helpers for [PSD2LiveViewModel]. */
package io.github.psd2live.ui.state

import io.github.psd2live.project.ParameterSnapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.JsonPrimitive
import io.github.psd2live.rig.model.ParameterId

internal fun PSD2LiveViewModel.resetPreviewParametersImpl() {
	resetAllParameters()
}

internal fun PSD2LiveViewModel.pruneParameterSnapshotPreview(current: PSD2LiveState) {
	val hover = parameterSnapshotHover ?: return
	if (hover.generation != current.projectOpenGeneration || hover.workspaceId != current.activeWorkspace.id ||
		hover.canvasId != current.activeCanvas.id || current.previewModel == null ||
		current.parameterSnapshots.none { it.id == hover.snapshotId }) parameterSnapshotHover = null
}

internal fun PSD2LiveViewModel.previewParameterSnapshotImpl(id: String) : ParameterSnapshotPreview? {
	val current = _state.value
	if (current.previewModel == null || current.parameterSnapshots.none { it.id == id }) return null
	return ParameterSnapshotPreview(id, current.projectOpenGeneration, current.activeWorkspace.id,
		current.activeCanvas.id).also { parameterSnapshotHover = it }
}

internal fun PSD2LiveViewModel.clearParameterSnapshotPreviewImpl(preview: ParameterSnapshotPreview) {
	if (parameterSnapshotHover === preview) parameterSnapshotHover = null
}

internal fun PSD2LiveViewModel.parameterSnapshotPreviewForImpl(canvasId: String) : ParameterSnapshot? {
	val hover = parameterSnapshotHover ?: return null
	val current = _state.value
	if (hover.generation != current.projectOpenGeneration || hover.workspaceId != current.activeWorkspace.id ||
		hover.canvasId != canvasId || hover.canvasId != current.activeCanvas.id) return null
	return current.parameterSnapshots.firstOrNull { it.id == hover.snapshotId }
}

/** Saves every parameter as the parameters panel shows it, the live pose included while previewing. */
internal fun PSD2LiveViewModel.saveParameterSnapshotImpl(name: String) {
    val values = shownParameterValues() ?: return
    editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.CreateSnapshot(java.util.UUID.randomUUID().toString(), name, values))
}

internal fun PSD2LiveViewModel.overwriteParameterSnapshotImpl(id: String) {
    val values = shownParameterValues() ?: return
    editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.UpdateSnapshot(id, values = values))
}

/** Loads a saved pose onto the parameters it still names; locked parameters keep their value. */
internal fun PSD2LiveViewModel.applyParameterSnapshotImpl(id: String) {
	val current = _state.value
	val snapshot = current.parameterSnapshots.firstOrNull { it.id == id } ?: return
    val workspace = workspaceBackend as? io.github.psd2live.application.WorkspaceAuxiliaryPort
    if (workspace != null) {
        workspace.applySavedSnapshotPose(workspace.savedProjectData().state, id)
        return
    }
    val parameters = current.previewModel?.rig?.puppet?.parameters ?: return
    val values = parameters.mapNotNull { parameter -> snapshot.values[parameter.id]
        ?.takeIf { parameter.id !in current.lockedParameters }?.let { parameter.id to it.coerceIn(parameter.min, parameter.max) } }.toMap()
    val pose = io.github.psd2live.application.WorkspacePose(current.parameterValues + values, current.lockedParameters)
    applyPreviewSession(current, pose, pose.values != current.parameterValues)
}

internal fun PSD2LiveViewModel.renameParameterSnapshotImpl(id: String, name: String) {
    editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.UpdateSnapshot(id, name = name))
}

internal fun PSD2LiveViewModel.deleteParameterSnapshotImpl(id: String) {
    editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.DeleteSnapshot(id))
}

/** The guides the edit canvases show: the ones still waiting to be saved, else the project's. */
internal fun PSD2LiveViewModel.canvasGuidesImpl(state: PSD2LiveState) : List<io.github.psd2live.project.CanvasGuide> =
	pendingCanvasGuides?.takeIf { it.first == state.projectOpenGeneration }?.second ?: state.canvasGuides

/** Replaces the edit canvases' ruler guides, as saved project data beside the snapshots, once no edit is running. */
internal fun PSD2LiveViewModel.setCanvasGuidesImpl(guides: List<io.github.psd2live.project.CanvasGuide>) {
	val current = _state.value
	if (current.analysis == null || guides == canvasGuides(current)) return
	pendingCanvasGuides = current.projectOpenGeneration to guides
	if (canvasGuideCommit?.isActive != true) canvasGuideCommit = scope.launch { commitCanvasGuides() }
}

internal fun PSD2LiveViewModel.clearCanvasGuidesImpl() {
	val current = _state.value
	val guides = canvasGuides(current)
	if (guides.isEmpty()) return
	clearedCanvasGuides = current.projectOpenGeneration to guides
	setCanvasGuides(emptyList())
}

/** Puts back the guides the last clear removed, beside any drawn since. */
internal fun PSD2LiveViewModel.restoreClearedCanvasGuidesImpl() {
	val (generation, cleared) = clearedCanvasGuides ?: return
	clearedCanvasGuides = null
	val current = _state.value
	if (generation != current.projectOpenGeneration) return
	setCanvasGuides(cleared.fold(canvasGuides(current)) { guides, guide ->
		if (guides.any { it.id == guide.id }) guides else io.github.psd2live.ui.CanvasGuides.put(guides, guide) })
}

internal fun PSD2LiveViewModel.workspaceIdle(state: PSD2LiveState) = !state.workspaceEditBusy && !state.editorDraftBusy

internal fun PSD2LiveViewModel.canvasEditorsIdle() = editorsSnapshot().none { it.busy || it.inGesture }

internal suspend fun PSD2LiveViewModel.commitCanvasGuides() {
	var conflicts = 0
	while (true) {
		val pending = pendingCanvasGuides ?: return
		if (!workspaceIdle(_state.value)) { _state.first(::workspaceIdle); continue }
		// A bake reads the state it started from between its rounds, so it is waited out too.
		if (simulation.isBakingActive()) {
			simulation.awaitActiveBakeOnce(); continue
		}
		if (!canvasEditorsIdle()) { androidx.compose.runtime.snapshotFlow { canvasEditorsIdle() }.first { it }; continue }
		val current = _state.value
		if (pending.first == current.projectOpenGeneration && current.analysis != null && pending.second != current.canvasGuides) {
			try { editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.SetCanvasGuides(pending.second)) }
			catch (failure: Exception) {
				if (failure is kotlinx.coroutines.CancellationException) throw failure
				// A write from elsewhere won the race: retry from its state on the next pass.
				if (failure is io.github.psd2live.application.WorkspaceConflict && ++conflicts < 3) { kotlinx.coroutines.yield(); continue }
				setErrorMessage(failure.message ?: failure.toString())
			}
		}
		conflicts = 0
		if (pendingCanvasGuides === pending) pendingCanvasGuides = null
	}
}

/**
 * The edit canvas a panel's canvas aid acts on - the onion skin, the random pose's parameters being edited: the
 * active canvas when it edits, else the first shown edit canvas; null with none.
 */
internal fun PSD2LiveViewModel.aidCanvasImpl(state: PSD2LiveState) : CanvasWindowState? {
	val workspace = state.activeWorkspace
	return workspace.activeCanvas.takeIf { it.mode == CanvasMode.EDIT && it.id !in workspace.hiddenModules }
		?: workspace.canvases.firstOrNull { it.mode == CanvasMode.EDIT && it.id !in workspace.hiddenModules }
}

/** Turns the onion skin of [aidCanvas] on or off, or changes its settings. */
internal fun PSD2LiveViewModel.setOnionSkinImpl(update: (io.github.psd2live.ui.CanvasAidOptions) -> io.github.psd2live.ui.CanvasAidOptions) {
	val canvas = aidCanvas() ?: return
	setCanvasViewOptions(canvas.id, canvas.view.copy(aids = update(canvas.view.aids)), CanvasMode.EDIT)
}

/**
 * Sets the unlocked parameters of the scope to random values in their ranges, to look for the combinations
 * that break. The first random pose remembers the values it replaced, so [restoreRandomPose] puts them back
 * however many follow. The pose is authored like a slider's, without keying an open motion.
 */
internal fun PSD2LiveViewModel.applyRandomPoseImpl(canvasId: String) {
	val current = _state.value
	val puppet = current.previewModel?.rig?.puppet ?: return
	val parameters = puppet.parameters
	// A preview canvas, or an edit canvas with no parameter picked yet, has nothing being edited: all of them move.
	val targets = if (randomPose.scope == io.github.psd2live.ui.RandomPoseScope.EDITING)
		canvasEditorFor(canvasId).deformationParameterIds().mapTo(HashSet(), ::ParameterId).takeIf { it.isNotEmpty() } else null
	val values = io.github.psd2live.ui.RandomPose.sample(parameters, targets, current.lockedParameters, randomPose.amount,
		kotlin.random.Random.Default)
	if (values.isEmpty()) return
	val saved = randomPose.restore?.takeIf { randomPoseRestorable(it, current) }
	val before = parameters.associate { it.id to (current.parameterValues[it.id] ?: it.default) }
	randomPose.restore = RandomPoseRestore(current.projectOpenGeneration, current.activeWorkspace.id,
		saved?.values ?: before)
	setParameterValues(values, autoKey = null)
}

/** Whether [restore] still belongs to the project and workspace on screen. */
internal fun PSD2LiveViewModel.randomPoseRestorableImpl(restore: RandomPoseRestore, state: PSD2LiveState) =
	restore.generation == state.projectOpenGeneration && restore.workspaceId == state.activeWorkspace.id &&
		state.previewModel != null

/** Puts back the pose the first random pose replaced. */
internal fun PSD2LiveViewModel.restoreRandomPoseImpl() {
	val saved = randomPose.restore ?: return
	randomPose.restore = null
	val current = _state.value
	if (!randomPoseRestorable(saved, current)) return
	val known = current.previewModel?.rig?.puppet?.parameters?.mapTo(HashSet()) { it.id } ?: return
	setParameterValues(saved.values.filterKeys { it in known && it !in current.lockedParameters }, autoKey = null)
}

/** Every parameter as the parameters panel shows it, the live pose included while previewing. */
internal fun PSD2LiveViewModel.shownParameterValues() : Map<ParameterId, Float>? {
	val current = _state.value
	val parameters = current.previewModel?.rig?.puppet?.parameters ?: return null
	val live = current.activeCanvas.mode == CanvasMode.PREVIEW && current.activeWorkspace.pose?.authoringPose != true && current.previewLive && (current.animationEnabled || current.mouseTrackingEnabled ||
		current.previewPhysicsActive)
	val pose = if (live) livePose.value else emptyMap()
	return parameters.associate { it.id to (pose[it.id] ?: current.parameterValues[it.id] ?: it.default) }
}

internal fun PSD2LiveViewModel.unlockAllParametersImpl() {
	val locked = _state.value.lockedParameters
	if (locked.isNotEmpty()) editPreviewSession(kotlinx.serialization.json.buildJsonObject { put("mode", "set"); putJsonObject("locks") { locked.forEach { put(it.raw, false) } } })
}

internal fun PSD2LiveViewModel.setMouseTrackingEnabledImpl(enabled: Boolean) {
	val pointer = if (enabled && pointerActive) kotlinx.serialization.json.JsonArray(listOf(
		kotlinx.serialization.json.JsonPrimitive(pointerX), kotlinx.serialization.json.JsonPrimitive(-pointerY))) else null
	if (!configurePlayback("tracking", kotlinx.serialization.json.buildJsonObject { put("enabled", enabled); pointer?.let { put("pointer", it) } })) {
		if (workspaceBackend != null && currentWorkspaceState() != null) return
		val current = _state.value
		updateCanvasPresentation(current.activeWorkspace.id, current.previewControlCanvas().id, CanvasMode.PREVIEW) {
			it.copy(mouseTrackingEnabled = enabled)
		}
	}
	if (!enabled) {
		pointerActive = false
		pointerX = 0f
		pointerY = 0f
	}
}

internal fun PSD2LiveViewModel.setSmoothMouseTrackingImpl(enabled: Boolean) {
	val current = _state.value
	if (!configurePlayback("tracking", buildJsonObject {
		put("enabled", current.mouseTrackingEnabled); put("smooth", enabled)
		if (pointerActive) put("pointer", kotlinx.serialization.json.JsonArray(listOf(
			kotlinx.serialization.json.JsonPrimitive(pointerX), kotlinx.serialization.json.JsonPrimitive(-pointerY))))
	})) {
		if (workspaceBackend != null && currentWorkspaceState() != null) return
		updateState { it.copy(smoothMouseTracking = enabled) }
	}
}

internal fun PSD2LiveViewModel.updatePointerImpl(screenNormX: Float, screenNormY: Float, owner: String?) {
    if (owner != null) canvasPointers[owner] = screenNormX.coerceIn(-1f, 1f) to screenNormY.coerceIn(-1f, 1f)
    pointerOwner = owner
	pointerActive = true
	pointerX = screenNormX.coerceIn(-1f, 1f)
	pointerY = screenNormY.coerceIn(-1f, 1f)
	sendPlaybackPointer(pointerX to -pointerY)
}

/** Only the coordinates: the next clock frame evaluates them, so a mouse move costs no frame or state update. */
internal fun PSD2LiveViewModel.sendPlaybackPointer(pointer: Pair<Float, Float>?) {
	val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return
	try { port.playbackPointer(pointer) } catch (_: IllegalArgumentException) { /* A non-finite pointer is not tracked. */ }
}

internal fun PSD2LiveViewModel.clearPointerImpl(owner: String?) {
    if (owner != null) canvasPointers.remove(owner) else canvasPointers.clear()
    if (owner != null && pointerOwner != owner) return
    pointerOwner = null
	pointerActive = false
	processPointerActive = false
	sendPlaybackPointer(null)
}

internal fun PSD2LiveViewModel.clearErrorMessageImpl() {
	updateState { it.copy(errorMessage = null) }
}

internal fun PSD2LiveViewModel.setErrorMessageImpl(message: String?) {
	updateState { it.copy(errorMessage = message) }
}
