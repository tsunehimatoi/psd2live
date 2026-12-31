package io.github.psd2live.application

import io.github.psd2live.project.rawConfig
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.project.preview

import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceAddLayerRequest
import io.github.psd2live.project.WorkspaceAssetPreview
import io.github.psd2live.project.WorkspaceCreateParameterRequest
import io.github.psd2live.project.WorkspaceHistorySnapshot
import io.github.psd2live.project.WorkspaceKeyformTargetRef
import io.github.psd2live.project.WorkspaceModelViewRequest
import io.github.psd2live.project.WorkspacePadViewRequest
import io.github.psd2live.project.WorkspaceObjectSnapshot
import io.github.psd2live.project.WorkspaceProjectSnapshot
import io.github.psd2live.project.WorkspaceRenderedView
import io.github.psd2live.project.WorkspaceTaskSnapshot
import io.github.psd2live.project.WorkspaceUpdateParameterRequest
import io.github.psd2live.project.WorkspaceViewBackground
import io.github.psd2live.project.WorkspaceViewFrame
import io.github.psd2live.project.WorkspaceViewOutputSpec
import io.github.psd2live.project.WorkspaceViewSpatialMetadata
import io.github.psd2live.project.WorkspaceWorkflowResult
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.WorkspaceStore

import io.github.psd2live.document.Bounds
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.float
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import io.github.psd2live.application.atlas.WorkspaceTextureCommands
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureResult
import io.github.psd2live.application.atlas.WorkspaceTextureView



/**
 * The workspace behind every host: the runtime with its document and history, the application commands, persistence,
 * recovery, and opening and saving projects. A host shows it through [presentation] - the desktop editor in Compose
 * state, the headless MCP endpoint not at all - and the runtime's document stays authoritative for both.
 */
internal class WorkspaceHost<V>(
    internal val presentation: WorkspaceHostPresentation<V>,
    internal val storeRoot: Path = WorkspaceStore.defaultRoot(),
    /** Task records and the save baseline; a host shares it with its presentation. */
    val lifecycle: WorkspaceLifecycleCoordinator = WorkspaceLifecycleCoordinator(),
    historyStorageHook: WorkspaceHistoryStorageHook? = null,
    internal val defaultCompactionSettings: () -> io.github.psd2live.document.settings.HistoryCompactionSettings = {
        io.github.psd2live.document.settings.HistoryCompactionSettings.Default
    },
    internal val pluginStore: io.github.psd2live.core.modifier.ModifierPluginStore =
        io.github.psd2live.core.modifier.ModifierPluginStore.shared,
    internal val instanceId: String? = null,
    internal val instanceRegistry: AppInstanceRegistry? = null,
) : WorkspaceBackend, AutoCloseable {
    internal val repository = io.github.psd2live.project.ProjectRepository(
        pluginPackageResolver = StorePluginPackageResolver(pluginStore),
    )
    internal val historyStorageHook: WorkspaceHistoryStorageHook =
        historyStorageHook ?: ProjectRepositoryHistoryStorageHook(repository) { workspaceStore }

    internal val embeddedPluginLock = Any()
    internal var activeEmbeddedProjectId: String? = null
    internal var activeEmbeddedProvider: ProjectScopedEmbeddedPluginProvider? = null
    internal var openedEmbeddedDescriptors: List<io.github.psd2live.project.EmbeddedPluginDescriptor> = emptyList()
    internal val _pendingUntrustedPlugins = MutableStateFlow<PendingUntrustedPlugins?>(null)
    /** Untrusted embedded plugins discovered in the currently opened v3 project. */
    internal val pendingUntrustedPlugins: StateFlow<PendingUntrustedPlugins?> = _pendingUntrustedPlugins.asStateFlow()
    internal val _externalOnlyPlugins = MutableStateFlow<List<ExternalOnlyPluginStatus>>(emptyList())
    /** Heavy `external-only` plugins referenced by the currently opened v3 project. */
    internal val externalOnlyPlugins: StateFlow<List<ExternalOnlyPluginStatus>> = _externalOnlyPlugins.asStateFlow()
    override suspend fun previewDocumentEdits(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject {
        val before = captureForMutation()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        return documentCommands.preview(before.projectId, before.state, edits)
    }
    override suspend fun previewRegeneration(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject {
        val before = captureForMutation()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        return documentCommands.previewRegeneration(before.projectId, before.state, edits)
    }
    override suspend fun dryRunDocumentEdits(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject {
        val before = captureForMutation()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        return documentCommands.dryRunBatch(before.projectId, before.state, edits)
    }
    override suspend fun applyDocumentEdits(state: String, summary: String, edits: List<WorkspaceDocumentOperation>,
                                            author: MutationAuthor): WorkspaceMutationResult = WorkspaceEditObservation.observe(state, summary) { editMutex.withLock {
        require(edits.size in 1..128) { "Use 1..128 edits" }
        require(edits.all { it.operation in WorkspaceDocumentEdits.supported || it.operation == "modifier_rebind" }) { "Batch contains an unsupported document operation" }
        val before = captureForMutation()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
        val result = documentCommands.execute(before.projectId, before.state, summary, edits, mutationAuthor(author),
            poses = { presentation.posesChanged(current, it) },
            beforeCommit = { _, document, model ->
                showCommit(model, document, summary, current)
            })
        if (result.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.capture.model)
        }
        WorkspaceDocumentCommands.mutationResult(before, result, summary, edits)
    } }

    override fun savedProjectData(): WorkspaceAuxiliarySnapshot {
        val read = runtime.read()
        val captured = requireNotNull(read.runtime.capture) { "No workspace is loaded" }
        return WorkspaceAuxiliarySnapshot(captured.projectId, captured.state, captured.historyHead,
            io.github.psd2live.project.WorkspaceAuxiliaryCodec.decode(captured.auxiliary),
            requireNotNull(read.history).selections.mapTo(HashSet()) { it.node.id })
    }

    override fun editSavedProjectData(state: String, edit: WorkspaceAuxiliaryEdit): WorkspaceAuxiliarySnapshot = synchronized(historyLock) {
        val before = runtime.capture()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        val current = presentation.current()
        val data = io.github.psd2live.project.WorkspaceAuxiliaryCodec.decode(before.auxiliary)
        val nodeIds = runtime.history(before.state).selections.mapTo(HashSet()) { it.node.id }
        val next = WorkspaceAuxiliaryEdits.apply(data, edit, before.model.rig.puppet.parameters, nodeIds)
        // An edit that changes nothing keeps the state: no new token to reject edits in flight, no dirty project.
        if (next == data) return@synchronized WorkspaceAuxiliarySnapshot(before.projectId, before.state, before.historyHead, data, nodeIds)
        val encoded = kotlinx.serialization.json.JsonObject(before.auxiliary + io.github.psd2live.project.WorkspaceAuxiliaryCodec.encode(next))
        val committed = runtime.updateAuxiliary(before.projectId, before.state, encoded) { _, _ ->
            presentation.savedDataInstalled(current, data, next)
        }
        WorkspaceAuxiliarySnapshot(committed.projectId, committed.state, committed.historyHead, next, nodeIds)
    }

    override fun sampleSourceColor(layerId: String, x: Int, y: Int): List<Int> =
        captureQueries().sampleSourceColor(layerId, x, y)

    internal fun auxiliaryJson(state: V) = presentation.auxiliary(state)

    private fun canvasAddresses(state: V): List<CanvasAddress> = state.facts().canvasAddresses()

    internal fun V.facts(): WorkspaceHostFacts = presentation.facts(this)

    override fun canvasVisibility(): WorkspaceCanvasVisibilitySnapshot = synchronized(historyLock) {
        canvasVisibilityCommands.snapshot(runtime.capture(), canvasAddresses(presentation.current()))
    }

    override fun editCanvasVisibility(state: String, address: CanvasAddress, intent: CanvasVisibilityIntent): WorkspaceCanvasVisibilitySnapshot =
        synchronized(historyLock) {
            val current = presentation.current()
            canvasVisibilityCommands.edit(runtime.capture().projectId, state, address, canvasAddresses(current), intent) { _, value, changed ->
                presentation.canvasVisibility(current, address, value, changed)
            }
        }

    /** Called only for an authored pose boundary, never for evaluated animation/physics frames. */
    override fun commitAuthoredPoses(state: String, poses: Map<String, io.github.psd2live.application.WorkspacePose>) = synchronized(historyLock) {
        val before = runtime.capture()
        previewCommands.authored(before.projectId, state, poses)
        Unit
    }

    override fun previewSession(): kotlinx.serialization.json.JsonObject = captureQueries().previewSession()

    override fun authoredPose(workspaceId: String): io.github.psd2live.application.WorkspacePose {
        val captured = runtime.capture()
        return PreviewSessions.read(captured.model.rig.puppet.parameters, captured.auxiliary, workspaceId)
    }

    override fun controlPlayback(arguments: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject = synchronized(historyLock) {
        val captured = runtime.capture()
        requireExpected(arguments.getValue("state").jsonPrimitive.content, captured)
        val current = presentation.current()
        val result = playbackSessions.configure(captured.projectId, captured.state, current.facts().activeWorkspaceId, arguments,
            initialTracking = current.facts().mouseTracking, initialSmoothTracking = current.facts().smoothTracking)
        presentation.playbackFrame(result)
        result
    }

    override fun playbackFrame(dt: Float?): kotlinx.serialization.json.JsonObject = synchronized(historyLock) {
        runtime.capture()
        val current = presentation.current().facts()
        playbackSessions.frame(current.activeWorkspaceId, dt, current.mouseTracking, current.smoothTracking)
    }

    override fun playbackFrameDirect(dt: Float?): PlaybackFrameData = synchronized(historyLock) {
        runtime.capture()
        val current = presentation.current().facts()
        playbackSessions.frameData(current.activeWorkspaceId, dt, current.mouseTracking, current.smoothTracking)
    }

    override fun playbackPointer(pointer: Pair<Float, Float>?) =
        playbackSessions.pointer(presentation.current().facts().activeWorkspaceId, pointer)

    override fun previewPhysics(arguments: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject = synchronized(historyLock) {
        val capture = runtime.capture()
        requireExpected(arguments.getValue("state").jsonPrimitive.content, capture)
        playbackSessions.physics(capture.projectId, capture.state, presentation.current().facts().activeWorkspaceId, arguments)
    }

    override fun previewPhysicsDirect(state: String, inputs: Map<io.github.psd2live.rig.model.ParameterId, Float>,
                                      dt: Float, playing: Boolean): PreviewPhysicsData = synchronized(historyLock) {
        val capture = runtime.capture()
        requireExpected(state, capture)
        playbackSessions.physicsData(capture.projectId, capture.state, presentation.current().facts().activeWorkspaceId, inputs, dt, playing)
    }

    override suspend fun authorPose(arguments: kotlinx.serialization.json.JsonObject, author: MutationAuthor): kotlinx.serialization.json.JsonObject = editMutex.withLock {
        val captured = captureForMutation()
        requireExpected(arguments.getValue("state").jsonPrimitive.content, captured)
        val current = presentation.current()
        // A queued GUI change lands in the workspace it was made in, even if focus has moved on since.
        val commit = kotlinx.coroutines.currentCoroutineContext()[PendingPoseCommit]
        val workspaceId = commit?.workspaceId ?: current.facts().activeWorkspaceId
        val beforeDoc = captured.document
        var documentChanged = false
        val result = poseCommands.execute(captured.projectId, captured.state, workspaceId, arguments, mutationAuthor(author)) { _, document, model, pose ->
            presentation.authoredPose(current, pose, pose != PreviewSessions.read(captured.model.rig.puppet.parameters, captured.auxiliary, workspaceId), commit) {
                if (document != beforeDoc) {
                    documentChanged = true
                    showCommit(model, document, "Author pose", current)
                }
            }
        }
        val frame = resetAuthoredPlayback(captured.projectId, result.getValue("state").jsonPrimitive.content, current, preserveDynamics = commit != null)
        presentation.playbackFrame(frame)
        if (documentChanged) {
            scheduleHistoryPersistence(captured.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(runtime.capture().model)
        } else {
            val read = runtime.read()
            if (read.runtime.capture?.projectId == captured.projectId) scheduleRecoveryCheckpoint(read)
        }
        result
    }

    override suspend fun setPreviewSession(arguments: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject = editMutex.withLock {
        val captured = captureForMutation()
        requireExpected(arguments.getValue("state").jsonPrimitive.content, captured)
        val current = presentation.current()
        val commit = kotlinx.coroutines.currentCoroutineContext()[PendingPoseCommit]
        val result = previewCommands.edit(captured.projectId, captured.state, commit?.workspaceId ?: current.facts().activeWorkspaceId, arguments) { _, pose, changed ->
            presentation.previewSession(current, pose, changed, commit)
        }
        val frame = resetAuthoredPlayback(captured.projectId, result.getValue("state").jsonPrimitive.content, current, preserveDynamics = commit != null)
        presentation.playbackFrame(frame)
        result
    }

    override fun applySavedSnapshotPose(state: String, id: String): kotlinx.serialization.json.JsonObject = synchronized(historyLock) {
        val captured = runtime.capture()
        if (state != captured.state) throw WorkspaceConflict(state, captured.state)
        val current = presentation.current()
        val result = previewCommands.snapshot(captured.projectId, captured.state, current.facts().activeWorkspaceId, id) { _, pose, changed ->
            presentation.previewSession(current, pose, changed)
        }
        presentation.playbackFrame(resetAuthoredPlayback(captured.projectId, result.getValue("state").jsonPrimitive.content, current))
        result
    }

    /** An authored change stops playback and restarts the clocks from the new pose; tracking and the open motion stay. */
    internal fun resetAuthoredPlayback(projectId: String, state: String, current: V, preserveDynamics: Boolean = false): kotlinx.serialization.json.JsonObject =
        playbackSessions.restart(projectId, state, current.facts().activeWorkspaceId, initialTracking = current.facts().mouseTracking, initialSmoothTracking = current.facts().smoothTracking, preserveDynamics = preserveDynamics)

    override fun layerMeshSettings(layerId: String): kotlinx.serialization.json.JsonObject = captureQueries().layerMeshSettings(layerId)
    override suspend fun importPsd(path: String, discardUnsaved: Boolean, modifiers: WorkspaceInitialModifiers?, preset: WorkspaceInitialPreset?): WorkspaceMutationResult =
        doImportPsd(path, discardUnsaved, modifiers, preset)
    internal suspend fun preparePsdGuide(path: Path): WorkspacePsdGuide = doPreparePsdGuide(path)
    internal suspend fun installPsdGuide(guide: WorkspacePsdGuide, candidate: WorkspacePsdGuide.Candidate, discardUnsaved: Boolean) =
        doInstallPsdGuide(guide, candidate, discardUnsaved)
    override suspend fun importLayout(path: String, discardUnsaved: Boolean): WorkspaceMutationResult = doImportLayout(path, discardUnsaved)
    override suspend fun reloadPsd(state: String, path: String): WorkspaceMutationResult = doReloadPsd(state, path)
    override suspend fun importCmo3(path: Path, mode: io.github.psd2live.core.import.Cmo3ImportMode, discardUnsaved: Boolean): WorkspaceMutationResult =
        doImportCmo3(path, mode, discardUnsaved)

    override suspend fun setLayerMeshSettings(
        state: String, layerId: String, changes: kotlinx.serialization.json.JsonObject?, reset: Boolean,
    ): WorkspaceMutationResult = generationCommand(WorkspaceDocumentOperation("layer_mesh_update", buildJsonObject {
        put("layer_id", layerId); changes?.let { put("changes", it) }; put("reset", reset)
    }), state, "Updated mesh settings for $layerId")

    override suspend fun exportPsd(
        state: String, path: String, scale: Int, includeGeneratedLayers: Boolean,
    ): kotlinx.serialization.json.JsonObject = doExportPsd(state, path, scale, includeGeneratedLayers)

    override suspend fun exportModel(
        state: String,
        outputDirectory: String,
        allowMissingPlugins: Boolean,
        mode: ModelExportMode,
    ): kotlinx.serialization.json.JsonObject = doExportModel(state, outputDirectory, allowMissingPlugins, mode)

    override suspend fun exportTarget(
        state: String,
        targetId: String,
        outputDirectory: String,
        settings: Map<String, String>,
        allowMissingPlugins: Boolean,
    ): kotlinx.serialization.json.JsonObject = doExportTarget(state, targetId, outputDirectory, settings, allowMissingPlugins)
    override fun projectSettings(): kotlinx.serialization.json.JsonObject = captureQueries().projectSettings()

    override fun skeletonSpec(): io.github.psd2live.document.SkeletonSpec? = captureQueries().skeletonSpec()

    override fun proposeSkeleton(): io.github.psd2live.document.SkeletonSpec = captureQueries().proposeSkeleton()

    override suspend fun editSkeleton(state: String, request: kotlinx.serialization.json.JsonObject): WorkspaceMutationResult =
        mutateModel(state, null, "Edited skeleton", "skeleton") { document, model -> WorkspaceDocumentEdits.skeleton(document, model, request) }

    override fun solveSkeletonPose(request: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject = captureQueries().solveSkeletonPose(request)

    override fun motionClips(): List<io.github.psd2live.algorithms.motion.MotionClip> = captureQueries().motionClips()
    override fun resolvedMotionParameterId(standardId: String) = captureQueries().resolvedMotionParameterId(standardId)

    override fun modelSidecars(): WorkspaceSidecars = captureQueries().modelSidecars()

    override suspend fun editMotion(state: String, request: kotlinx.serialization.json.JsonObject,
                                    bakeSourceClipId: String?): WorkspaceMutationResult {
        var changed = emptyList<String>()
        val result = mutateModel(state, null, "Edited motion", request["id"]?.jsonPrimitive?.contentOrNull ?: "motion") { document, model ->
            val operation = WorkspaceDocumentOperation("motion_" + request.getValue("mode").jsonPrimitive.content, request)
            val next = WorkspaceDocumentEdits.apply(operation, document, model, bakeSourceClipId = bakeSourceClipId)
            changed = (document.rigEdits.motionClips.filter { old -> next.rigEdits.motionClips.none { it == old } }.map { it.id } +
                next.rigEdits.motionClips.filter { clip -> document.rigEdits.motionClips.none { it == clip } }.map { it.id }).distinct()
            next
        }
        return result.copy(affectedObjectIds = changed.takeIf { result.applied }.orEmpty())
    }

    override suspend fun updateProjectSettings(
        state: String,
        changes: kotlinx.serialization.json.JsonObject,
    ): WorkspaceMutationResult = generationCommand(WorkspaceDocumentOperation("settings_update", buildJsonObject {
        put("changes", changes)
    }), state, "Updated project settings")

    override suspend fun deletePhysics(id: String, expectedState: String): WorkspaceMutationResult {
        return physicsCommand(WorkspaceDocumentOperation("physics_delete", kotlinx.serialization.json.buildJsonObject { put("id", id) }),
            expectedState, "Deleted physics group $id").first
    }

	internal val editMutex = TrackedEditMutex()
	internal val historyLock = Any()
	internal var workspaceStore = WorkspaceStore(storeRoot)
	/** Names the project whose unsaved edits only the store holds, so a killed app can offer them back. */
	internal val sessionRecovery = SessionRecovery(
        root = storeRoot,
        instanceId = instanceId,
        isInstanceAlive = { id -> instanceRegistry?.isInstanceAlive(id) == true },
    )
    internal val resources = io.github.psd2live.project.WorkspaceProjectResources(storeRoot, instanceId).also {
        it.reclaimOrphans(sessionRecovery.protectedStoreRoots())
    }
	internal val persistence = io.github.psd2live.application.WorkspacePersistenceCoordinator()
	@Volatile internal var persistenceReadError: String? = null
	@Volatile internal var recoveringProjectId: String? = null
	internal val spatialByViewId = ConcurrentHashMap<String, WorkspaceViewSpatialMetadata>()
	internal var taskProjectId: String? = null
	internal val previewBuilder = WorkspacePreviewBuilder()
    internal val runtime = WorkspaceRuntime<io.github.psd2live.core.RigPreviewModel>({ document ->
        previewBuilder.build(document, runtimeModel())
    }, rebuildFrom = { document, previous -> previewBuilder.build(document, previous) }, onCommitted = ::scheduleRecoveryCheckpoint)
    private val simulationWork = object : WorkspaceSimulationWork {
        override fun <T> run(id: String, action: ((Float) -> Unit, () -> Boolean) -> T): T = presentation.simulationBake(id, action)
    }
    private val assetSessions = WorkspaceAssetSessions(runtime)
    internal val documentCommands = WorkspaceDocumentCommands(runtime, simulationWork, assetResources = { assetSessions.workflow(it, workspaceStore) })
    private val assetLayerCommands = WorkspaceAssetLayerCommands(runtime) { assetSessions.workflow(it, workspaceStore) }
    private val imageLayerCommands = WorkspaceImageLayerCommands(runtime)
    internal val simulationCommands = WorkspaceSimulationCommands(runtime, simulationWork)
    internal val physicsCommands = WorkspacePhysicsCommands(runtime)
    private val rasterCommands = WorkspaceRasterCommands(runtime)
    private val layerCommands = WorkspaceLayerCommands(runtime)
    internal val generationCommands = WorkspaceGenerationCommands(runtime)
    private val partitionCommands = WorkspacePartitionCommands(runtime)
    private val generationUpdateCommands = WorkspaceGenerationUpdateCommands(runtime)
    internal val warpCommands = WorkspaceWarpCommands(runtime)
    internal val warpControlCommands = WorkspaceWarpControlCommands(runtime)
    private val previewCommands = WorkspacePreviewCommands(runtime)
    private val canvasVisibilityCommands = WorkspaceCanvasVisibilityCommands(runtime)
    private val poseCommands = WorkspacePoseCommands(runtime)
    private val playbackSessions = WorkspacePlaybackSessions(runtime)
    internal val swingSessions = WorkspaceSwingSessions(runtime)
    internal val simulationPreviewSessions = WorkspaceSimulationPreviewSessions(runtime)
    internal val physicsAuditionSessions = io.github.psd2live.application.WorkspacePhysicsAuditionSessions(runtime)
    internal val draftScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val directEditLock = Any()
    internal val pendingDirectEdits = ArrayDeque<DirectEditTask>()
    internal var inFlightDirectEdit: DirectEditTask? = null
    internal var inFlightDirectEditJob: kotlinx.coroutines.Job? = null
    internal var directEditDrainJob: kotlinx.coroutines.Job? = null
    private val textureCommands = WorkspaceTextureCommands(runtime)
    internal val crossProjectPaste = WorkspaceCrossProjectPaste(runtime)

    internal suspend fun copyObjectsToCrossProjectClipboard(targets: List<String>) =
        crossProjectPaste.copyFromCurrentProject(targets)

    internal suspend fun pasteObjectsFromCrossProjectClipboard(targetParent: String?, summary: String) =
        editMutex.withLock {
            val before = captureForMutation()
            val current = presentation.current()
            val outcome = crossProjectPaste.pasteIntoCurrentProject(
                targetParent = targetParent,
                summary = summary,
                author = MutationAuthor.USER,
                expectedCapture = before,
                beforeCommit = { _, document, model -> showCommit(model, document, summary, current) },
            )
            if (outcome.result.applied) {
                scheduleHistoryPersistence(before.projectId)
                presentation.historyChanged(history())
                outcome.model?.let { presentation.modelPublished(it) }
            }
            outcome
        }

    override suspend fun copyProjectObjectsToClipboard(targets: List<String>): CrossProjectClipboardCopyInfo? =
        copyObjectsToCrossProjectClipboard(targets)?.let {
            CrossProjectClipboardCopyInfo(it.clipId, it.sourceProjectId, it.copiedAt)
        }

    override suspend fun cutProjectObjectsToClipboard(
        targets: List<String>,
        summary: String,
        author: MutationAuthor,
        expectedState: String?,
    ): CrossProjectClipboardCutInfo = doCutProjectObjectsToClipboard(targets, summary, author, expectedState)

    override suspend fun pasteProjectObjectsFromClipboard(
        targetParent: String?,
        summary: String,
        author: MutationAuthor,
        expectedState: String?,
    ): CrossProjectClipboardPasteInfo = editMutex.withLock {
        val before = captureForMutation()
        expectedState?.let { requireExpected(it, before) }
        val current = presentation.current()
        val effectiveAuthor = mutationAuthor(author)
        if (current.facts().generating || current.facts().saving || recoveringProjectId != null ||
            (current.facts().analyzing && effectiveAuthor != MutationAuthor.USER)
        ) throw WorkspaceBusy()
        val outcome = crossProjectPaste.pasteIntoCurrentProject(
            targetParent = targetParent,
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
        CrossProjectClipboardPasteInfo(outcome.result, outcome.pastedCount, outcome.createdParameterCount)
    }
    internal val sourceImporter = WorkspaceSourceImporter(runtime, { document -> previewBuilder.build(document) },
        initialWorkspaceIds = { presentation.current().facts().workspaceIds },
        rebuild = { document, current -> previewBuilder.build(document, current) })
    internal val cmo3Importer = WorkspaceCmo3Importer(runtime, { document, current -> previewBuilder.build(document, current) },
        initialWorkspaceIds = { presentation.current().facts().workspaceIds })
    private fun runtimeModel(): io.github.psd2live.core.RigPreviewModel? = runtime.state.value.capture?.model

    /** The committed HEAD, read without the runtime lock. */
    internal fun currentHistoryHead(): String? = runtime.state.value.capture?.historyHead

    internal fun turnStylePreview(expectedState: String, pose: Map<io.github.psd2live.rig.model.ParameterId, Float>,
                                  visibleLayers: Set<String>): WorkspaceTurnStylePreview? =
        runtime.read().runtime.capture?.takeIf { it.state == expectedState }?.let { capture ->
            WorkspaceTurnStylePreview(capture, documentCommands, pose, visibleLayers)
        }

    /** Installs a source the presentation analysed itself, when it holds one, without blocking the caller/EDT thread. */
    internal fun attachCurrentWorkspace() {
        if (presentation.importedSource(presentation.current()) != null) {
            draftScope.launch {
                try {
                    importedPsd()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    System.err.println("Workspace attach failed: ${failure.message}")
                }
            }
        }
    }
    internal fun discardEditorQueues() {
        doDiscardDirectEdits()
        presentation.discardDrafts()
    }

    internal suspend fun captureForMutation(): WorkspaceCapture<io.github.psd2live.core.RigPreviewModel> {
        awaitDirectEditsSettled()
        return runtime.capture().also { currentCoroutineContext()[WorkspaceExecution]?.check(it.projectId, it.state) }
    }

    internal suspend fun expectedRuntimeState(): String = runtime.state.value.let { value ->
        currentCoroutineContext()[WorkspaceExecution]?.check(value.capture?.projectId, value.state)
        value.state
    }

    internal suspend fun mutationAuthor(fallback: MutationAuthor): MutationAuthor =
        currentCoroutineContext()[WorkspaceExecution]?.author ?: fallback

    internal fun requireExpected(expected: String, capture: WorkspaceCapture<io.github.psd2live.core.RigPreviewModel>) {
        if (expected != capture.state)
            throw WorkspaceConflict(expected, capture.state)
    }
    internal fun commitPrepared(capture: WorkspaceCapture<io.github.psd2live.core.RigPreviewModel>,
        current: V, document: WorkspaceDocument, preview: io.github.psd2live.core.RigPreviewModel,
        summary: String, author: MutationAuthor, taskId: String? = null, checkpoint: Boolean = false) =
        runtime.commitPrepared(capture.projectId, capture.state, summary, author, document, preview, taskId, checkpoint) { _, next, model ->
            showCommit(model, next, summary, current)
        }
    /** For tests: runs [hook] inside each commit after the presentation was shown it and before its state is published. */
    internal fun beforePublishingForTest(hook: (() -> Unit)?) { runtime.beforePublish = hook }

    internal fun projectSaved(capture: ProjectCapture<V>) = runtime.saved(capture.runtimeState).also {
        // Queued after the history writes before it, which may still record the marker.
        if (runtime.state.value.capture?.dirty != true) schedulePersistence {
            if (runtime.state.value.capture?.dirty != true) sessionRecovery.forget()
        }
    }

    internal fun savedResult(capture: ProjectCapture<V>): WorkspaceMutationResult {
        val head = capture.history.selections.single { it.node.id == capture.history.headNodeId }.node
        return WorkspaceMutationResult(head.id, head.revisionId, emptyList(), "Project saved", applied = capture.createdNode,
            state = capture.runtimeState, projectId = capture.projectId)
    }


    internal data class ProjectCapture<V>(
        val projectId: String,
        val history: io.github.psd2live.history.WorkspaceHistoryState<WorkspaceDocument>,
        /** The presentation the archive stores, projected over the captured document. */
        val presentation: JsonObject,
        val tasks: List<WorkspaceTaskSnapshot>,
        val store: WorkspaceStore,
        val spatial: Map<String, WorkspaceViewSpatialMetadata>,
        /** False when the workspace already matched HEAD, so the capture appended no node. */
        val createdNode: Boolean = true,
        val runtimeState: String,
        val auxiliary: JsonObject = JsonObject(emptyMap()),
        /** The presentation's own snapshot at capture, before the archive's projection normalizes it. */
        val baseline: V,
        val model: io.github.psd2live.core.RigPreviewModel,
        val layerVisibility: Map<String, Boolean>,
    )
    internal val projectDirectories = mutableListOf<Path>()
    internal fun rememberProjectDirectory(path: Path) = synchronized(historyLock) {
        resources.adopt(path)
        if (path !in projectDirectories) projectDirectories.add(path)
        // Only the installed project's extraction backs the workspace now. Release the earlier ones behind the
        // writes already queued into them, so opening project after project in one session (an agent's batch run)
        // does not keep every extraction on disk until the app closes.
        if (projectDirectories.size > 1) schedulePersistence(::releaseInactiveProjectDirectories)
    }
    private fun releaseInactiveProjectDirectories() {
        val protectedRoots = sessionRecovery.protectedStoreRoots()
        synchronized(historyLock) {
            val activeRoot = workspaceStore.root
            projectDirectories.filterNot { directory ->
                protectedRoots.any { it.startsWith(directory) } || activeRoot.startsWith(directory)
            }.forEach { directory -> runCatching { resources.release(directory) } }
            projectDirectories.removeIf { directory -> !Files.exists(directory) }
        }
    }
    internal suspend fun flushProjectPersistence() {
        persistence.flush { it is PersistenceDestination && (it.root == workspaceStore.root || it.kind == "session") && it.kind != "observation" }
    }

    internal suspend fun importedPsd(recoverLegacy: Boolean = true) = doImportedPsd(recoverLegacy)

    /** Transient previews prepare against the committed rig without publishing document or history changes. */
    override suspend fun previewEditorSettingsDraft(projectId: String, state: String, changes: List<JsonObject>): io.github.psd2live.core.RigPreviewModel {
        val captured = runtime.capture()
        if (captured.state != state || captured.projectId != projectId) throw WorkspaceConflict(state, captured.state)
        val prepared = generationCommands.prepareSettingsDraft(WorkspaceDraft(captured.document, captured.auxiliary), captured.model, changes)
        return previewBuilder.build(prepared.document, captured.model)
    }

    override suspend fun previewEditorDraft(projectId: String, state: String, document: WorkspaceDocument,
                                            settingsIntents: List<JsonObject>): io.github.psd2live.core.RigPreviewModel {
        val captured = runtime.capture()
        if (captured.state != state || captured.projectId != projectId) throw WorkspaceConflict(state, captured.state)
        val prepared = generationCommands.prepareEditorDraft(WorkspaceDraft(captured.document, captured.auxiliary),
            captured.model, document, settingsIntents)
        return previewBuilder.build(prepared.document, captured.model)
    }

    /** Completed GUI edits commit directly onto the single authoritative document (zero draft queue wall). */
    override fun submitEditorDraft(projectId: String, state: String, draft: WorkspaceEditorDraft,
                                   settingsIntents: List<kotlinx.serialization.json.JsonObject>,
                                   summary: String, author: MutationAuthor): kotlinx.coroutines.Deferred<WorkspaceMutationResult> =
        submitDirectEdit(projectId, state, draft, summary, author) { before, model, draftDoc, yielded ->
            generationCommands.prepareEditorDraft(before, model, draftDoc, settingsIntents.without(yielded))
        }

    override fun submitEditorSettingsDraft(projectId: String, state: String, draft: WorkspaceEditorDraft, changes: List<JsonObject>,
                                            summary: String, author: MutationAuthor): kotlinx.coroutines.Deferred<WorkspaceMutationResult> =
        submitDirectEdit(projectId, state, draft, summary, author) { before, model, _, yielded ->
            val kept = changes.without(yielded)
            if (kept.isEmpty()) before else {
                val prepared = generationCommands.prepareSettingsDraft(before, model, kept)
                if (yielded.isEmpty()) prepared else {
                    val preserved = prepared.document.settings.toMutableMap()
                    for (key in yielded) {
                        val beforeVal = before.document.settings[key]
                        if (beforeVal != null) preserved[key] = beforeVal else preserved.remove(key)
                    }
                    prepared.copy(document = prepared.document.copy(settings = JsonObject(preserved)))
                }
            }
        }

    private fun List<JsonObject>.without(keys: Set<String>): List<JsonObject> =
        if (keys.isEmpty()) this else mapNotNull { change -> JsonObject(change - keys).takeIf { it.isNotEmpty() } }

    override suspend fun awaitEditorDrafts() {
        awaitDirectEditsSettled()
    }

    override suspend fun settleEditorDrafts(projectId: String, state: String): String {
        awaitDirectEditsSettled()
        val captured = runtime.capture()
        if (captured.projectId != projectId) throw WorkspaceConflict(state, captured.state)
        return captured.state
    }

    internal suspend fun captureProject(summary: String, actor: String, alwaysCommit: Boolean = false): ProjectCapture<V> =
        doCaptureProject(summary, actor, alwaysCommit)

    internal data class ProjectOpenExpectation<V>(val view: V, val runtimeState: String)

    internal suspend fun captureProjectOpen(discardUnsaved: Boolean): ProjectOpenExpectation<V> {
        awaitDirectEditsSettled()
        val expected = expectedRuntimeState()
        val current = presentation.current()
        check(!current.facts().analyzing && !current.facts().generating) { "Workspace is still loading" }
        if (!discardUnsaved && current.facts().dirty) throw WorkspaceUnsavedChanges()
        return ProjectOpenExpectation(current, expected)
    }

    internal suspend fun installProject(
        id: String, file: Path?, source: Path, state: V,
        tree: WorkspaceHistoryTree<WorkspaceDocument>, store: WorkspaceStore, expectation: ProjectOpenExpectation<V>,
        discardUnsaved: Boolean,
        auxiliary: JsonObject = JsonObject(emptyMap()),
        dirty: Boolean = false,
        restoredTasks: List<WorkspaceTaskSnapshot>? = null,
        refs: io.github.psd2live.history.HistoryRefsState? = tree.refsState(),
    ) = doInstallProject(id, file, source, state, tree, store, expectation, discardUnsaved, auxiliary, dirty, restoredTasks, refs)

    internal fun openedResult(installed: WorkspaceCapture<io.github.psd2live.core.RigPreviewModel>) =
        WorkspaceMutationResult(installed.historyHead, installed.revision, emptyList(), "Project opened",
            state = installed.state, projectId = installed.projectId)

    override suspend fun openProjectAt(path: Path, discardUnsaved: Boolean): WorkspaceMutationResult {
        require(path.isAbsolute && Files.isRegularFile(path)) { "Provide an absolute project archive path" }
        val installed = openProject(path, discardUnsaved)
        return openedResult(installed)
    }

    override suspend fun saveProject(): WorkspaceMutationResult = saveProjectAt()

    override suspend fun saveProjectAt(path: Path?): WorkspaceMutationResult {
        require(path == null || path.isAbsolute) { "Provide an absolute project archive path" }
        captureForMutation()
        val author = mutationAuthor(MutationAuthor.AGENT)
        val target = path ?: (lifecycle.capture()?.projectFile ?: presentation.current().facts().projectFile)?.let(Path::of)
            ?: error("Choose a project archive path with save-as first")
        val saved = saveCapture(target, actor = author.historyActor)
        return savedResult(saved)
    }
    override suspend fun checkpoint(summary: String): WorkspaceMutationResult {
        require(summary.isNotBlank()) { "Checkpoint summary is required" }
        // The one deliberate exception: a checkpoint exists to pin a moment, so it appends even when the
        // workspace already matches HEAD. Every other commit path records a change or records nothing.
        val capture = captureProject(summary, "agent", alwaysCommit = true)
        val node = capture.history.selections.last().node
        return WorkspaceMutationResult(node.id, node.revisionId, emptyList(), summary, state = capture.runtimeState, projectId = capture.projectId)
    }

    override fun captureQueries(): WorkspaceQueries {
        val read = runtime.read()
        val ui = presentation.current().facts()
        val sameProject = ui.projectId == read.runtime.capture?.projectId
        return WorkspaceReadSession(read, WorkspaceQueryPresentation(
            workspaceId = ui.activeWorkspaceId,
            inputName = if (sameProject) ui.sourceName ?: ui.inputPath?.takeIf(String::isNotBlank)
                ?.let { runCatching { Path.of(it).fileName.toString() }.getOrNull() } else null,
            busy = ui.busy || recoveringProjectId != null,
            status = ui.status,
            selectedLayerId = ui.selectedLayerId.takeIf { sameProject },
            projectFile = ui.projectFile.takeIf { sameProject },
            projectDirty = sameProject && ui.dirty,
            projectSaving = sameProject && ui.saving,
            projectSaveError = ui.saveError.takeIf { sameProject },
            persistenceStatus = when {
                persistenceReadError != null || persistence.status.value.failures.isNotEmpty() -> "error"
                recoveringProjectId != null -> "restoring"
                persistence.status.value.pending > 0 -> "saving"
                else -> "ready"
            },
            persistenceError = persistenceReadError ?: persistence.status.value.failures.values.firstOrNull()?.cause?.message,
        ))
    }

	override fun snapshot(): WorkspaceProjectSnapshot = captureQueries().snapshot()
    override fun stateToken(): String? = runtime.state.value.capture?.state
    override fun hasUnsavedChanges(): Boolean = runtime.state.value.capture?.dirty == true

    override fun history(): WorkspaceHistorySnapshot = captureQueries().history()

    override suspend fun renderLayer(layerId: String, background: WorkspaceViewBackground, output: WorkspaceViewOutputSpec): WorkspaceRenderedView =
        captureObservation().renderLayer(layerId, background, output)

    override suspend fun renderContext(layerId: String, objectScale: Float, aspectRatio: Float, background: WorkspaceViewBackground,
                                       output: WorkspaceViewOutputSpec): WorkspaceRenderedView =
        captureObservation().renderContext(layerId, objectScale, aspectRatio, background, output)

    override suspend fun renderModel(request: WorkspaceModelViewRequest): WorkspaceRenderedView =
        captureObservation().renderModel(request)

    override suspend fun renderPad(request: WorkspacePadViewRequest): WorkspaceWorkflowResult =
        captureObservation().renderPad(request)
    override suspend fun assetWorkflow(operation: String, arguments: JsonObject): WorkspaceWorkflowResult =
        if (operation == "asset_preview_composite") {
            val store = synchronized(historyLock) { workspaceStore }
            val api = assetSessions.captureWorkflow(store)
            withContext(Dispatchers.Default) { api.preview(arguments) }
        } else editMutex.withLock {
            commitAsset(operation, arguments)
        }

    private suspend fun commitAsset(operation: String, arguments: JsonObject): WorkspaceWorkflowResult {
        val captured = captureForMutation()
        requireExpected(arguments.getValue("state").jsonPrimitive.content, captured)
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating || recoveringProjectId != null) throw WorkspaceBusy()
        return assetSessions.execute(captured.projectId, captured.state, workspaceStore, operation, arguments) {
            val latest = presentation.current()
            check(latest.facts().projectId == current.facts().projectId && latest.facts().openGeneration == current.facts().openGeneration) {
                "Asset candidate belongs to an old project load"
            }
            presentation.auxiliaryChanged()
        }
    }

    override suspend fun setLayerPlacement(layerId: String, registrationId: String, expectedState: String, taskId: String?) =
        assetLayer(WorkspaceDocumentOperation("layer_set_placement", buildJsonObject {
            put("layer_id", layerId); put("registration_id", registrationId)
        }), expectedState, "Repositioned layer $layerId under existing parent", taskId)

    override suspend fun finalizeLayerPlacement(layerId: String, expectedState: String, taskId: String?) =
        assetLayer(WorkspaceDocumentOperation("layer_finalize_placement", buildJsonObject { put("layer_id", layerId) }),
            expectedState, "Finalized placement $layerId (existing parent retained)", taskId)

    override suspend fun inspectAsset(assetId: String): WorkspaceAssetPreview {
        val store = synchronized(historyLock) { workspaceStore }
        val api = assetSessions.captureWorkflow(store)
        return withContext(Dispatchers.Default) { api.inspect(assetId) }
    }

    override suspend fun importPng(arguments: JsonObject): WorkspaceWorkflowResult = editMutex.withLock {
        commitAsset("asset_import_png", arguments)
    }

    override suspend fun addLayer(request: WorkspaceAddLayerRequest): WorkspaceMutationResult =
        assetLayer(request.documentOperation(), request.expectedState, "Added generated layer '${request.name.trim()}'", request.taskId)

    private suspend fun assetLayer(operation: WorkspaceDocumentOperation, expectedState: String, summary: String,
                                   taskId: String?): WorkspaceMutationResult = editMutex.withLock {
        val before = captureForMutation()
        requireExpected(expectedState, before)
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating || recoveringProjectId != null) throw WorkspaceBusy()
        val result = assetLayerCommands.execute(before.projectId, before.state, operation, summary, mutationAuthor(MutationAuthor.AGENT), taskId) {
                _, document, model -> showCommit(model, document, summary, current)
        }
        if (result.commit.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.commit.capture.model)
        }
        result.mutation
    }

    override fun captureTextures(): WorkspaceTextureView = WorkspaceTextureView(runtime.capture())

    override suspend fun editTexture(state: String, edit: WorkspaceTextureEdit, author: MutationAuthor): WorkspaceTextureResult = editMutex.withLock {
        val before = captureForMutation(); requireExpected(state, before)
        require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
        val ui = presentation.current()
        if (ui.facts().analyzing || ui.facts().generating) throw WorkspaceBusy()
        val result = textureCommands.execute(before.projectId, before.state, edit, mutationAuthor(author)) { _, document, model ->
            showCommit(model, document, "Texture edit: ${edit.operation}", ui)
        }
        if (result.commit.applied) {
            scheduleHistoryPersistence(before.projectId); presentation.historyChanged(history()); presentation.modelPublished(result.commit.capture.model)
        }
        result.result
    }

	override suspend fun deleteLayer(
		layerId: String,
		expectedState: String,
		taskId: String?,
	): WorkspaceMutationResult = layerMembership(WorkspaceDocumentOperation("layer_delete", buildJsonObject {
        put("layer_id", layerId)
    }), expectedState, "Deleted layer $layerId", taskId)

    private suspend fun layerMembership(operation: WorkspaceDocumentOperation, expectedState: String, summary: String,
                                        taskId: String?): WorkspaceMutationResult = editMutex.withLock {
        val before = captureForMutation()
        requireExpected(expectedState, before)
        require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
        val result = layerCommands.execute(before.projectId, before.state, operation, summary, mutationAuthor(MutationAuthor.AGENT), taskId) { _, document, model ->
            showCommit(model, document, summary, current)
        }
        if (result.commit.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.commit.capture.model)
        }
        result.mutation
    }

    override suspend fun classifyLayer(
        layerId: String,
        fields: JsonObject,
        expectedState: String,
    ): WorkspaceMutationResult = generationCommand(WorkspaceDocumentOperation("layer_classify",
        JsonObject(fields + ("layer_id" to JsonPrimitive(layerId)))), expectedState, "Classified layer $layerId")

    private suspend fun generationCommand(operation: WorkspaceDocumentOperation, expectedState: String, summary: String): WorkspaceMutationResult = editMutex.withLock {
        val before = captureForMutation()
        requireExpected(expectedState, before)
        require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
        val result = generationCommands.execute(before.projectId, before.state, operation, summary, mutationAuthor(MutationAuthor.AGENT),
            poses = { presentation.posesChanged(current, it) }) { _, document, model ->
            showCommit(model, document, summary, current)
        }
        if (result.commit.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.commit.capture.model)
        }
        result.mutation
    }

	override suspend fun createParameter(request: WorkspaceCreateParameterRequest): WorkspaceMutationResult =
        mutateParameter(request.expectedState, request.id.trim(), request.taskId, "Created parameter ${request.id.trim()}") { document, model ->
            WorkspaceDocumentEdits.parameter(document, model, "create", kotlinx.serialization.json.buildJsonObject {
                put("parameter_id", request.id); put("name", request.name); put("min", request.min); put("max", request.max)
                put("default", request.default); put("kind", request.kind); put("repeat", request.repeat)
            })
        }

    override suspend fun updateParameter(request: WorkspaceUpdateParameterRequest): WorkspaceMutationResult =
        mutateParameter(request.expectedState, request.id.trim(), request.taskId, "Updated parameter ${request.id.trim()}") { document, model ->
            WorkspaceDocumentEdits.parameter(document, model, "update", kotlinx.serialization.json.buildJsonObject {
                put("parameter_id", request.id)
                request.name?.let { put("name", it) }; request.min?.let { put("min", it) }; request.max?.let { put("max", it) }
                request.default?.let { put("default", it) }; request.kind?.let { put("kind", it) }; request.repeat?.let { put("repeat", it) }
            })
        }

    override suspend fun deleteParameter(parameterId: String, expectedState: String, taskId: String?): WorkspaceMutationResult =
        mutateParameter(expectedState, parameterId.trim(), taskId, "Deleted parameter ${parameterId.trim()} and collapsed its keyform axes at the previous default") { document, model ->
            WorkspaceDocumentEdits.parameter(document, model, "delete", kotlinx.serialization.json.buildJsonObject { put("parameter_id", parameterId) })
        }

    private suspend fun mutateParameter(
        expectedState: String, parameterId: String, taskId: String?, summary: String,
        mutation: (WorkspaceDocument, io.github.psd2live.core.RigPreviewModel) -> WorkspaceDocument,
    ): WorkspaceMutationResult {
        val result = mutateModel(expectedState, taskId, summary, parameterId) { document, model ->
            mutation(document, model)
        }
        return result.copy(affectedParameterIds = if (result.applied) listOf(parameterId) else emptyList(),
            affectedObjectIds = emptyList())
    }

    override fun listRigObjectSummaries(): List<kotlinx.serialization.json.JsonObject> = captureQueries().listRigObjectSummaries()

    override suspend fun authorRig(state: String, edits: kotlinx.serialization.json.JsonArray, author: MutationAuthor): WorkspaceMutationResult = editMutex.withLock {
        val before = captureForMutation()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
        val summary = "Authored ${edits.size} ordered edits"
        val result = documentCommands.executeJournal(before.projectId, before.state, summary, edits, mutationAuthor(author)) { _, document, model ->
            showCommit(model, document, summary, current)
        }
        if (result.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.modelPublished(result.capture.model)
        }
        val ids = if (!result.applied) emptyList() else edits.mapNotNull { it.jsonObject["target"]?.jsonPrimitive?.content }.distinct()
        WorkspaceMutationResult(result.capture.historyHead, result.capture.revision, emptyList(), summary,
            affectedObjectIds = ids, applied = result.applied, state = result.capture.state, projectId = result.capture.projectId,
            geometryDiagnostics = result.geometryDiagnostics)
    }

    override suspend fun createArtwork(arguments: kotlinx.serialization.json.JsonObject): WorkspaceMutationResult = editMutex.withLock {
        val discard = arguments["discard_unsaved"]?.jsonPrimitive?.boolean ?: false
        val (state, current) = captureSourceImport(discard)
        val result = sourceImporter.createArtwork(arguments, state.capture?.projectId, state.state, discard,
            sourceConfig(state, current)) { document, preview, id ->
            presentation.sourceInstalled(current, document, preview, null, id)
        }
        finishSourceImport(result)
        result.mutation("Created source artwork")
    }

    override suspend fun createLayoutProject(width: Int, height: Int, discardUnsaved: Boolean): WorkspaceMutationResult = editMutex.withLock {
        val (state, current) = captureSourceImport(discardUnsaved)
        val result = sourceImporter.createLayout(width, height, state.capture?.projectId, state.state, discardUnsaved,
            sourceConfig(state, current)) { document, preview, id ->
            presentation.sourceInstalled(current, document, preview, null, id)
        }
        finishSourceImport(result)
        result.mutation("Created layout project")
    }

    override fun captureObservation(): WorkspaceObservation {
        val (read, store, visible) = synchronized(historyLock) {
            val read = runtime.read()
            Triple(read, workspaceStore, read.runtime.capture?.let { capture ->
                presentation.visibleLayers(capture, presentation.current()) ?: capture.document.renderVisibleLayers(capture.model) })
        }
        val projectId = read.runtime.capture?.projectId
        return WorkspaceObservationSession(read, previewBuilder, WorkspaceMotionSampler { bundle, parameters, frames, fps, progress, cancelled ->
            presentation.sampleMotion(bundle, parameters, frames, fps, progress, cancelled)
        }, { view -> remember(requireNotNull(projectId), store, view) }, visible)
    }
    override suspend fun splitArtwork(arguments: JsonObject, author: MutationAuthor): WorkspaceMutationResult =
        partitionSource(arguments.getValue("state").jsonPrimitive.content,
            listOf(WorkspaceDocumentOperation("source_split_polygon", JsonObject(arguments - "state"))), author)

    override suspend fun splitMeshComponents(state: String, splits: List<JsonObject>): WorkspaceMutationResult =
        partitionSource(state, splits.map { WorkspaceDocumentOperation("source_split_components", it) }, MutationAuthor.AGENT)

    override suspend fun splitDepth(state: String, request: JsonObject): WorkspaceMutationResult =
        partitionSource(state, listOf(WorkspaceDocumentOperation("source_split_depth", request)), MutationAuthor.AGENT)

    override fun sourceMeshComponents(layerId: String): JsonObject = captureQueries().sourceMeshComponents(layerId)

    override fun structureMeshPreview(request: JsonObject, checkpoint: () -> Unit): JsonObject =
        captureQueries().structureMeshPreview(request, checkpoint)

    override fun findObjects(request: JsonObject): JsonObject = captureQueries().findObjects(request)

    override fun planObjectEdit(operation: String, request: JsonObject): Pair<JsonObject, JsonObject> =
        captureQueries().planObjectEdit(operation, request)

    private suspend fun partitionSource(expectedState: String, operations: List<WorkspaceDocumentOperation>, author: MutationAuthor): WorkspaceMutationResult = editMutex.withLock {
        val before = captureForMutation()
        requireExpected(expectedState, before)
        require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
        val summary = "Partitioned ${operations.size} source layers"
        val result = partitionCommands.execute(before.projectId, before.state, operations, summary, mutationAuthor(author)) { _, document, model ->
            showCommit(model, document, summary, current)
        }
        if (result.commit.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.commit.capture.model)
        }
        result.mutation
    }

    override suspend fun updateGeneration(state: String, author: MutationAuthor): JsonObject = editMutex.withLock {
        val before = captureForMutation()
        requireExpected(state, before)
        require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
        val summary = "Updated the generated rig"
        val result = generationUpdateCommands.execute(before.projectId, before.state, summary, mutationAuthor(author)) { _, document, model ->
            showCommit(model, document, summary, current)
        }
        if (result.commit.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.commit.capture.model)
        }
        result.result
    }

    override suspend fun importImages(state: String, paths: List<Path>, insertion: ImageLayerInsertion): WorkspaceMutationResult = editMutex.withLock {
        val before = captureForMutation()
        requireExpected(state, before)
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating || recoveringProjectId != null) throw WorkspaceBusy()
        val summary = "Imported ${paths.size} image layers"
        val result = imageLayerCommands.importImages(before.projectId, before.state, paths, insertion, summary,
            mutationAuthor(MutationAuthor.USER)) { _, document, model ->
            showCommit(model, document, summary, current)
        }
        if (result.commit.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.commit.capture.model)
        }
        result.mutation
    }

    override suspend fun paintSource(arguments: kotlinx.serialization.json.JsonObject): WorkspaceMutationResult {
        val id = arguments.getValue("layer_id").jsonPrimitive.content
        return rasterCommand(arguments.getValue("state").jsonPrimitive.content, id, arguments = arguments)
    }

    override suspend fun commitPaintRaster(state: String, request: WorkspacePaintRaster): WorkspaceMutationResult =
        rasterCommand(state, request.layerId, raster = request)

    private suspend fun rasterCommand(expectedState: String, layerId: String, arguments: kotlinx.serialization.json.JsonObject? = null,
                                      raster: WorkspacePaintRaster? = null): WorkspaceMutationResult = editMutex.withLock {
        require((arguments == null) != (raster == null))
        val before = captureForMutation()
        requireExpected(expectedState, before)
        require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
        val operation = arguments?.let {
            val mode = it.getValue("mode").jsonPrimitive.content
            WorkspaceDocumentOperation("source_paint_$mode", kotlinx.serialization.json.JsonObject(it - "mode"))
        }
        val summary = "Painted source layer $layerId"
        val project: (WorkspaceCapture<io.github.psd2live.core.RigPreviewModel>, WorkspaceDocument, io.github.psd2live.core.RigPreviewModel) -> Unit = { _, document, model ->
            showCommit(model, document, summary, current)
        }
        val result = if (operation != null) rasterCommands.execute(before.projectId, before.state, operation, summary,
            mutationAuthor(MutationAuthor.AGENT), beforeCommit = project)
        else rasterCommands.commitRaster(before.projectId, before.state, requireNotNull(raster), summary,
            mutationAuthor(MutationAuthor.USER), beforeCommit = project)
        if (result.commit.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.commit.capture.model)
        }
        result.mutation
    }


    override fun currentPuppet(): io.github.psd2live.rig.model.PuppetModel? =
        captureQueries().currentPuppet()

    override fun inspectRigGeometry(arguments: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject = captureQueries().inspectRigGeometry(arguments)

    override fun listPhysics(): List<io.github.psd2live.core.PhysicsGroup> = captureQueries().listPhysics()

    override fun listInteriorEffects() = captureQueries().listInteriorEffects()
    override fun listSwings() = captureQueries().listSwings()
    override fun hitAreas() = captureQueries().hitAreas()
    override fun hitAreaModel() = captureQueries().hitAreaModel()
    override fun runtimeExtensions() = captureQueries().runtimeExtensions()
    override fun layoutState() = captureQueries().layoutState()
    override fun rigModules() = captureQueries().rigModules()
    override fun modifierStack() = captureQueries().modifierStack()
    override fun modifierPlan(request: JsonObject) = captureQueries().modifierPlan(request)
    override fun modifierApplyPlan(id: String, scope: String) = captureQueries().modifierApplyPlan(id, scope)
    override fun modifierConvertPreview(mode: String, onCheckpoint: () -> Unit) = captureQueries().modifierConvertPreview(mode, onCheckpoint)

    fun availableModifierUpgrades(
        store: io.github.psd2live.core.modifier.ModifierPluginStore = io.github.psd2live.core.modifier.ModifierPluginStore.shared,
    ): List<ModifierUpgradeCandidate> {
        val raw = runtime.read().runtime.capture?.document?.rigEdits?.modifierStack ?: return emptyList()
        return WorkspaceModifierUpgrade.detect(io.github.psd2live.core.modifier.RigModifierStack.fromJson(raw), store)
    }

    suspend fun upgradeModifier(
        instanceId: String,
        targetVersion: String? = null,
        expectedState: String? = null,
        author: MutationAuthor = MutationAuthor.USER,
    ): WorkspaceMutationResult {
        val state = expectedState ?: runtime.capture().state
        return applyDocumentEdits(
            state = state,
            summary = "Upgraded modifier $instanceId",
            edits = listOf(
                WorkspaceDocumentOperation(
                    WorkspaceModifierUpgrade.OPERATION,
                    buildJsonObject {
                        put("instance_id", instanceId)
                        targetVersion?.let { put("target_version", it) }
                    },
                ),
            ),
            author = author,
        )
    }

    suspend fun upgradeAllModifiers(
        expectedState: String? = null,
        author: MutationAuthor = MutationAuthor.USER,
    ): WorkspaceMutationResult {
        val state = expectedState ?: runtime.capture().state
        return applyDocumentEdits(
            state = state,
            summary = "Upgraded all modifiers",
            edits = listOf(
                WorkspaceDocumentOperation(
                    WorkspaceModifierUpgrade.OPERATION,
                    buildJsonObject { put("upgrade_all", true) },
                ),
            ),
            author = author,
        )
    }

    override fun generatedOverrideIssues() = captureQueries().generatedOverrideIssues()
    override fun supersededEntryNotes() = captureQueries().supersededEntryNotes()
    override fun seeThroughNotes() = captureQueries().seeThroughNotes()
    override fun regenerationIssues() = captureQueries().regenerationIssues()
    override fun skeletonBindingIssues() = captureQueries().skeletonBindingIssues()
    override fun staleRegenerations() = captureQueries().staleRegenerations()

    override fun listSimulations() = captureQueries().listSimulations()
    override fun simulationBakeStale(sim: io.github.psd2live.algorithms.simulation.RigSimEdit) = captureQueries().simulationBakeStale(sim)
    override suspend fun putSimulation(arguments: kotlinx.serialization.json.JsonObject, expectedState: String, taskId: String?,
        autoBake: Boolean?): Pair<WorkspaceMutationResult, kotlinx.serialization.json.JsonObject> =
        doPutSimulation(arguments, expectedState, taskId, autoBake)
    override suspend fun applyModelPreset(preset: io.github.psd2live.core.sim.ModelPresets.Preset, layers: Set<String>, expectedState: String,
        author: MutationAuthor, autoBake: Boolean?): Pair<WorkspaceMutationResult, kotlinx.serialization.json.JsonObject> =
        doApplyModelPreset(preset, layers, expectedState, author, autoBake)
    override suspend fun restoreClassicHair(front: Boolean, expectedState: String, author: MutationAuthor, sway: Boolean) =
        doRestoreClassicHair(front, expectedState, author, sway)
    override suspend fun removeClothingPresets(expectedState: String, author: MutationAuthor) =
        doRemoveClothingPresets(expectedState, author)
    override suspend fun deleteSimulation(id: String, expectedState: String) = doDeleteSimulation(id, expectedState)
    override suspend fun bakeSimulation(id: String, expectedState: String): Pair<WorkspaceMutationResult, kotlinx.serialization.json.JsonObject> =
        doBakeSimulation(id, expectedState)
    override suspend fun putSimulationBake(id: String, bake: io.github.psd2live.algorithms.simulation.SimBakeResult?, expectedState: String) =
        doPutSimulationBake(id, bake, expectedState)
    override suspend fun putSimulationBakes(bakes: Map<String, io.github.psd2live.algorithms.simulation.SimBakeResult?>, expectedState: String) =
        doPutSimulationBakes(bakes, expectedState)
    override fun compareSimulation(id: String, motions: List<String>, progress: (Float) -> Unit, cancelled: () -> Boolean): kotlinx.serialization.json.JsonObject =
        captureQueries().compareSimulation(id, motions, progress, cancelled)
    override fun reportSimulation(id: String, hold: Float, release: Float, wind: Pair<Float, Float>?, progress: (Float) -> Unit,
                                  cancelled: () -> Boolean): kotlinx.serialization.json.JsonObject = captureQueries().reportSimulation(id, hold, release, wind, progress, cancelled)
    override suspend fun controlSwingPreview(arguments: JsonObject, author: MutationAuthor): WorkspaceSwingPreview =
        doControlSwingPreview(arguments, author)
    override suspend fun controlSimulationPreview(arguments: JsonObject): WorkspaceSimulationPreview =
        doControlSimulationPreview(arguments)
    override suspend fun stepSimulationPreview(arguments: JsonObject): WorkspaceSimulationPreview =
        doStepSimulationPreview(arguments)
    override fun controlPhysicsAudition(arguments: JsonObject): JsonObject = doControlPhysicsAudition(arguments)
    override fun stepPhysicsAudition(arguments: JsonObject): JsonObject = doStepPhysicsAudition(arguments)
    override fun physicsAudition(sessionId: String): JsonObject = physicsAuditionSessions.get(
        runtime.capture().projectId, presentation.current().facts().activeWorkspaceId, sessionId)
    override fun simulationPreviewFrame(sessionId: String): WorkspaceSimulationPreview = simulationPreviewSessions.get(
        runtime.capture().projectId, presentation.current().facts().activeWorkspaceId, sessionId)
    override suspend fun renderSimulationPreview(sessionId: String, request: WorkspaceModelViewRequest): WorkspaceRenderedView =
        doRenderSimulationPreview(sessionId, request)
    override fun swingPreviewFrame(sessionId: String, time: Float?): WorkspaceSwingPreview = swingSessions.get(presentation.current().facts().activeWorkspaceId, sessionId, time)
    override suspend fun renderSwingPreview(sessionId: String, request: WorkspaceModelViewRequest): WorkspaceRenderedView =
        doRenderSwingPreview(sessionId, request)
    override suspend fun putSwing(edit: io.github.psd2live.algorithms.swing.RigSwingEdit, estimatePhysics: Boolean, expectedState: String,
        taskId: String?, author: MutationAuthor) = doPutSwing(edit, estimatePhysics, expectedState, taskId, author)
    override suspend fun deleteSwing(id: String, bake: Boolean, expectedState: String, author: MutationAuthor) =
        doDeleteSwing(id, bake, expectedState, author)
    override suspend fun createIndependentWarp(request: JsonObject, expectedState: String) = doIndependentWarp(request, expectedState)
    override suspend fun editWarpControls(operation: String, expectedState: String, request: JsonObject, author: MutationAuthor): JsonObject =
        doEditWarpControls(operation, expectedState, request, author)
    override suspend fun putPhysics(arguments: kotlinx.serialization.json.JsonObject, expectedState: String, taskId: String?): WorkspaceMutationResult =
        doPutPhysics(arguments, expectedState, taskId)
    override fun simulatePhysics(arguments: kotlinx.serialization.json.JsonObject, progress: (Float) -> Unit,
                                 cancelled: () -> Boolean): kotlinx.serialization.json.JsonObject = captureQueries().simulatePhysics(arguments, progress, cancelled)
    override fun physicsFps() = captureQueries().physicsFps()
    override fun activePhysics() = captureQueries().activePhysics()
    override suspend fun configurePhysics(order: List<String>?, fps: Int?, expectedState: String): WorkspaceMutationResult =
        doConfigurePhysics(order, fps, expectedState)
    override suspend fun importPhysics(path: String, expectedState: String): Pair<WorkspaceMutationResult, kotlinx.serialization.json.JsonObject> =
        doImportPhysics(path, expectedState)
    override suspend fun fitPhysics(id: String, target: Float, expectedState: String,
                                    observedPeaks: Map<Int, Float>?): WorkspaceMutationResult =
        doFitPhysics(id, target, expectedState, observedPeaks)
    private suspend fun physicsCommand(operation: WorkspaceDocumentOperation, expectedState: String, summary: String,
                                       taskId: String? = null): Pair<WorkspaceMutationResult, kotlinx.serialization.json.JsonObject> =
        doPhysicsCommand(operation, expectedState, summary, taskId)
    override suspend fun editPhysics(intent: WorkspacePhysicsIntent, expectedState: String): Pair<WorkspaceMutationResult, kotlinx.serialization.json.JsonObject> =
        doEditPhysics(intent, expectedState)

	override fun getObject(target: WorkspaceKeyformTargetRef): WorkspaceObjectSnapshot = captureQueries().getObject(target)

	internal suspend fun mutateRigKeyform(
		expectedState: String,
		taskId: String?,
		summary: String,
		affectedObjectId: String,
		author: MutationAuthor = MutationAuthor.AGENT,
		mutation: (WorkspaceDocument, PuppetModel) -> WorkspaceDocument,
	): WorkspaceMutationResult = mutateModel(expectedState, taskId, summary, affectedObjectId, author) { document, model ->
        mutation(document, model.rig.puppet)
    }

    internal suspend fun mutateModel(
        expectedState: String, taskId: String?, summary: String, affectedObjectId: String,
        author: MutationAuthor = MutationAuthor.AGENT,
        mutation: (WorkspaceDocument, io.github.psd2live.core.RigPreviewModel) -> WorkspaceDocument,
    ): WorkspaceMutationResult = editMutex.withLock {
        val before = captureForMutation()
        requireExpected(expectedState, before)
        require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
        val current = presentation.current()
        if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
        val result = documentCommands.executeCandidate(before.projectId, before.state, summary, mutationAuthor(author),
            taskId, mutation, beforeCommit = { _, document, model ->
            showCommit(model, document, summary, current)
        })
        if (result.applied) {
            scheduleHistoryPersistence(before.projectId)
            presentation.historyChanged(history())
            presentation.modelPublished(result.capture.model)
        }
        WorkspaceMutationResult(result.capture.historyHead, result.capture.revision, emptyList(), summary,
            affectedObjectIds = if (result.applied) (listOf(affectedObjectId) +
                WorkspaceDocumentCommands.createdObjectIds(before.model.rig.puppet, result.capture.model.rig.puppet)).distinct() else emptyList(),
            applied = result.applied, state = result.capture.state, projectId = result.capture.projectId,
            geometryDiagnostics = result.geometryDiagnostics)
    }

    override suspend fun checkoutHistory(nodeId: String, author: MutationAuthor): WorkspaceMutationResult =
        doCheckoutHistory(nodeId, author)
    override fun historyLog(ref: String, limit: Int, since: java.time.Instant?, includeAllBranches: Boolean): WorkspaceHistoryLogResult =
        doHistoryLog(ref, limit, since, includeAllBranches)
    override fun historyCompactionSettings(): io.github.psd2live.document.settings.HistoryCompactionSettings = doHistoryCompactionSettings()
    override fun historyCompactionStatus(): io.github.psd2live.document.settings.HistoryCompactionStatus = doHistoryCompactionStatus()
    override fun historyStatus(): WorkspaceHistoryStatusSnapshot = doHistoryStatus()
    override fun historyDiff(fromRef: String, toRef: String): io.github.psd2live.history.HistoryDiffResult<WorkspaceDocumentDiff> =
        doHistoryDiff(fromRef, toRef)
    override suspend fun historyBranch(action: String, name: String?, newName: String?, targetRef: String, force: Boolean, author: MutationAuthor): WorkspaceHistoryBranchResult =
        doHistoryBranch(action, name, newName, targetRef, force, author)
    override suspend fun historyTag(action: String, name: String?, targetRef: String, message: String, author: MutationAuthor): WorkspaceHistoryTagResult =
        doHistoryTag(action, name, targetRef, message, author)
    override suspend fun cherryPickHistory(expectedState: String, sourceRef: String, summary: String?, author: MutationAuthor): WorkspaceHistoryCherryPickResult =
        doCherryPickHistory(expectedState, sourceRef, summary, author)
    override suspend fun resetHistory(expectedState: String, targetRef: String, author: MutationAuthor): WorkspaceHistoryResetResult =
        doResetHistory(expectedState, targetRef, author)
    override suspend fun squashHistory(expectedState: String, baseRef: String, tipRef: String, summary: String, author: MutationAuthor): WorkspaceHistorySquashResult =
        doSquashHistory(expectedState, baseRef, tipRef, summary, author)
    internal suspend fun squashColdHistory(hotKeepSteps: Int, summary: String = "Squash cold history", author: MutationAuthor = MutationAuthor.USER): WorkspaceHistorySquashResult? =
        doSquashColdHistory(hotKeepSteps, summary, author)
    override suspend fun runHistoryGc(dryRun: Boolean, repack: Boolean, hotKeepSteps: Int?, reflogRetentionDays: Int?): WorkspaceHistoryGcResult =
        doRunHistoryGc(dryRun, repack, hotKeepSteps, reflogRetentionDays)
    override suspend fun pruneUnusedBranches(dryRun: Boolean, author: MutationAuthor): List<String> =
        doPruneUnusedBranches(dryRun, author)

    internal fun tasksForProject(projectId: String): List<WorkspaceTaskSnapshot> = doTasksForProject(projectId)
    internal data class PersistenceDestination(val root: Path, val projectId: String?, val kind: String)
    override fun observePersistence(): kotlinx.coroutines.flow.Flow<WorkspacePersistenceState> = doObservePersistence()
    override fun retryPersistence() { scheduleRecoveryCheckpoint(runtime.read()) }
    internal fun scheduleHistoryPersistence(projectId: String) = doScheduleHistoryPersistence(projectId)
    internal fun scheduleRecoveryCheckpoint(read: io.github.psd2live.application.WorkspaceReadCapture<io.github.psd2live.core.RigPreviewModel>) =
        doScheduleRecoveryCheckpoint(read)
    internal fun projectPresentationChanged(state: V) {
        if (isClosed.get()) return
        val read = runtime.read()
        val capture = read.runtime.capture ?: return
        if (capture.projectId == state.facts().projectId) scheduleRecoveryCheckpoint(read)
    }
    internal suspend fun restoreSession(session: SessionRecovery.Session): WorkspaceMutationResult = doRestoreSession(session)
    internal fun schedulePersistence(block: () -> Unit) {
        persistence.submit(PersistenceDestination(storeRoot, null, "session"), runtime.state.value.state, write = block)
    }
    internal fun remember(projectId: String, capturedStore: WorkspaceStore, view: WorkspaceRenderedView): WorkspaceRenderedView =
        doRememberView(projectId, capturedStore, view)
    internal fun showCommit(
        preview: io.github.psd2live.core.RigPreviewModel,
        next: WorkspaceDocument,
        status: String,
        view: V = presentation.current(),
        base: WorkspaceDocument? = runtime.capture().document,
    ) = presentation.show(view, preview, base, next, status)
    internal val saves = Mutex()
    internal fun reportProjectProgress(step: WorkspaceProjectStep, path: Path, from: Float, to: Float, fraction: Double = 0.0) =
        presentation.projectProgress(step, path, from + (to - from) * fraction.toFloat())
    internal suspend fun saveCapture(path: Path, actor: String = "user", repository: io.github.psd2live.project.ProjectRepository = this.repository): ProjectCapture<V> =
        doSaveCapture(path, actor, repository)
    internal suspend fun saveShallowCopy(path: Path, keepNodeIds: Set<String>? = null, actor: String = "user", repository: io.github.psd2live.project.ProjectRepository = this.repository): String =
        doSaveShallowCopy(path, keepNodeIds, actor, repository)
    internal suspend fun repackProject(path: Path): io.github.psd2live.project.ProjectStorageStats = doRepackProject(path)
    internal suspend fun purgeProjectToMilestones(path: Path): Pair<io.github.psd2live.project.ProjectStorageStats, io.github.psd2live.project.ProjectGcResult> =
        doPurgeProjectToMilestones(path)
    internal suspend fun clearProjectAccelerationCache(path: Path): io.github.psd2live.project.ProjectStorageStats =
        doClearProjectAccelerationCache(path)
    internal suspend fun openProjectAsCopy(path: Path, discardUnsaved: Boolean = true): WorkspaceMutationResult =
        doOpenProjectAsCopy(path, discardUnsaved)
    override suspend fun openProjectCopyAt(path: Path, discardUnsaved: Boolean): WorkspaceMutationResult =
        openProjectAsCopy(path, discardUnsaved)
    override fun embeddedPluginsStatus(): ProjectEmbeddedPluginsStatus = doEmbeddedPluginsStatus()
    override suspend fun trustProjectEmbeddedPlugins(sha256s: List<String>) { trustEmbeddedPlugins(sha256s) }
    override fun keepProjectUntrustedPluginsMaterialized() { keepUntrustedPluginsMaterialized() }
    internal suspend fun openProject(path: Path, discardUnsaved: Boolean = true, repository: io.github.psd2live.project.ProjectRepository = this.repository, detachAsCopy: Boolean = false) =
        doOpenProject(path, discardUnsaved, repository, detachAsCopy)
    internal suspend fun trustEmbeddedPlugins(sha256s: List<String>) = doTrustEmbeddedPlugins(sha256s)
    internal fun keepUntrustedPluginsMaterialized() = doKeepUntrustedPluginsMaterialized()
    private fun refreshExternalOnlyStatus() = doRefreshExternalOnlyStatus()
    internal fun clearEmbeddedPluginState() = doClearEmbeddedPluginState()

	internal val isClosed = AtomicBoolean(false)
    @Volatile internal var closeReason = io.github.psd2live.application.WorkspaceCloseReason.ABNORMAL

    internal fun prepareClose(reason: io.github.psd2live.application.WorkspaceCloseReason) {
        check(!isClosed.get()) { "Workspace is already closed" }
        closeReason = reason
    }

    init {
        val pluginRevisionAtStart = pluginStore.revision.value
        draftScope.launch {
            pluginStore.revision.collectLatest { revision ->
                if (revision == pluginRevisionAtStart) return@collectLatest
                refreshExternalOnlyStatus()
                try {
                    editMutex.withLock {
                        val before = runtime.state.value.capture ?: return@withLock
                        if (before.document.rigEdits.modifierStack == null) return@withLock
                        val refreshed = runtime.refreshModel(before.state, { previewBuilder.build(it) }) { capture, model ->
                            showCommit(model, capture.document, "", base = capture.document)
                        }
                        presentation.modelPublished(refreshed.model)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (failure: Exception) { System.err.println("Plugin preview refresh failed: ${failure.message}") }
            }
        }
    }

    override fun close() = doClose()
}
