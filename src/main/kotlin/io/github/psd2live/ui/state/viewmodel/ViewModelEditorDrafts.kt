/** ViewModel extensions for editor draft submission, history checkout, commit presentation, and preview rebuilds. */
package io.github.psd2live.ui.state

import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.application.canvasLayers
import io.github.psd2live.project.WorkspaceHistorySnapshot
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import io.github.psd2live.ui.state.PSD2LiveViewModel.EditorSessionHold
import io.github.psd2live.ui.state.PSD2LiveViewModel.TakenDraft
import io.github.psd2live.util.runBestEffort

/**
 * Ends a field session and records whatever it was holding.
 *
 * The edit is recorded before the session closes: closing it can ask the workspace to record an
 * editor change, and the object edit is the one that has to land first.
 */
internal fun PSD2LiveViewModel.beginEditorSessionInternal(token: String) = beginEditorSession(token)

internal fun PSD2LiveViewModel.endEditorFieldImpl(token: String) {
    sceneHierarchy.flushPendingRigEdit(token)
    editorSessions.end(token)
}

/** Closes every open field session so a save or a window close sees the value just typed. */
internal fun PSD2LiveViewModel.flushEditorFieldsImpl() {
	canvasGestures.flush()
	commitParameterScrub()
	editorSessions.flush()
	commitMotionKeyField()
}

internal fun PSD2LiveViewModel.editorChanged(summary: String? = null) {
    val backend = workspaceBackend
    val taken = synchronized(stateLock) {
        editorDraftHasDocumentEdits = true
        if (editorSessions.anyOpen) null else takeEditorChangeLocked(backend)
    }
    if (taken != null && backend != null) submitTakenEditorChange(backend, taken, summary)
}

internal fun PSD2LiveViewModel.takeEditorChangeLocked(backend: WorkspaceBackend?) : TakenDraft? {
    val session = EditorSessionHold(editorSettingsIntents.toList(), editorYieldedSettings.toSet() + editorTouchedSettings,
        editorSettingsEffects.toList(), editorDraftHasDocumentEdits)
    editorSettingsIntents.clear(); editorYieldedSettings.clear(); editorTouchedSettings.clear()
    editorSettingsEffects.clear(); editorDraftHasDocumentEdits = false
    backend ?: return null
    val intents = session.intents
    val captured = _state.value
    if (captured.analysis == null) return null
    val document = WorkspaceStateCodec.document(captured)
    // The draft's untouched fields mirror the last commit shown here. The runtime publishes a commit's state
    // only after showing it, so the state read now may be older than that commit; the queue then carries
    // the draft from origin onto it.
    val origin = shownDocument?.takeIf { it.first == captured.projectOpenGeneration }?.second
    val expected = backend.snapshot()
    if (!expected.loaded || expected.projectId == null) return null
    // A switch turned off and back on leaves the document as it was but still released poses.
    if (intents.isEmpty() && !captured.editorDraftBusy && (document == origin ||
        io.github.psd2live.project.WorkspaceRevisions.of(document) == expected.revisionId)) return null
    // The draft's commit checks the state still holds this document and installs its own model. A local
    // preview rebuild in flight would write rigEdits/atlasSize in between, so it is superseded here.
    previewRebuildToken++
    previewRebuildJob?.cancel()
    // A setting another author's commit changed (or won) during the session keeps that value where a switch
    // replayed with the draft would write another - unless the editor has changed it again since.
    val yielded = session.yielded.filterTo(HashSet()) { key -> origin != null && document.settings[key] == origin.settings[key] }
    // A switch withdrawn whole also leaves out what it does to the preview.
    val effects = session.effects.filterNot { (changes, _) -> changes.keys.all { it in yielded } }.map { it.second }
    editorDraftCount++
    updateState { it.copy(editorDraftBusy = true) }
    return TakenDraft(captured, io.github.psd2live.application.WorkspaceEditorDraft(document, origin, yielded), expected,
        intents, effects, !session.documentEdits && intents.isNotEmpty())
}

internal fun PSD2LiveViewModel.submitTakenEditorChange(
    backend: WorkspaceBackend,
    taken: TakenDraft,
    summary: String? = null,
) : kotlinx.coroutines.Deferred<WorkspaceMutationResult> {
    val workspace: io.github.psd2live.application.WorkspaceEditorDraftPort = backend
    val (current, draft, expected) = taken
    val intents = taken.intents
    val effects = taken.effects
    val settingsOnly = taken.settingsOnly
    val result = try {
        if (settingsOnly) workspace.submitEditorSettingsDraft(expected.projectId!!, expected.state, draft, intents,
            summary ?: "Updated model presets", MutationAuthor.USER)
        else workspace.submitEditorDraft(expected.projectId!!, expected.state, draft, intents,
            summary ?: "Workspace changed in the editor", MutationAuthor.USER)
    } catch (failure: Throwable) {
        synchronized(stateLock) {
            editorDraftCount--
            updateState { it.copy(editorDraftBusy = editorDraftCount > 0) }
        }
        throw failure
    }
    scope.launch {
        var committed = false
        try { result.await(); committed = true }
        catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            updateState { state ->
                if (state.projectId != current.projectId || state.projectOpenGeneration != current.projectOpenGeneration) state
                else state.copy(errorMessage = failure.message ?: "Could not save editor changes")
            }
        } finally {
            synchronized(stateLock) {
                editorDraftCount--
                updateState { it.copy(editorDraftBusy = editorDraftCount > 0) }
            }
        }
        if (committed && _state.value.projectId == current.projectId && _state.value.projectOpenGeneration == current.projectOpenGeneration) {
            effects.forEach { effect ->
                try { effect() }
                catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    addLog(tr("log.previewUpdateFailed", failure.message ?: failure.javaClass.simpleName), level = LogLevel.WARNING, tag = "Preset")
                }
            }
        }
    }
    return result
}

internal fun PSD2LiveViewModel.commitEditorChange(summary: String? = null) : kotlinx.coroutines.Deferred<WorkspaceMutationResult>? {
    val backend = workspaceBackend
    // The session's switches, what they yielded, what commits touched meanwhile, the draft and the commit it
    // mirrors are read in one section: a commit shown in between would otherwise go unrecorded.
    val taken = synchronized(stateLock) { takeEditorChangeLocked(backend) } ?: return null
    return submitTakenEditorChange(backend!!, taken, summary)
}

internal fun PSD2LiveViewModel.installSavedProjectData(expected: PSD2LiveState, before: io.github.psd2live.project.WorkspaceAuxiliaryData,
                                      next: io.github.psd2live.project.WorkspaceAuxiliaryData) = synchronized(stateLock) {
    val current = _state.value
    check(current.projectId == expected.projectId && current.projectOpenGeneration == expected.projectOpenGeneration &&
        current.savedProjectData() == before) {
        "Saved project data changed while the operation was being prepared"
    }
    updateState { it.copy(parameterSnapshots = next.parameterSnapshots, historyAnnotations = next.historyAnnotations,
        canvasGuides = next.canvasGuides, timelineAids = next.timelineAids, projectDirty = it.projectDirty || it.analysis != null, projectEditVersion = it.projectEditVersion + 1,
        projectAuxiliaryVersion = it.projectAuxiliaryVersion + 1) }
}

internal fun PSD2LiveViewModel.editSavedProjectData(edit: io.github.psd2live.application.WorkspaceAuxiliaryEdit) {
    val workspace = workspaceBackend as? io.github.psd2live.application.WorkspaceAuxiliaryPort
    if (workspace != null) {
        workspace.editSavedProjectData(workspace.savedProjectData().state, edit)
        return
    }
    updateState { current ->
        val before = current.savedProjectData()
        val next = io.github.psd2live.application.WorkspaceAuxiliaryEdits.apply(before, edit,
            current.previewModel?.rig?.puppet?.parameters.orEmpty(), current.historySnapshot?.nodes.orEmpty().mapTo(HashSet()) { it.id })
        if (next == before) current else current.copy(parameterSnapshots = next.parameterSnapshots,
            historyAnnotations = next.historyAnnotations, canvasGuides = next.canvasGuides, timelineAids = next.timelineAids, projectDirty = current.projectDirty || current.analysis != null,
            projectEditVersion = current.projectEditVersion + 1, projectAuxiliaryVersion = current.projectAuxiliaryVersion + 1)
    }
}

internal fun PSD2LiveViewModel.redoHistoryImpl() = stepHistory { history ->
    val children = history.nodes.filter { it.parentId == history.headNodeId }
    when (children.size) {
        1 -> children.single().id
        else -> {
            if (children.size > 1) showHistoryModule()
            null
        }
    }
}

/**
 * Commits a field that is still being typed, then chooses the history node from the head that commit
 * produced. Undo and redo are handled before a focused field sees the key, so leaving the session open
 * would drop the typed value and let a later blur commit it onto the checked-out document.
 */
internal fun PSD2LiveViewModel.stepHistory(choose: (WorkspaceHistorySnapshot) -> String?) {
    if (_state.value.workspaceEditBusy) return
    checkoutHistorySelection { history -> history?.let(choose) }
}

internal fun PSD2LiveViewModel.setHistoryViewImpl(zoom: Float, x: Float, y: Float, search: String, showHidden: Boolean) {
    updateState { if (it.historyZoom == zoom && it.historyPanX == x && it.historyPanY == y && it.historySearch == search && it.historyShowHidden == showHidden) it
        else it.copy(historyZoom = zoom, historyPanX = x, historyPanY = y, historySearch = search, historyShowHidden = showHidden) }
}

internal fun PSD2LiveViewModel.updateHistorySnapshotImpl(snapshot: WorkspaceHistorySnapshot) {
	// Commits publish from several threads: a snapshot read before a later commit must not land after it.
	val backend = workspaceBackend as? DesktopWorkspace
	updateState {
		val head = backend?.currentHistoryHead()
		if (head != null && head != snapshot.headNodeId) return@updateState it
		it.copy(historySnapshot = snapshot, projectDirty = it.projectDirty || (it.historySnapshot != null && it.historySnapshot.headNodeId != snapshot.headNodeId), projectEditVersion = it.projectEditVersion + if (it.historySnapshot?.headNodeId != snapshot.headNodeId) 1 else 0)
	}
}

internal fun PSD2LiveViewModel.selectHistoryNodeImpl(nodeId: String?) {
	updateState { it.copy(selectedHistoryNodeId = nodeId) }
}

internal fun PSD2LiveViewModel.checkoutHistorySelection(choose: (WorkspaceHistorySnapshot?) -> String?) {
	// A field still being typed has to land before the checkout replaces the document, or a later blur
	// commits that value onto the node this checkout installed.
	flushEditorFields()
	// Include draft settlement and node selection in the busy interval: save and later history steps
	// must not capture the head before this step's checkout lands.
	val marked = !_state.value.canvasEditBusy
	if (marked) updateState { it.copy(canvasEditBusy = true) }
	// A local preview rebuild in flight would publish the document the checkout is leaving over the one it installs.
	synchronized(stateLock) { previewRebuildToken++; previewRebuildJob?.cancel() }
	scope.launch {
		try {
			runBestEffort("ViewModelEditorDrafts.awaitEditorDrafts") { workspaceBackend?.awaitEditorDrafts() }
			val nodeId = choose(_state.value.historySnapshot) ?: return@launch
			val ws = workspaceBackend ?: throw IllegalStateException("Agent workspace is not attached")
			val result = withContext(Dispatchers.Default) {
				ws.checkoutHistory(nodeId, io.github.psd2live.project.MutationAuthor.USER)
			}
			// The history snapshot logs the checkout; this only reflects it in the status bar.
			updateState { current ->
				current.copy(
					statusText = result.summary,
					selectedHistoryNodeId = nodeId,
				)
			}
		} catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
			val err = failure.message ?: failure.javaClass.simpleName
			// The error the window reports is logged with it.
			updateState { it.copy(errorMessage = err) }
		} finally {
			if (marked) updateState { it.copy(canvasEditBusy = false) }
		}
	}
}

/** Runs or stops the generated idle on the workspace session; its frame switches every view. */
internal fun PSD2LiveViewModel.setAnimationEnabledImpl(enabled: Boolean) {
	if (!configurePlayback("animation", kotlinx.serialization.json.buildJsonObject { put("enabled", enabled) })) {
		if (workspaceBackend != null && currentWorkspaceState() != null) return
		// No session yet (no project): only the projection can show the switch.
		if (enabled) motionEditor.playing = false
		val current = _state.value
		updateCanvasPresentation(current.activeWorkspace.id, current.previewControlCanvas().id, CanvasMode.PREVIEW) {
			it.copy(animationEnabled = enabled)
		}
	}
	lastTick = System.nanoTime()
}

internal fun PSD2LiveViewModel.setParameterSearchQueryImpl(query: String) {
	updateState { it.copy(parameterSearchQuery = query) }
}

// ---- Selection, visibility, deletion & reparenting ([SceneHierarchyController]) ----

/**
 * Shows one already-built authoritative commit atomically in Compose and the preview. Under Immediate-Mode SSOT,
 * [next] is the single source of truth; a state already showing another project load is left alone.
 */
internal fun PSD2LiveViewModel.showWorkspaceCommit(
	preview: RigPreviewModel,
	base: io.github.psd2live.project.WorkspaceDocument?,
	next: io.github.psd2live.project.WorkspaceDocument,
	status: String,
	expectedProjectId: String? = _state.value.projectId,
	expectedProjectOpenGeneration: Long = _state.value.projectOpenGeneration,
) {
	var applied = false
	var drafted = false
	var discarded = false
	updateState { current ->
		applied = false
		if (current.projectId != expectedProjectId || current.projectOpenGeneration != expectedProjectOpenGeneration) return@updateState current
		val draft = current.analysis?.let { WorkspaceStateCodec.document(current) }
		val mirrored = shownDocument?.takeIf { it.first == current.projectOpenGeneration }?.second
		discarded = base == null && draft != null && draft != (mirrored ?: next)
		if (base == null) discardEditorSessionDrafts()
		val conflictedKeys = HashSet<String>()
		val shownSettings = if (base != null && draft != null) {
			val merged = next.settings.toMutableMap()
			val allKeys = base.settings.keys + draft.settings.keys + next.settings.keys
			for (k in allKeys) {
				val bv = base.settings[k]
				val dv = draft.settings[k]
				val nv = next.settings[k]
				if (dv != bv) {
					if (nv == bv) {
						if (dv != null) merged[k] = dv else merged.remove(k)
					} else {
						conflictedKeys += k
					}
				}
			}
			kotlinx.serialization.json.JsonObject(merged)
		} else next.settings
		val shown = if (shownSettings == next.settings) next else next.copy(settings = shownSettings)
		shownDocument = current.projectOpenGeneration to next
		if (base != null && editorSettingsIntents.isNotEmpty())
			(base.settings.keys + next.settings.keys).filterTo(editorTouchedSettings) { base.settings[it] != next.settings[it] }
		applied = true
		previewRebuildToken++
		drafted = shown.settings != next.settings
		dropSettingsIntents(conflictedKeys)
		val settings = shown.settings
		val layerVisibility = shown.layerVisibility
		val layerOverrides = shown.layerOverrides
		val parentOverrides = shown.parentOverrides
		val rigEdits = shown.rigEdits
		val layout = shown.layout
		val assets = io.github.psd2live.application.asset.AssetPoolProjection.withModifierDerived(shown.assets, preview)
		val layerAssetIds = shown.layerAssetIds()
		val meshOverrides = shown.meshOverrides
		val canvasLayerIds = preview.canvasLayers().mapTo(HashSet()) { it.id }
		val shownAtlasConfig = io.github.psd2live.document.settings.WorkspaceSettingsCodec.atlasPackConfig(settings)
		val shownAtlas = if (shown.atlas.config == shownAtlasConfig) shown.atlas else shown.atlas.copy(config = shownAtlasConfig)
		io.github.psd2live.ui.state.WorkspaceStateCodec.decode(settings, current).copy(
			analysis = preview.analysis,
			previewModel = preview,
			previewModelDirty = false,
			documentLayerVisibility = layerVisibility,
			layerOverrides = layerOverrides,
			parentOverrides = parentOverrides,
			rigEdits = rigEdits,
            layout = layout,
            assets = assets,
            layerAssetIds = layerAssetIds,
            scene = shown.scene,
            atlas = shownAtlas,
			meshOverrides = meshOverrides,
			selectedLayerId = current.selectedLayerId?.takeIf { it in canvasLayerIds },
			selectedLayerIds = current.selectedLayerIds.filterTo(LinkedHashSet()) { it in canvasLayerIds },
			// Canvas solo is local presentation; a document commit neither ends nor forgets it.
			isolationSnapshot = current.isolationSnapshot,
			lockedParameters = current.lockedParameters.intersect(preview.rig.puppet.parameters.mapTo(mutableSetOf()) { it.id }),
			// The pose is not part of the document: a commit or a history checkout (undo, redo) keeps it.
			parameterValues = preview.rig.puppet.parameters.associate { parameter ->
				parameter.id to (current.parameterValues[parameter.id] ?: parameter.default).coerceIn(parameter.min, parameter.max)
			},
			previewParameterValues = current.previewParameterValues,
			statusText = status,
			errorMessage = null,
		).let { shownState ->
			if (discarded) shownState.withLog(level = LogLevel.WARNING, tag = "Workspace", message = tr("log.editorDraftDiscarded"))
			else shownState
		}
	}
	if (applied) {
		previewRebuildJob?.cancel()
		resetCanvasPaintSessions()
	}
	// Fields the editor still drafts over the commit need a preview of their own.
	if (drafted) schedulePreviewRebuild()
}

/**
 * The settings switches of an open session that a commit has overridden no longer replay with its draft, and the
 * keys keep the commit's value when the draft lands, also where a remaining switch would derive them.
 */
internal fun PSD2LiveViewModel.dropSettingsIntents(keys: Set<String>) {
	if (keys.isEmpty()) return
	synchronized(stateLock) {
		if (editorSettingsIntents.isEmpty()) return
		val kept = editorSettingsIntents.mapNotNull { intent -> kotlinx.serialization.json.JsonObject(intent - keys).takeIf { it.isNotEmpty() } }
		editorSettingsIntents.clear(); editorSettingsIntents.addAll(kept)
		editorYieldedSettings.addAll(keys)
	}
}

/** A queued draft gave up [fields] to another author's commit; the editor shows that commit's values. */
internal fun PSD2LiveViewModel.reportDraftYielded(view: PSD2LiveState, fields: List<String>) = updateState { current ->
	if (current.projectId != view.projectId || current.projectOpenGeneration != view.projectOpenGeneration) current
	else current.withLog(level = LogLevel.WARNING, tag = "Workspace", message = tr("log.editorDraftConflict", fields.joinToString(", ")))
}

/** Ends what the open editor sessions still held: a replaced document (a checkout, a project load) discards it. */
internal fun PSD2LiveViewModel.discardEditorSessionDrafts() = synchronized(stateLock) {
	editorSettingsIntents.clear(); editorSettingsEffects.clear(); editorYieldedSettings.clear(); editorTouchedSettings.clear()
	editorDraftHasDocumentEdits = false
	sceneHierarchy.clearPendingRigEdits()
}

internal fun PSD2LiveViewModel.refreshWorkspaceRendererImpl(preview: RigPreviewModel) = synchronized(stateLock) {
	// Publication belongs to the runtime commit. Renderer activation must not restore an old model.
	if (_state.value.previewModel === preview) refreshSdkSession(preview)
}

internal fun PSD2LiveViewModel.scheduleRuntimeBundleUpdate() {
	if (_state.value.previewModel == null) return
	if (_state.value.isAnalyzing || _state.value.isGenerating) return

	previewRebuildJob?.cancel()
	previewRebuildJob = scope.launch {
		delay(200)
		try {
			val previous = _state.value.previewModel ?: return@launch
			val config = _state.value.buildConfig()
			val updated = runInterruptible(Dispatchers.Default) {
				pipeline.updateRuntimeBundle(previous, config)
			}
			var accepted = false
			updateState {
				if (it.previewModel !== previous || it.buildConfig() != config) it
				else { accepted = true; it.copy(previewModel = updated) }
			}
			// This can reflect uncommitted editor settings, and updateRuntimeBundle may even rebuild textures.
			// Never inherit the previous model's observation by revision: refreshSdkSession requires the exact
			// currently captured model. A derived draft stays uncorrelated until an authoritative commit.
			if (accepted) refreshSdkSession(updated) else scheduleRuntimeBundleUpdate()
		} catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
			val detail = workspaceFailureMessage(failure)
			updateState {
				it.withLog(tr("log.previewUpdateFailed", detail), level = LogLevel.ERROR, tag = "Preview").copy(
					statusText = tr("status.previewUpdateFailed", detail),
				)
			}
		}
	}
}

internal fun PSD2LiveViewModel.schedulePreviewRebuild() {
	val previous = _state.value.previewModel ?: return
	if (_state.value.isAnalyzing || _state.value.isGenerating) return

	previewRebuildJob?.cancel()
	val token = synchronized(stateLock) { ++previewRebuildToken }
	previewRebuildJob = scope.launch {
		delay(60)
		updateState { current ->
			current.copy(
				statusText = tr("status.applyingLayerChanges"),
				progress = 0f,
			)
		}
		try {
			val config = buildPreviewConfig(_state.value)
			var lastReportedStage: String? = null
			val progress = ProgressListener { stage, frac ->
				updateState { current ->
					val shouldLog = stage.isNotBlank() && stage != lastReportedStage
					if (shouldLog) {
						lastReportedStage = stage
					}
					val base = if (shouldLog) {
						current.withLog(
							message = "%3d%%  %s".format((frac * 100).toInt(), stage),
							level = LogLevel.INFO,
							tag = "Preview",
						)
					} else {
						current
					}
					base.copy(
						statusText = stage,
						progress = frac.toFloat().coerceIn(0f, 1f),
					)
				}
			}
			val backend = workspaceBackend
			val rebuilt = if (backend != null) {
				val expected = backend.snapshot()
				val (document, intents, settingsOnly) = synchronized(stateLock) {
					val intents = editorSettingsIntents.toList()
					Triple(WorkspaceStateCodec.document(_state.value).copy(meshOverrides = config.meshOverrides), intents,
						!editorDraftHasDocumentEdits && intents.isNotEmpty() && previewMeshSettingsOverrides.isEmpty())
				}
				withContext(io.github.psd2live.application.WorkspacePreviewProgress { fraction ->
					progress.update("", fraction.toDouble())
				}) {
					if (settingsOnly) backend.previewEditorSettingsDraft(requireNotNull(expected.projectId), expected.state, intents)
					else backend.previewEditorDraft(requireNotNull(expected.projectId), expected.state, document, intents)
				}
			} else runInterruptible(Dispatchers.Default) {
				pipeline.rebuildPreview(previous, config, progress)
			}
			val packedAtlasSize = rebuilt.atlas.pages.firstOrNull()?.image?.width ?: config.atlasSize
			var published = false
			updateState { current ->
				if (previewRebuildToken != token) return@updateState current
				published = true
				val validParamIds = rebuilt.rig.puppet.parameters.mapTo(mutableSetOf()) { it.id }
				val base = current.withLog(
					message = tr("log.previewUpdated"),
					level = LogLevel.SUCCESS,
					tag = "Preview",
				)
				base.copy(
					previewModel = rebuilt,
					analysis = rebuilt.analysis,
					rigEdits = if (backend == null && previewMeshSettingsOverrides.isEmpty()) rebuilt.config.rigEdits else current.rigEdits,
					atlasSize = if (backend == null) maxOf(current.atlasSize, packedAtlasSize) else current.atlasSize,
					progress = 1f,
					lockedParameters = current.lockedParameters.intersect(validParamIds),
					parameterValues = rebuilt.rig.puppet.parameters.associate { param ->
						param.id to (current.parameterValues[param.id] ?: param.default).coerceIn(param.min, param.max)
					},
					statusText = tr("status.layerChangesApplied"),
					errorMessage = null,
				)
			}
			if (published) refreshSdkSession(rebuilt)
		} catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) {
                throw failure
            }
            if (failure is io.github.psd2live.application.WorkspaceConflict) {
                return@launch
            }
			val detail = workspaceFailureMessage(failure)
			updateState {
				it.withLog(
					message = tr("log.previewUpdateFailed", detail),
					level = LogLevel.ERROR,
					tag = "Preview",
				).copy(
					statusText = tr("status.previewUpdateFailed", detail),
					errorMessage = detail,
				)
			}
		}
	}
}

internal fun PSD2LiveViewModel.buildPreviewConfig(state: PSD2LiveState) : PipelineConfig {
	val config = state.buildConfig()
	val previews = synchronized(stateLock) { previewMeshSettingsOverrides.toMap() }
	if (previews.isEmpty()) return config
	return config.copy(meshOverrides = config.meshOverrides + previews)
}

internal fun PSD2LiveViewModel.registerCompositedParameterPanelImpl() : () -> Unit {
	compositedParameterPanels.incrementAndGet()
	return { compositedParameterPanels.decrementAndGet() }
}

internal fun PSD2LiveViewModel.registerCompositedTimelinePanelImpl() : () -> Unit {
	compositedTimelinePanels.incrementAndGet()
	return { compositedTimelinePanels.decrementAndGet() }
}
