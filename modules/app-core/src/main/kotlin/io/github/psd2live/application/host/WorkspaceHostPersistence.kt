/** Persistence, recovery checkpoints, project open/save/repack/purge, and embedded plugin trust for [WorkspaceHost]. */
package io.github.psd2live.application

import io.github.psd2live.util.runQuietly
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.Bounds
import io.github.psd2live.project.OwnedProjectSource
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectGcResult
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.ProjectStage
import io.github.psd2live.project.ProjectStorageStats
import io.github.psd2live.project.ProjectThumbnail
import io.github.psd2live.project.V3ArchiveSession
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.WorkspaceRecoveryCheckpoint
import io.github.psd2live.project.WorkspaceRenderedView
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.WorkspaceTaskSnapshot
import io.github.psd2live.project.WorkspaceViewBackground
import io.github.psd2live.project.WorkspaceViewFrame
import io.github.psd2live.project.WorkspaceViewOutputSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

/** Persistence, recovery checkpoints, project open/save/repack/purge, and embedded plugin trust for [WorkspaceHost]. */

fun <V> WorkspaceHost<V>.doTasksForProject(projectId: String): List<WorkspaceTaskSnapshot> = synchronized(historyLock) {
    if (taskProjectId != projectId) {
        try {
            lifecycle.restoreTasks(workspaceStore.loadTasks(projectId))
        } catch (failure: Exception) {
            persistenceReadError = failure.message ?: failure.javaClass.simpleName
            throw IllegalStateException("Unable to load persisted Agent tasks: $persistenceReadError", failure)
        }
        taskProjectId = projectId
        persistenceReadError = null
    }
    lifecycle.tasks()
}

fun <V> WorkspaceHost<V>.doObservePersistence(): Flow<WorkspacePersistenceState> =
    combine(runtime.state, persistence.status) { runtimeState, writes ->
        val capture = runtimeState.capture
        writes.projectState(
            capture?.projectId,
            capture?.state,
            WorkspaceHost.PersistenceDestination(workspaceStore.root, capture?.projectId, "recovery"),
        )
    }

fun <V> WorkspaceHost<V>.doScheduleHistoryPersistence(projectId: String) {
    val read = runtime.read()
    if (read.runtime.capture?.projectId == projectId) scheduleRecoveryCheckpoint(read)
    presentation.historyChanged(history())
}

fun <V> WorkspaceHost<V>.doScheduleRecoveryCheckpoint(read: WorkspaceReadCapture<RigPreviewModel>) {
    if (isClosed.get()) return
    val capture = read.runtime.capture ?: return
    val history = read.history ?: return
    val store = workspaceStore
    presentation.withCurrent { ui ->
        val facts = ui.facts()
        if (facts.projectId != capture.projectId || runtime.read().runtime.capture !== capture) return@withCurrent
        val tasks = lifecycle.tasks()
        val dirty = capture.dirty || facts.dirty
        val session = SessionRecovery.Session(
            store.root,
            capture.projectId,
            facts.projectFile,
            facts.inputPath ?: "",
            facts.sourceName ?: capture.projectId,
        )
        persistence.submit(
            WorkspaceHost.PersistenceDestination(store.root, capture.projectId, "recovery"),
            capture.state,
            coalesce = true,
        ) {
            val checkpoint = WorkspaceRecoveryCheckpoint(
                capture.loadingIdentity,
                capture.state,
                capture.historyHead,
                presentation.encode(capture, ui, checkpoint = true),
                capture.auxiliary,
                tasks,
            )
            store.persistRecoveryCheckpoint(capture.projectId, history, checkpoint)
            val active = runtime.state.value.capture
            if (active?.loadingIdentity == capture.loadingIdentity) {
                if (dirty) sessionRecovery.record(session)
                else if (!active.dirty && !presentation.current().facts().dirty) sessionRecovery.forget()
            }
        }
    }
}

suspend fun <V> WorkspaceHost<V>.doRestoreSession(session: SessionRecovery.Session): WorkspaceMutationResult {
    val store = WorkspaceStore(session.storeRoot)
    val tree = withContext(Dispatchers.IO) { store.loadHistory(session.projectId) }
        ?: error("The unsaved history of ${session.name} is no longer on disk")
    val checkpoint = withContext(Dispatchers.IO) { store.loadRecoveryCheckpoint(session.projectId) }
    if (checkpoint != null) tree.checkout(checkpoint.historyHead)
    val expected = captureProjectOpen(discardUnsaved = true)
    val installed = installProject(
        session.projectId,
        session.projectFile?.let(Path::of),
        Path.of(session.inputPath),
        presentation.decode(checkpoint?.presentation),
        tree,
        store,
        expected,
        discardUnsaved = true,
        auxiliary = checkpoint?.auxiliary ?: JsonObject(emptyMap()),
        dirty = true,
        restoredTasks = checkpoint?.tasks,
    )
    session.storeRoot.parent?.takeIf(resources::isManagedDirectory)?.let(::rememberProjectDirectory)
    presentation.modelPublished(installed.model)
    return openedResult(installed)
}

fun <V> WorkspaceHost<V>.doRememberView(
    projectId: String,
    capturedStore: WorkspaceStore,
    view: WorkspaceRenderedView,
): WorkspaceRenderedView = view.also {
    synchronized(historyLock) {
        if (runtime.state.value.capture?.projectId == projectId) spatialByViewId[it.viewId] = it.spatial
    }
    persistence.submit(WorkspaceHost.PersistenceDestination(capturedStore.root, projectId, "observation"), it.viewId) {
        capturedStore.persistView(projectId, it)
    }
}

suspend fun <V> WorkspaceHost<V>.doSaveCapture(
    path: Path,
    actor: String,
    repository: ProjectRepository,
): WorkspaceHost.ProjectCapture<V> = saves.withLock {
    var captured = presentation.current()
    val committed = AtomicBoolean()
    val completion = currentCoroutineContext()[WorkspaceJobCompletion]
    presentation.saveStarted()
    reportProjectProgress(WorkspaceProjectStep.CAPTURING, path, 0f, 0.15f)
    try {
        val capture = withContext(
            WorkspacePreviewProgress { reportProjectProgress(WorkspaceProjectStep.CAPTURING, path, 0f, 0.15f, it.toDouble()) },
        ) {
            captureProject("Save project", actor)
        }
        captured = capture.baseline
        flushProjectPersistence()
        val thumbnail = withContext(Dispatchers.Default) { thumbnailOfCapture(capture) }
        val projectRefs = runtime.refs().toProjectRefsState(capture.history.headNodeId)
        val persistFullHistory = defaultCompactionSettings().persistFullHistoryOnSave
        repository.save(
            ProjectSaveCapture(
                capture.projectId,
                capture.history,
                capture.presentation,
                OwnedProjectSource.resolve(capture.store.root, capture.auxiliary),
                capture.store,
                capture.spatial,
                capture.tasks,
                capture.auxiliary,
                thumbnail,
                persistFullHistory = persistFullHistory,
            ),
            path,
            progress = { stage, fraction ->
                when (stage) {
                    ProjectStage.STAGING -> reportProjectProgress(WorkspaceProjectStep.STAGING, path, 0.15f, 0.4f, fraction)
                    ProjectStage.PACKING -> reportProjectProgress(WorkspaceProjectStep.PACKING, path, 0.4f, 1f, fraction)
                    else -> Unit
                }
            },
            refs = projectRefs,
            onCommitted = {
                committed.set(true)
                try {
                    completion?.committed(WorkspaceOperationOutput(savedResult(capture).lifecycleResult()))
                } finally {
                    val current = projectSaved(capture)
                    presentation.saveFinished(path, capture.history.headNodeId, capture.baseline, capture.runtimeState, current)
                }
            },
        )
        capture
    } catch (failure: Throwable) {
        if (!committed.get()) presentation.saveFailed(failure, captured)
        throw failure
    } finally {
        presentation.projectProgressCleared()
    }
}

private fun <V> thumbnailOfCapture(capture: WorkspaceHost.ProjectCapture<V>): ByteArray? = runCatching {
    val model = capture.model
    val source = model.analysis.source
    val layers = model.rig.layerIdByDrawableId.values.filterTo(mutableSetOf()) { capture.layerVisibility[it] != false }
    WorkspaceViewRenderer.modelComposite(
        model,
        "thumbnail",
        emptyMap(),
        layers,
        emptySet(),
        WorkspaceViewFrame.CanvasRect(Bounds(0f, 0f, source.widthPx.toFloat(), source.heightPx.toFloat())),
        WorkspaceViewBackground.TRANSPARENT,
        WorkspaceViewOutputSpec(ProjectThumbnail.LONG_EDGE),
    ).png
}.getOrNull()

suspend fun <V> WorkspaceHost<V>.doSaveShallowCopy(
    path: Path,
    keepNodeIds: Set<String>?,
    actor: String,
    repository: ProjectRepository,
): String = saves.withLock {
    val capture = captureProject("Save shallow project copy", actor)
    flushProjectPersistence()
    val thumbnail = withContext(Dispatchers.Default) { thumbnailOfCapture(capture) }
    val effectiveKeep = (keepNodeIds ?: setOf(capture.history.headNodeId)) + capture.history.headNodeId
    withContext(Dispatchers.IO) {
        repository.saveShallow(
            ProjectSaveCapture(
                capture.projectId,
                capture.history,
                capture.presentation,
                OwnedProjectSource.resolve(capture.store.root, capture.auxiliary),
                capture.store,
                capture.spatial,
                capture.tasks,
                capture.auxiliary,
                thumbnail,
            ),
            path,
            keepNodeIds = effectiveKeep,
        )
    }
}

suspend fun <V> WorkspaceHost<V>.doRepackProject(path: Path): ProjectStorageStats = saves.withLock {
    withContext(Dispatchers.IO) {
        workspaceStore.withDetachedV3Session(path) {
            ProjectFormatV3.repackOrGc(path, keepNodeIds = null).first
        }
    }
}

suspend fun <V> WorkspaceHost<V>.doPurgeProjectToMilestones(
    path: Path,
): Pair<ProjectStorageStats, ProjectGcResult> = saves.withLock {
    withContext(Dispatchers.IO) {
        workspaceStore.withDetachedV3Session(path) {
            val keepIds = V3ArchiveSession.open(path).use { session ->
                buildSet {
                    session.refs.headNodeId.takeIf { it.isNotBlank() }?.let(::add)
                    session.commits.firstOrNull { it.parentId == null }?.id?.let(::add)
                    addAll(session.refs.branches.values)
                    addAll(session.refs.tags.values)
                }
            }
            ProjectFormatV3.repackOrGc(path, keepNodeIds = keepIds)
        }
    }
}

suspend fun <V> WorkspaceHost<V>.doClearProjectAccelerationCache(path: Path): ProjectStorageStats = saves.withLock {
    withContext(Dispatchers.IO) {
        workspaceStore.withDetachedV3Session(path) {
            ProjectFormatV3.clearCache(path)
        }
    }
}

suspend fun <V> WorkspaceHost<V>.doOpenProjectAsCopy(path: Path, discardUnsaved: Boolean): WorkspaceMutationResult {
    require(path.isAbsolute && Files.isRegularFile(path)) { "Provide an absolute project archive path" }
    val tempDir = runInterruptible(Dispatchers.IO) {
        Files.createTempDirectory("psd2live-project-").also { dir ->
            val copyTarget = dir.resolve(path.fileName.toString())
            Files.copy(path, copyTarget, StandardCopyOption.REPLACE_EXISTING)
        }
    }
    val copyArchive = tempDir.resolve(path.fileName.toString())
    val installed = try {
        openProject(copyArchive, discardUnsaved = discardUnsaved, detachAsCopy = true)
    } catch (t: Throwable) {
        runQuietly { ProjectArchive.deleteTemporaryDirectory(tempDir) }
        throw t
    }
    rememberProjectDirectory(tempDir)
    return openedResult(installed)
}

fun <V> WorkspaceHost<V>.doEmbeddedPluginsStatus(): ProjectEmbeddedPluginsStatus {
    val pending = _pendingUntrustedPlugins.value
    val external = _externalOnlyPlugins.value
    val projectId = pending?.projectId ?: runtime.state.value.capture?.projectId
    return ProjectEmbeddedPluginsStatus(
        projectId = projectId,
        pendingUntrusted = pending?.plugins.orEmpty().map {
            ProjectUntrustedPluginInfo(it.pluginId, it.version, it.sha256, it.sizeBytes)
        },
        externalOnly = external.map { status ->
            ProjectExternalPluginInfo(
                pluginId = status.pluginId,
                version = status.version,
                sha256 = status.sha256,
                sizeBytes = status.sizeBytes,
                installedLocally = status.installedLocally,
                externalArtifacts = status.externalArtifacts.map { art ->
                    ProjectExternalArtifactInfo(art.artifactId, art.sha256, art.sourceRef, art.sizeBytes, art.kind)
                },
            )
        },
    )
}

suspend fun <V> WorkspaceHost<V>.doOpenProject(
    path: Path,
    discardUnsaved: Boolean,
    repository: ProjectRepository,
    detachAsCopy: Boolean,
): WorkspaceCapture<RigPreviewModel> = saves.withLock {
    val expected = captureProjectOpen(discardUnsaved)
    val completion = currentCoroutineContext()[WorkspaceJobCompletion]
    try {
        repository.open(path, progress = { stage, fraction ->
            when (stage) {
                ProjectStage.EXTRACTING -> reportProjectProgress(WorkspaceProjectStep.EXTRACTING, path, 0f, 0.45f, fraction)
                ProjectStage.READING -> reportProjectProgress(WorkspaceProjectStep.READING, path, 0.45f, 0.6f, fraction)
                else -> Unit
            }
        }).use { opened ->
            val state = presentation.decode(opened.presentation)
            reportProjectProgress(WorkspaceProjectStep.BUILDING, path, 0.6f, 1f)
            val embeddedDescriptors = runInterruptible(Dispatchers.IO) {
                pluginStore.retainBundledReferences(
                    opened.pluginReferences.mapTo(HashSet(), RigModifierStack::decodePluginReference),
                )
                opened.listEmbeddedPlugins()
            }
            val embeddedInspection = WorkspaceEmbeddedPlugins.inspect(embeddedDescriptors, pluginStore)
            val embeddedProvider = ProjectScopedEmbeddedPluginProvider(
                sessionProvider = { workspaceStore.v3Session ?: opened.store.v3Session },
                initialAllowedSha256s = embeddedInspection.allowedEmbeddedSha256s,
            )
            val registeredBeforeInstall = embeddedInspection.allowedEmbeddedSha256s.isNotEmpty()
            if (registeredBeforeInstall) {
                pluginStore.registerProjectEmbeddedProvider(opened.projectId, embeddedProvider, notify = false)
            }
            val installed = try {
                withContext(
                    WorkspacePreviewProgress { reportProjectProgress(WorkspaceProjectStep.BUILDING, path, 0.6f, 1f, it.toDouble()) },
                ) {
                    installProject(
                        opened.projectId,
                        if (detachAsCopy) null else opened.file,
                        opened.source,
                        state,
                        opened.history,
                        opened.store,
                        expected,
                        discardUnsaved,
                        opened.presentation,
                        dirty = detachAsCopy,
                        refs = opened.refs.toHistoryRefsState(),
                    )
                }
            } catch (failure: Throwable) {
                if (registeredBeforeInstall) {
                    val previousActive = synchronized(embeddedPluginLock) { activeEmbeddedProjectId }
                    if (previousActive != opened.projectId) {
                        pluginStore.unregisterProjectEmbeddedProvider(opened.projectId, notify = false)
                    }
                }
                throw failure
            }
            synchronized(embeddedPluginLock) {
                val previousProjectId = activeEmbeddedProjectId
                if (previousProjectId != null && previousProjectId != opened.projectId) {
                    pluginStore.unregisterProjectEmbeddedProvider(previousProjectId, notify = false)
                }
                activeEmbeddedProjectId = opened.projectId
                activeEmbeddedProvider = embeddedProvider
                openedEmbeddedDescriptors = embeddedDescriptors
                _pendingUntrustedPlugins.value = embeddedInspection.pendingUntrusted
                    .takeIf { it.isNotEmpty() }
                    ?.let { PendingUntrustedPlugins(opened.projectId, opened.file, it) }
                _externalOnlyPlugins.value = embeddedInspection.externalOnly
            }
            rememberProjectDirectory(opened.transferDirectory())
            completion?.committed(WorkspaceOperationOutput(openedResult(installed).lifecycleResult()))
            presentation.modelPublished(installed.model)
            installed
        }
    } finally {
        presentation.projectProgressCleared()
    }
}

suspend fun <V> WorkspaceHost<V>.doTrustEmbeddedPlugins(sha256s: List<String>) {
    val normalizedTargets = sha256s.map { it.lowercase() }.filter { it.isNotBlank() }.toSet()
    if (normalizedTargets.isEmpty()) return
    withContext(Dispatchers.IO) {
        val pending = _pendingUntrustedPlugins.value
        val pendingBySha = pending?.plugins?.associateBy { it.sha256.lowercase() }.orEmpty()
        val descriptorsBySha = synchronized(embeddedPluginLock) {
            val projectId = activeEmbeddedProjectId
            val provider = activeEmbeddedProvider
            if (projectId != null && provider != null) {
                provider.allowAll(normalizedTargets)
                pluginStore.registerProjectEmbeddedProvider(projectId, provider)
            }
            openedEmbeddedDescriptors.associateBy { it.sha256.lowercase() }
        }
        for (sha in normalizedTargets) {
            val pendingItem = pendingBySha[sha]
            val descriptor = descriptorsBySha[sha]
            pluginStore.trustEmbeddedPlugin(
                sha256 = sha,
                pluginId = pendingItem?.pluginId ?: descriptor?.pluginId,
                version = pendingItem?.version ?: descriptor?.version,
            )
        }
        synchronized(embeddedPluginLock) {
            val remaining = _pendingUntrustedPlugins.value?.plugins
                ?.filterNot { it.sha256.lowercase() in normalizedTargets }
                .orEmpty()
            _pendingUntrustedPlugins.value = if (remaining.isEmpty()) {
                null
            } else {
                _pendingUntrustedPlugins.value?.copy(plugins = remaining)
            }
        }
    }
}

fun <V> WorkspaceHost<V>.doKeepUntrustedPluginsMaterialized() {
    synchronized(embeddedPluginLock) {
        _pendingUntrustedPlugins.value = null
    }
}

fun <V> WorkspaceHost<V>.doRefreshExternalOnlyStatus() {
    val descriptors = synchronized(embeddedPluginLock) { openedEmbeddedDescriptors }
    if (descriptors.isEmpty()) return
    val inspection = WorkspaceEmbeddedPlugins.inspect(descriptors, pluginStore)
    _externalOnlyPlugins.value = inspection.externalOnly
}

fun <V> WorkspaceHost<V>.doClearEmbeddedPluginState() {
    synchronized(embeddedPluginLock) {
        activeEmbeddedProjectId?.let { pluginStore.unregisterProjectEmbeddedProvider(it) }
        activeEmbeddedProjectId = null
        activeEmbeddedProvider = null
        openedEmbeddedDescriptors = emptyList()
        _pendingUntrustedPlugins.value = null
        _externalOnlyPlugins.value = emptyList()
    }
}
