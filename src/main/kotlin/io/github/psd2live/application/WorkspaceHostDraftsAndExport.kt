package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.history.HistoryRefsState
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.WorkspaceTaskSnapshot
import io.github.psd2live.project.rawConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/** Export, editor draft queue, skeleton draft, legacy PSD recovery, and project install/capture helpers for [WorkspaceHost]. */

/**
 * [Mutex] wrapper that tracks which coroutine currently holds the lock so [awaitDirectEditsSettled]
 * can drain queued direct edits inline when already inside [WorkspaceHost.editMutex] instead of
 * waiting on a background drainer coroutine that is itself waiting to acquire [WorkspaceHost.editMutex].
 */
internal class TrackedEditMutex(
    private val delegate: Mutex = Mutex(),
) : Mutex by delegate {
    @Volatile
    private var holderJob: Job? = null

    override suspend fun lock(owner: Any?) {
        delegate.lock(owner)
        holderJob = currentCoroutineContext()[Job]
    }

    override fun tryLock(owner: Any?): Boolean =
        delegate.tryLock(owner)

    override fun unlock(owner: Any?) {
        val previousHolder = holderJob
        holderJob = null
        try {
            delegate.unlock(owner)
        } catch (failure: Throwable) {
            holderJob = previousHolder
            throw failure
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun isHeldByCurrentCoroutine(): Boolean {
        val holder = holderJob ?: return false
        var job: Job? = currentCoroutineContext()[Job]
        while (job != null) {
            if (job === holder) return true
            job = job.parent
        }
        return false
    }
}

internal class DirectEditTask(
    val result: CompletableDeferred<WorkspaceMutationResult> = CompletableDeferred(),
    val execute: suspend () -> WorkspaceMutationResult,
)

internal suspend fun <V> WorkspaceHost<V>.doExportPsd(
    state: String,
    path: String,
    scale: Int,
    includeGeneratedLayers: Boolean,
): JsonObject {
    val session = editMutex.withLock {
        val captured = captureForMutation()
        requireExpected(state, captured)
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating && mutationAuthor(MutationAuthor.AGENT) != MutationAuthor.USER) throw WorkspaceBusy()
        WorkspaceExportSession(captured, WorkspaceExportSession.resolveSourceName(current.facts()))
    }
    return session.psd(Path.of(path), scale, includeGeneratedLayers)
}

internal suspend fun <V> WorkspaceHost<V>.doExportModel(
    state: String,
    outputDirectory: String,
    allowMissingPlugins: Boolean,
    mode: ModelExportMode,
): JsonObject {
    val session = editMutex.withLock {
        val captured = captureForMutation()
        requireExpected(state, captured)
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating && mutationAuthor(MutationAuthor.AGENT) != MutationAuthor.USER) throw WorkspaceBusy()
        WorkspaceExportSession(captured, WorkspaceExportSession.resolveSourceName(current.facts()))
    }
    return session.model(Path.of(outputDirectory), allowMissingPlugins = allowMissingPlugins, mode = mode)
}

internal suspend fun <V> WorkspaceHost<V>.doExportTarget(
    state: String,
    targetId: String,
    outputDirectory: String,
    settings: Map<String, String>,
    allowMissingPlugins: Boolean,
): JsonObject {
    val session = editMutex.withLock {
        val captured = captureForMutation()
        requireExpected(state, captured)
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating && mutationAuthor(MutationAuthor.AGENT) != MutationAuthor.USER) throw WorkspaceBusy()
        WorkspaceExportSession(captured, WorkspaceExportSession.resolveSourceName(current.facts()))
    }
    return session.target(targetId, Path.of(outputDirectory), settings, allowMissingPlugins = allowMissingPlugins)
}

internal suspend fun <V> WorkspaceHost<V>.doImportedPsd(recoverLegacy: Boolean) = editMutex.withLock {
    val expectedRuntime = expectedRuntimeState()
    val state = presentation.current()
    val imported = presentation.importedSource(state) ?: error("Imported project has no identity")
    val id = imported.projectId
    val store = WorkspaceStore(storeRoot)
    val legacyId = imported.legacyProjectId
    val legacy = if (recoverLegacy) withContext(Dispatchers.IO) { store.loadHistory(legacyId) } else null
    val migrated = legacy?.let { old ->
        WorkspaceHistoryTree.restore(
            old.selections().map { selection ->
                val document = selection.snapshot.copy(settings = selection.snapshot.settings.ifEmpty { imported.legacySettings })
                val revision = WorkspaceRevisions.of(document)
                selection.copy(node = selection.node.copy(revisionId = revision, snapshotHash = revision), snapshot = document)
            },
            old.head().node.id,
        )
    }
    val document = migrated?.head()?.snapshot ?: imported.document
    val preview = if (migrated != null) previewBuilder.build(document, imported.preview) else imported.preview
    if (migrated != null) {
        withContext(Dispatchers.IO) {
            store.copyAuxiliary(legacyId, store.projectRoot(id), targetProjectId = id)
            store.persistTasks(id, store.loadTasks(legacyId))
        }
    }
    val tasks = withContext(Dispatchers.IO) { store.loadTasks(id) }
    WorkspaceTaskRecords().restore(tasks)
    currentCoroutineContext().ensureActive()
    synchronized(historyLock) {
        runtime.install(
            expectedRuntime,
            id,
            document,
            preview,
            migrated?.state(),
            auxiliary = auxiliaryJson(state),
            discardUnsaved = true,
            dirty = imported.dirty,
        ) {
            if (migrated != null) showCommit(preview, document, "Recovered legacy workspace", state, base = null)
        }
        discardEditorQueues()
        if (workspaceStore !== store) workspaceStore.closeV3Session()
        workspaceStore = store
        recoveringProjectId = null
        taskProjectId = id
        lifecycle.restoreTasks(tasks)
        spatialByViewId.clear()
        scheduleHistoryPersistence(id)
    }
    if (migrated != null) presentation.modelPublished(preview)
}

/** Direct Immediate-Mode editor commit (no secondary draft queue or rebase wall). */
internal fun <V> WorkspaceHost<V>.submitDirectEdit(
    projectId: String,
    state: String,
    editorDraft: WorkspaceEditorDraft,
    summary: String,
    author: MutationAuthor,
    prepare: suspend (WorkspaceDraft, RigPreviewModel, WorkspaceDocument, Set<String>) -> WorkspaceDraft,
): Deferred<WorkspaceMutationResult> {
    val expectedUi = presentation.current()
    val document = editorDraft.document
    val task = DirectEditTask {
        currentCoroutineContext().ensureActive()
        val captured = runtime.capture()
        require(captured.projectId == projectId) { "Editor edit targets another project" }
        val prepared = prepare(
            WorkspaceDraft(captured.document, captured.auxiliary),
            captured.model,
            document,
            editorDraft.yieldedSettings,
        )
        currentCoroutineContext().ensureActive()
        val preview = previewBuilder.build(prepared.document, captured.model)
        currentCoroutineContext().ensureActive()
        val committed = runtime.commitPrepared(
            projectId = captured.projectId,
            expectedState = captured.state,
            summary = summary,
            author = author,
            document = prepared.document,
            model = preview,
            auxiliary = prepared.auxiliary,
        ) { _, next, model ->
            val current = presentation.current()
            check(
                current.facts().projectId == expectedUi.facts().projectId &&
                    current.facts().openGeneration == expectedUi.facts().openGeneration,
            ) { "Editor edit belongs to an old project load" }
            // Settings still showing this edit follow its commit; later ones belong to an edit yet to commit.
            showCommit(model, next, summary, current, base = document)
        }
        WorkspaceDocumentCommands.changedPoses(captured, prepared, preview).takeIf { it.isNotEmpty() }
            ?.let { presentation.posesChanged(expectedUi, it) }
        synchronized(historyLock) {
            val current = presentation.current()
            if (current.facts().projectId == expectedUi.facts().projectId &&
                current.facts().openGeneration == expectedUi.facts().openGeneration
            ) {
                if (committed.applied) {
                    scheduleHistoryPersistence(projectId)
                } else {
                    showCommit(committed.capture.model, committed.capture.document, summary, current, base = document)
                }
                presentation.modelPublished(committed.capture.model)
            }
        }
        WorkspaceMutationResult(
            committed.capture.historyHead,
            committed.capture.revision,
            emptyList(),
            summary,
            applied = committed.applied,
            state = committed.capture.state,
            projectId = committed.capture.projectId,
        )
    }
    return enqueueDirectEdit(task)
}

internal fun <V> WorkspaceHost<V>.enqueueDirectEdit(task: DirectEditTask): Deferred<WorkspaceMutationResult> {
    var closed = false
    val drainer = synchronized(directEditLock) {
        if (isClosed.get() || !draftScope.isActive) {
            closed = true
            null
        } else {
            pendingDirectEdits.addLast(task)
            ensureDirectEditDrainerLocked()
        }
    }
    if (closed) {
        task.result.cancel(CancellationException("Workspace host is closed"))
    } else {
        startDirectEditDrainer(drainer)
    }
    return task.result
}

// Must be called while holding directEditLock. Returns a newly created LAZY drainer that the caller
// MUST start via startDirectEditDrainer() after releasing directEditLock.
private fun <V> WorkspaceHost<V>.ensureDirectEditDrainerLocked(): Job? {
    val existing = directEditDrainJob
    if (existing != null && !existing.isCompleted && !existing.isCancelled) return null
    if (pendingDirectEdits.isEmpty()) return null
    if (isClosed.get() || !draftScope.isActive) return null
    val launched = draftScope.launch(start = CoroutineStart.LAZY) {
        val selfJob = coroutineContext[Job]
        while (true) {
            val hasWork = synchronized(directEditLock) {
                if (pendingDirectEdits.isEmpty()) {
                    if (directEditDrainJob === selfJob) {
                        directEditDrainJob = null
                    }
                    false
                } else {
                    true
                }
            }
            if (!hasWork) break
            editMutex.withLock {
                drainPendingDirectEditsHoldingEditMutex()
            }
        }
    }
    directEditDrainJob = launched
    return launched
}

private fun <V> WorkspaceHost<V>.startDirectEditDrainer(drainer: Job?) {
    if (drainer == null) return
    drainer.invokeOnCompletion {
        val replacement = synchronized(directEditLock) {
            if (directEditDrainJob === drainer) {
                directEditDrainJob = null
            }
            if (pendingDirectEdits.isNotEmpty() && !isClosed.get() && draftScope.isActive) {
                ensureDirectEditDrainerLocked()
            } else {
                null
            }
        }
        startDirectEditDrainer(replacement)
    }
    drainer.start()
}

/**
 * Executes all pending direct edits in FIFO submission order while the caller already holds [WorkspaceHost.editMutex].
 */
internal suspend fun <V> WorkspaceHost<V>.drainPendingDirectEditsHoldingEditMutex() {
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            var cancelledBecauseClosed: List<DirectEditTask>? = null
            var nextTask: DirectEditTask? = null
            val runner: Job? = synchronized(directEditLock) {
                if (isClosed.get() || !draftScope.isActive) {
                    if (pendingDirectEdits.isNotEmpty()) {
                        cancelledBecauseClosed = pendingDirectEdits.toList()
                        pendingDirectEdits.clear()
                    }
                    null
                } else {
                    while (pendingDirectEdits.isNotEmpty()) {
                        val candidate = pendingDirectEdits.removeFirst()
                        if (!candidate.result.isCompleted) {
                            nextTask = candidate
                            break
                        }
                    }
                    val task = nextTask ?: return@synchronized null
                    inFlightDirectEdit = task
                    val launched = draftScope.launch(start = CoroutineStart.LAZY) {
                        try {
                            val outcome = task.execute()
                            task.result.complete(outcome)
                        } catch (cancelled: CancellationException) {
                            task.result.cancel(cancelled)
                            throw cancelled
                        } catch (failure: Throwable) {
                            task.result.completeExceptionally(failure)
                        }
                    }
                    inFlightDirectEditJob = launched
                    launched
                }
            }
            val closedTasks = cancelledBecauseClosed
            if (closedTasks != null) {
                val reason = CancellationException("Workspace host is closed")
                for (task in closedTasks) {
                    task.result.cancel(reason)
                }
                return
            }
            val task = nextTask ?: return
            val launched = runner ?: return
            launched.invokeOnCompletion { cause ->
                if (cause != null) {
                    if (cause is CancellationException) {
                        task.result.cancel(cause)
                    } else {
                        task.result.completeExceptionally(cause)
                    }
                }
                synchronized(directEditLock) {
                    if (inFlightDirectEdit === task) inFlightDirectEdit = null
                    if (inFlightDirectEditJob === launched) inFlightDirectEditJob = null
                }
            }
            launched.start()
            try {
                launched.join()
            } finally {
                if (!launched.isCompleted) {
                    withContext(NonCancellable) {
                        launched.join()
                    }
                }
            }
        }
    } catch (cancelled: CancellationException) {
        val respawn = synchronized(directEditLock) {
            if (pendingDirectEdits.isNotEmpty() && !isClosed.get() && draftScope.isActive) {
                ensureDirectEditDrainerLocked()
            } else {
                null
            }
        }
        startDirectEditDrainer(respawn)
        throw cancelled
    }
}

internal suspend fun <V> WorkspaceHost<V>.awaitDirectEditsSettled() {
    if (editMutex.isHeldByCurrentCoroutine()) {
        drainPendingDirectEditsHoldingEditMutex()
        return
    }
    val (activeRunner, snapshot, drainer) = synchronized(directEditLock) {
        val pending = pendingDirectEdits.toList()
        val launched = if (pending.isNotEmpty()) ensureDirectEditDrainerLocked() else null
        Triple(inFlightDirectEditJob, pending, launched)
    }
    startDirectEditDrainer(drainer)
    activeRunner?.join()
    for (task in snapshot) {
        task.result.join()
    }
}

internal fun <V> WorkspaceHost<V>.doDiscardDirectEdits() {
    val toCancel: List<DirectEditTask>
    val activeRunner: Job?
    val activeDrainer: Job?
    synchronized(directEditLock) {
        toCancel = pendingDirectEdits.toList()
        pendingDirectEdits.clear()
        activeRunner = inFlightDirectEditJob
        activeDrainer = directEditDrainJob
        directEditDrainJob = null
    }
    val reason = CancellationException("Editor draft queue discarded")
    for (task in toCancel) {
        task.result.cancel(reason)
    }
    activeRunner?.cancel(reason)
    activeDrainer?.cancel(reason)
}

internal suspend fun <V> WorkspaceHost<V>.doCaptureProject(
    summary: String,
    actor: String,
    alwaysCommit: Boolean,
): WorkspaceHost.ProjectCapture<V> = editMutex.withLock {
    val before = captureForMutation()
    val captureAuthor = mutationAuthor(if (actor == "agent") MutationAuthor.AGENT else MutationAuthor.USER)
    val state = presentation.current()
    require(!state.facts().analyzing && recoveringProjectId == null && !state.facts().canvasEditBusy) { "Workspace still has an operation in progress" }
    synchronized(historyLock) {
        val result = if (alwaysCommit) commitPrepared(before, state, before.document, before.model, summary, captureAuthor, checkpoint = true)
        else WorkspaceCommit(before, false)
        if (result.applied) scheduleHistoryPersistence(before.projectId)
        val tasks = tasksForProject(before.projectId)
        runtime.withCapture { captured ->
            requireExpected(result.capture.state, captured)
            val history = runtime.history(captured.state)
            if (presentation.shownHistoryHead() != captured.historyHead) {
                presentation.historyChanged(captureQueries().history())
            }
            presentation.withCurrent { ui ->
                if (ui.facts().workspaceEditBusy) throw WorkspaceBusy()
                WorkspaceHost.ProjectCapture(
                    before.projectId,
                    history,
                    presentation.encode(captured, ui, checkpoint = false),
                    tasks,
                    workspaceStore,
                    spatialByViewId.toMap(),
                    result.applied,
                    captured.state,
                    captured.auxiliary,
                    baseline = presentation.savedView(captured, ui),
                    model = captured.model,
                    layerVisibility = captured.document.layerVisibility,
                )
            }
        }
    }
}

internal suspend fun <V> WorkspaceHost<V>.doInstallProject(
    id: String,
    file: Path?,
    source: Path,
    state: V,
    tree: WorkspaceHistoryTree<WorkspaceDocument>,
    store: WorkspaceStore,
    expectation: WorkspaceHost.ProjectOpenExpectation<V>,
    discardUnsaved: Boolean,
    auxiliary: JsonObject,
    dirty: Boolean,
    restoredTasks: List<WorkspaceTaskSnapshot>?,
    refs: HistoryRefsState?,
): WorkspaceCapture<RigPreviewModel> = editMutex.withLock {
    val expected = expectation.view
    val expectedRuntime = expectation.runtimeState
    val document = tree.head().snapshot
    val (basis, drawOrders) = presentation.basis(state)
    val preview = previewBuilder.build(document, basis, drawOrders)
    val tasks = restoredTasks ?: store.loadTasks(id)
    WorkspaceTaskRecords().restore(tasks)
    currentCoroutineContext().ensureActive()
    lateinit var installed: WorkspaceCapture<RigPreviewModel>
    synchronized(historyLock) {
        val current = presentation.current().facts()
        val before = expected.facts()
        if (!discardUnsaved && current.dirty) throw WorkspaceUnsavedChanges()
        require(
            current.projectId == before.projectId &&
                current.openGeneration == before.openGeneration &&
                current.saveIdentity() == before.saveIdentity() &&
                runtime.state.value.state == expectedRuntime,
        ) { "Workspace changed while opening project; open again after saving your edits" }
        installed = runtime.install(
            expectedRuntime,
            id,
            document,
            preview,
            tree.state(),
            auxiliary = JsonObject(auxiliary + auxiliaryJson(state)),
            discardUnsaved = discardUnsaved,
            dirty = dirty,
            refs = refs,
        ) {
            presentation.projectInstalled(state, expected, id, file, source, document, preview, dirty)
        }
        discardEditorQueues()
        if (workspaceStore !== store) workspaceStore.closeV3Session()
        workspaceStore = store
        recoveringProjectId = null
        persistenceReadError = null
        taskProjectId = id
        lifecycle.restoreTasks(tasks)
        spatialByViewId.clear()
        presentation.historyChanged(history())
    }
    if (!dirty) {
        schedulePersistence {
            val active = runtime.state.value.capture
            if (active?.loadingIdentity == installed.loadingIdentity && !active.dirty) sessionRecovery.forget()
        }
    }
    installed
}

internal suspend fun <V> WorkspaceHost<V>.doImportPsd(
    path: String,
    discardUnsaved: Boolean,
    modifiers: WorkspaceInitialModifiers?,
    preset: WorkspaceInitialPreset?,
): WorkspaceMutationResult = editMutex.withLock {
    val (state, current) = captureSourceImport(discardUnsaved)
    val input = Path.of(path)
    val owned = kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
        io.github.psd2live.core.RigBuildProfile.threadStage("source import: capture owned PSD") {
            io.github.psd2live.project.OwnedProjectSource.capture(workspaceStore.root, input)
        }
    }
    val result = sourceImporter.importPsd(
        owned.path,
        state.capture?.projectId,
        state.state,
        discardUnsaved,
        sourceConfig(state, current),
        sourceAuxiliary = owned.auxiliary,
        displayName = input.fileName.toString(),
        modifiers = modifiers,
        preset = preset,
    ) { document, preview, id ->
        presentation.sourceInstalled(current, document, preview, input, id)
    }
    finishSourceImport(result)
    result.mutation("Imported PSD ${input.fileName}")
}

internal suspend fun <V> WorkspaceHost<V>.doPreparePsdGuide(path: Path): WorkspacePsdGuide {
    val root = workspaceStore.root
    val config = sourceConfig(runtime.state.value, presentation.current())
    val owned = kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
        io.github.psd2live.project.OwnedProjectSource.capture(root, path)
    }
    val document = sourceImporter.prepareGuidedPsd(owned.path, path.fileName.toString(), config)
    val preview = WorkspacePreviewBuilder(deferRuntimeBundles = true).build(document)
    return WorkspacePsdGuide(path, root, owned, WorkspacePsdGuide.Candidate(document, preview))
}

internal suspend fun <V> WorkspaceHost<V>.doInstallPsdGuide(
    guide: WorkspacePsdGuide,
    candidate: WorkspacePsdGuide.Candidate,
    discardUnsaved: Boolean,
) = editMutex.withLock {
    val (state, current) = captureSourceImport(discardUnsaved)
    if (guide.storeRoot != workspaceStore.root) throw WorkspaceConflict(guide.storeRoot.toString(), workspaceStore.root.toString())
    val preview = previewBuilder.build(candidate.document, candidate.model)
    try {
        val result = sourceImporter.installGuidedPsd(
            state.state,
            candidate.document,
            preview,
            guide.owned.auxiliary,
            discardUnsaved,
        ) { document, model, id ->
            presentation.sourceInstalled(current, document, model, guide.path, id)
        }
        finishSourceImport(result)
    } finally {
        preview.modifierBuildOwner?.takeUnless { it.published || it === candidate.model.modifierBuildOwner }?.close()
    }
}

internal suspend fun <V> WorkspaceHost<V>.doImportLayout(path: String, discardUnsaved: Boolean): WorkspaceMutationResult = editMutex.withLock {
    val (state, current) = captureSourceImport(discardUnsaved)
    val input = Path.of(path)
    val result = sourceImporter.importLayout(
        input,
        state.capture?.projectId,
        state.state,
        discardUnsaved,
        sourceConfig(state, current),
    ) { document, preview, id ->
        presentation.sourceInstalled(current, document, preview, input, id)
    }
    finishSourceImport(result)
    result.mutation("Imported layout ${input.fileName}")
}

internal suspend fun <V> WorkspaceHost<V>.doReloadPsd(state: String, path: String): WorkspaceMutationResult {
    val initial = runtime.capture()
    requireExpected(state, initial)
    val input = Path.of(path).toAbsolutePath().normalize()
    val originalPath = io.github.psd2live.project.OwnedProjectSource.resolve(workspaceStore.root, initial.auxiliary)
    val sources = kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
        require(
            originalPath != null &&
                originalPath.fileName.toString().endsWith(".psd", true) &&
                input.fileName.toString().endsWith(".psd", true) &&
                java.nio.file.Files.isRegularFile(input),
        ) {
            io.github.psd2live.i18n.tr("psdReload.sourceRequired")
        }
        val original = io.github.psd2live.codec.psd.PsdReader.read(java.nio.file.Files.readAllBytes(originalPath))
        val incoming = io.github.psd2live.codec.psd.PsdReader.read(java.nio.file.Files.readAllBytes(input))
        original to incoming
    }
    return editMutex.withLock {
        val before = captureForMutation()
        requireExpected(state, before)
        val current = presentation.current()
        val author = mutationAuthor(MutationAuthor.AGENT)
        if (
            current.facts().generating || current.facts().saving || recoveringProjectId != null ||
            (current.facts().analyzing && author != MutationAuthor.USER)
        ) throw WorkspaceBusy()
        require(io.github.psd2live.project.OwnedProjectSource.resolve(workspaceStore.root, before.auxiliary) == originalPath) {
            io.github.psd2live.i18n.tr("psdReload.sourceRequired")
        }
        val context = currentCoroutineContext()
        val summary = io.github.psd2live.i18n.tr("psdReload.completed")
        val result = documentCommands.executeCandidate(
            before.projectId,
            before.state,
            summary,
            author,
            mutation = { document, model -> WorkspacePsdReload.prepare(document, model, sources.first, sources.second) { context.ensureActive() } },
            beforeCommit = { _, document, model -> showCommit(model, document, summary, current) },
        )
        if (result.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.capture.model)
        }
        WorkspaceMutationResult(
            result.capture.historyHead,
            result.capture.revision,
            emptyList(),
            summary,
            applied = result.applied,
            state = result.capture.state,
            projectId = result.capture.projectId,
        )
    }
}

internal fun <V> WorkspaceHost<V>.sourceConfig(state: WorkspaceRuntimeState<RigPreviewModel>, current: V) =
    io.github.psd2live.core.import.Cmo3ModelImport.generationRestored(
        state.capture?.document?.rawConfig() ?: presentation.config(current),
    )

internal suspend fun <V> WorkspaceHost<V>.captureSourceImport(discardUnsaved: Boolean): Pair<WorkspaceRuntimeState<RigPreviewModel>, V> {
    awaitDirectEditsSettled()
    val state = runtime.state.value
    currentCoroutineContext()[WorkspaceExecution]?.check(state.capture?.projectId, state.state)
    val current = presentation.current()
    val author = mutationAuthor(MutationAuthor.AGENT)
    if (current.facts().generating || current.facts().saving || (author != MutationAuthor.USER && current.facts().analyzing)) throw WorkspaceBusy()
    if (!discardUnsaved && current.facts().dirty) throw WorkspaceUnsavedChanges()
    return state to current
}

internal suspend fun <V> WorkspaceHost<V>.finishSourceImport(result: WorkspaceCommit<RigPreviewModel>) {
    synchronized(historyLock) {
        discardEditorQueues()
        recoveringProjectId = null
        taskProjectId = result.capture.projectId
        lifecycle.restoreTasks(emptyList())
        spatialByViewId.clear()
        scheduleHistoryPersistence(result.capture.projectId)
    }
    io.github.psd2live.core.RigBuildProfile.threadStage("source import: renderer notification") {
        presentation.modelPublished(result.capture.model)
    }
}

internal suspend fun <V> WorkspaceHost<V>.doImportCmo3(
    path: Path,
    mode: io.github.psd2live.core.import.Cmo3ImportMode,
    discardUnsaved: Boolean,
): WorkspaceMutationResult = editMutex.withLock {
    awaitDirectEditsSettled()
    val state = runtime.state.value
    currentCoroutineContext()[WorkspaceExecution]?.check(state.capture?.projectId, state.state)
    val current = presentation.current()
    val author = mutationAuthor(MutationAuthor.AGENT)
    if (current.facts().generating || current.facts().saving || (author != MutationAuthor.USER && current.facts().analyzing)) throw WorkspaceBusy()
    if (mode != io.github.psd2live.core.import.Cmo3ImportMode.REPLACE && !discardUnsaved && current.facts().dirty) throw WorkspaceUnsavedChanges()
    val owned = kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
        io.github.psd2live.project.OwnedProjectSource.capture(workspaceStore.root, path)
    }
    val result = cmo3Importer.import(
        owned.path,
        mode,
        state.capture?.projectId,
        state.state,
        author,
        discardUnsaved,
        initialConfig = presentation.config(current),
        sourceAuxiliary = owned.auxiliary,
    ) { _, document, preview, id ->
        presentation.cmo3Installed(current, document, preview, path, id, mode == io.github.psd2live.core.import.Cmo3ImportMode.REPLACE)
    }
    synchronized(historyLock) {
        if (mode == io.github.psd2live.core.import.Cmo3ImportMode.NEW) {
            discardEditorQueues()
            recoveringProjectId = null
            taskProjectId = null
            lifecycle.restoreTasks(emptyList())
            spatialByViewId.clear()
        }
        if (result.applied) scheduleHistoryPersistence(result.capture.projectId)
    }
    presentation.modelPublished(result.capture.model)
    result.mutation("Imported CMO3 ${path.fileName}")
}

internal suspend fun <V> WorkspaceHost<V>.doCutProjectObjectsToClipboard(
    targets: List<String>,
    summary: String,
    author: MutationAuthor,
    expectedState: String?,
): CrossProjectClipboardCutInfo = editMutex.withLock {
    val before = captureForMutation()
    expectedState?.let { requireExpected(it, before) }
    val current = presentation.current()
    val effectiveAuthor = mutationAuthor(author)
    if (current.facts().generating || current.facts().saving || recoveringProjectId != null ||
        (current.facts().analyzing && effectiveAuthor != MutationAuthor.USER)
    ) throw WorkspaceBusy()
    val outcome = crossProjectPaste.cutFromCurrentProject(
        targets = targets,
        summary = summary,
        author = effectiveAuthor,
        expectedCapture = before,
        beforeCommit = { _, document, model -> showCommit(model, document, summary, current) },
    )
    if (outcome.result.applied) {
        scheduleHistoryPersistence(before.projectId)
        presentation.historyChanged(history())
        outcome.model?.let { presentation.modelPublished(it) }
    }
    val copyInfo = outcome.copy?.let { CrossProjectClipboardCopyInfo(it.clipId, it.sourceProjectId, it.copiedAt) }
    CrossProjectClipboardCutInfo(outcome.result, copyInfo, outcome.deletedCount)
}

internal fun <V> WorkspaceHost<V>.doClose() {
    if (!isClosed.compareAndSet(false, true)) return
    clearEmbeddedPluginState()
    runtime.releaseBuildCaches()
    discardEditorQueues()
    draftScope.cancel()
    val relinquished = closeReason != WorkspaceCloseReason.ABNORMAL
    val activeProjectId = runtime.state.value.capture?.projectId
    val activeDirty = !relinquished && presentation.current().facts().dirty
    fun finishCleanup(flushed: Boolean) {
        persistence.cancel()
        workspaceStore.closeV3Session()
        if (relinquished && sessionRecovery.pending()?.projectId == activeProjectId) {
            sessionRecovery.forget()
        }
        if (flushed && (relinquished || persistence.status.value.failures.isEmpty())) {
            // Opened archives are owned temporary directories. Recovery may still need the active
            // one after a crash/shutdown, but old or saved sessions need not accumulate on disk.
            val protectedRoots = sessionRecovery.protectedStoreRoots()
            val activeRoot = workspaceStore.root.takeIf { activeDirty }
            synchronized(historyLock) {
                projectDirectories.filterNot { directory ->
                    protectedRoots.any { it.startsWith(directory) } || activeRoot?.startsWith(directory) == true
                }.forEach { directory -> runCatching { resources.release(directory) } }
                projectDirectories.removeIf { directory -> !Files.exists(directory) }
            }
        }
    }
    val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    if (SwingUtilities.isEventDispatchThread()) {
        // Cancel queued persistence writes and wait briefly for any single in-flight IO write
        // to close its file handles before releasing the v3 session and temporary directories.
        persistence.cancelAndAwaitIdle(2_000L)
        finishCleanup(flushed = true)
        shutdownScope.cancel()
        return
    }
    val flushedFuture = CompletableFuture<Boolean>()
    shutdownScope.launch {
        val ok = runCatching {
            withTimeoutOrNull(5_000L) { persistence.finish(); true } == true
        }.getOrDefault(false)
        flushedFuture.complete(ok)
    }
    val flushed = runCatching { flushedFuture.get(5_500L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    shutdownScope.cancel()
    finishCleanup(flushed)
}
