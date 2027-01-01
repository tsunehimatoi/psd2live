/**
 * Project open, save, legacy migration, history compaction, instance conflict, and session recovery helpers for [PSD2LiveViewModel].
 */
package io.github.psd2live.ui.state

import io.github.psd2live.application.SessionRecovery
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.coroutineContext
import io.github.psd2live.ui.state.PSD2LiveViewModel.Quadruple
import io.github.psd2live.util.runBestEffort

internal suspend fun PSD2LiveViewModel.saveProjectNowImpl(path: Path?) : String {
    val started = _state.value
    updateState { it.copy(projectSaveError = null) }
    try {
        return executeUserProject({ it.saveProjectAt(path?.toAbsolutePath()?.normalize()) }).historyNodeId
    } catch (failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        // Fields can fail before the workspace starts a save; Save and Close must report that too.
        if (_state.value.projectSaveError == null) reportProjectSaveFailure(failure, started, _state.value.projectSaving)
        throw failure
    }
}

internal suspend fun PSD2LiveViewModel.executeUserProject(
    action: suspend (io.github.psd2live.application.WorkspaceProjectLifecycle) -> WorkspaceMutationResult,
    discardRejectedDraft: Boolean = false,
) : WorkspaceMutationResult {
    val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
    awaitProjectDrafts(workspace, discardRejectedDraft)
    // Discard follows the edit already in flight, just like source imports. Freeze the open
    // boundary after that edit, instead of racing its eventual commit with archive loading.
    if (discardRejectedDraft) _state.first { !it.workspaceEditBusy && !it.editorDraftBusy }
    val expected = workspace.snapshot()
    return withContext(io.github.psd2live.application.WorkspaceExecution(
        expected.projectId, expected.state, MutationAuthor.USER)) { action(workspace) }
}

internal suspend fun PSD2LiveViewModel.awaitProjectDrafts(workspace: WorkspaceBackend, discardRejectedDraft: Boolean) {
    try { workspace.awaitEditorDrafts() }
    catch (failure: Exception) {
        // Awaiting a cancelled draft also throws CancellationException while this caller is
        // still active. Discard may leave that draft behind; cancelling this operation must stop it.
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (!discardRejectedDraft) throw failure
    }
}

internal suspend fun PSD2LiveViewModel.openProjectNowImpl(path: Path, discardUnsaved: Boolean) =
    executeUserProject({ it.openProjectAt(path.toAbsolutePath().normalize(), discardUnsaved) },
        discardRejectedDraft = discardUnsaved)

internal fun PSD2LiveViewModel.openProjectImpl(path: Path) {
    if (openingProjectJob?.isActive == true) return
    val normalized = path.toAbsolutePath().normalize()
    val holder = instanceRegistry?.findInstanceHoldingProject(normalized)
    if (holder != null) {
        updateState { it.copy(projectConflictPrompt = ProjectConflictPromptState(normalized, holder)) }
        return
    }
    openProjectUnchecked(normalized)
}

internal fun PSD2LiveViewModel.promptLegacyMigration(normalized: Path, legacyVersion: Int) {
    val isV3Solidification = legacyVersion == io.github.psd2live.project.ProjectFormatV3.VERSION
    updateState {
        it.copy(
            legacyMigrationPrompt = LegacyMigrationPromptState(
                file = normalized,
                detectedVersion = legacyVersion,
                requiresSolidification = isV3Solidification,
                recomputePreviewLoading = isV3Solidification,
            ),
        )
    }
    if (isV3Solidification) {
        recomputePreviewJob?.cancel()
        recomputePreviewJob = scope.launch {
            val preview = withContext(Dispatchers.Default) {
                legacyMigrationBridge.previewRecomputeArchive(normalized)
            }
            updateState { current ->
                val active = current.legacyMigrationPrompt ?: return@updateState current
                if (active.file != normalized) current
                else current.copy(
                    legacyMigrationPrompt = active.copy(
                        recomputePreview = preview,
                        recomputePreviewLoading = false,
                    ),
                )
            }
        }
    }
}

internal fun PSD2LiveViewModel.launchProjectOpenTask(block: suspend () -> Unit) {
    if (openingProjectJob?.isActive == true) return
    withSavedChanges {
        if (openingProjectJob?.isActive == true) return@withSavedChanges
        openingProjectJob = scope.launch {
            try {
                block()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                updateState { it.copy(errorMessage = failure.message) }
            } finally {
                if (openingProjectJob === coroutineContext[Job]) openingProjectJob = null
            }
        }
    }
}

internal fun PSD2LiveViewModel.openProjectUnchecked(path: Path) = launchProjectOpenTask {
    val legacyVersion = withContext(Dispatchers.IO) { legacyMigrationBridge.detectLegacyVersion(path) }
    if (legacyVersion != null) {
        if (openingProjectJob === coroutineContext[Job]) openingProjectJob = null
        promptLegacyMigration(path.toAbsolutePath().normalize(), legacyVersion)
        return@launchProjectOpenTask
    }
    val generation = _state.value.projectOpenGeneration
    openProjectNow(path, discardUnsaved = true)
    if (_state.value.projectOpenGeneration != generation) {
        leaveStartPage()
    }
}

internal fun PSD2LiveViewModel.dismissProjectConflictImpl() {
    updateState { it.copy(projectConflictPrompt = null) }
}

internal fun PSD2LiveViewModel.focusConflictingInstanceImpl() {
    val prompt = _state.value.projectConflictPrompt ?: return
    updateState { it.copy(projectConflictPrompt = null) }
    focusRunningInstance(prompt.owner)
}

internal fun PSD2LiveViewModel.openConflictingProjectAsCopyImpl() {
    val prompt = _state.value.projectConflictPrompt ?: return
    updateState { it.copy(projectConflictPrompt = null) }
    launchProjectOpenTask {
        val workspace = workspaceBackend as? DesktopWorkspace ?: return@launchProjectOpenTask
        val generation = _state.value.projectOpenGeneration
        executeUserProject({ workspace.openProjectAsCopy(prompt.file, discardUnsaved = true) }, discardRejectedDraft = true)
        if (_state.value.projectOpenGeneration != generation) leaveStartPage()
    }
}

internal fun PSD2LiveViewModel.focusRunningInstanceImpl(instance: io.github.psd2live.application.RunningInstanceInfo) {
    if (instance.isCurrent) return
    scope.launch(Dispatchers.IO) {
        val focused = io.github.psd2live.application.InstanceIpcClient.requestFocus(instance)
        if (!focused) {
            instanceRegistry?.refresh()
        }
    }
}

internal fun PSD2LiveViewModel.launchNewWindowImpl() {
    scope.launch(Dispatchers.IO) {
        val launched = io.github.psd2live.ui.utils.AppLauncher.launchNewWindow()
        if (!launched) {
            updateState { it.copy(errorMessage = tr("app.newWindowFailed")) }
        }
    }
}

internal fun PSD2LiveViewModel.dismissLegacyMigrationPromptImpl() {
    val prompt = _state.value.legacyMigrationPrompt ?: return
    recomputePreviewJob?.cancel()
    recomputePreviewJob = null
    if (prompt.inProgress) {
        openingProjectJob?.cancel()
        openingProjectJob = null
    }
    updateState { it.copy(legacyMigrationPrompt = null) }
}

internal fun PSD2LiveViewModel.keepUntrustedPluginsMaterializedImpl() {
    if (trustingEmbeddedPluginsJob?.isActive == true) return
    (workspaceBackend as? DesktopWorkspace)?.keepUntrustedPluginsMaterialized()
    updateState { it.copy(untrustedPluginPrompt = null) }
}

internal fun PSD2LiveViewModel.trustPendingEmbeddedPluginsImpl() {
    val prompt = _state.value.untrustedPluginPrompt ?: return
    if (prompt.inProgress || trustingEmbeddedPluginsJob?.isActive == true) return
    val workspace = workspaceBackend as? DesktopWorkspace ?: return
    val digests = prompt.plugins.map { it.sha256 }
    updateState { current ->
        current.copy(untrustedPluginPrompt = current.untrustedPluginPrompt?.copy(inProgress = true, errorMessage = null))
    }
    trustingEmbeddedPluginsJob = scope.launch {
        try {
            withContext(Dispatchers.IO) {
                workspace.trustEmbeddedPlugins(digests)
            }
            updateState { current ->
                if (current.untrustedPluginPrompt?.projectId == prompt.projectId) {
                    current.copy(untrustedPluginPrompt = null)
                } else {
                    current
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            updateState { current ->
                val active = current.untrustedPluginPrompt ?: return@updateState current
                current.copy(
                    untrustedPluginPrompt = active.copy(
                        inProgress = false,
                        errorMessage = failure.message ?: failure.javaClass.simpleName,
                    )
                )
            }
        } finally {
            if (trustingEmbeddedPluginsJob === coroutineContext[Job]) trustingEmbeddedPluginsJob = null
        }
    }
}

internal fun PSD2LiveViewModel.convertAndOpenLegacyProjectImpl(keepBackup: Boolean) {
    executeLegacyMigration(io.github.psd2live.migration.ProjectMigrationPath.LOSSLESS_SOLIDIFY, keepBackup)
}

internal fun PSD2LiveViewModel.executeLegacyMigrationImpl(path: io.github.psd2live.migration.ProjectMigrationPath, keepBackup: Boolean) {
    val prompt = _state.value.legacyMigrationPrompt ?: return
    if (prompt.inProgress || openingProjectJob?.isActive == true) return
    recomputePreviewJob?.cancel()
    recomputePreviewJob = null
    openingProjectJob = scope.launch {
        updateState {
            it.copy(
                legacyMigrationPrompt = prompt.copy(
                    selectedPath = path,
                    inProgress = true,
                    progress = 0f,
                    errorMessage = null,
                ),
            )
        }
        var containerMigrated = false
        try {
            val migrated = withContext(Dispatchers.IO) {
                legacyMigrationBridge.executeMigration(prompt.file, path, keepBackup) { fraction ->
                    updateState { current ->
                        val active = current.legacyMigrationPrompt ?: return@updateState current
                        current.copy(legacyMigrationPrompt = active.copy(progress = fraction.coerceIn(0f, 1f)))
                    }
                }
            }
            containerMigrated = true
            val generation = _state.value.projectOpenGeneration
            var migrationCommitted = false
            if (migrated.readOnly) {
                updateState { it.copy(legacyMigrationPrompt = null, errorMessage = null) }
                val stagedDir = migrated.targetFile.parent?.takeIf {
                    it.fileName?.toString()?.startsWith("psd2live-readonly-") == true
                }
                val desktop = workspaceBackend as? DesktopWorkspace
                try {
                    if (desktop != null) {
                        executeUserProject({ desktop.openProjectAsCopy(migrated.targetFile, discardUnsaved = true) }, discardRejectedDraft = true)
                    } else {
                        openProjectNow(migrated.targetFile, discardUnsaved = true)
                    }
                } finally {
                    if (stagedDir != null && desktop != null) {
                        withContext(Dispatchers.IO) {
                            runCatching { io.github.psd2live.project.ProjectArchive.deleteTemporaryDirectory(stagedDir) }
                        }
                    }
                }
                migrationCommitted = _state.value.projectOpenGeneration != generation
            } else {
                updateState { it.copy(legacyMigrationPrompt = null, errorMessage = null) }
                openProjectNow(migrated.targetFile, discardUnsaved = true)
                migrationCommitted = _state.value.projectOpenGeneration != generation
            }
            if (migrationCommitted) {
                previewRebuildJob?.cancel()
                previewRebuildJob = null
                synchronized(stateLock) { previewRebuildToken++ }
                leaveStartPage()
                val statusMsg = when {
                    migrated.readOnly -> tr("project.migration.doneReadOnly")
                    migrated.backupFile != null ->
                        tr("project.migration.doneWithBackup", migrated.backupFile.fileName?.toString().orEmpty())
                    else -> tr("project.migration.doneCleaned")
                }
                updateState { it.copy(statusText = statusMsg).withLog(statusMsg, tag = "Project") }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            updateState { current ->
                if (current.legacyMigrationPrompt?.file == prompt.file) current.copy(legacyMigrationPrompt = null)
                else current
            }
            throw cancelled
        } catch (failure: Exception) {
            val message = failure.message ?: failure::class.simpleName.orEmpty()
            if (containerMigrated) {
                // Container is already upgraded to v3 (or staged read-only); dismiss modal and report error
                // cleanly without re-opening the pre-open legacy migration dialog over an already-v3 project.
                updateState { current ->
                    if (current.legacyMigrationPrompt?.file == prompt.file) current.copy(legacyMigrationPrompt = null)
                    else current
                }
                setErrorMessage(message)
            } else {
                updateState { current ->
                    val active = current.legacyMigrationPrompt ?: prompt
                    current.copy(
                        legacyMigrationPrompt = active.copy(
                            inProgress = false,
                            errorMessage = message,
                        ),
                    )
                }
            }
        } finally {
            if (openingProjectJob === coroutineContext[Job]) openingProjectJob = null
        }
    }
}

internal fun PSD2LiveViewModel.dismissHistoryCompactionBannerImpl() {
    updateState { it.copy(historyCompactionBannerDismissedGeneration = it.projectOpenGeneration) }
}

internal fun PSD2LiveViewModel.triggerHistoryCompactionImpl(action: HistoryCompactionAction, shallowTargetPath: Path?) {
    if (_state.value.historyCompactionBusy || historyCompactionJob?.isActive == true) return
    val projectFile = _state.value.projectFile?.let(Path::of)
    val generation = _state.value.projectOpenGeneration
    historyCompactionJob = scope.launch {
        updateState { it.copy(historyCompactionBusy = true) }
        try {
            val result = withContext(Dispatchers.IO) {
                when (action) {
                    HistoryCompactionAction.REPACK -> historyCompactionBridge.repack(projectFile)
                    HistoryCompactionAction.PRUNE_BRANCHES -> historyCompactionBridge.pruneUnusedBranches()
                    HistoryCompactionAction.SQUASH_COLD ->
                        historyCompactionBridge.squashColdHistory(AppSettings.historyCompaction.historyHotKeepSteps)
                    HistoryCompactionAction.SHALLOW_SAVE -> {
                        val target = requireNotNull(shallowTargetPath) { "Shallow save target path is required" }
                        historyCompactionBridge.saveShallowCopy(target)
                    }
                    HistoryCompactionAction.PURGE_TO_MILESTONES ->
                        historyCompactionBridge.purgeToMilestones(projectFile)
                    HistoryCompactionAction.CLEAR_CACHE ->
                        historyCompactionBridge.clearAccelerationCache(projectFile)
                }
            }
            val (refreshedSize, refreshedLedger) = withContext(Dispatchers.IO) {
                historyCompactionBridge.inspectHistorySizeBytes(projectFile) to
                    historyCompactionBridge.inspectStorageLedger(projectFile)
            }
            val feedback = result.message.ifBlank {
                when (action) {
                    HistoryCompactionAction.REPACK -> tr("history.compaction.done.repack")
                    HistoryCompactionAction.PRUNE_BRANCHES -> tr("history.compaction.done.prune")
                    HistoryCompactionAction.SQUASH_COLD -> tr("history.compaction.done.squash")
                    HistoryCompactionAction.SHALLOW_SAVE -> tr("history.compaction.done.shallowSave")
                    HistoryCompactionAction.PURGE_TO_MILESTONES -> tr("storage.action.done.purgeMilestones")
                    HistoryCompactionAction.CLEAR_CACHE -> tr("storage.action.done.clearCache")
                }
            }
            updateState { current ->
                if (current.projectOpenGeneration != generation) return@updateState current
                current.copy(
                    historyCompactionBusy = false,
                    projectHistorySizeBytes = refreshedSize,
                    projectStorageLedger = refreshedLedger,
                    statusText = feedback,
                ).withLog(feedback, tag = "History")
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            updateState { current ->
                if (current.projectOpenGeneration == generation) current.copy(historyCompactionBusy = false)
                else current
            }
            throw cancelled
        } catch (failure: Exception) {
            val message = tr("history.compaction.failed", failure.message ?: failure::class.simpleName.orEmpty())
            updateState { current ->
                if (current.projectOpenGeneration != generation) return@updateState current
                current.copy(
                    historyCompactionBusy = false,
                    statusText = message,
                ).withLog(message, level = LogLevel.WARNING, tag = "History")
            }
        } finally {
            if (historyCompactionJob === coroutineContext[Job]) historyCompactionJob = null
            updateState { current ->
                if (current.projectOpenGeneration == generation && current.historyCompactionBusy) {
                    current.copy(historyCompactionBusy = false)
                } else current
            }
        }
    }
}

internal fun PSD2LiveViewModel.refreshProjectStorageLedgerImpl() {
    val cur = _state.value
    refreshProjectHistorySizeAsync(cur.projectFile?.let(Path::of), cur.projectOpenGeneration)
}

internal fun PSD2LiveViewModel.refreshProjectHistorySizeAsync(projectFile: Path?, generation: Long) {
    if (isClosed.get()) return
    historySizeRefreshJob?.cancel()
    historySizeRefreshJob = scope.launch {
        val (sizeBytes, ledger) = runCatching {
            withContext(Dispatchers.IO) {
                historyInspectLock.lock()
                try {
                    if (isClosed.get()) return@withContext 0L to null
                    ensureActive()
                    val size = historyCompactionBridge.inspectHistorySizeBytes(projectFile)
                    if (isClosed.get()) return@withContext 0L to null
                    ensureActive()
                    size to historyCompactionBridge.inspectStorageLedger(projectFile)
                } finally {
                    historyInspectLock.unlock()
                }
            }
        }.getOrDefault(0L to null)
        updateState { current ->
            if (current.projectOpenGeneration != generation) current
            else current.copy(
                projectHistorySizeBytes = sizeBytes.coerceAtLeast(0L),
                projectStorageLedger = ledger,
            )
        }
    }
}

internal fun PSD2LiveViewModel.installProjectState(state: PSD2LiveState, expected: PSD2LiveState? = null, dirty: Boolean = false,
                                 cancelActiveWork: Boolean = true,
                                 document: io.github.psd2live.project.WorkspaceDocument? = null) = synchronized(stateLock) {
    expected?.let { prior ->
        val current = _state.value
        require(current.projectId == prior.projectId && current.projectOpenGeneration == prior.projectOpenGeneration &&
            current.saveIdentity == prior.saveIdentity) { "Workspace changed while loading project" }
    }
    projectLifecycle.close()
    modifiers.close()
    materials.close()
    atlasWorkspace.resetOnProjectSwitch()
    io.github.psd2live.ui.views.MaterialThumbnails.clear()
    io.github.psd2live.ui.views.texture.AtlasPageThumbnails.clear()
    liveHoverChannel.clear()
    motionEditor.scrubbing = false
    motionController.clearOnProjectSwitch()
    canvasGestures.clear()
    previewRebuildJob?.cancel()
    recomputePreviewJob?.cancel()
    recomputePreviewJob = null
    historyCompactionJob?.cancel()
    historyCompactionJob = null
    historySizeRefreshJob?.cancel()
    historySizeRefreshJob = null
    if (cancelActiveWork) activeWorkJob?.cancel()
    resetCanvasPaintSessions()
    state.projectFile?.let(AppSettings::rememberRecentFile)
    val nextGeneration = _state.value.projectOpenGeneration + 1
    replaceState(state.copy(
        projectDirty = dirty, recoveryPersistence = null,
        legacyMigrationPrompt = null,
        historyCompactionBusy = false,
        projectHistorySizeBytes = 0L,
        projectStorageLedger = null,
        projectOpenGeneration = nextGeneration,
        textureWorkspace = state.textureWorkspace.resetForProject(),
        recentFiles = AppSettings.recentFiles(),
    ))
    mirrorInstalled(document)
    _state.value.let { lifecycle.install(it.projectId, it.projectOpenGeneration, it.saveIdentity, clean = !dirty, projectFile = it.projectFile) }
    refreshProjectHistorySizeAsync(state.projectFile?.let(Path::of), nextGeneration)
}

internal fun PSD2LiveViewModel.applySourceImportImpl(expected: PSD2LiveState, document: io.github.psd2live.project.WorkspaceDocument, preview: RigPreviewModel, path: Path?, projectId: String) {
    val recognized = preview.analysis.layers.count { it.semantic.tag != SemanticTag.UNKNOWN }
    val status = tr("status.analysisSummary", preview.analysis.source.widthPx, preview.analysis.source.heightPx,
        preview.analysis.layers.size, recognized)
    applyImportedSource(expected, document, preview, path, path?.fileName?.toString() ?: "Generated artwork", projectId, false, status)
    val hiddenMouthWarnings = preview.modifierEvaluation?.entries.orEmpty().mapNotNull { entry ->
        val artwork = io.github.psd2live.application.WorkspaceMouthArtwork.hiddenOpening(preview, entry.instance)
        artwork.takeIf { it.isNotEmpty() }?.let {
            io.github.psd2live.application.WorkspaceMouthArtwork.openingNotice(it) + " " + tr("mouth.opening.recover")
        }
    }.distinct()
    if (path != null) updateState { state ->
        state.withLog(tr("log.analysis", preview.analysis.layers.size,
            preview.analysis.anchors.character.width.toInt(), preview.analysis.anchors.character.height.toInt()), tag = "Analysis")
            .withLogs((preview.analysis.warnings + hiddenMouthWarnings).map { warning -> tr("log.warning", warning) },
                level = LogLevel.WARNING, tag = "Analysis")
    }
}

internal fun PSD2LiveViewModel.applyCmo3Import(expected: PSD2LiveState, document: io.github.psd2live.project.WorkspaceDocument,
                           preview: RigPreviewModel, path: Path, projectId: String, replacing: Boolean) =
    applyImportedSource(expected, document, preview, path, path.fileName.toString(), projectId, replacing,
        tr("cmo3.imported", path.fileName.toString()))

/** Domain reading, generation and history belong to the application; the GUI only projects a prepared import. */
internal fun PSD2LiveViewModel.applyImportedSource(expected: PSD2LiveState, document: io.github.psd2live.project.WorkspaceDocument,
                                preview: RigPreviewModel, path: Path?, sourceName: String, projectId: String,
                                replacing: Boolean, status: String) = synchronized(stateLock) {
    val current = _state.value
    check(current.projectId == expected.projectId && current.projectOpenGeneration == expected.projectOpenGeneration &&
        current.saveIdentity == expected.saveIdentity) { "Workspace changed while importing model" }
    val defaults = preview.rig.puppet.parameters.associate { it.id to it.default }
    val workspaces = current.workspaces.map { workspace ->
        val pose = WorkspacePose(parameterValues = defaults,
            authoringPose = replacing && workspace.pose?.authoringPose == true,
            mouseTrackingEnabled = if (replacing) workspace.pose?.mouseTrackingEnabled ?: current.mouseTrackingEnabled else true)
        val canvases = workspace.canvases.map { canvas ->
            fun reset(session: CanvasModeSession) = session.copy(
                camera = if (replacing) session.camera else TabCamera(),
                presentation = if (replacing) session.presentation.copy(selectedReferenceId = null, selectedLayerId = null, selectedLayerIds = emptySet(),
                    selectedDeformerId = null, hoveredLayerId = null, hoveredDeformerId = null,
                    isolatedLayerId = null, isolationSnapshot = null) else CanvasPresentation())
            canvas.copy(editSession = reset(canvas.editSession), previewSession = reset(canvas.previewSession))
        }
        workspace.copy(canvases = canvases).withPose(pose)
    }
    val next = WorkspaceStateCodec.decode(document.settings, current).copy(
        workspaces = workspaces, mouseTrackingEnabled = if (replacing) current.mouseTrackingEnabled else true,
        projectId = projectId, projectSourceName = if (replacing) current.projectSourceName else sourceName,
        projectFile = if (replacing) current.projectFile else null,
        inputPath = if (replacing) current.inputPath else path?.toString().orEmpty(),
        externalPsdPath = if (replacing) current.externalPsdPath else path?.takeIf { it.fileName.toString().endsWith(".psd", true) }?.toString(),
        loadedInputPath = if (replacing) current.loadedInputPath else path?.toString(),
        loadedInputFileSignature = if (replacing) current.loadedInputFileSignature else null,
        analysis = preview.analysis, previewModel = preview, previewModelDirty = false,
        rigEdits = document.rigEdits, layout = document.layout,
        assets = io.github.psd2live.application.asset.AssetPoolProjection.withModifierDerived(document.assets, preview),
        layerAssetIds = document.layerAssetIds(),
        scene = document.scene, atlas = document.atlas,
        layerOverrides = document.layerOverrides, documentLayerVisibility = document.layerVisibility,
        parentOverrides = document.parentOverrides, meshOverrides = document.meshOverrides,
        layerVisibility = if (replacing) current.layerVisibility else emptyMap(),
        deformerVisibility = if (replacing) current.deformerVisibility else emptyMap(),
        selectedReferenceId = null, selectedLayerId = null, selectedLayerIds = emptySet(), selectedDeformerId = null,
        hoveredLayerId = null, hoveredDeformerId = null, isolatedLayerId = null, isolationSnapshot = null, clipMaskPickSourceId = null,
        svgOrderRequest = null, svgSplitRequest = null, hdComparisonLayerId = null,
        parameterValues = preview.rig.puppet.parameters.associate { it.id to it.default },
        previewParameterValues = emptyMap(), lockedParameters = emptySet(),
        parameterSnapshots = if (replacing) current.parameterSnapshots else emptyList(),
        animationEnabled = false, simulationPreviewId = null,
        historySnapshot = if (replacing) current.historySnapshot else null,
        historyAnnotations = if (replacing) current.historyAnnotations else emptyMap(),
        canvasGuides = if (replacing) current.canvasGuides else emptyList(),
        timelineAids = if (replacing) current.timelineAids else io.github.psd2live.project.TimelineAids(),
        projectDirty = true, projectEditVersion = current.projectEditVersion + 1,
        textureWorkspace = current.textureWorkspace.resetForProject(),
        showProjectLocationDialog = false, statusText = status, errorMessage = null,
    )
    if (replacing) {
        previewRebuildJob?.cancel()
        atlasWorkspace.resetOnProjectSwitch()
        resetCanvasPaintSessions()
        replaceState(next)
        mirrorInstalled(document)
    } else installProjectState(next, current, dirty = true, cancelActiveWork = false, document = document)
}

/** An installed document is what the editor's fields mirror until the next commit is shown. */
internal fun PSD2LiveViewModel.mirrorInstalled(document: io.github.psd2live.project.WorkspaceDocument?) {
    val state = _state.value
    shownDocument = (document ?: state.analysis?.let { WorkspaceStateCodec.document(state) })?.let { state.projectOpenGeneration to it }
    discardEditorSessionDrafts()
}

internal fun PSD2LiveViewModel.projectSaveFailed(failure: Throwable, captured: PSD2LiveState) {
    val saving = pendingProjectSaves.decrementAndGet() > 0
    reportProjectSaveFailure(failure, captured, saving)
}

internal fun PSD2LiveViewModel.reportProjectSaveFailure(failure: Throwable, captured: PSD2LiveState, saving: Boolean) {
    updateState { current ->
        if (current.projectId != captured.projectId || current.projectOpenGeneration != captured.projectOpenGeneration) {
            current.copy(projectSaving = saving)
        } else current.copy(projectSaving = saving, projectDirty = true, projectSaveError = workspaceFailureMessage(failure),
            logEntries = current.logEntries.appendingLog(listOf(AppLogEntry(source = LogSource.EDITOR, level = LogLevel.ERROR,
                tag = "Project", message = tr("log.project.saveFailed", workspaceFailureMessage(failure))))))
    }
}

internal fun PSD2LiveViewModel.projectSaveFinished(path: Path, headId: String, captured: PSD2LiveState,
                                 capturedRuntimeState: String, runtimeSaved: Boolean) {
    val saving = pendingProjectSaves.decrementAndGet() > 0
    val saved = path.toAbsolutePath().normalize().toString()
    AppSettings.rememberRecentFile(saved)
    synchronized(stateLock) {
        if (_state.value.projectId == captured.projectId && _state.value.projectOpenGeneration == captured.projectOpenGeneration)
            lifecycle.saved(captured.projectId, captured.projectOpenGeneration, captured.saveIdentity, saved)
        updateState { current ->
            if (current.projectId != captured.projectId || current.projectOpenGeneration != captured.projectOpenGeneration) {
                return@updateState current.copy(projectSaving = saving, recentFiles = AppSettings.recentFiles())
            }
            current.copy(projectFile = saved, projectSaving = saving,
                projectDirty = current.workspaceEditBusy || current.editorDraftBusy ||
                    !runtimeSaved || workspaceBackend?.stateToken() != capturedRuntimeState ||
                    current.historySnapshot?.headNodeId != headId || current.saveIdentity != captured.saveIdentity,
                projectSaveError = null, recentFiles = AppSettings.recentFiles(),
                logEntries = current.logEntries.appendingLog(listOf(AppLogEntry(source = LogSource.EDITOR, level = LogLevel.SUCCESS,
                    tag = "Project", message = tr("log.project.saved", path.fileName), detail = saved))))
        }
    }
    if (_state.value.projectId == captured.projectId && _state.value.projectOpenGeneration == captured.projectOpenGeneration) {
        refreshProjectHistorySizeAsync(path.toAbsolutePath().normalize(), captured.projectOpenGeneration)
    }
}

/** Restores [session]'s edits as an unsaved project; see [DesktopWorkspace.restoreSession]. */
internal fun PSD2LiveViewModel.restoreRecoveredSessionImpl(session: SessionRecovery.Session) {
	recoveryOffer.value = null
	val workspace = workspaceBackend as? DesktopWorkspace ?: return
	scope.launch {
		try {
			workspace.restoreSession(session)
			workspace.sessionRecovery.forget(session)
			addLog(tr("recovery.restored", session.name), level = LogLevel.SUCCESS, tag = "Project")
		} catch (failure: Exception) {
			if (failure is kotlinx.coroutines.CancellationException) throw failure
			updateState { it.copy(errorMessage = tr("recovery.failed", failure.message ?: failure.javaClass.simpleName)) }
		}
	}
}

internal fun PSD2LiveViewModel.discardRecoveredSessionImpl() {
	val offered = recoveryOffer.value
	recoveryOffer.value = null
	val recovery = (workspaceBackend as? DesktopWorkspace)?.sessionRecovery
	if (offered != null) recovery?.forget(offered) else recovery?.forget()
}

internal fun PSD2LiveViewModel.attachInstanceRegistryImpl(registry: io.github.psd2live.application.AppInstanceRegistry) {
    instanceRegistry = registry
    registry.startWatching(scope)
    instanceRegistryObservation?.cancel()
    instanceRegistryObservation = scope.launch {
        registry.instances.collect { live ->
            updateState { current ->
                if (current.runningInstances == live) current else current.copy(runningInstances = live)
            }
        }
    }
    instanceProjectSyncObservation?.cancel()
    instanceProjectSyncObservation = scope.launch {
        var lastKey: Quadruple<String?, String?, String?, Boolean>? = null
        _state.collect { s ->
            val projectName = s.projectFile?.let { runCatching { Path.of(it).fileName.toString() }.getOrNull() }
                ?: s.inputPath.takeIf { it.isNotBlank() }?.let { runCatching { Path.of(it).fileName.toString() }.getOrNull() }
                ?: s.projectId?.let { tr("project.untitled") }
            val key = Quadruple(s.projectId, projectName, s.projectFile, s.projectDirty)
            if (key != lastKey) {
                lastKey = key
                registry.updateProject(key.first, key.second, key.third, key.fourth)
            }
        }
    }
}

internal fun PSD2LiveViewModel.attachWorkspaceImpl(workspace: WorkspaceBackend) {
	workspaceBackend = workspace
    if (workspace is DesktopWorkspace && historyCompactionBridge === DefaultHistoryCompactionActionBridge) {
        historyCompactionBridge = workspace.historyCompactionBridge
    }
    persistenceObservation?.cancel()
    persistenceObservation = scope.launch {
        workspace.observePersistence().collect { saved ->
            if (workspaceBackend === workspace) updateState { current ->
                current.copy(recoveryPersistence = saved.takeIf { it.projectId == current.projectId })
            }
        }
    }
    embeddedPluginTrustObservation?.cancel()
    externalOnlyPluginObservation?.cancel()
    if (workspace is DesktopWorkspace) {
        embeddedPluginTrustObservation = scope.launch {
            workspace.pendingUntrustedPlugins.collect { pending ->
                if (workspaceBackend === workspace) updateState { current ->
                    current.copy(untrustedPluginPrompt = pending?.let(UntrustedPluginPromptState::from))
                }
            }
        }
        externalOnlyPluginObservation = scope.launch {
            workspace.externalOnlyPlugins.collect { list ->
                if (workspaceBackend === workspace) updateState { current ->
                    current.copy(externalOnlyPlugins = list.map(ExternalOnlyPluginHint::from))
                }
            }
        }
    } else {
        updateState { it.copy(untrustedPluginPrompt = null, externalOnlyPlugins = emptyList()) }
    }
    (workspace as? DesktopWorkspace)?.attachCurrentWorkspace()
	recoveryOffer.value = (workspace as? DesktopWorkspace)?.sessionRecovery?.pendingForRecovery()
	runBestEffort("ViewModelProjectLifecycle.loadHistory") {
		val snapshot = workspace.history()
		updateState { it.copy(historySnapshot = snapshot, projectDirty = it.projectDirty || (it.historySnapshot != null && it.historySnapshot.headNodeId != snapshot.headNodeId), projectEditVersion = it.projectEditVersion + if (it.historySnapshot?.headNodeId != snapshot.headNodeId) 1 else 0) }
	}
}

internal fun PSD2LiveViewModel.setInputPathImpl(path: String) {
	val normalized = path.trim()
	if (classifyRecentPath(normalized) == RecentFileKind.PSD) {
		AppSettings.rememberRecentFile(normalized)
	}
	updateState { current ->
		val currentOutput = current.outputPath
		val nextOutput = if (currentOutput.isBlank() && normalized.isNotBlank()) {
			try {
				val p = Path.of(normalized)
				val parent = p.toAbsolutePath().parent
				val name = p.fileName.toString().substringBeforeLast('.')
				parent.resolve("$name-psd2live").toString()
			} catch (_: Exception) {
				currentOutput
			}
		} else currentOutput
		current.copy(inputPath = normalized, outputPath = nextOutput, recentFiles = AppSettings.recentFiles())
	}
}

/** Finder and startup requests wait for saves/imports and finish before the next request begins. */
internal suspend fun PSD2LiveViewModel.openExternalFileImpl(path: String) {
	_state.first { !it.isBusy && !it.projectSaving && !it.workspaceEditBusy && !it.editorDraftBusy &&
		!it.showProjectLocationDialog }
	val target = runCatching { Path.of(path).toAbsolutePath().normalize() }.getOrNull()
	val kind = target?.takeIf(Files::isRegularFile)?.let { classifyRecentPath(it.toString()) }
	if (target == null || kind == null) { openRecentFile(path); return }
	if (kind == RecentFileKind.PSD) {
		openPsdGuide(target)
		psdGuide.awaitIdle()
		return
	}
	val permission = kotlinx.coroutines.CompletableDeferred<Boolean>()
	withSavedChangesOrCancel({ permission.complete(false) }) { permission.complete(true) }
	if (!permission.await()) return
	try {
		when (kind) {
			RecentFileKind.PROJECT -> {
				val holder = instanceRegistry?.findInstanceHoldingProject(target)
				if (holder != null) {
					updateState { it.copy(projectConflictPrompt = ProjectConflictPromptState(target, holder)) }
					return
				}
				val legacyVersion = withContext(Dispatchers.IO) { legacyMigrationBridge.detectLegacyVersion(target) }
				if (legacyVersion != null) {
					promptLegacyMigration(target, legacyVersion)
					return
				}
				val generation = _state.value.projectOpenGeneration
				openProjectNow(target, discardUnsaved = true)
				if (_state.value.projectOpenGeneration != generation) leaveStartPage()
			}
			RecentFileKind.PSD -> Unit
		}
	} catch (failure: Exception) {
		if (failure is kotlinx.coroutines.CancellationException) throw failure
		updateState { it.copy(errorMessage = failure.message) }
	}
}

internal fun PSD2LiveViewModel.openRecentFileImpl(path: String) {
	if (_state.value.isBusy) return
	val target = runCatching { Path.of(path).toAbsolutePath().normalize() }.getOrNull()
	if (target == null || !Files.isRegularFile(target)) {
		AppSettings.forgetRecentFile(path)
		updateState {
			it.copy(recentFiles = AppSettings.recentFiles(), errorMessage = tr("canvas.start.missing", path))
		}
		return
	}
	when (classifyRecentPath(target.toString())) {
		RecentFileKind.PROJECT -> openProject(target)
		RecentFileKind.PSD -> openPsdGuide(target)
		null -> {
			AppSettings.forgetRecentFile(path)
			updateState { it.copy(recentFiles = AppSettings.recentFiles()) }
		}
	}
}

internal fun PSD2LiveViewModel.forgetRecentFileImpl(path: String) {
	AppSettings.forgetRecentFile(path)
	updateState { it.copy(recentFiles = AppSettings.recentFiles()) }
}

internal fun PSD2LiveViewModel.clearRecentFilesImpl() {
	AppSettings.clearRecentFiles()
	updateState { it.copy(recentFiles = AppSettings.recentFiles()) }
}
