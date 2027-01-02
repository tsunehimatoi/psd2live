/** Central Compose Desktop view model coordinating workspace state, controllers, preview frames, and project lifecycle. */
package io.github.psd2live.ui.state

import io.github.psd2live.core.finished
import io.github.psd2live.application.SessionRecovery
import io.github.psd2live.application.PendingPoseCommit
import io.github.psd2live.application.WorkspacePoseQueue
import io.github.psd2live.application.WorkspaceRenderCoordinator
import io.github.psd2live.application.WorkspaceLayoutPreview
import io.github.psd2live.project.HistoryAnnotation
import io.github.psd2live.project.ParameterSnapshot
import io.github.psd2live.project.WorkspaceProjectSnapshot
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.MotionCatalog
import io.github.psd2live.core.MotionClips
import io.github.psd2live.algorithms.motion.MotionHandle
import io.github.psd2live.algorithms.motion.MotionKey
import io.github.psd2live.core.MeshComponentSplit
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PreviewFrame
import io.github.psd2live.core.PreviewSessions
import io.github.psd2live.core.PreviewBackend
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.PhysicsGenerator
import io.github.psd2live.core.PhysicsGroup
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.algorithms.swing.SwingPreset
import io.github.psd2live.document.Side
import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.project.WorkspaceHistorySnapshot
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.long
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.JsonPrimitive
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.PaintSession
import io.github.psd2live.ui.EditHierarchyMode
import java.io.File
import java.nio.file.Path
import io.github.psd2live.util.AppPreferences
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import io.github.psd2live.ui.theme.CustomTheme

class PSD2LiveViewModel : AutoCloseable {
	internal fun controllerProgress(busyKey: String): (Boolean) -> Unit = { busy ->
		val working = tr(busyKey)
		updateState {
			it.copy(
				canvasEditBusy = busy,
				statusText = if (busy) working else if (it.statusText == working) tr("status.ready") else it.statusText,
			)
		}
	}

	internal fun controllerFailed(tag: String): (String) -> Unit = { message ->
		addLog(message, level = LogLevel.WARNING, tag = tag)
		updateState { it.copy(statusText = message) }
	}

	internal val interior by lazy {
		InteriorController(
			state = { _state.value },
			backend = { workspaceBackend },
			scope = scope,
			editorFor = ::canvasEditorFor,
			editVisibility = { editCanvasVisibility(it) },
			setView = { zoom, x, y, canvas, mode -> setCanvasView(zoom, x, y, canvas, mode) },
			progress = controllerProgress("interior.busy"),
			failed = controllerFailed("Interior"),
		)
	}
	internal val structureMesh by lazy {
		StructureMeshController(
			backend = { workspaceBackend },
			scope = scope,
			progress = controllerProgress("mesh.structure.busy"),
			failed = controllerFailed("Mesh"),
		)
	}
	internal val textureEnhance by lazy {
		TextureEnhanceController(
			scope = scope,
			emitAppLog = { message, level, tag ->
				addLog(message, level = level, source = LogSource.SYSTEM, tag = tag)
			},
		)
	}
	internal val atlasWorkspace by lazy { AtlasWorkspaceController(this) }
	internal val paint by lazy { PaintController(this) }
	internal val sceneHierarchy by lazy { SceneHierarchyController(this) }
	internal val swing by lazy { SwingController(this) }
	internal val simulation by lazy { SimulationController(this) }
	internal val clipboard by lazy { ClipboardController(this) }
	internal val motionController by lazy { MotionEditorController(this) }
	internal val assetLibrary by lazy { AssetLibraryController(this) }
	internal val keymapWorkspaces by lazy { KeymapAndWorkspaceController(this) }
    /** Transient hover input; changing it invalidates the canvas without writing document state. */
    internal var parameterSnapshotHover by mutableStateOf<ParameterSnapshotPreview?>(null)

    internal data class MeshSplitOffer(
        val layerId: String,
        val layerName: String,
        val plan: MeshComponentSplit.Plan,
        val preview: RigPreviewModel,
        val expected: io.github.psd2live.project.WorkspaceProjectSnapshot?,
        val fromImport: Boolean,
    )

    internal data class LayerSplitDecision(
        val offer: MeshSplitOffer,
        val names: List<String>,
        val sides: List<Side>,
    )

    /** Several layers that can be split by mesh, offered together: after a layer import, or from the Model menu. */
    internal data class MeshSplitBatchOffer(
        val preview: RigPreviewModel,
        val splits: List<MeshSplitOffer>,
    )

    internal val pendingMeshSplit: MeshSplitOffer? get() = paint.pendingMeshSplit
    internal val pendingMeshSplitBatch: MeshSplitBatchOffer? get() = paint.pendingMeshSplitBatch

    /**
     * The app's pages open as tabs at the head of the workspace strip, in [AppPage] order; the active one covers the
     * dock. They belong to the app, not the project: nothing about them is saved with one. The start page shows at
     * launch and goes once a project opens; help and settings stay until closed.
     */
    internal var openPages by mutableStateOf(listOf(AppPage.START))
        internal set
    /** The page covering the dock, or null while the active workspace shows. */
    internal var activePage by mutableStateOf<AppPage?>(AppPage.START)
        internal set
    internal val startPageShown: Boolean get() = activePage == AppPage.START
    /** Each page's arrangement, read from the preferences when first shown and written back as it changes. */
    internal val pageArrangements = androidx.compose.runtime.mutableStateMapOf<AppPage, PageArrangement>()
    /** The help topic shown, and the settings topic: each page's contents pick one. */
    @set:JvmName("assignHelpTab")
    internal var helpTab by mutableStateOf(HelpTab.MANUAL)
        internal set
    /** The manual or tutorial page shown while [helpTab] is one of those trees. */
    internal var helpPage by mutableStateOf(Manual.FIRST_MANUAL)
        internal set
    /** The MCP operations as the running server publishes them, for the manual pages' MCP sections; set by the app. */
    internal var operationDocs: () -> List<io.github.psd2live.agent.AgentOperationDoc> = { emptyList() }
    @set:JvmName("assignSettingsTopic")
    internal var settingsTopic by mutableStateOf(SettingsTopic.SCALE)
        internal set
    /** A page panel to bring forward: its tab selected, shown again if closed. Cleared once the page's dock has. */
    internal var requestedPageModule by mutableStateOf<String?>(null)
        internal set
    /** The start page's section; always lands on the projects browser. */
    internal var startSection by mutableStateOf(StartSection.RECENT)
        internal set
    /** The presets the next PSD import applies. */
    @set:JvmName("assignStartChoices")
    internal var startChoices by mutableStateOf(AppSettings.startChoices)
        internal set
    /** Status of the latest GitHub Releases update check triggered from Help. */
    internal var updateCheckState by mutableStateOf<UpdateCheckState>(UpdateCheckState.Idle)
        internal set
    internal var updateCheckJob: Job? = null

    /**
     * A swing being authored on the canvas. [draft] keeps the targets as picked (meshes stay meshes until the
     * commit wraps them); [gizmo] is the handle geometry on the live preview, where those meshes are wrapped.
     * [motion] is the direction the handles edit.
     */
    internal class SwingSession(val existingId: String?, draft: RigSwingEdit,
                                internal val expectation: io.github.psd2live.project.WorkspaceProjectSnapshot?, internal val sessionId: String) {
        var draft by mutableStateOf(draft)
        var gizmo by mutableStateOf<io.github.psd2live.core.SwingGizmo?>(null)
        var motion by mutableStateOf(0)
        var playing by mutableStateOf(false)
        var busy by mutableStateOf(false)
        var error by mutableStateOf<String?>(null)
        /** The patched rig and the edit as replayed on it; the handles are rebuilt from these when the pose changes. */
        internal var preview: Pair<PuppetModel, RigSwingEdit>? = null
    }

    internal val swingSession: SwingSession? get() = swing.swingSession
    internal val swingPreviewValues: Map<ParameterId, Float> get() = swing.swingPreviewValues
    internal fun beginSwing(targets: List<String>) = swing.beginSwing(targets)
    internal fun endSwing() = swing.endSwing()
    internal fun updateSwing(draft: RigSwingEdit) = swing.updateSwing(draft)
    internal fun refreshSwingGizmo() = swing.refreshSwingGizmo()
    internal fun updateSwingSettings(settings: RigSwingEdit) = swing.updateSwingSettings(settings)
    internal fun setSwingKinds(kinds: List<SwingKind>) = swing.setSwingKinds(kinds)
    internal fun setSwingSegments(motion: Int, segments: Int) = swing.setSwingSegments(motion, segments)
    internal fun selectSwingMotion(motion: Int) = swing.selectSwingMotion(motion)
    internal fun setSwingPreset(preset: SwingPreset) = swing.setSwingPreset(preset)
    internal fun setSwingPhysicsEnabled(enabled: Boolean) = swing.setSwingPhysicsEnabled(enabled)
    internal fun applySwingPreview(preview: io.github.psd2live.application.WorkspaceSwingPreview) = swing.applySwingPreview(preview)
    internal fun playSwing(play: Boolean) = swing.playSwing(play)
    internal fun commitSwing() = swing.commitSwing()
    internal fun deleteSwing(bake: Boolean) = swing.deleteSwing(bake)

	internal var cachedKnownParamsRef: List<io.github.psd2live.rig.model.Parameter>? = null
	internal var cachedKnownParamIds: Set<ParameterId> = emptySet()

	/**
	 * The pose the edit canvases show and resolve edits at: the one the sliders show ([shownPose]) plus a swing draft.
	 */
	internal fun canvasPose(current: PSD2LiveState, live: Map<ParameterId, Float> = livePose.value): Map<ParameterId, Float> =
		canvasPoseImpl(current, live)

    /** What the simulation panel shows under the list. */
    sealed interface SimulationStatus {
        data object Idle : SimulationStatus
        data object Preparing : SimulationStatus
        data class Running(val notes: List<String>) : SimulationStatus
        data class Failed(val message: String) : SimulationStatus
    }

    data class SimulationBaking(val id: String, val progress: Float, val index: Int = 0, val count: Int = 1) {
        val overall: Float get() = (index + progress) / count
    }

    /** A project being opened or saved: what it is doing and how far along, 0..1; null while none is. */
    data class ProjectProgress(val text: String, val fraction: Float)

    internal val _projectProgress = MutableStateFlow<ProjectProgress?>(null)
    val projectProgress: StateFlow<ProjectProgress?> = _projectProgress.asStateFlow()
    internal fun reportProjectProgress(text: String, fraction: Float) = _projectProgress.update { current ->
        val next = fraction.coerceIn(0f, 1f)
        if (current != null && current.text == text && (next * 100).toInt() <= (current.fraction * 100).toInt()) current
        else ProjectProgress(text, next)
    }
    internal fun clearProjectProgress() { _projectProgress.value = null }

    internal val simulationSessionId: String? get() = simulation.simulationSessionId
    val simulationFrames: StateFlow<io.github.psd2live.core.sim.SimulatedFrame?> get() = simulation.simulationFrames
    val simulationStatus: StateFlow<SimulationStatus> get() = simulation.simulationStatus
    val simulationBaking: StateFlow<SimulationBaking?> get() = simulation.simulationBaking
    val simulationChecks: StateFlow<Map<String, SimulationCheck>> get() = simulation.simulationChecks
    val simulationAutoBake: StateFlow<Boolean> get() = simulation.simulationAutoBake
    val modelPresetReport: StateFlow<kotlinx.serialization.json.JsonObject?> get() = simulation.modelPresetReport
    internal var selectedSimulationId: String?
        get() = simulation.selectedSimulationId
        set(value) { simulation.selectedSimulationId = value }

    internal fun bakeSimulation(id: String) = simulation.bakeSimulation(id)
    internal suspend fun awaitSimulationBakes() = simulation.awaitSimulationBakes()
    internal fun simulationsToBake(current: PSD2LiveState = _state.value): List<String> = simulation.simulationsToBake(current)
    internal fun bakeAllSimulations() = simulation.bakeAllSimulations()
    internal fun clearAllSimulationBakes() = simulation.clearAllSimulationBakes()
    internal fun cancelSimulationBake() = simulation.cancelSimulationBake()
    internal fun <T> trackSimulationBake(id: String, bake: (progress: (Float) -> Unit, cancelled: () -> Boolean) -> T): T =
        simulation.trackSimulationBake(id, bake)
    internal fun clearSimulationBake(id: String) = simulation.clearSimulationBake(id)
    internal fun setSimulationPreview(id: String?) = simulation.setSimulationPreview(id)
    internal fun simulationView(): SimulationView = simulation.simulationView()
    internal fun setSimulationView(view: SimulationView) = simulation.setSimulationView(view)
    internal fun showSimulationSideBySide(id: String) = simulation.showSimulationSideBySide(id)
    internal fun playSimulationMotion(name: String) = simulation.playSimulationMotion(name)
    internal fun checkSimulation(id: String, motions: List<String>) = simulation.checkSimulation(id, motions)
    internal fun restartSimulationPreview() = simulation.restartSimulationPreview()
    internal fun applySimulationPreview(preview: io.github.psd2live.application.WorkspaceSimulationPreview) = simulation.applySimulationPreview(preview)
    internal fun setSimulationAutoBake(on: Boolean) = simulation.setSimulationAutoBake(on)
    internal fun putSimulation(edit: io.github.psd2live.algorithms.simulation.RigSimEdit) = simulation.putSimulation(edit)
    internal fun putSimulationObstacles(simId: String, colliders: List<io.github.psd2live.algorithms.simulation.SimCollider>) =
        simulation.putSimulationObstacles(simId, colliders)
    internal fun beginSimulationObstacleEdit(simId: String) = simulation.beginSimulationObstacleEdit(simId)
    internal fun putSimulationTextureDirections(simId: String, patch: kotlinx.serialization.json.JsonArray) =
        simulation.putSimulationTextureDirections(simId, patch)
    internal fun putSimulationCollisionPaint(simId: String, entries: List<io.github.psd2live.core.sim.SimMeshCollisionPaint>) =
        simulation.putSimulationCollisionPaint(simId, entries)
    internal fun putSimulationWalls(simId: String, walls: List<io.github.psd2live.algorithms.simulation.SimWallCollider>) =
        simulation.putSimulationWalls(simId, walls)
    internal fun beginSimulationCollisionPaint(simId: String) = simulation.beginSimulationCollisionPaint(simId)
    internal fun beginSimulationTextureDirectionEdit(simId: String) = simulation.beginSimulationTextureDirectionEdit(simId)
    internal fun renameSimulationOutput(simId: String, outputId: String, name: String, defaultName: String) =
        simulation.renameSimulationOutput(simId, outputId, name, defaultName)
    internal fun setSimulationOutput(simId: String, baked: String, output: io.github.psd2live.algorithms.simulation.SimOutput) =
        simulation.setSimulationOutput(simId, baked, output)
    internal fun deleteSimulation(id: String) = simulation.deleteSimulation(id)
    internal fun applyModelPreset(preset: io.github.psd2live.core.sim.ModelPresets.Preset, selectedOnly: Boolean) =
        simulation.applyModelPreset(preset, selectedOnly)
    internal fun restoreClassicHair(front: Boolean, sway: Boolean = true) = simulation.restoreClassicHair(front, sway)
    internal fun removeClothingPresets() = simulation.removeClothingPresets()
    internal fun createSimulationFromSelection(kind: io.github.psd2live.algorithms.simulation.SimKind): String? =
        simulation.createSimulationFromSelection(kind)
    internal fun beginVertexGroupPaint(drawableId: String, kind: io.github.psd2live.rig.model.VertexGroupKind) =
        simulation.beginVertexGroupPaint(drawableId, kind)
    internal fun stepSimulationPreview(current: PSD2LiveState, model: RigPreviewModel?, dt: Float) =
        simulation.stepSimulationPreview(current, model, dt)

    /** False while a live simulation needs frames, so the paused preview keeps pumping. */
    val previewSettled: Boolean get() = pausedPhysicsSettled && (_state.value.simulationPreviewId == null || simulationStatus.value is SimulationStatus.Failed)

    internal val stateLock = Any()
    internal val lifecycle = io.github.psd2live.application.WorkspaceLifecycleCoordinator()
    internal inline fun <T> withProjectStateLock(block: () -> T): T = synchronized(stateLock) { block() }

    internal fun trackProjectChanges(before: PSD2LiveState, next: PSD2LiveState): PSD2LiveState {
        if (before.projectId != next.projectId || before.projectOpenGeneration != next.projectOpenGeneration ||
            next.analysis == null) return next
        next.inheritSaveIdentity(before)
        val changed = before.saveIdentity != next.saveIdentity
        val dirty = lifecycle.observe(next.projectId, next.projectOpenGeneration, next.saveIdentity,
            runtimeDirty = workspaceBackend?.hasUnsavedChanges() == true, requestedDirty = next.projectDirty,
            busy = next.workspaceEditBusy || next.editorDraftBusy)
        return next.copy(projectDirty = dirty, projectEditVersion = before.projectEditVersion + if (changed) 1 else 0)
            .also { it.inheritSaveIdentity(next) }
    }
    /** Captures an archive projection and its comparison baseline while the caller holds the runtime capture. */
    internal fun <T> withProjectState(read: (PSD2LiveState) -> T): T = synchronized(stateLock) { read(_state.value) }

    internal fun mutateState(transform: (PSD2LiveState) -> PSD2LiveState) = updateState(transform)

    internal inline fun updateState(transform: (PSD2LiveState) -> PSD2LiveState) {
        var resumeSave = false
        var durableChange: PSD2LiveState? = null
        synchronized(stateLock) {
            val before = _state.value
            _state.update { current ->
                var next = reconcileCanvasPresentation(current, transform(current).reconcileSelection(current)).withStateChangeLog(current)
                val parameters = next.previewModel?.rig?.puppet?.parameters
                if (parameters != null && (parameters != current.previewModel?.rig?.puppet?.parameters ||
                    next.rigEdits.motionClips != current.rigEdits.motionClips)) {
                    val clips = MotionClips.reconcileParameters(next.rigEdits.motionClips, parameters)
                    if (clips != next.rigEdits.motionClips) next = next.copy(rigEdits = next.rigEdits.copy(motionClips = clips))
                }
                if (next.projectOpenGeneration != current.projectOpenGeneration) {
                    paint.clearOnProjectSwitch()
                }
                if (next.activeWorkspace.id != current.activeWorkspace.id || next.projectOpenGeneration != current.projectOpenGeneration)
                    next = next.copy(simulationPreviewId = null)
                // Pruning walks the entire rig and every canvas session. Pointer hover, camera
                // and dock updates must never pay that cost; only a new model can invalidate ids.
                if (next.previewModel !== current.previewModel ||
                    next.projectOpenGeneration != current.projectOpenGeneration ||
                    next.scene.references.map { it.id } != current.scene.references.map { it.id }
                ) next = pruneCanvasSessions(next)
                trackProjectChanges(current, next)
            }
            val after = _state.value
            if (before.projectOpenGeneration == after.projectOpenGeneration && before.saveIdentity != after.saveIdentity) {
                // A slider drag moves the authored pose on every pointer sample, and recovery encodes the whole
                // document for each notice; it hears of the drag once, on release.
                if (parameterScrub != null) scrubDurableChange = true else durableChange = after
            }
            pruneParameterSnapshotPreview(after)
            if (before.activeWorkspace.id != after.activeWorkspace.id ||
                before.projectOpenGeneration != after.projectOpenGeneration) {
                simulation.resetLiveSession()
                motionEditor.playing = false
                stopProcessMotion()
                latestLiveParameters = emptyMap()
                pausedPhysics = emptyMap()
                setLivePose(emptyMap())
                setMotionFramePose(emptyMap())
                resetPreviewPhysics()
                pointerActive = false
                processPointerActive = false
            } else if (before.previewModel !== after.previewModel ||
                (after.activeWorkspace.pose?.authoringPose == true &&
                    (before.parameterValues != after.parameterValues || before.activeWorkspace.pose?.authoringPose != true))) {
                setLivePose(emptyMap())
                pausedPhysics = emptyMap()
                latestLiveParameters = emptyMap()
                if (before.previewModel !== after.previewModel) {
                    simulation.resetLiveSession()
                }
            }
            // With no preview on screen no frame will replace the last one the sliders show.
            if (before.previewLive && !after.previewLive) setLivePose(emptyMap())
            livePoseChannel.syncParameters(after.previewModel?.rig?.puppet?.parameters.orEmpty())
            livePoseChannel.syncAuthored(after.parameterValues)
            _uiState.value = _state.value
            if (before.parameterValues != after.parameterValues) {
                io.github.psd2live.render.SkiaGpu.requestAllRedraws()
            }
            resumeSave = (before.workspaceEditBusy || before.editorDraftBusy) &&
                !_state.value.workspaceEditBusy && !_state.value.editorDraftBusy
        }
        durableChange?.let { (workspaceBackend as? DesktopWorkspace)?.projectPresentationChanged(it) }
        // Every editor completion owns this transition, including simulation, undo and source commands.
        // Defer until its commit/cleanup has left the runtime and projection locks.
        if (resumeSave) scope.launch { yield(); runQueuedProjectSave() }
    }

    internal fun replaceState(next: PSD2LiveState) {
        synchronized(stateLock) {
            if (next.projectOpenGeneration != _state.value.projectOpenGeneration) {
                paint.clearOnProjectSwitch()
                simulation.resetLiveSession()
            }
            val logged = trackProjectChanges(_state.value, next).withStateChangeLog(_state.value)
            _state.value = logged
            pruneParameterSnapshotPreview(logged)
            livePoseChannel.syncParameters(logged.previewModel?.rig?.puppet?.parameters.orEmpty())
            livePoseChannel.syncAuthored(logged.parameterValues)
            _uiState.value = logged
            io.github.psd2live.render.SkiaGpu.requestAllRedraws()
        }
    }

    /** [this] with the log lines its change from [before] implies; see [stateChangeLogEntries]. */
    internal fun PSD2LiveState.withStateChangeLog(before: PSD2LiveState): PSD2LiveState {
        val entries = stateChangeLogEntries(before, this)
        return if (entries.isEmpty()) this else copy(logEntries = logEntries.withChangeLog(entries)).also { it.inheritSaveIdentity(this) }
    }

    internal fun updateCanvasPresentation(
        workspaceId: String,
        canvasId: String,
        mode: CanvasMode? = null,
        transform: (PSD2LiveState) -> PSD2LiveState,
    ) = updateCanvasPresentationImpl(workspaceId, canvasId, mode, transform)

    // Canvas IDs may repeat across workspaces. Transient editing state belongs to both.
    // Guarded by itself: the UI thread and workspace commands both reach it. Two unsynchronized lookups
    // could each create an editor for one canvas and orphan one.
    internal val canvasEditors = mutableMapOf<Pair<String, String>, CanvasEditor>()
    internal var editorGeneration = -1L
    internal fun editorsSnapshot(): List<CanvasEditor> = synchronized(canvasEditors) { canvasEditors.values.toList() }
    internal fun canvasEditorFor(canvasId: String): CanvasEditor {
        val current = uiState.value
        return synchronized(canvasEditors) {
            if (editorGeneration != current.projectOpenGeneration) {
                canvasEditors.clear()
                editorGeneration = current.projectOpenGeneration
            }
            canvasEditors.getOrPut(current.activeWorkspace.id to canvasId) {
                CanvasEditor(this, current.activeWorkspace.id, canvasId)
            }
        }
    }
    internal val canvasEditor: CanvasEditor get() = canvasEditorFor(uiState.value.activeCanvas.id)

    /** Paint confirm for whichever canvas still has the dialog open, not only the focused one. */
    // ---- Paint, overflow detection, depth split & mesh component split ([PaintController]) ----

    internal fun resetCanvasPaintSessions() = paint.resetCanvasPaintSessions()
    suspend fun applyCommittedPaint(updatedPreview: RigPreviewModel, summary: String) = paint.applyCommittedPaint(updatedPreview, summary)
    internal fun capturePaintExpectation() = paint.capturePaintExpectation()
    internal fun beginPaintSession(layerId: String) = paint.beginPaintSession(layerId)
    internal fun savePaintSession( session: io.github.psd2live.ui.PaintSession, rebuildMesh: Boolean, preserveSourceRaster: Boolean, summary: String, onCommitted: () -> Unit,) = savePaintSessionImpl(session, rebuildMesh, preserveSourceRaster, summary, onCommitted)
    internal fun detectPaintOverflowAsync(layerId: String) = paint.detectOverflowAsync(layerId)
    internal fun clearPaintOverflow() = paint.clearPaintOverflow()
    internal fun expandRebuildOverflowMesh(layerId: String? = _state.value.paintOverflow?.layerId) = paint.expandRebuildOverflowMesh(layerId)
    internal fun offerImportMeshSplit(layerIds: List<String>) = paint.offerImportMeshSplit(layerIds)
    internal fun offerMeshSplitAfterMeshSettings(layerId: String) = paint.offerMeshSplitAfterMeshSettings(layerId)
    internal fun requestMeshSplitScan() = paint.requestMeshSplitScan()
    internal fun applyMeshSplitBatch(decisions: List<LayerSplitDecision>) = paint.applyMeshSplitBatch(decisions)
    internal fun dismissMeshSplitBatch() = paint.dismissMeshSplitBatch()
    internal fun dismissMeshSplit() = paint.dismissMeshSplit()

    /** Whether a model is currently loaded in the editor workspace. */
    internal val hasOpenModel: Boolean get() = _state.value.previewModel != null

    /** The active application-level destination (Projects / Updates / Help / Settings), or null when in a workspace or workflow page. */
    internal val activeAppSection: StartSection? get() = if (activePage == AppPage.START) startSection else null

    /** Currently open temporary workflow pages (such as PSD Guide or Texture Enhance), separate from app-level destinations. */
    internal val openWorkflowPages: List<AppPage> get() = openPages.filter { it != AppPage.START }

    internal fun showStartPage(section: StartSection? = null) = showStartPageImpl(section)
    fun leaveStartPage() = leaveStartPageImpl()
    internal fun showPage(page: AppPage, module: String? = null) = showPageImpl(page, module)
    internal fun checkForUpdates(openAbout: Boolean = false) = checkForUpdatesImpl(openAbout)
    internal fun setHelpTab(tab: HelpTab) = setHelpTabImpl(tab)
    internal fun showHelpPage(id: String) = showHelpPageImpl(id)
    internal fun setSettingsTopic(topic: SettingsTopic) = setSettingsTopicImpl(topic)
    internal fun toggleStartSection(section: StartSection) = toggleStartSectionImpl(section)
    internal fun closePage(page: AppPage) = closePageImpl(page)
    internal fun showWorkspace() = showWorkspaceImpl()
    internal fun clearPageModuleRequest() = clearPageModuleRequestImpl()
    internal fun pageArrangement(page: AppPage): PageArrangement =
        pageArrangements.getOrPut(page) { AppSettings.pageArrangement(page) }

    internal fun setPageArrangement(page: AppPage, arrangement: PageArrangement) = setPageArrangementImpl(page, arrangement)
    internal fun setPageModuleVisible(page: AppPage, module: String, visible: Boolean) = setPageModuleVisibleImpl(page, module, visible)
    internal fun resetPageArrangement(page: AppPage) = resetPageArrangementImpl(page)
    internal fun setStartChoices(choices: StartPresetChoices) = setStartChoicesImpl(choices)
    internal fun requestMeshSplit(layerId: String) = paint.requestMeshSplit(layerId)

    internal data class DepthSplitOffer(
        val preview: RigPreviewModel,
        val sourceId: String,
        val workspaceId: String,
        val canvasId: String,
        val initialMiddleId: String?,
        val expected: io.github.psd2live.project.WorkspaceProjectSnapshot,
    )

    internal val pendingDepthSplit: DepthSplitOffer? get() = paint.pendingDepthSplit
    internal fun depthSplitMiddleIds(drawableId: String): List<String> = paint.depthSplitMiddleIds(drawableId)
    internal fun requestDepthSplit(drawableId: String) = paint.requestDepthSplit(drawableId)
    internal fun dismissDepthSplit() = paint.dismissDepthSplit()

    internal data class MeshFillStrokeOffer(
        val workspaceId: String,
        val editor: CanvasEditor,
        val session: PaintSession,
        val sampledColor: Int?,
    ) {
        val layerName get() = session.layerName
    }

    internal val pendingMeshFillStroke: MeshFillStrokeOffer? get() = paint.pendingMeshFillStroke
    internal fun requestPaintFillStroke(editor: CanvasEditor) = paint.requestPaintFillStroke(editor)
    internal fun dismissMeshFillStroke() = paint.dismissMeshFillStroke()
    internal fun applyPaintFillStroke(options: io.github.psd2live.core.MeshFillStrokeOptions) = applyPaintFillStrokeImpl(options)
    internal val objectClipboard: List<String> get() = clipboard.objectClipboard

    internal enum class ObjectDialog { FIND_REPLACE, CONVERT_IDS }

    internal fun submitShadowEdit(summary: String, operation: io.github.psd2live.application.WorkspaceDocumentOperation) = submitShadowEditImpl(summary, operation)
    internal val modifiers by lazy {
        ModifierController({ _state.value }, { workspaceBackend }, ::currentWorkspaceState,
            ::selectedObjectTargets, scope, ::saveDocumentEdits, ::setErrorMessage)
    }
    internal val modifierAddition get() = modifiers.modifierAddition
    internal val legacyConversionPreview get() = modifiers.legacyConversionPreview
    internal fun requestLegacyConversion(mode: String = "stack") = modifiers.requestLegacyConversion(mode)
    internal fun commitLegacyConversion(mode: String, acceptDifferences: Boolean) = modifiers.commitLegacyConversion(mode, acceptDifferences)
    internal fun dismissLegacyConversionPreview() = modifiers.dismissLegacyConversionPreview()
    internal fun dismissLegacyConversionPreviewIfStale(projectId: String?, generation: Long, historyHead: String?) =
        modifiers.dismissLegacyConversionPreviewIfStale(projectId, generation, historyHead)
    internal fun openModifierAddition(group: Boolean = false) = modifiers.openModifierAddition(group)
    internal fun dismissModifierAddition() = modifiers.dismissModifierAddition()
    internal fun previewModifierAddition(type: String?, group: String?, configuration: kotlinx.serialization.json.JsonObject? = null, preset: String? = null) =
        modifiers.previewModifierAddition(type, group, configuration, preset)
    internal fun switchModifierPreset(group: String, richness: String = "standard", skeleton: Boolean = false) =
        modifiers.switchModifierPreset(group, richness, skeleton)
    internal fun confirmModifierAddition() = modifiers.confirmModifierAddition()
    internal fun modifierEditOrigin(): ModifierEditOrigin? = modifiers.modifierEditOrigin()
    internal fun modifierEditState(origin: ModifierEditOrigin? = null): String? = modifiers.modifierEditState(origin)
    internal fun openTurnStylePreview() : io.github.psd2live.application.WorkspaceTurnStylePreview? = openTurnStylePreviewImpl()
    internal val geometryEditStage: String get() = canvasEditor.geometryEditStage
    internal fun changeGeometryEditStage(stage: String) = canvasEditor.changeGeometryEditStage(stage)
    internal fun addManualAdjustmentStage( index: Int? = null, onCreated: (String) -> Unit = {}, onComplete: (String?) -> Unit = {},) = addManualAdjustmentStageImpl(index, onCreated)
    internal fun freezeEvaluatedIr(onComplete: (String?) -> Unit = {}) = freezeEvaluatedIrImpl(onComplete)
    internal fun extractModifierOverrides(instanceId: String, onComplete: (String?) -> Unit = {}) = extractModifierOverridesImpl(instanceId, onComplete)
    internal fun pruneOrphanedModifierOverrides(instanceId: String, onComplete: (String?) -> Unit = {}) = pruneOrphanedModifierOverridesImpl(instanceId, onComplete)
    internal fun applyModifierPrefix(instanceId: String, onComplete: (String?) -> Unit = {}) = applyModifierPrefixImpl(instanceId, onComplete)
    internal fun applyModifierFix( fix: io.github.psd2live.core.modifier.ModifierFixAction, stack: io.github.psd2live.core.modifier.RigModifierStack? = null, onComplete: (String?) -> Unit = {},) = applyModifierFixImpl(fix, stack, onComplete)
    internal fun reportModifierError(message: String) = reportModifierErrorImpl(message)
    internal fun editModifier(operation: String, request: kotlinx.serialization.json.JsonObject, expectedState: String? = modifierEditState(),
                              onComplete: (String?) -> Unit = {}) = modifiers.editModifier(operation, request, expectedState, onComplete)
    internal fun editModifiers(operations: List<io.github.psd2live.application.WorkspaceDocumentOperation>, expectedState: String? = modifierEditState(),
                               onComplete: (String?) -> Unit = {}) = modifiers.editModifiers(operations, expectedState, onComplete)
    internal fun upgradeModifier(instanceId: String, targetVersion: String? = null, onComplete: (String?) -> Unit = {}) =
        modifiers.upgradeModifier(instanceId, targetVersion, onComplete)
    internal fun upgradeAllModifiers(onComplete: (String?) -> Unit = {}) =
        modifiers.upgradeAllModifiers(onComplete)

    internal fun locateModifierContent(kind: String, id: String) = locateModifierContentImpl(kind, id)
    internal val objectDialog: ObjectDialog? get() = clipboard.objectDialog
    internal fun openObjectDialog(dialog: ObjectDialog) = clipboard.openObjectDialog(dialog)
    internal fun dismissObjectDialog() = clipboard.dismissObjectDialog()
    internal fun selectedObjectTargets(): List<String> = clipboard.selectedObjectTargets()
    internal fun hasObjectClipboard(): Boolean = clipboard.hasObjectClipboard()
    internal fun copyObjects(targets: List<String> = selectedObjectTargets()): Boolean = clipboard.copyObjects(targets)
    internal fun cutObjects(targets: List<String> = selectedObjectTargets()): Boolean = clipboard.cutObjects(targets)
    internal fun pasteObjects(parent: String? = null): Boolean = clipboard.pasteObjects(parent)
    internal fun copyAssets(ids: List<String>): Boolean = clipboard.copyAssets(ids)
    internal fun cutAssets(ids: List<String>): Boolean = clipboard.cutAssets(ids)
    internal fun pasteAssets(targetFolderId: String?): Boolean = clipboard.pasteAssets(targetFolderId)
    internal fun meshDuplicationTargets(source: String): List<String> = clipboard.meshDuplicationTargets(source)
    internal fun duplicateMesh(source: String, targets: List<String> = meshDuplicationTargets(source)) = clipboard.duplicateMesh(source, targets)
    internal fun findObjects(request: kotlinx.serialization.json.JsonObject): Result<List<io.github.psd2live.application.WorkspaceObjectEdits.Match>> = clipboard.findObjects(request)
    internal fun replaceObjects(request: kotlinx.serialization.json.JsonObject, count: Int) = clipboard.replaceObjects(request, count)
    internal fun convertObjectIds(renames: Map<String, String>) = clipboard.convertObjectIds(renames)

    internal fun canUpdateGeneration(state: PSD2LiveState) : Boolean = canUpdateGenerationImpl(state)
    internal fun updateGeneration() = updateGenerationImpl()
    internal fun previewGenerationUpdate() = previewGenerationUpdateImpl()
    internal fun confirmDepthSplit(middleId: String) = paint.confirmDepthSplit(middleId)
    internal fun confirmMeshSplit(names: List<String>, sides: List<Side>) = paint.confirmMeshSplit(names, sides)

    fun requestCanvasPathTool() = requestCanvasPathToolImpl()
    internal fun editorForFocusedCanvas() : CanvasEditor = editorForFocusedCanvasImpl()
    /** Opaque document generation/version, captured when a gesture or dialog begins. */
    internal fun currentWorkspaceState(): String? = workspaceBackend?.stateToken()

    fun saveAuthoringEdits(expectedState: String, edits: kotlinx.serialization.json.JsonArray, onComplete: (String?) -> Unit) = saveAuthoringEditsImpl(expectedState, edits, onComplete)
    internal fun saveDocumentEdits(expectedState: String, summary: String, edits: List<io.github.psd2live.application.WorkspaceDocumentOperation>, onComplete: (String?) -> Unit) = saveDocumentEditsImpl(expectedState, summary, edits, onComplete)
    internal val canvasGestures by lazy {
        CanvasGestureController({ _state.value }, { updateState(it) }, ::currentWorkspaceState, ::saveDocumentEdits)
    }
    internal fun applyWarpControlField(token: String, operation: String, request: kotlinx.serialization.json.JsonObject) = canvasGestures.applyWarpControlField(token, operation, request)
    internal fun endWarpControlField(token: String) = canvasGestures.endWarpControlField(token)

    fun applyRigStaticLive( token: String, kind: String, id: String, vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>,) = applyRigStaticLiveImpl(token, kind, id, *fields)
    fun applyRigStaticNow(kind: String, id: String, vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>) =
        sceneHierarchy.applyRigStaticNow(kind, id, *fields)

    fun applyRigStructureLive(token: String, action: String, kind: String, id: String, fields: kotlinx.serialization.json.JsonObject) =
        sceneHierarchy.applyRigStructureLive(token, action, kind, id, fields)

    fun applyRigStructure( action: String, kind: String, id: String, fields: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),) = applyRigStructureImpl(action, kind, id, fields)
    fun deleteDeformers(idsInnermostFirst: List<String>, deleteSubtree: Boolean = false) =
        sceneHierarchy.deleteDeformers(idsInnermostFirst, deleteSubtree)

    fun deletePart(partId: String, deleteSubtree: Boolean) = sceneHierarchy.deletePart(partId, deleteSubtree)
    fun deformerHasChildren(deformerId: String): Boolean = sceneHierarchy.deformerHasChildren(deformerId)
    fun deleteSelectedObjects(): Boolean = sceneHierarchy.deleteSelectedObjects()
    fun deleteLayers(layerIds: Collection<String>) = sceneHierarchy.deleteLayers(layerIds)

    fun applyClipMask(targetDrawableIds: List<String>, maskDrawableId: String, replace: Boolean = false, invert: Boolean? = null) =
        sceneHierarchy.applyClipMask(targetDrawableIds, maskDrawableId, replace, invert)

    fun removeClipMask(targetDrawableId: String, maskDrawableId: String) =
        sceneHierarchy.removeClipMask(targetDrawableId, maskDrawableId)

    fun clearClipMasks(targetDrawableIds: List<String>) = sceneHierarchy.clearClipMasks(targetDrawableIds)
    fun setInvertMask(targetDrawableIds: List<String>, invert: Boolean) = sceneHierarchy.setInvertMask(targetDrawableIds, invert)
    fun selectDrawables(drawableIds: List<String>) = sceneHierarchy.selectDrawables(drawableIds)

    fun saveParameterDefinition( action: String, id: String, name: String, min: Float, default: Float, max: Float, parameterKind: io.github.psd2live.document.ParameterKind = io.github.psd2live.document.ParameterKind.NORMAL, /** Whether the value wraps from its maximum back to its minimum (Cubism's parameter repeat). */ repeat: Boolean = false, keyEdits: List<kotlinx.serialization.json.JsonObject> = emptyList(), expectedState: String? = null, parentGroupId: String? = null, onComplete: (String?) -> Unit,) = saveParameterDefinitionImpl(action, id, name, min, default, max, parameterKind, repeat, keyEdits, expectedState, parentGroupId, onComplete)
    fun createParameterGroup(name: String, parentGroupId: String? = null) = createParameterGroupImpl(name, parentGroupId)
    fun renameParameterGroup(groupId: String, name: String) = renameParameterGroupImpl(groupId, name)
    fun deleteParameterGroup(groupId: String) = deleteParameterGroupImpl(groupId)
    fun setParameterGroupLabelColor(groupId: String, color: io.github.psd2live.rig.model.ParameterLabelColor) = setParameterGroupLabelColorImpl(groupId, color)
    fun moveParameterPanelNode( kind: String, id: String, parentGroupId: String?, beforeId: String?, beforeKind: String?,) = moveParameterPanelNodeImpl(kind, id, parentGroupId, beforeId, beforeKind)
    fun setParameterLink(horizontalId: String, partnerId: String, linked: Boolean) = setParameterLinkImpl(horizontalId, partnerId, linked)
	internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
	internal val pipeline = PSD2LivePipeline()
	internal val preferences by lazy { AppPreferences.userNodeForPackage(PSD2LiveViewModel::class.java) }
	internal var workspaceBackend: WorkspaceBackend? = null
    internal val projectLifecycle by lazy {
        ProjectLifecycleController({ _state.value }, { updateState(it) },
            { workspaceBackend?.hasUnsavedChanges() == true }, ::flushEditorFields, ::saveProjectNow, scope)
    }
    var confirmUnsavedChanges: (() -> Int)?
        get() = projectLifecycle.confirmUnsavedChanges
        set(value) { projectLifecycle.confirmUnsavedChanges = value }
    fun withSavedChanges(action: () -> Unit) = projectLifecycle.withSavedChanges(action)
    internal val queuedProjectSave: Boolean? get() = projectLifecycle.queuedProjectSave
    fun requestProjectSave(saveAs: Boolean = false) = projectLifecycle.requestProjectSave(saveAs)
    internal fun runQueuedProjectSave() = projectLifecycle.runQueuedProjectSave()
    fun clearProjectSaveError() = projectLifecycle.clearProjectSaveError()
    fun cancelProjectLocation() = projectLifecycle.cancelProjectLocation()
    fun saveProjectTo(path: Path) = projectLifecycle.saveProjectTo(path)

    internal suspend fun saveProjectNow(path: Path? = null) : String = saveProjectNowImpl(path)
    internal suspend fun openProjectNow(path: Path, discardUnsaved: Boolean = false) = openProjectNowImpl(path, discardUnsaved)
    internal var openingProjectJob: Job? = null
    internal suspend fun awaitOpeningProject() { openingProjectJob?.join() }
    internal var recomputePreviewJob: Job? = null
    internal var historyCompactionJob: Job? = null
    internal var historySizeRefreshJob: Job? = null

    /** Pluggable bridge for detecting and converting legacy v1/v2 `.psd2live` projects to v3. */
    var legacyMigrationBridge: LegacyProjectMigrationBridge = DefaultLegacyProjectMigrationBridge

    /** Pluggable bridge for non-blocking history compaction actions (repack/prune/squash/shallow save). */
    var historyCompactionBridge: HistoryCompactionActionBridge = DefaultHistoryCompactionActionBridge

    fun openProject(path: Path) = openProjectImpl(path)
    fun dismissProjectConflict() = dismissProjectConflictImpl()
    fun focusConflictingInstance() = focusConflictingInstanceImpl()
    fun openConflictingProjectAsCopy() = openConflictingProjectAsCopyImpl()
    fun focusRunningInstance(instance: io.github.psd2live.application.RunningInstanceInfo) = focusRunningInstanceImpl(instance)
    fun launchNewWindow() = launchNewWindowImpl()
    fun dismissLegacyMigrationPrompt() = dismissLegacyMigrationPromptImpl()
    fun keepUntrustedPluginsMaterialized() = keepUntrustedPluginsMaterializedImpl()
    fun trustPendingEmbeddedPlugins() = trustPendingEmbeddedPluginsImpl()
    fun convertAndOpenLegacyProject(keepBackup: Boolean) = convertAndOpenLegacyProjectImpl(keepBackup)
    fun executeLegacyMigration( path: io.github.psd2live.migration.ProjectMigrationPath, keepBackup: Boolean,) = executeLegacyMigrationImpl(path, keepBackup)
    fun dismissHistoryCompactionBanner() = dismissHistoryCompactionBannerImpl()
    fun triggerHistoryCompaction(action: HistoryCompactionAction, shallowTargetPath: Path? = null) = triggerHistoryCompactionImpl(action, shallowTargetPath)
    fun refreshProjectStorageLedger() = refreshProjectStorageLedgerImpl()
    internal val historyInspectLock = java.util.concurrent.locks.ReentrantLock()

    internal fun applySourceImport(expected: PSD2LiveState, document: io.github.psd2live.project.WorkspaceDocument, preview: RigPreviewModel, path: Path?, projectId: String) = applySourceImportImpl(expected, document, preview, path, projectId)
    internal val pendingProjectSaves = java.util.concurrent.atomic.AtomicInteger()
    internal fun projectSaveStarted() { pendingProjectSaves.incrementAndGet(); updateState { it.copy(projectSaving = true, projectSaveError = null) } }
    internal fun markProjectAuxiliaryChanged() { updateState { it.copy(projectDirty = true, projectEditVersion = it.projectEditVersion + 1, projectAuxiliaryVersion = it.projectAuxiliaryVersion + 1) } }
    /**
     * Open field sessions, so a slider drag or a half-typed value commits once rather than per sample or
     * per keystroke. See [EditorFieldSessions].
     */
    internal val editorSessions = EditorFieldSessions { commitEditorChange() }
    internal var editorDraftCount = 0
    /** Settings switches made while a field session is open; the draft replays them through the settings intent. */
    internal val editorSettingsIntents = mutableListOf<kotlinx.serialization.json.JsonObject>()
    internal var editorDraftHasDocumentEdits = false
    /** Settings the open session's draft gave up to another author's commit; they keep that value when it commits. */
    internal val editorYieldedSettings = mutableSetOf<String>()
    /** Settings that commits changed while the open session held settings switches to replay. */
    internal val editorTouchedSettings = mutableSetOf<String>()
    /** The last commit shown, by project load: the runtime document the editor's untouched fields mirror. */
    internal var shownDocument: Pair<Long, io.github.psd2live.project.WorkspaceDocument>? = null
    internal class EditorSessionHold(val intents: List<kotlinx.serialization.json.JsonObject>, val yielded: Set<String>,
                                    val effects: List<Pair<kotlinx.serialization.json.JsonObject, suspend () -> Unit>>, val documentEdits: Boolean)
    internal data class TakenDraft(val current: PSD2LiveState, val draft: io.github.psd2live.application.WorkspaceEditorDraft,
                                  val expected: io.github.psd2live.project.WorkspaceProjectSnapshot,
                                  val intents: List<kotlinx.serialization.json.JsonObject>, val effects: List<suspend () -> Unit>,
                                  val settingsOnly: Boolean)
    /** What each switch of the session does to the preview once it commits, by the changes it made. */
    internal val editorSettingsEffects = mutableListOf<Pair<kotlinx.serialization.json.JsonObject, suspend () -> Unit>>()

    fun beginEditorGesture() = beginEditorSession(SLIDER_SESSION)
    fun endEditorGesture() = editorSessions.end(SLIDER_SESSION)

	internal val poseQueue = WorkspacePoseQueue()

	@Volatile internal var parameterScrub: ParameterScrub? = null
	/** A durable change [updateState] held back while the scrub ran; see [flushScrubDurableChange]. Under [stateLock]. */
	internal var scrubDurableChange = false
	internal val parameterScrubValues = mutableStateMapOf<ParameterId, Float>()
	internal var _parameterScrubActive by mutableStateOf(false)
	val parameterScrubActive: Boolean get() = _parameterScrubActive || motionEditor.scrubbing

	fun parameterScrubValueOf(id: ParameterId): Float? = parameterScrubValues[id]

    fun beginParameterScrub() = beginParameterScrubImpl()
    fun endParameterScrub() = endParameterScrubImpl()
    fun endIkTargetScrub(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) = endIkTargetScrubImpl(id, target)
    fun cancelParameterScrub() = cancelParameterScrubImpl()
    internal fun editIkTarget(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) = editIkTargetImpl(id, target)
    internal fun editBoneIk(id: String, settings: io.github.psd2live.document.SkeletonIkSettings) = editBoneIkImpl(id, settings)
    internal fun poseGestureTarget(id: String, x: Float, y: Float, ik: Boolean) = poseGestureTargetImpl(id, x, y, ik)
    /** Brackets one text/number field's editing session; [token] has to match the paired `end`. */
    fun beginEditorField(token: String) = beginEditorSession(token)

    internal fun editorChangedInternal(summary: String? = null) = editorChanged(summary)
    internal fun schedulePreviewRebuildInternal() = schedulePreviewRebuild()

    fun endEditorField(token: String) = endEditorFieldImpl(token)
    fun flushEditorFields() = flushEditorFieldsImpl()
    fun editHistoryAnnotation(id: String, title: String, note: String, hidden: Boolean) {
        editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.PutAnnotation(id, HistoryAnnotation(title, note, hidden)))
    }
    fun undoHistory() = stepHistory { history ->
        history.nodes.firstOrNull { it.id == history.headNodeId }?.parentId
    }
    fun redoHistory() = redoHistoryImpl()
    fun setHistoryView(zoom: Float, x: Float, y: Float, search: String, showHidden: Boolean) = setHistoryViewImpl(zoom, x, y, search, showHidden)
    fun setHistoryCompressed(compressed: Boolean) = setHistoryCompressedImpl(compressed)
    fun setHierarchyView(width: Float = _state.value.hierarchyWidth, collapsed: Boolean = _state.value.hierarchyCollapsed, search: String = _state.value.hierarchySearch) = setHierarchyViewImpl(width, collapsed, search)
    fun setHierarchySearch(search: String) = setHierarchySearchImpl(search)
    fun setDrawOrderRulerWidth(width: Float, min: Float = 14f, max: Float = 100f) = setDrawOrderRulerWidthImpl(width, min, max)
    fun setInspectorCollapsed(collapsed: Boolean) = setInspectorCollapsedImpl(collapsed)
    fun requestSelectDockModule(moduleId: String) = requestSelectDockModuleImpl(moduleId)
    fun clearDockModuleRequest() = clearDockModuleRequestImpl()
    /**
     * Cameras a canvas holds locally and has not written yet (a wheel zoom waiting for the wheel to settle,
     * a pan still in flight), by [pendingCameraKey]. A mode or workspace switch folds them into the same
     * update, so the view neither jumps back nor loses the zoom when the viewport goes away first.
     */
    internal val pendingCanvasCameras = java.util.concurrent.ConcurrentHashMap<String, TabCamera>()

    internal fun notePendingCanvasCamera(generation: Long, workspaceId: String, canvasId: String, camera: TabCamera) = notePendingCanvasCameraImpl(generation, workspaceId, canvasId, camera)
    internal fun PSD2LiveState.withPendingCameras(workspaceId: String, cameras: Map<String, TabCamera>): PSD2LiveState =
        if (cameras.isEmpty()) this else updateWorkspace(workspaceId) { workspace ->
            workspace.copy(canvases = workspace.canvases.map { canvas ->
                val camera = cameras[canvas.id]
                if (camera == null) canvas else canvas.updateSession { it.copy(camera = camera) }
            })
        }

    fun setCanvasView( zoom: Float, x: Float, y: Float, canvasId: String = _state.value.activeCanvas.id, mode: CanvasMode? = null,) = setCanvasViewImpl(zoom, x, y, canvasId, mode)
	/** Unsaved edits the last run left behind when it was killed; the window asks once whether to restore them. */
	internal val recoveryOffer = kotlinx.coroutines.flow.MutableStateFlow<SessionRecovery.Session?>(null)

    internal fun restoreRecoveredSession(session: SessionRecovery.Session) = restoreRecoveredSessionImpl(session)
    internal fun discardRecoveredSession() = discardRecoveredSessionImpl()
    internal fun projectSaveFeedback(state: PSD2LiveState) = projectSaveFeedback(state,
        workspaceBackend?.stateToken(), workspaceBackend?.hasUnsavedChanges() == true, editorSessions.anyOpen)

    internal var persistenceObservation: Job? = null
    internal var embeddedPluginTrustObservation: Job? = null
    internal var externalOnlyPluginObservation: Job? = null
    internal var trustingEmbeddedPluginsJob: Job? = null
    internal var instanceRegistry: io.github.psd2live.application.AppInstanceRegistry? = null
    internal var instanceRegistryObservation: Job? = null
    internal var instanceProjectSyncObservation: Job? = null

    internal fun attachInstanceRegistry(registry: io.github.psd2live.application.AppInstanceRegistry) = attachInstanceRegistryImpl(registry)
    internal data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
    fun retryRecoveryPersistence() { workspaceBackend?.retryPersistence() }

    fun attachWorkspace(workspace: WorkspaceBackend) = attachWorkspaceImpl(workspace)
	var lastExportDirectory: String?
		get() = runCatching { preferences.get(PREF_LAST_EXPORT_DIR, null) }.getOrNull()?.takeIf(String::isNotBlank)
		internal set(value) {
			runBestEffort("PSD2LiveViewModel.saveLastExportDirectory") {
				if (value.isNullOrBlank()) preferences.remove(PREF_LAST_EXPORT_DIR)
				else preferences.put(PREF_LAST_EXPORT_DIR, value.trim())
			}
		}

	internal val _state = MutableStateFlow(PSD2LiveState(statusText = tr("status.ready")))
	val state: StateFlow<PSD2LiveState> = _state.asStateFlow()
	internal val _uiState = mutableStateOf(_state.value)
	/** Same document [state] publishes, readable as Compose snapshot state so one frame cannot mix two copies. */
	val uiState: State<PSD2LiveState> get() = _uiState
	internal val _sdkFrame = MutableStateFlow<PreviewFrame?>(null)
    internal val renderCoordinator = WorkspaceRenderCoordinator()
    internal var sdkSourceModel: RigPreviewModel? = null
    internal var sdkDisplayModel: RigPreviewModel? = null
    internal val _layoutAnimationPreview = MutableStateFlow<LayoutAnimationPresentation?>(null)
    internal val layoutAnimationPreview = _layoutAnimationPreview.asStateFlow()
    fun canvasRenderKey(canvasId: String, mode: CanvasMode = state.value.activeWorkspace.canvases
        .firstOrNull { it.id == canvasId }?.mode ?: CanvasMode.EDIT): String =
        "${state.value.projectOpenGeneration}/${state.value.activeWorkspace.id}/$canvasId/${mode.name}"
    fun sdkFrameFor(renderKey: String): StateFlow<PreviewFrame?> =
        renderCoordinator.frameFor(renderKey)
    internal fun retainCanvasFrame(renderKey: String): StateFlow<PreviewFrame?> {
        return renderCoordinator.retain(renderKey)
    }
    internal fun releaseRetainedCanvasFrame(renderKey: String) {
        if (renderCoordinator.releaseRetained(renderKey)) releaseCanvasFrame(renderKey)
    }
    fun releaseCanvasFrame(renderKey: String) = releaseCanvasFrameImpl(renderKey)
	internal var previewRebuildJob: Job? = null
	/** Changed under [stateLock] when a rebuild is scheduled or an editor draft takes over the preview. */
	internal var previewRebuildToken = 0L
	internal val previewMeshSettingsOverrides = mutableMapOf<String, MeshSettings>()
	internal var previewMeshSettingsBaseline: RigPreviewModel? = null
	internal var motionJob: Job? = null
	internal var processActiveMotion: String? by mutableStateOf(null)
	@Volatile internal var processFrameValues: Map<ParameterId, Float> = emptyMap()
	@Volatile internal var processPlaybackActive = false
	@Volatile internal var processPointerActive = false
	/** Shared by the animation panel and the animation editor. Initialized before [startMotionLoop]. */
	internal val motionEditor = MotionEditorState()
	internal var activeWorkJob: Job? = null

	internal val canvasPointers = mutableMapOf<String, Pair<Float, Float>>()
	internal var pointerOwner: String? = null
	internal var pointerActive = false
	internal var pointerX = 0f
	internal var pointerY = 0f
	internal var lastTick = System.nanoTime()
	internal var lastSdkParameterPublishNanos = 0L
	internal var lastSdkParameterCanvasId: String? = null
    internal fun acceptSdkFrame(frame: PreviewFrame, nowNanos: Long = System.nanoTime()) = acceptSdkFrameImpl(frame, nowNanos)
	internal var cachedCoveredAuthoredRef: Map<ParameterId, Float>? = null
	internal var cachedCoveredKeyArray: Array<ParameterId>? = null
	internal var cachedCoveredResult: Boolean = false

    fun setPreviewPhysicsEnabled(enabled: Boolean) = setPreviewPhysicsEnabledImpl(enabled)
	/** Whether Interactive Preview sandbox mode is active on preview canvases. */
	var previewInteractiveEnabled by mutableStateOf(false)
		internal set

	/** Active interaction tool while Interactive Preview mode is enabled. */
	var previewInteractiveTool by mutableStateOf(io.github.psd2live.core.PreviewInteractiveTool.SMART)

	/** Grab brush radius in canvas pixels (`0f` = single nearest vertex by default). */
	var previewInteractiveGrabRadius by mutableStateOf(0f)

	/** Injects physical shake inertia when panning the preview canvas with the middle mouse button. */
	var previewInteractiveShakeInertia by mutableStateOf(true)

	/** Draws live runtime capsule & ArtMesh colliders on the Interactive Preview canvas. */
	var previewInteractiveShowColliders by mutableStateOf(false)

	/** Draws hovered touch-policy mesh highlight & zero-readback occupied rects on the Interactive Preview canvas. */
	var previewInteractiveShowBounds by mutableStateOf(false)

	/** Latest live interactive snapshot (hovered hit area, touch policy, grab tension, graph inputs, state machines). */
	var interactiveSnapshot by mutableStateOf<io.github.psd2live.core.PreviewInteractiveSnapshot?>(null)
		internal set

	internal var lastInteractiveHudNanos: Long = 0L

    fun setPreviewInteractive(enabled: Boolean) = setPreviewInteractiveImpl(enabled)
    fun sendInteractiveCommand(command: io.github.psd2live.core.PreviewInteractiveCommand, viewId: String = "") = sendInteractiveCommandImpl(command, viewId)
	internal val _previewBackend = MutableStateFlow(PreviewBackend.P2LRT)
	/** The runtime that draws the preview canvases: p2lrt by default, or Cubism comparison when selected and installed. */
	val previewBackend: StateFlow<PreviewBackend> = _previewBackend.asStateFlow()
	/** Whether the active preview backend applies per-drawable visibility hiding directly inside the native GPU rig. */
	val previewSupportsDrawableHiding: Boolean get() = sdkSession.supportsDrawableHiding
	/** Whether the active preview backend applies per-drawable draw-order overrides directly inside the native GPU rig. */
	val previewSupportsDrawOrderOverride: Boolean get() = sdkSession.supportsDrawableOrderOverride

	internal val sdkSession: PreviewSessions = run {
        io.github.psd2live.ui.RenderPreviewBridge.install()
        PreviewSessions(
        onFrame = { frame -> acceptSdkFrame(frame) },
		onStatus = { status ->
			if (status != "ready") { _sdkFrame.value = null; renderCoordinator.clearFrames() }
			updateState { it.copy(sdkStatus = status) }
			if (status == "ready") logPreviewRenderPath()
		},
		onBackend = { backend -> previewBackendChanged(backend) },
	) }
	internal var loggedPreviewPath: String? = null

    fun selectPreviewBackend(backend: PreviewBackend) = selectPreviewBackendImpl(backend)
    fun installCubismSdk(source: Path, activatePreview: Boolean = true) : Result<io.github.psd2live.core.CubismSdkInstaller.Status> = installCubismSdkImpl(source, activatePreview)
    fun installFfmpeg(source: Path) : Result<io.github.psd2live.core.FfmpegInstaller.Status> = installFfmpegImpl(source)
    fun startFfmpegDownload() = startFfmpegDownloadImpl()
    fun cancelFfmpegDownload() = cancelFfmpegDownloadImpl()
    fun removeFfmpeg() : io.github.psd2live.core.FfmpegInstaller.Status = removeFfmpegImpl()
    fun setInputPath(path: String) = setInputPathImpl(path)
    internal suspend fun openExternalFile(path: String) = openExternalFileImpl(path)
    fun openRecentFile(path: String) = openRecentFileImpl(path)
    fun forgetRecentFile(path: String) = forgetRecentFileImpl(path)
    fun clearRecentFiles() = clearRecentFilesImpl()
    fun setOutputPath(path: String) = setOutputPathImpl(path)
    fun setGlobalMeshSettings(settings: MeshSettings) = setGlobalMeshSettingsImpl(settings)
    fun setMeshUnits(units: io.github.psd2live.document.MeshUnits) = setMeshUnitsImpl(units)
    fun setMeshTrace(trace: io.github.psd2live.document.MeshTrace) = setMeshTraceImpl(trace)
    fun setMeshAlphaCoverage(enabled: Boolean) = setMeshAlphaCoverageImpl(enabled)
    fun setPartMeshSettings(layerId: String, settings: MeshSettings) = setPartMeshSettingsImpl(layerId, settings)
    fun resetPartMeshSettings(layerId: String) = resetPartMeshSettingsImpl(layerId)
    fun previewPartMeshSettings(layerId: String, settings: MeshSettings) = previewPartMeshSettingsImpl(layerId, settings)
    fun cancelPartMeshSettingsPreview(layerId: String) = cancelPartMeshSettingsPreviewImpl(layerId)
    fun confirmPartMeshSettingsPreview(layerId: String, settings: MeshSettings) = confirmPartMeshSettingsPreviewImpl(layerId, settings)
    fun setHeadStrength(strength: Float) = editPresetSettings(buildJsonObject { put("headStrength", strength.coerceIn(0f, 4f)) })

    fun setBodyStrength(strength: Float) = editPresetSettings(buildJsonObject { put("bodyStrength", strength.coerceIn(0f, 4f)) })

    fun setRigTuning(id: String, value: Float) = setRigTuningImpl(id, value)
    fun resetRigTuning(ids: List<String>) = resetRigTuningImpl(ids)
    fun setRigModule(id: String, on: Boolean) = setRigModuleImpl(id, on)
    fun setRigModuleValue(id: String, knob: String, value: Float) = setRigModuleValueImpl(id, knob, value)
    fun applyTurnStyle(index: Int) = applyTurnStyleImpl(index)
    /** Builds [area] with the base [id], at the values it had if it already did. */
    fun setRigBase(area: String, id: String) = editRig { putJsonObject("bases") { putJsonObject(area) { put("base", id) } } }

    fun setRigBaseValue(area: String, knob: String, value: Float) = setRigBaseValueImpl(area, knob, value)
    fun setRigModules(on: Set<String>) = setRigModulesImpl(on)
    fun moveFeatureHandle(feature: String, handle: String, move: Pair<Float, Float>?) = moveFeatureHandleImpl(feature, handle, move)
    fun resetFeatureMoves(features: Collection<String>) = resetFeatureMovesImpl(features)
    /** A project saved before rig modules builds with the newest bases and every module from now on. */
    fun upgradeRig() = editRig {}

    fun resetRig() = resetRigImpl()
    fun setRigModulesExpanded(expanded: Boolean) = updateState { it.copy(rigModulesExpanded = expanded) }

    fun toggleRigArea(area: String) = toggleRigAreaImpl(area)
    fun setTexturePadding(padding: Int) = setTexturePaddingImpl(padding)
    fun setAlphaThreshold(threshold: Int) = setAlphaThresholdImpl(threshold)
    fun setMouthOutlineEnabled(enabled: Boolean) = editPresetSettings(buildJsonObject { put("mouthOutlineEnabled", enabled) })

    fun setMouthShapeCurve(shape: String, curve: io.github.psd2live.document.MouthCurve) = setMouthShapeCurveImpl(shape, curve)
    fun setMouthThickness(thickness: Float) = editPresetSettings(buildJsonObject { put("mouthThickness", thickness.coerceIn(0.5f, 8f)) })
    fun setSeeThroughBrows(enabled: Boolean) = editPresetSettings(buildJsonObject { put("seeThroughBrows", enabled) })
    fun setSeeThroughEyes(enabled: Boolean) = editPresetSettings(buildJsonObject { put("seeThroughEyes", enabled) })
    fun setSeeThroughOpacity(opacity: Float) = setSeeThroughOpacityImpl(opacity)
    fun setMouthColor(color: Int?) = setMouthColorImpl(color)
    fun setMeshOnly(enabled: Boolean) = setMeshOnlyImpl(enabled)
    fun setFeatureDisplacementEnabled(enabled: Boolean) = editPresetSettings(buildJsonObject { put("featureDisplacementEnabled", enabled) })

    fun setMotionBasic(enabled: Boolean) = setMotionBasicImpl(enabled)
    fun setMotionIdle(enabled: Boolean) = editPresetSettings(buildJsonObject { put("motionIdle", enabled) })

    fun setMotionBlink(enabled: Boolean) = editPresetSettings(buildJsonObject { put("motionBlink", enabled) })

    fun setMotionNod(enabled: Boolean) = setMotionNodImpl(enabled)
    fun setMotionShake(enabled: Boolean) = setMotionShakeImpl(enabled)
    fun setMotionSkeleton(enabled: Boolean) = setMotionSkeletonImpl(enabled)
    fun setGeneratePhysics(enabled: Boolean) = setGeneratePhysicsImpl(enabled)
	fun setPhysicsFrontHair(enabled: Boolean) = setPresetPhysics(PhysicsGenerator.FRONT_HAIR_ID, enabled)
	fun setPhysicsBackHair(enabled: Boolean) = setPresetPhysics(PhysicsGenerator.BACK_HAIR_ID, enabled)
	fun setPhysicsEyeJelly(enabled: Boolean) = setPresetPhysics(PhysicsGenerator.EYE_JELLY_ID, enabled)

	internal var physicsCatalogCache: Pair<List<Any?>, List<PhysicsGroup>>? = null

    fun physicsGroups(state: PSD2LiveState = _state.value) : List<PhysicsGroup> = physicsGroupsImpl(state)
    fun putPhysicsGroup(edit: RigPhysicsEdit) = putPhysicsGroupImpl(edit)
    fun setPhysicsGroupEnabled(id: String, enabled: Boolean) = setPhysicsGroupEnabledImpl(id, enabled)
    fun removePhysicsGroup(id: String) = removePhysicsGroupImpl(id)
    fun createPhysicsGroup(from: RigPhysicsEdit? = null, onCreated: (String) -> Unit = {}) = createPhysicsGroupImpl(from, onCreated)
	/** Moves [id] [by] places in the evaluation order. */
	fun movePhysicsGroup(id: String, by: Int) = submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Move(id, by))

	/** The project's one frame rate, [RigEditOverlay.UNLIMITED_FPS] for the display's: preview, parameters and physics. */
	fun setProjectFps(fps: Int) = submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Fps(fps))

    fun fitPhysicsScales(id: String, peaks: Map<Int, Float>) = fitPhysicsScalesImpl(id, peaks)
    fun applyPhysicsPreset(id: String, preset: io.github.psd2live.core.PhysicsPresets.Preset) = applyPhysicsPresetImpl(id, preset)
    fun importPhysics(path: String, onCreated: (String) -> Unit = {}) = importPhysicsImpl(path, onCreated)
	val motionClips: List<MotionClip> get() = MotionCatalog.entries(_state.value.rigEdits)

    fun editingMotionClip(state: PSD2LiveState = _state.value) : MotionClip? = editingMotionClipImpl(state)
	@Volatile internal var presetClipCache: PresetClip? = null

    fun setMotionPresetValue(name: String, knobId: String, value: Float) = setMotionPresetValueImpl(name, knobId, value)
	fun resetMotionPreset(name: String) = editMotionPreset(name, "reset")
    fun deleteMotionPreset(name: String) = deleteMotionPresetImpl(name)
	fun restoreMotionPreset(name: String) = editMotionPreset(name, "restore")
    fun setMotionPresetEnabled(name: String, enabled: Boolean) = setMotionPresetEnabledImpl(name, enabled)
    fun toggleMotionPlayback(clipId: String) = toggleMotionPlaybackImpl(clipId)
	internal fun motionParameterRanges(): Map<String, ClosedFloatingPointRange<Float>> =
		_state.value.previewModel?.rig?.puppet?.parameters?.associate { it.id.raw to it.min..it.max }.orEmpty()

    fun createMotionClip(fromBuiltin: String? = null) : String = createMotionClipImpl(fromBuiltin)
    fun duplicateMotionClip(id: String) = duplicateMotionClipImpl(id)
    fun renameMotionClip(id: String, name: String) = renameMotionClipImpl(id, name)
    fun deleteMotionClip(id: String) = deleteMotionClipImpl(id)
    fun updateMotionClipProperties(id: String, transform: (MotionClip) -> MotionClip) = updateMotionClipPropertiesImpl(id, transform)
	internal sealed interface AnimationAuthoringModal {
		data object ControllerRecorder : AnimationAuthoringModal
		data class ApplyTemplate(val template: io.github.psd2live.core.MotionTemplate, val fileName: String) : AnimationAuthoringModal
		data class BakePhysics(val source: MotionClip) : AnimationAuthoringModal
		data object BakeLipSync : AnimationAuthoringModal
	}

	internal var animationAuthoringModal by mutableStateOf<AnimationAuthoringModal?>(null)

    internal fun closeAnimationAuthoringModal() = closeAnimationAuthoringModalImpl()
	internal fun openControllerRecorderDialog() = motionController.openControllerRecorderDialog()
	internal fun canBakePhysics(clip: MotionClip): Boolean = motionController.canBakePhysics(clip)
	internal fun openBakePhysicsDialog(clip: MotionClip) = motionController.openBakePhysicsDialog(clip)
	internal fun openBakeLipSyncDialog() = motionController.openBakeLipSyncDialog()
	internal fun nextGeneratedMotionId(): String = motionController.nextGeneratedMotionId()
	internal fun uniqueGeneratedMotionName(preferred: String): String = motionController.uniqueGeneratedMotionName(preferred)
	internal fun previewControllerPose(controller: io.github.psd2live.core.ParameterController, x: Float, y: Float) =
		motionController.previewControllerPose(controller, x, y)
	internal fun commitGeneratedMotionClip(clip: MotionClip, onComplete: (String?) -> Unit = {}) =
		motionController.commitGeneratedMotionClip(clip, onComplete)
	internal fun saveClipAsTemplate(clip: MotionClip) = motionController.saveClipAsTemplate(clip)
	internal fun openApplyTemplateDialog() = motionController.openApplyTemplateDialog()
    internal fun applyMotionTemplate( template: io.github.psd2live.core.MotionTemplate, clipName: String, mappings: Map<String, String>, onResult: (String?) -> Unit,) = applyMotionTemplateImpl(template, clipName, mappings, onResult)
	internal fun cancelMotionBake() = motionController.cancelMotionBake()
	internal fun bakePhysicsToMotion(source: MotionClip, fps: Int, tailSeconds: Float, onResult: (String?) -> Unit) =
		motionController.bakePhysicsToMotion(source, fps, tailSeconds, onResult)
	internal fun bakeLipSyncToMotion(wavPath: java.nio.file.Path, parameterId: String, fps: Int, gain: Float, onResult: (String?) -> Unit) =
		motionController.bakeLipSyncToMotion(wavPath, parameterId, fps, gain, onResult)
	fun openMotionInEditor(id: String, focus: Boolean = true) = motionController.openMotionInEditor(id, focus)
	fun focusMotionCurve(parameterId: String?) = motionController.focusMotionCurve(parameterId)
	fun closeMotionEditorClip() = motionController.closeMotionEditorClip()
	fun toggleMotionAutoKey() = motionController.toggleMotionAutoKey()
	fun setMotionAutoKey(enabled: Boolean) = motionController.setMotionAutoKey(enabled)
	fun addMotionCurve(parameterId: String) = motionController.addMotionCurve(parameterId)
	fun addMotionCurves(parameterIds: List<String>) = motionController.addMotionCurves(parameterIds)
	fun removeMotionCurve(parameterId: String) = motionController.removeMotionCurve(parameterId)
	fun setMotionKey(parameterId: String, time: Float, value: Float? = null) = motionController.setMotionKey(parameterId, time, value)
	fun keyCurrentPose() = motionController.keyCurrentPose()
	fun insertSavedSkeletonPose(name: String) = motionController.insertSavedSkeletonPose(name)
	fun deleteSelectedMotionKeys() = motionController.deleteSelectedMotionKeys()
	internal fun stageMotionKeyField(transform: (String, MotionKey) -> MotionKey) = motionController.stageMotionKeyField(transform)
	internal fun commitMotionKeyField() = motionController.commitMotionKeyField()
	fun updateSelectedMotionKeys(transform: (String, MotionKey) -> MotionKey) = motionController.updateSelectedMotionKeys(transform)
	fun copySelectedMotionKeys() = motionController.copySelectedMotionKeys()
	fun pasteMotionKeys() = motionController.pasteMotionKeys()
	fun beginMotionKeyDrag() = motionController.beginMotionKeyDrag()
	fun dragMotionKeys(dt: Float, dv: Float = 0f, normalized: Boolean = false) = motionController.dragMotionKeys(dt, dv, normalized)
	internal fun dragMotionHandle(ref: MotionKeyRef, outgoing: Boolean, handle: MotionHandle) =
		motionController.dragMotionHandle(ref, outgoing, handle)
	fun endMotionKeyDrag() = motionController.endMotionKeyDrag()
	internal fun cancelMotionKeyDrag() = motionController.cancelMotionKeyDrag()
	fun beginMotionPlayheadScrub() = motionController.beginMotionPlayheadScrub()
	fun scrubMotionPlayhead(time: Float) = motionController.scrubMotionPlayhead(time)
	fun endMotionPlayheadScrub() = motionController.endMotionPlayheadScrub()
	fun setMotionPlayhead(time: Float) = motionController.setMotionPlayhead(time)
	internal fun applyPlaybackFrame(frame: kotlinx.serialization.json.JsonObject, commandsSeen: Long? = null) =
		motionController.applyPlaybackFrame(frame, commandsSeen)
	internal fun applyPlaybackFrameData(frame: io.github.psd2live.application.PlaybackFrameData, commandsSeen: Long? = null) =
		motionController.applyPlaybackFrameData(frame, commandsSeen)
	fun togglePreviewPlayback() = motionController.togglePreviewPlayback()
	fun setMotionEditorPlaying(playing: Boolean) = motionController.setMotionEditorPlaying(playing)
	fun stopMotionEditorPlayback() = motionController.stopMotionEditorPlayback()
	fun openMotionAids(state: PSD2LiveState = _state.value): io.github.psd2live.project.MotionTimelineAids =
		motionController.openMotionAids(state)
	fun toggleMotionBookmark(parameterId: String) = motionController.toggleMotionBookmark(parameterId)
	fun toggleMotionShy(parameterId: String) = motionController.toggleMotionShy(parameterId)
	fun toggleMotionFreeze(parameterId: String) = motionController.toggleMotionFreeze(parameterId)
	fun addMotionMarker(time: Float = motionEditor.livePlayhead) = motionController.addMotionMarker(time)
	fun updateMotionMarker(marker: io.github.psd2live.project.TimelineMarker) = motionController.updateMotionMarker(marker)
	fun deleteMotionMarker(id: String) = motionController.deleteMotionMarker(id)
	fun jumpToMotionMarker(forward: Boolean) = motionController.jumpToMotionMarker(forward)
	fun closeMotionLoop() = motionController.closeMotionLoop()
	// endregion

    fun setSkeleton(spec: io.github.psd2live.document.SkeletonSpec, expectedState: String? = currentWorkspaceState(), onComplete: (String?) -> Unit = {}) = setSkeletonImpl(spec, expectedState, onComplete)
    fun deleteSkeleton(expectedState: String? = currentWorkspaceState(), onComplete: (String?) -> Unit = {}) = deleteSkeletonImpl(expectedState, onComplete)
	fun setSkeletonPoseMetadata(spec: io.github.psd2live.document.SkeletonSpec) = setSkeleton(spec)

	fun setExportCan3(enabled: Boolean) = updateExportSetting { it.copy(exportCan3 = enabled) }
	fun setExportJson(enabled: Boolean) = updateExportSetting { it.copy(exportJson = enabled) }
	fun setRuntimeTarget(target: io.github.psd2live.document.RuntimeTarget) = updateExportSetting(rebuild = true) { it.copy(runtimeTarget = target) }
	fun setExportHiddenParts(enabled: Boolean) = updateExportSetting { it.copy(exportHiddenParts = enabled) }
	fun setExportHiddenDrawables(enabled: Boolean) = updateExportSetting { it.copy(exportHiddenDrawables = enabled) }
	fun setExportGuideImageParts(enabled: Boolean) = updateExportSetting { it.copy(exportGuideImageParts = enabled) }
	fun setExportIncludePhysics(enabled: Boolean) = updateExportSetting { it.copy(exportIncludePhysics = enabled) }
	fun setExportIncludeUserData(enabled: Boolean) = updateExportSetting { it.copy(exportIncludeUserData = enabled) }
	fun setExportIncludeDisplayInfo(enabled: Boolean) = updateExportSetting { it.copy(exportIncludeDisplayInfo = enabled) }
	fun setExportPixelsPerUnit(value: Float?) = updateExportSetting { it.copy(exportPixelsPerUnit = value?.takeIf { v -> v > 0f }) }

    fun setDynamicsSubExpanded(expanded: Boolean) = setDynamicsSubExpandedImpl(expanded)
    fun setSimulationPresetsExpanded(expanded: Boolean) = setSimulationPresetsExpandedImpl(expanded)
    fun setStrengthSubExpanded(expanded: Boolean) = setStrengthSubExpandedImpl(expanded)
    fun resetModelPresetsToDefault() = resetModelPresetsToDefaultImpl()
    fun setLanguage(language: AppLanguage) = setLanguageImpl(language)
	internal val zoomScaleSteps = listOf(1.0f, 1.15f, 1.25f, 1.35f, 1.5f, 1.75f, 2.0f, 2.25f, 2.5f)

    fun setUiScale(scale: Float) = setUiScaleImpl(scale)
    fun setFontScale(scale: Float) = setFontScaleImpl(scale)
    fun setTheme(id: String) = setThemeImpl(id)
    fun setCanvasBackground(background: CanvasBackground) = setCanvasBackgroundImpl(background)
    fun toggleDarkTheme() = toggleDarkThemeImpl()
    fun duplicateTheme(fromId: String) = duplicateThemeImpl(fromId)
    fun updateCustomTheme(theme: CustomTheme) = updateCustomThemeImpl(theme)
    fun deleteCustomTheme(id: String) = deleteCustomThemeImpl(id)
    fun importTheme(text: String) : Boolean = importThemeImpl(text)
	internal var customThemeSaveJob: Job? = null

    fun zoomIn() = zoomInImpl()
    fun zoomOut() = zoomOutImpl()
    fun resetZoom() = resetZoomImpl()
    fun resetInteractionPrefs() = resetInteractionPrefsImpl()
    fun setPromptEnabled(prompt: AppPrompt, enabled: Boolean) = setPromptEnabledImpl(prompt, enabled)
    fun restorePrompts() = restorePromptsImpl()
	fun openSettings() = showStartPage(StartSection.SETTINGS)

    internal fun openSettings(topic: SettingsTopic) = openSettingsImpl(topic)
	fun textureSnapshot(): TextureSnapshot? = atlasWorkspace.textureSnapshot()
	fun setTexturePage(page: Int) = atlasWorkspace.setTexturePage(page)
	fun setTextureHeatmap(on: Boolean) = atlasWorkspace.setTextureHeatmap(on)
	fun setTextureOutlines(on: Boolean) = atlasWorkspace.setTextureOutlines(on)
	fun setTextureShowPage(on: Boolean) = atlasWorkspace.setTextureShowPage(on)
	fun setTextureShowMeshes(on: Boolean) = atlasWorkspace.setTextureShowMeshes(on)
	fun setTextureShowPageStrip(on: Boolean) = atlasWorkspace.setTextureShowPageStrip(on)
	fun setTextureLocalAvoidance(on: Boolean) = atlasWorkspace.setTextureLocalAvoidance(on)
	fun cancelTextureOperation() = atlasWorkspace.cancelTextureOperation()
	fun takeOverExternalAtlas(snapshot: TextureSnapshot) = atlasWorkspace.takeOverExternalAtlas(snapshot)
	fun addAtlasPage(snapshot: TextureSnapshot) = atlasWorkspace.addAtlasPage(snapshot)
	fun removeAtlasPage(snapshot: TextureSnapshot) = atlasWorkspace.removeAtlasPage(snapshot)
	fun repackAtlasPage(snapshot: TextureSnapshot, pageIndex: Int) = atlasWorkspace.repackAtlasPage(snapshot, pageIndex)
	fun setTextureArrangeOptions(byMesh: Boolean, selectionOnly: Boolean) = atlasWorkspace.setTextureArrangeOptions(byMesh, selectionOnly)
	fun setTextureReplaceOptions(fit: io.github.psd2live.application.atlas.WorkspaceImageFit, rebuildMesh: Boolean) =
		atlasWorkspace.setTextureReplaceOptions(fit, rebuildMesh)
	fun clearTextureError() = atlasWorkspace.clearTextureError()
	fun draggedTextureTile(snapshot: TextureSnapshot, layerId: String, x: Float, y: Float): TileDragDraft? =
		atlasWorkspace.draggedTextureTile(snapshot, layerId, x, y)
	fun draggedTextureTiles(snapshot: TextureSnapshot, primaryLayerId: String, layerIds: Collection<String>, dx: Float, dy: Float): TileDragDraft? =
		atlasWorkspace.draggedTextureTiles(snapshot, primaryLayerId, layerIds, dx, dy)
	fun texturePlacementCollides(snapshot: TextureSnapshot, placed: Map<String, io.github.psd2live.application.atlas.WorkspaceAtlasTile>): Boolean =
		atlasWorkspace.texturePlacementCollides(snapshot, placed)
    fun placeTextureTiles( snapshot: TextureSnapshot, placed: Map<String, io.github.psd2live.application.atlas.WorkspaceAtlasTile>, refusal: String = "texture.scale.collides",) : Boolean = placeTextureTilesImpl(snapshot, placed, refusal)
	fun moveTextureTile(snapshot: TextureSnapshot, draft: TileDragDraft): Boolean = atlasWorkspace.moveTextureTile(snapshot, draft)
	fun rotateTextureTile(snapshot: TextureSnapshot, layerId: String, degrees: Float): Boolean =
		atlasWorkspace.rotateTextureTile(snapshot, layerId, degrees)
	fun turnTextureTiles(snapshot: TextureSnapshot, layerIds: List<String>, turn: (Float) -> Float): Boolean =
		atlasWorkspace.turnTextureTiles(snapshot, layerIds, turn)
	fun moveTextureTilesToPage(snapshot: TextureSnapshot, layerIds: List<String>, page: Int): Boolean =
		atlasWorkspace.moveTextureTilesToPage(snapshot, layerIds, page)
	fun previewTextureDensity(factors: Map<String, Float>) = atlasWorkspace.previewTextureDensity(factors)
	fun shownTextureDensity(snapshot: TextureSnapshot, layerId: String): Float = atlasWorkspace.shownTextureDensity(snapshot, layerId)
	fun setTextureDensity(snapshot: TextureSnapshot, layerIds: List<String>, density: Float?) =
		atlasWorkspace.setTextureDensity(snapshot, layerIds, density)
    fun scaleTextureDensity( snapshot: TextureSnapshot, layerIds: List<String>, factor: Float, origins: Map<String, Pair<Int, Int>> = emptyMap(),) = scaleTextureDensityImpl(snapshot, layerIds, factor, origins)
	internal fun discardUncommittedTextureEdits() = atlasWorkspace.discardUncommittedTextureEdits()
	fun setTextureLock(snapshot: TextureSnapshot, layerIds: List<String>, lock: Boolean) = atlasWorkspace.setTextureLock(snapshot, layerIds, lock)
	fun setLayerCanvasRect(snapshot: TextureSnapshot, layerId: String, rect: io.github.psd2live.document.LayerCanvasRect) =
		atlasWorkspace.setLayerCanvasRect(snapshot, layerId, rect)
	fun replaceLayerImage(snapshot: TextureSnapshot, layerId: String, file: java.io.File) = atlasWorkspace.replaceLayerImage(snapshot, layerId, file)
    fun setAtlasConfig( snapshot: TextureSnapshot, pageSize: Int? = null, maxPages: Int? = null, padding: Int? = null, bleedEdgeColors: Boolean? = null, rotationMode: io.github.psd2live.document.atlas.AtlasRotationMode? = null, compressUniformRegions: Boolean? = null, allowHollowNesting: Boolean? = null, shrinkTailPage: Boolean? = null,) = setAtlasConfigImpl(snapshot, pageSize, maxPages, padding, bleedEdgeColors, rotationMode, compressUniformRegions, allowHollowNesting, shrinkTailPage)
    fun arrangeAtlas( snapshot: TextureSnapshot, selection: List<String> = emptyList(), onlySelection: Boolean = _state.value.textureWorkspace.arrangeSelectionOnly,) = arrangeAtlasImpl(snapshot, selection, onlySelection)
	fun setAtlasAuto(snapshot: TextureSnapshot, auto: Boolean) = atlasWorkspace.setAtlasAuto(snapshot, auto)
	fun resetAtlasConfig(snapshot: TextureSnapshot) = atlasWorkspace.resetAtlasConfig(snapshot)
	internal suspend fun awaitTextureEdits() = atlasWorkspace.awaitTextureEdits()
	internal suspend fun commitTextureEditNow(state: String, edit: io.github.psd2live.application.atlas.WorkspaceTextureEdit):
		io.github.psd2live.application.atlas.WorkspaceTextureResult = atlasWorkspace.commitTextureEditNow(state, edit)
    fun saveAtlasPage(snapshot: TextureSnapshot, page: Int, file: java.io.File) = saveAtlasPageImpl(snapshot, page, file)
	fun beginKeyCapture(action: ShortcutAction, index: Int) = keymapWorkspaces.beginKeyCapture(action, index)
	fun cancelKeyCapture() = keymapWorkspaces.cancelKeyCapture()
	fun captureKeyEvent(event: KeyEvent) = keymapWorkspaces.captureKeyEvent(event)
	fun captureBinding(binding: KeyBinding) = keymapWorkspaces.captureBinding(binding)
	fun removeKeyBinding(action: ShortcutAction, index: Int) = keymapWorkspaces.removeKeyBinding(action, index)
	fun resetKeyBinding(action: ShortcutAction) = keymapWorkspaces.resetKeyBinding(action)
	fun applyKeymapPreset(preset: KeymapPreset) = keymapWorkspaces.applyKeymapPreset(preset)
	fun resetKeymap() = keymapWorkspaces.resetKeymap()
	fun setActiveWorkspace(id: String) = keymapWorkspaces.setActiveWorkspace(id)
	fun addWorkspace(preset: WorkspacePreset = WorkspacePreset.EDIT): String = keymapWorkspaces.addWorkspace(preset)
	fun openWorkspacePreset(preset: WorkspacePreset) = keymapWorkspaces.openWorkspacePreset(preset)
	fun duplicateWorkspace(id: String = _state.value.activeWorkspace.id): String = keymapWorkspaces.duplicateWorkspace(id)
	fun closeWorkspace(id: String) = keymapWorkspaces.closeWorkspace(id)
	fun closeOtherWorkspaces(id: String) = keymapWorkspaces.closeOtherWorkspaces(id)
	fun closeWorkspacesToRight(id: String) = keymapWorkspaces.closeWorkspacesToRight(id)
	fun closeWorkspaces(ids: Collection<String>) = keymapWorkspaces.closeWorkspaces(ids)
	fun moveWorkspace(id: String, toIndex: Int) = keymapWorkspaces.moveWorkspace(id, toIndex)
	fun renameWorkspace(id: String, name: String) = keymapWorkspaces.renameWorkspace(id, name)
	fun cycleWorkspace(delta: Int) = keymapWorkspaces.cycleWorkspace(delta)
	fun activateWorkspaceByIndex(index: Int) = keymapWorkspaces.activateWorkspaceByIndex(index)
	fun focusCanvas(canvasId: String) = keymapWorkspaces.focusCanvas(canvasId)

    internal fun requestCanvasFocus(canvasId: String) = requestCanvasFocusImpl(canvasId)
    fun setCanvasMode(canvasId: String, mode: CanvasMode) = setCanvasModeImpl(canvasId, mode)
    fun addCanvas(mode: CanvasMode, focus: Boolean = true) : String = addCanvasImpl(mode, focus)
    fun closeCanvas(canvasId: String) = closeCanvasImpl(canvasId)
    fun setModuleVisible(module: String, visible: Boolean) = setModuleVisibleImpl(module, visible)
	fun showHistoryModule() = setModuleVisible("history", true)

    fun toggleSidebar(side: SidebarSide) = toggleSidebarImpl(side)
    fun setPlaceModules(modules: List<String>) = setPlaceModulesImpl(modules)
    fun setWorkspaceLayout(workspaceId: String, layoutJson: String) = setWorkspaceLayoutImpl(workspaceId, layoutJson)
    fun resetWorkspaceArrangement() = resetWorkspaceArrangementImpl()
    fun ensureEditCanvas() = ensureEditCanvasImpl()
    fun ensurePreviewCanvas(focus: Boolean = false) = ensurePreviewCanvasImpl(focus)
    fun showCanvas(mode: CanvasMode) = showCanvasImpl(mode)
    fun canvasTitle(canvas: CanvasWindowState, workspace: EditorWorkspace = _state.value.activeWorkspace) : String = canvasTitleImpl(canvas, workspace)
    fun setCanvasViewOptions( canvasId: String = _state.value.activeCanvas.id, options: TabViewOptions, mode: CanvasMode? = null,) = setCanvasViewOptionsImpl(canvasId, options, mode)
    fun switchHierarchyModeView(mode: EditHierarchyMode, canvasId: String = state.value.activeCanvas.id, workspaceId: String = state.value.activeWorkspace.id) = switchHierarchyModeViewImpl(mode, canvasId, workspaceId)
    fun updateEditViewOptions(canvasId: String, workspaceId: String, transform: (TabViewOptions) -> TabViewOptions) : TabViewOptions? = updateEditViewOptionsImpl(canvasId, workspaceId, transform)
    fun resetCanvasViewOptions(canvasId: String = _state.value.activeCanvas.id, mode: CanvasMode? = null) = resetCanvasViewOptionsImpl(canvasId, mode)
    fun addLog( message: String, level: LogLevel = LogLevel.INFO, source: LogSource = LogSource.SYSTEM, tag: String = "", imageBytes: ByteArray? = null, imageLabel: String? = null, detail: String? = null,) = addLogImpl(message, level, source, tag, imageBytes, imageLabel, detail)
	/** Logs every MCP tool call with the renders it returned, and clients connecting and leaving. */
	val agentCallObserver = object : io.github.psd2live.agent.AgentCallObserver {
		override fun onCall(record: io.github.psd2live.agent.AgentCallRecord) = addLog(agentCallLogEntries(record))
		override fun onSessionEvent(event: io.github.psd2live.agent.AgentSessionEvent) =
			addLog(agentSessionLogEntries(event))
	}

    fun watchAgentMcp(status: kotlinx.coroutines.flow.StateFlow<io.github.psd2live.agent.AgentMcpStatus>) = watchAgentMcpImpl(status)
    fun addLog(entries: List<AppLogEntry>) = addLogImpl(entries)
    fun clearLogs() = clearLogsImpl()
	internal fun PSD2LiveState.withLog(
		message: String,
		level: LogLevel = LogLevel.INFO,
		tag: String = "System",
	): PSD2LiveState {
		val entry = AppLogEntry(source = LogSource.SYSTEM, level = level, tag = tag, message = message)
		return copy(logEntries = logEntries.appendingLog(listOf(entry)))
	}

	internal fun PSD2LiveState.withLogs(
		messages: List<String>,
		level: LogLevel = LogLevel.INFO,
		tag: String = "System",
	): PSD2LiveState {
		val entries = messages.map { AppLogEntry(source = LogSource.SYSTEM, level = level, tag = tag, message = it) }
		return copy(logEntries = logEntries.appendingLog(entries))
	}

    fun setLogPanelExpanded(expanded: Boolean) = setLogPanelExpandedImpl(expanded)
    fun setLogPanelHeight(height: Float) = setLogPanelHeightImpl(height)
    fun openLightbox(imageBytes: ByteArray, title: String? = null) = openLightboxImpl(imageBytes, title)
    fun closeLightbox() = closeLightboxImpl()
    fun updateHistorySnapshot(snapshot: WorkspaceHistorySnapshot) = updateHistorySnapshotImpl(snapshot)
    fun selectHistoryNode(nodeId: String?) = selectHistoryNodeImpl(nodeId)
	fun checkoutHistoryNode(nodeId: String) = checkoutHistorySelection { nodeId }

    fun setAnimationEnabled(enabled: Boolean) = setAnimationEnabledImpl(enabled)
    fun setParameterSearchQuery(query: String) = setParameterSearchQueryImpl(query)
	internal fun noteSelectionAnchor(layerId: String?) = sceneHierarchy.noteSelectionAnchor(layerId)
	fun selectLayer(layerId: String?, additive: Boolean = false, subtractive: Boolean = false) =
		sceneHierarchy.selectLayer(layerId, additive, subtractive)
	fun selectLayers(layerIds: Collection<String>, additive: Boolean = false) = sceneHierarchy.selectLayers(layerIds, additive)
	fun deselectLayers(layerIds: Collection<String>) = sceneHierarchy.deselectLayers(layerIds)
	fun beginClipMaskPick(sourceDrawableId: String) = sceneHierarchy.beginClipMaskPick(sourceDrawableId)
	internal fun tryApplyClipMaskPick(layerId: String): Boolean = sceneHierarchy.tryApplyClipMaskPick(layerId)
	fun selectLayerRange(orderedLayerIds: List<String>, clickedId: String) = sceneHierarchy.selectLayerRange(orderedLayerIds, clickedId)
	fun toggleLayerSelection(layerId: String) = sceneHierarchy.toggleLayerSelection(layerId)
	fun selectDeformer(deformerId: String?) = sceneHierarchy.selectDeformer(deformerId)
	fun setAutoDetectMeshSplitsOnImport(enabled: Boolean) = setPromptEnabled(AppPrompt.MESH_SPLITS_ON_IMPORT, enabled)
	fun setHoveredItem(layerId: String?, deformerId: String?) = sceneHierarchy.setHoveredItem(layerId, deformerId)
	fun setDeformerVisibility(deformerId: String, visible: Boolean) = sceneHierarchy.setDeformerVisibility(deformerId, visible)
	fun setDeformersVisibility(visibility: Map<String, Boolean>) = sceneHierarchy.setDeformersVisibility(visibility)
	fun toggleLayerVisibility(layerId: String) = sceneHierarchy.toggleLayerVisibility(layerId)
	fun setLayerVisibility(layerId: String, visible: Boolean) = sceneHierarchy.setLayerVisibility(layerId, visible)
	fun setLayersVisibility(visibility: Map<String, Boolean>) = sceneHierarchy.setLayersVisibility(visibility)
	fun setAllLayersVisibility(visible: Boolean) = sceneHierarchy.setAllLayersVisibility(visible)
	fun invertLayerVisibility() = sceneHierarchy.invertLayerVisibility()
	fun isolateLayer(layerId: String) = sceneHierarchy.isolateLayer(layerId)
	fun deleteLayer(layerId: String) = sceneHierarchy.deleteLayer(layerId)

	/** A hierarchy drag commits one structure journal edit; old v1 parentOverrides are never rewritten. */
    internal data class SkeletonReparent(val child: String, val parent: String?, val state: String)
    internal val pendingSkeletonReparent: SkeletonReparent? get() = sceneHierarchy.pendingSkeletonReparent
    internal fun resolveSkeletonReparent(apply: Boolean) = sceneHierarchy.resolveSkeletonReparent(apply)
    fun reparentItem(childId: String, newParentId: String?) = sceneHierarchy.reparentItem(childId, newParentId)

	/** Where system files dragged over the window would land: the panels under the pointer register their zones. */
	val fileDrops = FileDropRouter(fallback = { carried ->
		carried.opens?.let { FileDropIntent.Open(it, tr("drop.intent.open", openedName(it))) }
	}, hint = ::fileDropHint)

    fun dropFiles(files: List<java.io.File>, x: Float?, y: Float?) = dropFilesImpl(files, x, y)
    fun importLayersFromFiles(files: List<java.io.File>, insertion: io.github.psd2live.application.ImageLayerInsertion, asReference: Boolean = false) = importLayersFromFilesImpl(files, insertion, asReference)
	/** A material carried by the pointer from the materials panel, at [position] in root coordinates. */
	data class MaterialDrag(val id: String, val label: String, val position: androidx.compose.ui.geometry.Offset)

    internal val materials by lazy {
        MaterialController({ _state.value }, { workspaceBackend }, { editorSessions.anyOpen },
            { finished, action -> runWorkspaceCommand(onFinished = finished, action = action) }, ::setStatusText,
            { selectReference(it) }, ::toggleLayerVisibility, ::deleteLayer, fileDrops, ::perform)
    }
    fun startMaterialDrag(id: String, label: String, position: androidx.compose.ui.geometry.Offset) = materials.startMaterialDrag(id, label, position)
    fun moveMaterialDrag(position: androidx.compose.ui.geometry.Offset) = materials.moveMaterialDrag(position)
    fun cancelMaterialDrag() = materials.cancelMaterialDrag()
    fun endMaterialDrag() = materials.endMaterialDrag()
    val materialDrag get() = materials.materialDrag
    val materialDropTargets get() = materials.materialDropTargets
    val referenceOpacityDraft get() = materials.referenceOpacityDraft
    val materialEditor get() = materials.materialEditor

    fun selectReference(id: String?, canvasId: String = _state.value.activeCanvas.id, workspaceId: String = _state.value.activeWorkspace.id) = selectReferenceImpl(id, canvasId, workspaceId)
    internal fun assetReferenceGraph(state: PSD2LiveState = _state.value) : io.github.psd2live.application.asset.AssetReferenceGraph? = assetReferenceGraphImpl(state)
	fun setLayoutReference(materialId: String?, opacity: Float? = null, removing: String? = null, under: Boolean = false) = materials.setLayoutReference(materialId, opacity, removing, under)

	fun previewReferenceOpacity(id: String, opacity: Float) = materials.previewReferenceOpacity(id, opacity)

	fun previewReferenceOpacity(target: ReferenceTarget, opacity: Float) = materials.previewReferenceOpacity(target, opacity)

	fun commitReferenceOpacity(id: String, opacity: Float) = materials.commitReferenceOpacity(id, opacity)

	fun commitReferenceOpacity(target: ReferenceTarget, opacity: Float) = materials.commitReferenceOpacity(target, opacity)

	fun editReference(id: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = materials.editReference(id, fields)

	fun removeReference(id: String) = materials.removeReference(id)

	fun orderReference(id: String, index: Int) = materials.orderReference(id, index)

	fun setReferencePin(target: ReferenceTarget, points: List<io.github.psd2live.project.PinPoint>) = materials.setReferencePin(target, points)

	fun toggleReferencePoint(target: ReferenceTarget, point: io.github.psd2live.project.PinPoint) = materials.toggleReferencePoint(target, point)

	fun setReferenceMode(target: ReferenceTarget, mode: ReferenceMode) = materials.setReferenceMode(target, mode)

	fun setReferenceVisible(target: ReferenceTarget, visible: Boolean) = materials.setReferenceVisible(target, visible)

	fun removeReference(target: ReferenceTarget) = materials.removeReference(target)

	fun placeReference(id: String, rect: io.github.psd2live.document.LayerCanvasRect, rotation: Float) = materials.placeReference(id, rect, rotation)

	fun importMaterials(files: List<java.nio.file.Path>, folderId: String?, asReference: Boolean = false, under: Boolean = false) = materials.importMaterials(files, folderId, asReference, under)

    fun addReferenceImage() = addReferenceImageImpl()
	fun createMaterialFolder(name: String, parentId: String?) = materials.createMaterialFolder(name, parentId)

	fun moveMaterials(ids: Collection<String>, folderId: String?) = materials.moveMaterials(ids, folderId)

	fun renameMaterial(id: String, name: String) = materials.renameMaterial(id, name)

	fun deleteMaterials(ids: Collection<String>, cascade: Boolean = false) = materials.deleteMaterials(ids, cascade)

	fun tagMaterials(ids: Collection<String>, set: Set<String>) = materials.tagMaterials(ids, set)

	fun vectorizeHd(layerId: String, restore: Boolean) = materials.vectorizeHd(layerId, restore)
    fun showSvgOrder(layerId: String? = null, materialId: String? = null) = updateState {
        it.copy(svgOrderRequest = if (layerId == null && materialId == null) null else SvgOrderRequest(layerId, materialId))
    }
    fun previewHd(id: String) { showHdComparison(null); materials.previewHd(id) }
    fun restoreHdLayers(ids: Collection<String>) = materials.restoreHdLayers(ids)
    fun measureHdLayers(ids: Collection<String>, applyRecommended: Boolean = false) = materials.measureHdLayers(ids, applyRecommended)
	fun showHdComparison(id: String?) = updateState { it.copy(hdComparisonLayerId = id) }
	fun adoptHd(id: String) { showHdComparison(null); materials.adoptHd(id) }

    internal suspend fun compareHd(id: String, scale: Int, origin: Pair<Int, Int>?, pose: Map<ParameterId, Float>) = compareHdImpl(id, scale, origin, pose)
	fun setMaterialResolution(id: String, width: Int, height: Int) = materials.setMaterialResolution(id, width, height)

	fun setMaterialDensity(id: String, density: Float) = materials.setMaterialDensity(id, density)

    internal fun splitSvgMaterial( id: String?, layerId: String?, groups: List<io.github.psd2live.application.WorkspaceVectorSplit.SvgPartSummary>, density: Float, placeLayers: Boolean,) = splitSvgMaterialImpl(id, layerId, groups, density, placeLayers)
    fun requestSvgResolution(materialId: String) = requestSvgResolutionImpl(materialId)
    fun dismissSvgResolution() = dismissSvgResolutionImpl()
    fun requestSvgSplit(materialId: String, layerId: String? = null) = requestSvgSplitImpl(materialId, layerId)
    fun dismissSvgSplit() = dismissSvgSplitImpl()
	fun makeAssetUnique(layerIds: Collection<String>) = assetLibrary.makeAssetUnique(layerIds)
	fun purgeUnusedAssets() = materials.purgeUnusedAssets()
    fun openTextureEnhance( enhanceScope: io.github.psd2live.application.assetbridge.EnhanceScope = io.github.psd2live.application.assetbridge.EnhanceScope.AllBitmapLayers,) = openTextureEnhanceImpl(enhanceScope)
	fun dismissTextureEnhance() = assetLibrary.dismissTextureEnhance()
	fun applyTextureEnhance(onDone: (Result<Unit>) -> Unit = {}) = assetLibrary.applyTextureEnhance(onDone)

	fun placeMaterial(id: String, x: Float? = null, y: Float? = null, reference: Boolean? = null) = materials.placeMaterial(id, x, y, reference)

	fun markMaterialsReference(ids: Collection<String>, reference: Boolean) = materials.markMaterialsReference(ids, reference)

	fun replaceLayerWithMaterial(layerId: String, materialId: String) = materials.replaceLayerWithMaterial(layerId, materialId)

	fun openMaterialEditor(id: String) = materials.openMaterialEditor(id)

	fun closeMaterialEditor() = materials.closeMaterialEditor()

	fun showInMaterialEditor(id: String) = materials.showInMaterialEditor(id)

	fun paintMaterial(id: String, request: kotlinx.serialization.json.JsonObject) = materials.paintMaterial(id, request)

	internal fun adjustMaterial(id: String, adjustment: io.github.psd2live.application.WorkspaceMaterialPixels.Adjustment) = materials.adjustMaterial(id, adjustment)

	fun unlinkMaterials(layerIds: Collection<String>) = materials.unlinkMaterials(layerIds)

	fun adoptLayerAssets() = materials.adoptLayerAssets()

	fun generateLayout(refresh: Boolean = true) = materials.generateLayout(refresh)

	internal fun strings(values: Collection<String>) = kotlinx.serialization.json.JsonArray(values.map { kotlinx.serialization.json.JsonPrimitive(it) })

	fun createLayoutProject(width: Int, height: Int) = assetLibrary.createLayoutProject(width, height)
	fun exportMaterialFolder(folderId: String, path: java.nio.file.Path) = assetLibrary.exportMaterialFolder(folderId, path)
	fun tagLayers(layerIds: List<String>, set: Set<String>? = null, add: Set<String> = emptySet(), remove: Set<String> = emptySet()) =
		assetLibrary.tagLayers(layerIds, set, add, remove)
	fun reorderableSelection(state: PSD2LiveState = _state.value): List<String> = assetLibrary.reorderableSelection(state)
	fun referenceSelection(state: PSD2LiveState = _state.value): List<String> = assetLibrary.referenceSelection(state)
	fun markLayersReference(layerIds: Collection<String>, reference: Boolean) = assetLibrary.markLayersReference(layerIds, reference)
	fun toggleSelectedLayersReference(): Boolean = assetLibrary.toggleSelectedLayersReference()
	fun reorderSelectedLayers(to: String): Boolean = assetLibrary.reorderSelectedLayers(to)
	fun setLayerVariant(layerId: String, variant: io.github.psd2live.core.LayerVariant) = assetLibrary.setLayerVariant(layerId, variant)
	fun rebuildLayerMesh(layerId: String) = assetLibrary.rebuildLayerMesh(layerId)
    fun commitArtMeshSplit( layerId: String, curves: List<io.github.psd2live.core.SplitCutCurve>, names: List<String>, rebuildMode: io.github.psd2live.core.SplitMeshRebuildMode, onCommitted: () -> Unit = {},) = commitArtMeshSplitImpl(layerId, curves, names, rebuildMode, onCommitted)
	fun setLayerDrawOrder(targetId: String, order: Float) = sceneHierarchy.setLayerDrawOrder(targetId, order)
	fun resetLayerDrawOrder(targetId: String) = sceneHierarchy.resetLayerDrawOrder(targetId)
	fun assignMeshHitArea(meshId: String, areaId: String?) = sceneHierarchy.assignMeshHitArea(meshId, areaId)
	fun toggleMeshHitArea(meshId: String, areaId: String) = sceneHierarchy.toggleMeshHitArea(meshId, areaId)
	fun createHitArea(meshIds: List<String>) = sceneHierarchy.createHitArea(meshIds)
	fun renameHitArea(id: String, name: String) = sceneHierarchy.renameHitArea(id, name)
	fun changeHitAreaId(id: String, newId: String) = sceneHierarchy.changeHitAreaId(id, newId)
	fun deleteHitArea(id: String) = sceneHierarchy.deleteHitArea(id)
	fun presetHitAreas() = sceneHierarchy.presetHitAreas()
	fun setMeshTouchPolicy(meshId: String, policy: Int?) = sceneHierarchy.setMeshTouchPolicy(meshId, policy)
	var selectedMeshColliderId: String?
		get() = sceneHierarchy.selectedMeshColliderId
		set(value) { sceneHierarchy.selectedMeshColliderId = value }
	fun toggleMeshCollider(meshId: String, enabled: Boolean, friction: Float = 0.2f, margin: Float = 1.0f) =
		sceneHierarchy.toggleMeshCollider(meshId, enabled, friction, margin)
	fun updateMeshCollider(collider: io.github.psd2live.document.RigMeshCollider) = sceneHierarchy.updateMeshCollider(collider)
	fun removeMeshCollider(meshId: String) = sceneHierarchy.removeMeshCollider(meshId)
	fun openSimulationCollider(meshId: String) = sceneHierarchy.openSimulationCollider(meshId)
	fun toggleDynamicSurface(meshId: String, enabled: Boolean) = sceneHierarchy.toggleDynamicSurface(meshId, enabled)
	fun updateDynamicSurface(surface: io.github.psd2live.document.RigDynamicSurface) = sceneHierarchy.updateDynamicSurface(surface)
	fun openLogicGraph() = sceneHierarchy.openLogicGraph()
	fun updateLogicGraph(edit: io.github.psd2live.document.RigLogicGraphEdit?) = sceneHierarchy.updateLogicGraph(edit)
    internal fun previewHitTest( model: RigPreviewModel, geometry: io.github.psd2live.rig.model.RigDeformedGeometry, worldX: Float, worldY: Float,) : io.github.psd2live.document.RigHitArea? = previewHitTestImpl(model, geometry, worldX, worldY)
	fun setLayerClassification(layerId: String, override: LayerClassificationOverride) =
		sceneHierarchy.setLayerClassification(layerId, override)

    fun toggleParameterLock(id: ParameterId, currentValue: Float? = null) = toggleParameterLockImpl(id, currentValue)
	fun setParameterValue(id: ParameterId, value: Float) = setParameterValues(mapOf(id to value))

    fun setParameterValuesFromPanel(values: Map<ParameterId, Float>) = setParameterValuesFromPanelImpl(values)
    fun setParameterValueFromPanel(id: ParameterId, value: Float) = setParameterValuesFromPanel(mapOf(id to value))

	@Volatile internal var cachedParametersSource: List<io.github.psd2live.rig.model.Parameter>? = null
	internal var cachedParametersById: Map<ParameterId, io.github.psd2live.rig.model.Parameter> = emptyMap()

    fun setParameterValues(values: Map<ParameterId, Float>) = setParameterValuesImpl(values)
    internal fun setParameterValues(values: Map<ParameterId, Float>, autoKey: kotlinx.serialization.json.JsonObject?) = setParameterValuesImpl(values, autoKey)
    internal fun parameterScrubPose(current: PSD2LiveState, values: Map<ParameterId, Float>) : Map<ParameterId, Float> = parameterScrubPoseImpl(current, values)
	internal var parameterSnapJob: Job? = null
	internal var parameterSnapNoticeJob: Job? = null
	internal val _parameterSnapNotice = MutableStateFlow<String?>(null)
	/** Brief non-intrusive notice shown on the edit canvas when deformation snaps parameters to nearest keys. */
	val parameterSnapNotice: StateFlow<String?> = _parameterSnapNotice.asStateFlow()

	/** True while a snap-to-nearest-key animation is running. */
	val isSnappingParameters: Boolean get() = parameterSnapJob?.isActive == true

    fun snapPoseToDefaults(onReady: () -> Unit) : Boolean = snapPoseToDefaultsImpl(onReady)
    fun snapAxesToNearestKeys(axes: List<io.github.psd2live.rig.model.KeyformAxis>, onReady: () -> Unit) : Boolean = snapAxesToNearestKeysImpl(axes, onReady)
    internal fun snapAxesToNearestKeysOnModel(axes: List<io.github.psd2live.rig.model.KeyformAxis>, puppet: io.github.psd2live.rig.model.PuppetModel, onReady: () -> Unit) : Boolean = snapAxesToNearestKeysOnModelImpl(axes, puppet, onReady)
    fun unbindParameterFromSelection(id: ParameterId) = unbindParameterFromSelectionImpl(id)
    fun resetParameter(id: ParameterId) = resetParameterImpl(id)
    internal fun applyPreviewSession(expected: PSD2LiveState, pose: io.github.psd2live.application.WorkspacePose, persistedChange: Boolean, commit: PendingPoseCommit? = null) = applyPreviewSessionImpl(expected, pose, persistedChange, commit)
    fun resetAllParameters() = resetAllParametersImpl()
    fun resetPreviewParameters() = resetPreviewParametersImpl()
    internal fun previewParameterSnapshot(id: String) : ParameterSnapshotPreview? = previewParameterSnapshotImpl(id)
    internal fun clearParameterSnapshotPreview(preview: ParameterSnapshotPreview) = clearParameterSnapshotPreviewImpl(preview)
    internal fun parameterSnapshotPreviewFor(canvasId: String) : ParameterSnapshot? = parameterSnapshotPreviewForImpl(canvasId)
    fun saveParameterSnapshot(name: String = "") = saveParameterSnapshotImpl(name)
    fun overwriteParameterSnapshot(id: String) = overwriteParameterSnapshotImpl(id)
    fun applyParameterSnapshot(id: String) = applyParameterSnapshotImpl(id)
    fun renameParameterSnapshot(id: String, name: String) = renameParameterSnapshotImpl(id, name)
    fun deleteParameterSnapshot(id: String) = deleteParameterSnapshotImpl(id)
	/**
	 * Guides set while an edit, a pose commit or a gesture was still running: an auxiliary write would issue a
	 * new state and reject that edit, so the canvases show these until [commitCanvasGuides] can save them.
	 */
	internal var pendingCanvasGuides by mutableStateOf<Pair<Long, List<io.github.psd2live.project.CanvasGuide>>?>(null)
	internal var canvasGuideCommit: kotlinx.coroutines.Job? = null
	/** The guides set on the clear before last, for one step of [restoreClearedCanvasGuides]. Session only. */
	var clearedCanvasGuides by mutableStateOf<Pair<Long, List<io.github.psd2live.project.CanvasGuide>>?>(null)
		internal set

    fun canvasGuides(state: PSD2LiveState) : List<io.github.psd2live.project.CanvasGuide> = canvasGuidesImpl(state)
    fun setCanvasGuides(guides: List<io.github.psd2live.project.CanvasGuide>) = setCanvasGuidesImpl(guides)
    fun clearCanvasGuides() = clearCanvasGuidesImpl()
    fun restoreClearedCanvasGuides() = restoreClearedCanvasGuidesImpl()
    internal fun aidCanvas(state: PSD2LiveState = _state.value) : CanvasWindowState? = aidCanvasImpl(state)
    fun setOnionSkin(update: (io.github.psd2live.ui.CanvasAidOptions) -> io.github.psd2live.ui.CanvasAidOptions) = setOnionSkinImpl(update)
	/** The random pose's settings, and the pose it replaced while one is shown. Session only. */
	internal val randomPose = RandomPoseControls()

    fun applyRandomPose(canvasId: String) = applyRandomPoseImpl(canvasId)
    internal fun randomPoseRestorable(restore: RandomPoseRestore, state: PSD2LiveState = _state.value) = randomPoseRestorableImpl(restore, state)
    fun restoreRandomPose() = restoreRandomPoseImpl()
    fun unlockAllParameters() = unlockAllParametersImpl()
    fun setMouseTrackingEnabled(enabled: Boolean) = setMouseTrackingEnabledImpl(enabled)
    fun setSmoothMouseTracking(enabled: Boolean) = setSmoothMouseTrackingImpl(enabled)
    fun updatePointer(screenNormX: Float, screenNormY: Float, owner: String? = null) = updatePointerImpl(screenNormX, screenNormY, owner)
    fun clearPointer(owner: String? = null) = clearPointerImpl(owner)
    fun clearErrorMessage() = clearErrorMessageImpl()
    fun setErrorMessage(message: String?) = setErrorMessageImpl(message)
    fun setStatusText(text: String) = setStatusTextImpl(text)
    fun clearExportSuccess() = clearExportSuccessImpl()
    fun reloadPsd(path: Path) = reloadPsdImpl(path)
    internal fun rememberExternalPsd(path: String) = updateState { it.copy(externalPsdPath = path) }

    fun analyze(discardUnsaved: Boolean = false, checkImportedMeshSplits: Boolean = true) = analyzeImpl(discardUnsaved, checkImportedMeshSplits)
    internal val psdGuideDelegate = lazy { PsdGuideState(scope) }
    internal val psdGuide by psdGuideDelegate

    internal fun openPsdGuide(path: Path, outputDirectory: Path? = null) = openPsdGuideImpl(path, outputDirectory)
    internal fun discardPsdGuide() = discardPsdGuideImpl()
    internal fun skipPsdGuideOnce() = finishPsdGuideWithDefaults(disableGuide = false)

    internal fun disablePsdGuideAndImport() = finishPsdGuideWithDefaults(disableGuide = true)

    internal fun createPsdGuideProject(onCompleted: (() -> Unit)? = null) = createPsdGuideProjectImpl(onCompleted)
    fun importCmo3(path: Path, mode: io.github.psd2live.core.import.Cmo3ImportMode) = importCmo3Impl(path, mode)
    fun generateRig( targetOutputPath: String? = null, mode: io.github.psd2live.application.ModelExportMode = io.github.psd2live.application.ModelExportMode.CONFIGURED,) = generateRigImpl(targetOutputPath, mode)
    fun openExportDialog(kind: ExportDialogKind = ExportDialogKind.MOC3) = openExportDialogImpl(kind)
    fun closeExportDialog() = closeExportDialogImpl()
    fun openExportPsdDialog() = openExportPsdDialogImpl()
    fun closeExportPsdDialog() = closeExportPsdDialogImpl()
    fun openOtherExport(targetId: String) = openOtherExportImpl(targetId)
    fun closeOtherExport() = closeOtherExportImpl()
    internal fun exportClipChoices() : List<Pair<String, String>> = exportClipChoicesImpl()
	/** Settings changed in an export-as dialog, by target and key, kept while the app runs; the rest stay at their defaults. */
	internal val otherExportEdits = androidx.compose.runtime.mutableStateMapOf<Pair<String, String>, String>()

	internal fun otherExportSetting(target: io.github.psd2live.format.compile.ExportTarget, key: String): String? =
		otherExportEdits[target.id to key]

    internal fun setOtherExportSetting(target: io.github.psd2live.format.compile.ExportTarget, key: String, value: String?) = setOtherExportSettingImpl(target, key, value)
    internal fun otherExportSettings(target: io.github.psd2live.format.compile.ExportTarget) : Map<String, String> = otherExportSettingsImpl(target)
    internal fun otherExportTargets() : List<io.github.psd2live.format.compile.ExportTarget> = otherExportTargetsImpl()
    internal fun exportTargetDefaults(target: io.github.psd2live.format.compile.ExportTarget) : Map<String, String> = exportTargetDefaultsImpl(target)
    internal fun exportOtherFormat(targetId: String, settings: Map<String, String>) = exportOtherFormatImpl(targetId, settings)
    fun exportPsd(targetPath: Path, scale: Int = 1, includeGeneratedLayers: Boolean = true) = exportPsdImpl(targetPath, scale, includeGeneratedLayers)
    internal fun refreshWorkspaceRenderer(preview: RigPreviewModel) = refreshWorkspaceRendererImpl(preview)
	@Volatile internal var latestLiveParameters: Map<ParameterId, Float> = emptyMap()

	internal var compositorActiveCheck: () -> Boolean = { io.github.psd2live.render.SkiaGpu.hasActiveCompositor() }

	internal val livePoseChannel = LivePoseChannel()
	internal val liveHoverChannel = LiveHoverChannel()
	internal val compositedParameterPanels = java.util.concurrent.atomic.AtomicInteger(0)
	internal val compositedTimelinePanels = java.util.concurrent.atomic.AtomicInteger(0)

	fun liveHoveredLayerId(): String? =
		if (compositorActiveCheck()) liveHoverChannel.hoveredLayerId else _state.value.hoveredLayerId

	fun liveHoveredDeformerId(): String? =
		if (compositorActiveCheck()) liveHoverChannel.hoveredDeformerId else _state.value.hoveredDeformerId

	fun liveHoverVersion(): Long = liveHoverChannel.version

    internal fun registerCompositedParameterPanel(): () -> Unit = registerCompositedParameterPanelImpl()
    internal fun registerCompositedTimelinePanel(): () -> Unit = registerCompositedTimelinePanelImpl()
	internal val _livePoseActiveState = mutableStateOf(false)
	/** Coarse state that flips only when live playback starts or stops, never per frame. */
	val livePoseActive: androidx.compose.runtime.State<Boolean> get() = _livePoseActiveState

	internal val _livePoseDrivenIdsState = mutableStateOf<Set<ParameterId>>(emptySet())
	/** Coarse state updating only when the set of parameters driven by live playback changes keys. */
	val livePoseDrivenIds: androidx.compose.runtime.State<Set<ParameterId>> get() = _livePoseDrivenIdsState

	val livePoseVersion: Long get() = livePoseChannel.liveVersion

	val parameterScrubVersion: Long
		get() = livePoseChannel.scrubVersion + (if (motionEditor.scrubbing) livePoseChannel.liveVersion else 0L)

	internal fun hasActiveParameterScrub(): Boolean =
		(parameterScrub != null && livePoseChannel.hasScrub()) || (motionEditor.scrubbing && livePoseChannel.liveActive)

	internal fun forEachScrubValue(action: (ParameterId, Float) -> Unit) = livePoseChannel.forEachScrubValue(action)

	fun liveParameterSlotOf(id: ParameterId): Int = livePoseChannel.slotOf(id)

	fun liveParameterSlotVersion(slot: Int): Long = livePoseChannel.slotVersionAt(slot)

	fun liveParameterValueAtSlot(slot: Int, id: ParameterId, authoredFallback: Float): Float =
		livePoseChannel.readValueAtSlot(slot, id, authoredFallback)

	internal val _livePose = MutableStateFlow<Map<ParameterId, Float>>(emptyMap())
	internal val _livePoseShown = MutableStateFlow<Map<ParameterId, Float>>(emptyMap())
	/**
	 * Per-parameter mirror of [livePoseShown] for Compose. Reading [livePoseOf] only invalidates the caller when
	 * that parameter's live value changes, so the parameters list does not recompose every row on every frame.
	 */
	internal val _livePoseSnapshot: SnapshotStateMap<ParameterId, Float> = mutableStateMapOf()
	/**
	 * The pose the preview shows now, one update per rendered frame at the project rate: what the parameters
	 * list and the physics panel read, so neither runs a clock of its own. Playing, it is the whole pose; paused,
	 * only what the pointer's look and physics move, so a slider being dragged reads the document at once
	 * instead of the frame before. Readers lay it over the document's values.
	 */
	val livePose: StateFlow<Map<ParameterId, Float>> = _livePose.asStateFlow()

	/**
	 * [livePose] as the panels and the edit canvas show it: at most once per [LIVE_POSE_SHOWN_INTERVAL_NANOS], its
	 * last value always arriving, and an emptied pose at once. The preview renders at the display's rate (240 Hz
	 * and more); following it there would recompose the sliders and redraw the edit canvas on every refresh.
	 */
	val livePoseShown: StateFlow<Map<ParameterId, Float>> = _livePoseShown.asStateFlow()
	internal var livePoseShownNanos = 0L
	internal val livePoseShowScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

	/** Compose-readable shown live value for [id]; reading it only invalidates when that entry changes. */
	fun livePoseOf(id: ParameterId): Float? = _livePoseSnapshot[id]

	/** The evaluated frame's part of [livePose]: animation, the pointer's look or paused physics. */
	@Volatile internal var liveFramePose: Map<ParameterId, Float> = emptyMap()
	/**
	 * The timeline's part of [livePose]: while a motion is selected the preview poses its curves at the playhead,
	 * playing or not, so the sliders of those parameters follow the playhead like the canvases do.
	 */
	@Volatile internal var motionFramePose: Map<ParameterId, Float> = emptyMap()

	internal var lastDrivenKeyArray: Array<ParameterId>? = null

	/** When the preview's frame pump last advanced the motion clock; the fallback loop stays out while it runs. */
	internal var lastPumpTickNanos = 0L

    fun triggerMotion(name: String) = triggerMotionImpl(name)
    internal val previewFrameRecovery = PreviewFrameRecovery()
	internal var lastMergeBaseKeys: Array<ParameterId>? = null
	internal var lastMergeOverlayKeys: Array<ParameterId>? = null
	internal var lastMergeSlots: IntArray = IntArray(0)

	/**
	 * The physics outputs a paused preview shows over the edit pose. Cubism's update would also advance the
	 * paused motion, so the preview runs physics here, on the engine checked against the SDK frame by frame,
	 * and hands the outputs to the renderer with the pose.
	 */
	internal var pausedPhysics: Map<ParameterId, Float> = emptyMap()
	/** True once the paused physics has come to rest; the preview then stops asking for frames. */
	@Volatile var pausedPhysicsSettled = true
		internal set

    fun requestSdkFrame( width: Int, height: Int, scale: Float, offsetX: Float, offsetY: Float, deltaTime: Float = 1f / 60f, frameTimeNanos: Long = System.nanoTime(), viewId: String = "", gpu: io.github.psd2live.render.WindowGpu? = null,) = requestSdkFrameImpl(width, height, scale, offsetX, offsetY, deltaTime, frameTimeNanos, viewId, gpu)
	internal val isClosed = java.util.concurrent.atomic.AtomicBoolean(false)

	// After every field the motion loop reads: an earlier init would race property initializers
	// that sit lower in this class (pausedPhysics, live pose, etc.).
	init {
		val startupBackend = AppSettings.previewBackend.takeUnless {
			it == PreviewBackend.CUBISM && !io.github.psd2live.core.CubismSdkInstaller.currentStatus.installed
		} ?: PreviewBackend.P2LRT
		sdkSession.select(startupBackend)
		_previewBackend.value = sdkSession.active
		startMotionLoop()
		scope.launch {
			_state.map { it.takeIf(::showsLayoutAnimationPreview) }
				.distinctUntilChanged(::sameLayoutAnimationInputs)
				.collectLatest { source ->
					val model = source?.previewModel
					val display = if (source == null || model == null) null else try {
						runInterruptible(Dispatchers.Default) {
							WorkspaceLayoutPreview.animationModel(WorkspaceStateCodec.document(source), model)
						}
					} catch (cancelled: kotlinx.coroutines.CancellationException) {
						throw cancelled
					} catch (failure: Exception) {
						addLog(workspaceFailureMessage(failure), level = LogLevel.WARNING, tag = "Preview")
						null
					}
					synchronized(stateLock) {
						val current = _state.value
						if (sameLayoutAnimationInputs(source, current.takeIf(::showsLayoutAnimationPreview))) {
							_layoutAnimationPreview.value =
								if (source != null && display != null && display !== model) LayoutAnimationPresentation(source, display) else null
							if (current.previewLive) ensureSdkSessionLoaded()
						}
					}
				}
		}
		// What the atlas layout reports (a fit below 1, pages or locks beyond the budget) goes to the log only, once per change.
		scope.launch {
			_state.map { it.previewModel?.atlas?.notices.orEmpty() }.distinctUntilChanged().collect { notices ->
				notices.forEach { addLog(it, level = LogLevel.WARNING, tag = "Texture") }
			}
		}
	}

	/** Closes the canvas notice about stale regenerations until the checkpoints change. */
	internal fun dismissStaleRegenerations() = updateState { it.copy(staleRegenerationsDismissed = true) }

	internal suspend fun closeCubismBeforeWindowDisposal() = sdkSession.closeBeforeWindowDisposal()

	internal suspend fun replacePreviewWindow(replace: () -> Boolean) {
		closeCubismBeforeWindowDisposal()
		synchronized(stateLock) {
			if (isClosed.get() || !replace()) return
			_sdkFrame.value = null
			renderCoordinator.clearFrames()
			renderCoordinator.invalidateModel()
			sdkSourceModel = null
			sdkDisplayModel = null
			updateState { it.copy(sdkStatus = null) }
			sdkSession.reopenCubismAfterWindowReplacement()
		}
	}

	override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        psdGuide.clear()
        projectLifecycle.close()
        modifiers.close()
        materials.close()
        atlasWorkspace.clearCache()
        liveHoverChannel.clear()
        motionEditor.scrubbing = false
        motionController.clearOnClose()
        canvasGestures.clear()
        interior.close()
        structureMesh.close()
        atlasWorkspace.close()
        paint.close()
        io.github.psd2live.ui.views.MaterialThumbnails.clear()
        io.github.psd2live.ui.views.texture.AtlasPageThumbnails.clear()
		motionJob?.cancel()
		previewRebuildJob?.cancel()
		activeWorkJob?.cancel()
		historySizeRefreshJob?.cancel()
		historySizeRefreshJob = null
		scope.cancel()
		runQuietly {
			if (historyInspectLock.tryLock(5L, java.util.concurrent.TimeUnit.SECONDS)) {
				historyInspectLock.unlock()
			}
		}
		sdkSession.close()
        renderCoordinator.close()
        synchronized(canvasEditors) { canvasEditors.clear() }
	}

	internal fun setStateForTest(state: PSD2LiveState) {
		replaceState(state)
	}

	internal companion object {
		/**
		 * How often a playing preview's pose is written into the document state. The panels and canvases follow the
		 * live pose ([livePose]); each write composes every panel that takes the state, and the window then draws its
		 * whole picture again instead of the cached one, so it is rare.
		 */
		const val SDK_PARAMETER_PUBLISH_INTERVAL_NANOS = 500_000_000L
		/** How often the panels follow the live pose: about 60 Hz, which a 60 Hz display shows every frame of. */
		const val LIVE_POSE_SHOWN_INTERVAL_NANOS = 16_000_000L
		/** Without a pump frame for this long, the fallback loop runs the clock. */
		const val PUMP_IDLE_NANOS = 100_000_000L
		/** The fallback loop's step when the rate is unlimited. */
		const val UNLIMITED_TICK_NANOS = 16_000_000L
		const val PREF_LAST_EXPORT_DIR = "last_export_dir"
		/** The token every slider shares; the call sites predate the per-field tokens and stay untouched. */
		const val SLIDER_SESSION = "slider"
	}
}
