package io.github.psd2live.ui.state

import io.github.psd2live.core.finished
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.core.authoredMasksOf
import io.github.psd2live.application.SessionRecovery

import io.github.psd2live.application.PendingPoseCommit
import io.github.psd2live.application.WorkspacePoseQueue
import io.github.psd2live.application.WorkspacePoseQueue.Pending as PendingPose
import io.github.psd2live.application.WorkspaceRenderCoordinator
import io.github.psd2live.application.WorkspaceLayoutPreview
import io.github.psd2live.project.HistoryAnnotation

import io.github.psd2live.project.ParameterSnapshot

import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.WorkspaceProjectSnapshot

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.MotionCatalog
import io.github.psd2live.core.MotionClips
import io.github.psd2live.algorithms.motion.MotionHandle
import io.github.psd2live.algorithms.motion.MotionKey
import io.github.psd2live.document.settings.MotionPresetSettings
import io.github.psd2live.core.MotionPresets
import io.github.psd2live.core.MeshComponentSplit

import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigStructureEdits
import io.github.psd2live.core.PreviewFrame
import io.github.psd2live.core.PreviewSessions
import io.github.psd2live.core.PreviewBackend
import io.github.psd2live.core.PreviewRenderRequest
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.core.layerSelectionRange
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.PhysicsCatalog
import io.github.psd2live.core.PhysicsGenerator
import io.github.psd2live.core.PhysicsGroup
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.algorithms.swing.SwingPreset
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.ui.selectedParameterOwner
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.application.WorkspaceSwingPort
import io.github.psd2live.application.WorkspaceSimulationPort
import io.github.psd2live.project.WorkspaceHistorySnapshot
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.I18n
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.edit.freshParameterGroupId
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.PaintSession
import io.github.psd2live.ui.views.sidebars
import io.github.psd2live.ui.keyformAxesFor
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.document.art.SourceArt
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import io.github.psd2live.util.AppPreferences
import io.github.psd2live.ui.theme.CustomTheme
import io.github.psd2live.ui.theme.ThemeCatalog
import io.github.psd2live.ui.theme.ThemeCodec

private val prettyJson = kotlinx.serialization.json.Json { prettyPrint = true }

class PSD2LiveViewModel : AutoCloseable {
	internal val interior by lazy {
		InteriorController(
			state = { _state.value },
			backend = { workspaceBackend },
			scope = scope,
			editorFor = ::canvasEditorFor,
			editVisibility = { editCanvasVisibility(it) },
			setView = { zoom, x, y, canvas, mode -> setCanvasView(zoom, x, y, canvas, mode) },
			progress = { busy ->
				val working = tr("interior.busy")
				updateState {
					it.copy(
						canvasEditBusy = busy,
						statusText = if (busy) working else if (it.statusText == working) tr("status.ready") else it.statusText,
					)
				}
			},
			failed = { message ->
				addLog(message, level = LogLevel.WARNING, tag = "Interior")
				updateState { it.copy(statusText = message) }
			},
		)
	}
	internal val structureMesh by lazy {
		StructureMeshController(
			backend = { workspaceBackend },
			scope = scope,
			progress = { busy ->
				val working = tr("mesh.structure.busy")
				updateState {
					it.copy(
						canvasEditBusy = busy,
						statusText = if (busy) working else if (it.statusText == working) tr("status.ready") else it.statusText,
					)
				}
			},
			failed = { message ->
				addLog(message, level = LogLevel.WARNING, tag = "Mesh")
				updateState { it.copy(statusText = message) }
			},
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
    private var parameterSnapshotHover by mutableStateOf<ParameterSnapshotPreview?>(null)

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
        private set
    /** The page covering the dock, or null while the active workspace shows. */
    internal var activePage by mutableStateOf<AppPage?>(AppPage.START)
        private set
    internal val startPageShown: Boolean get() = activePage == AppPage.START
    /** Each page's arrangement, read from the preferences when first shown and written back as it changes. */
    internal val pageArrangements = androidx.compose.runtime.mutableStateMapOf<AppPage, PageArrangement>()
    /** The help topic shown, and the settings topic: each page's contents pick one. */
    internal var helpTab by mutableStateOf(HelpTab.MANUAL)
        private set
    /** The manual or tutorial page shown while [helpTab] is one of those trees. */
    internal var helpPage by mutableStateOf(Manual.FIRST_MANUAL)
        private set
    /** The MCP operations as the running server publishes them, for the manual pages' MCP sections; set by the app. */
    internal var operationDocs: () -> List<io.github.psd2live.agent.AgentOperationDoc> = { emptyList() }
    internal var settingsTopic by mutableStateOf(SettingsTopic.SCALE)
        private set
    /** A page panel to bring forward: its tab selected, shown again if closed. Cleared once the page's dock has. */
    internal var requestedPageModule by mutableStateOf<String?>(null)
        private set
    /** The start page's section; always lands on the projects browser. */
    internal var startSection by mutableStateOf(StartSection.RECENT)
        private set
    /** The presets the next PSD import applies. */
    internal var startChoices by mutableStateOf(AppSettings.startChoices)
        private set
    /** Status of the latest GitHub Releases update check triggered from Help. */
    internal var updateCheckState by mutableStateOf<UpdateCheckState>(UpdateCheckState.Idle)
        private set
    private var updateCheckJob: Job? = null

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

	private var cachedKnownParamsRef: List<io.github.psd2live.rig.model.Parameter>? = null
	private var cachedKnownParamIds: Set<ParameterId> = emptySet()

	private fun knownParameterIds(parameters: List<io.github.psd2live.rig.model.Parameter>): Set<ParameterId> {
		if (cachedKnownParamsRef !== parameters) {
			val set = HashSet<ParameterId>(parameters.size * 2)
			for (i in parameters.indices) set.add(parameters[i].id)
			cachedKnownParamIds = set
			cachedKnownParamsRef = parameters
		}
		return cachedKnownParamIds
	}

	/**
	 * The pose the edit canvases show and resolve edits at: the one the sliders show ([shownPose]) plus a swing draft.
	 */
	internal fun canvasPose(
		current: PSD2LiveState,
		live: Map<ParameterId, Float> = livePose.value,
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

    private val _projectProgress = MutableStateFlow<ProjectProgress?>(null)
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
    private fun stepSimulationPreview(current: PSD2LiveState, model: RigPreviewModel?, dt: Float) =
        simulation.stepSimulationPreview(current, model, dt)

    /** False while a live simulation needs frames, so the paused preview keeps pumping. */
    val previewSettled: Boolean get() = pausedPhysicsSettled && (_state.value.simulationPreviewId == null || simulationStatus.value is SimulationStatus.Failed)

    private val stateLock = Any()
    internal val lifecycle = io.github.psd2live.application.WorkspaceLifecycleCoordinator()
    internal inline fun <T> withProjectStateLock(block: () -> T): T = synchronized(stateLock) { block() }

    private fun trackProjectChanges(before: PSD2LiveState, next: PSD2LiveState): PSD2LiveState {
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

    private inline fun updateState(transform: (PSD2LiveState) -> PSD2LiveState) {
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
                    next.layout.references.map { it.id } != current.layout.references.map { it.id }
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

    private fun replaceState(next: PSD2LiveState) {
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
    private fun PSD2LiveState.withStateChangeLog(before: PSD2LiveState): PSD2LiveState {
        val entries = stateChangeLogEntries(before, this)
        return if (entries.isEmpty()) this else copy(logEntries = logEntries.withChangeLog(entries)).also { it.inheritSaveIdentity(this) }
    }

    internal fun updateCanvasPresentation(
        workspaceId: String,
        canvasId: String,
        mode: CanvasMode? = null,
        transform: (PSD2LiveState) -> PSD2LiveState,
    ) {
        updateState { current ->
            val canvas = current.workspaces.firstOrNull { it.id == workspaceId }
                ?.canvases?.firstOrNull { it.id == canvasId } ?: return@updateState current
            val targetMode = mode ?: canvas.mode
            val projected = current.forCanvas(canvasId, workspaceId, targetMode)
            val transformed = transform(projected).reconcileSelection(projected)
            val shared = WorkspacePose.capture(transformed)
            val presentation = CanvasPresentation.capture(transformed)
            if (presentation == canvas.session(targetMode).presentation && shared == current.activeWorkspace.pose) return@updateState current
            current.updateWorkspace(workspaceId) { workspace ->
                workspace.copy(canvases = workspace.canvases.map {
                    if (it.id == canvasId) it.updateSession(targetMode) { session ->
                        session.copy(presentation = presentation)
                    } else it
                }).withPose(shared)
            }
        }
    }

    // Canvas IDs may repeat across workspaces. Transient editing state belongs to both.
    // Guarded by itself: the UI thread and workspace commands both reach it. Two unsynchronized lookups
    // could each create an editor for one canvas and orphan one.
    internal val canvasEditors = mutableMapOf<Pair<String, String>, CanvasEditor>()
    private var editorGeneration = -1L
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

    private fun resetCanvasPaintSessions() = paint.resetCanvasPaintSessions()
    suspend fun applyCommittedPaint(updatedPreview: RigPreviewModel, summary: String) = paint.applyCommittedPaint(updatedPreview, summary)
    internal fun capturePaintExpectation() = paint.capturePaintExpectation()
    internal fun beginPaintSession(layerId: String) = paint.beginPaintSession(layerId)
    internal fun savePaintSession(
        session: io.github.psd2live.ui.PaintSession,
        rebuildMesh: Boolean,
        preserveSourceRaster: Boolean,
        summary: String,
        onCommitted: () -> Unit,
    ) = paint.savePaintSession(session, rebuildMesh, preserveSourceRaster, summary, onCommitted)
    internal fun savePaintRaster(
        request: io.github.psd2live.application.WorkspacePaintRaster,
        expected: io.github.psd2live.project.WorkspaceProjectSnapshot?,
        summary: String,
        onCommitted: () -> Unit,
    ) = paint.savePaintRaster(request, expected, summary, onCommitted)
    internal fun detectPaintOverflowAsync(layerId: String) = paint.detectOverflowAsync(layerId)
    internal fun clearPaintOverflow() = paint.clearPaintOverflow()
    internal fun expandRebuildOverflowMesh(layerId: String? = _state.value.paintOverflow?.layerId) = paint.expandRebuildOverflowMesh(layerId)
    private fun offerImportMeshSplit(layerIds: List<String>) = paint.offerImportMeshSplit(layerIds)
    private fun offerMeshSplitAfterMeshSettings(layerId: String) = paint.offerMeshSplitAfterMeshSettings(layerId)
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

    /** Shows the start page, on [section] when given. */
    internal fun showStartPage(section: StartSection? = null) {
        section?.let(::setStartSection)
        showPage(AppPage.START)
    }

    /** Back to the active workspace; the start page folds away, other pages keep their tabs. */
    fun leaveStartPage() {
        if (activePage == AppPage.START && startSection == StartSection.SETTINGS) endSettingsPage()
        openPages = openPages - AppPage.START
        showWorkspace()
    }

    /** Opens [page] as a tab and shows it, with [module] brought forward when given. */
    internal fun showPage(page: AppPage, module: String? = null) {
        if (page !in openPages) openPages = AppPage.entries.filter { it in openPages || it == page }
        if (activePage == AppPage.START && startSection == StartSection.SETTINGS && page != AppPage.START) endSettingsPage()
        activePage = page
        if (module != null && module in page.modules) requestedPageModule = module
    }

    /** Shows the help section on [tab] inside the start hub. */
    internal fun showHelp(tab: HelpTab) {
        helpTab = tab
        showStartPage(StartSection.HELP)
    }

    /** Checks GitHub Releases for a newer version; optionally navigates to Help > About to display the status. */
    internal fun checkForUpdates(openAbout: Boolean = false) {
        if (openAbout) showHelp(HelpTab.ABOUT)
        if (updateCheckJob?.isActive == true) return
        updateCheckState = UpdateCheckState.Checking
        updateCheckJob = scope.launch {
            updateCheckState = GitHubReleaseChecker.checkLatest()
        }
    }

    internal fun setHelpTab(tab: HelpTab) {
        helpTab = tab
    }

    /** Shows the manual or tutorial page [id] in the help section; a page that does not open is ignored. */
    internal fun showHelpPage(id: String) {
        val page = Manual.page(id)?.takeIf { it.opens } ?: return
        helpPage = page.id
        helpTab = if (page.root == Manual.Root.MANUAL) HelpTab.MANUAL else HelpTab.TUTORIALS
        showStartPage(StartSection.HELP)
    }

    internal fun setSettingsTopic(topic: SettingsTopic) {
        settingsTopic = topic
    }

    /** Shows [section], or returns to the workspace when it is already active and a model is open. */
    internal fun toggleStartSection(section: StartSection) {
        if (activePage == AppPage.START && startSection == section) {
            if (hasOpenModel) showWorkspace()
            else if (section != StartSection.RECENT) setStartSection(StartSection.RECENT)
        } else {
            showStartPage(section)
        }
    }

    /** Closes [page]'s tab, returning to the workspace if a model is open or to Projects otherwise. */
    internal fun closePage(page: AppPage) {
        if (page == AppPage.PSD_GUIDE) {
            if (!psdGuide.saving) {
                showPage(page, PSD_GUIDE_CONTENT)
                psdGuide.requestClose()
            }
            return
        }
        if (page == AppPage.START && activePage == AppPage.START && startSection == StartSection.SETTINGS) endSettingsPage()
        openPages = openPages - page
        if (activePage == page) {
            if (hasOpenModel) activePage = null else showStartPage(StartSection.RECENT)
        }
    }

    /** Back to the active workspace, every page keeping its tab. */
    internal fun showWorkspace() {
        if (activePage == AppPage.START && startSection == StartSection.SETTINGS) endSettingsPage()
        activePage = null
    }

    internal fun clearPageModuleRequest() {
        requestedPageModule = null
    }

    internal fun pageArrangement(page: AppPage): PageArrangement =
        pageArrangements.getOrPut(page) { AppSettings.pageArrangement(page) }

    internal fun setPageArrangement(page: AppPage, arrangement: PageArrangement) {
        if (pageArrangement(page) == arrangement) return
        pageArrangements[page] = arrangement
        AppSettings.setPageArrangement(page, arrangement)
    }

    /** Shows or hides one panel of [page]'s dock. */
    internal fun setPageModuleVisible(page: AppPage, module: String, visible: Boolean) {
        val current = pageArrangement(page)
        setPageArrangement(page, current.copy(hiddenModules = if (visible) current.hiddenModules - module else current.hiddenModules + module))
    }

    /** [page]'s panels back where they start, every one shown. */
    internal fun resetPageArrangement(page: AppPage) {
        setPageArrangement(page, PageArrangement())
    }

    internal fun setStartSection(section: StartSection) {
        if (startSection == StartSection.SETTINGS && section != StartSection.SETTINGS) endSettingsPage()
        startSection = section
    }

    internal fun setStartChoices(choices: StartPresetChoices) {
        startChoices = choices
        AppSettings.startChoices = choices
    }

    /** Whether the start page's presets can apply to the model open now: one generated from a PSD. */
    internal fun startPresetsApplyToCurrent(state: PSD2LiveState = _state.value): Boolean =
        startChoices.modifiers == null && state.rigEdits.modifierStack == null &&
            state.previewModel != null && !state.meshOnly &&
            state.atlas.mode != io.github.psd2live.document.atlas.AtlasMode.EXTERNAL

    /** Brings the open model to the start page's presets, then shows the edit workspace. */
    fun applyStartChoicesToCurrent() {
        if (!startPresetsApplyToCurrent()) return
        applyStartPresets(startChoices)
        leaveStartPage()
        openWorkspacePreset(WorkspacePreset.EDIT)
    }

    /** Brings the model to [choices] in the background: after a PSD import, or from the start page. */
    private fun applyStartPresets(choices: StartPresetChoices) {
        if (paint.presetsApplying) return
        paint.presetsApplying = true
        scope.launch {
            try {
                applyPresetChoices(choices)
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                setErrorMessage(workspaceFailureMessage(failure))
            } finally {
                paint.presetsApplying = false
                paint.resumeMeshSplits()
            }
        }
    }

    /**
     * Brings the model presets to [choices], changing only what differs: the rig, motion and sway switches as
     * one history step, then each hair or clothing simulation as its own, once the preview has been rebuilt.
     */
    private suspend fun applyPresetChoices(choices: StartPresetChoices) {
        val current = _state.value
        if (current.previewModel == null || current.meshOnly || current.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL) return
        val parts = PresetParts.of(current.analysis)
        // Both motion switches are one settings intent ahead of the field, so their pose releases are not left
        // to a later diff of the field's draft.
        val motions = buildJsonObject {
            if (choices.motionBasic != current.motionBasic) put("motionBasic", choices.motionBasic)
            if (choices.motionSkeleton != current.motionSkeleton) put("motionSkeleton", choices.motionSkeleton)
        }
        val motionsCommitted = motions.isNotEmpty() && applySettingsIntentNow(motions)
        if (motionsCommitted) {
            if (!choices.motionBasic) closePresetGroupMotion(skeleton = false)
            if (!choices.motionSkeleton) closePresetGroupMotion(skeleton = true)
        }
        val token = "startScreen"
        beginEditorField(token)
        try {
            if (!motionsCommitted && choices.motionBasic != current.motionBasic) setMotionBasic(choices.motionBasic)
            if (!motionsCommitted && choices.motionSkeleton != current.motionSkeleton) setMotionSkeleton(choices.motionSkeleton)
            if (choices.eyeJelly != current.physicsEyeJelly) {
                if (parts.eyeJelly) setPhysicsEyeJelly(choices.eyeJelly)
                else updateState { it.copy(physicsEyeJelly = choices.eyeJelly) }
            }
            // A simulated hair turned back to sway or still goes through its own step below.
            if (!current.hairSimulationFront && choices.frontHair != HairMode.SIMULATION &&
                (choices.frontHair == HairMode.CLASSIC) != current.physicsFrontHair) {
                if (parts.frontHair) setPhysicsFrontHair(choices.frontHair == HairMode.CLASSIC)
                else updateState { it.copy(physicsFrontHair = choices.frontHair == HairMode.CLASSIC) }
            }
            if (!current.hairSimulationBack && choices.backHair != HairMode.SIMULATION &&
                (choices.backHair == HairMode.CLASSIC) != current.physicsBackHair) {
                if (parts.backHair) setPhysicsBackHair(choices.backHair == HairMode.CLASSIC)
                else updateState { it.copy(physicsBackHair = choices.backHair == HairMode.CLASSIC) }
            }
            val rigChanged = choices.headStrength != current.headStrength || choices.bodyStrength != current.bodyStrength ||
                choices.featureDisplacement != current.featureDisplacementEnabled || choices.mouthOutline != current.mouthOutlineEnabled
            if (rigChanged) updateState {
                it.copy(
                    headStrength = choices.headStrength.coerceIn(0f, 4f),
                    bodyStrength = choices.bodyStrength.coerceIn(0f, 4f),
                    featureDisplacementEnabled = choices.featureDisplacement,
                    mouthOutlineEnabled = choices.mouthOutline,
                )
            }
            // One full rebuild covers what the switches above scheduled as runtime updates.
            if (StartPresetChoices.of(_state.value) != StartPresetChoices.of(current)) {
                schedulePreviewRebuild()
            }
        } finally {
            endEditorField(token)
        }

        val clothingNow = current.rigEdits.simEdits.any { it.id in io.github.psd2live.core.sim.ModelPresets.CLOTHING_SIMS.values }
        val steps = ArrayList<Pair<String, suspend (WorkspaceSimulationPort, String) -> io.github.psd2live.project.WorkspaceMutationResult>>()
        for (front in listOf(true, false)) {
            val exists = if (front) parts.frontHair else parts.backHair
            val simulated = if (front) current.hairSimulationFront else current.hairSimulationBack
            val wanted = if (front) choices.frontHair else choices.backHair
            val preset = if (front) io.github.psd2live.core.sim.ModelPresets.Preset.FRONT_HAIR else io.github.psd2live.core.sim.ModelPresets.Preset.BACK_HAIR
            if (exists && wanted == HairMode.SIMULATION && !simulated) steps += "Applied model preset ${preset.jsonName}" to simulation.modelPresetMutation(preset, emptySet())
            if (simulated && wanted != HairMode.SIMULATION) steps += "Restored classic hair sway" to { workspace, head ->
                workspace.restoreClassicHair(front, head, io.github.psd2live.project.MutationAuthor.USER, wanted == HairMode.CLASSIC)
            }
        }
        if (parts.clothing && choices.clothing && !clothingNow) {
            val preset = io.github.psd2live.core.sim.ModelPresets.Preset.CLOTHING
            steps += "Applied model preset ${preset.jsonName}" to simulation.modelPresetMutation(preset, emptySet())
        }
        if (clothingNow && !choices.clothing) steps += "Removed clothing simulation presets" to { workspace, head ->
            simulation.clearPresetReport()
            workspace.removeClothingPresets(head, io.github.psd2live.project.MutationAuthor.USER)
        }
        if (steps.isEmpty()) return
        workspaceBackend?.awaitEditorDrafts()
        awaitPreviewRebuild()
        simulation.resetStatus()
        for ((summary, mutation) in steps) {
            if (_state.value.workspaceEditBusy) return
            updateState { it.copy(canvasEditBusy = true) }
            simulation.performSimulationMutation(summary, mutation)
        }
    }

    /** Waits until no preview rebuild or runtime update is pending, including one a finished job queued again. */
    private suspend fun awaitPreviewRebuild() {
        while (true) {
            val job = previewRebuildJob ?: return
            job.join()
            if (previewRebuildJob === job) return
        }
    }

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
    internal fun applyPaintFillStroke(options: io.github.psd2live.core.MeshFillStrokeOptions) = paint.applyPaintFillStroke(options)

    // --- Objects: copy, cut, paste, mesh duplication, find and replace, ID conversion ([ClipboardController]) ---

    internal val objectClipboard: List<String> get() = clipboard.objectClipboard

    internal enum class ObjectDialog { FIND_REPLACE, CONVERT_IDS }

    internal fun submitShadowEdit(summary: String, operation: io.github.psd2live.application.WorkspaceDocumentOperation) {
        val expected = currentWorkspaceState() ?: return
        saveDocumentEdits(expected, summary, listOf(operation)) { error ->
            if (error != null) setErrorMessage(error)
        }
    }

    private val modifiers by lazy {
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
    internal fun openTurnStylePreview(): io.github.psd2live.application.WorkspaceTurnStylePreview? {
        val workspace = workspaceBackend as? DesktopWorkspace ?: return null
        val current = _state.value
        if (current.isBusy || current.workspaceEditBusy || current.editorDraftBusy) return null
        val expected = modifierEditState() ?: return null
        val pose = current.parameterValues + _livePose.value.ifEmpty { current.previewParameterValues }.takeIf { current.previewLive }.orEmpty()
        return workspace.host.turnStylePreview(expected, pose, current.effectiveVisibleLayerIds)
            ?: run { setErrorMessage(tr("modifier.stale")); null }
    }

    internal val geometryEditStage: String get() = canvasEditor.geometryEditStage
    internal fun changeGeometryEditStage(stage: String) = canvasEditor.changeGeometryEditStage(stage)
    internal fun addManualAdjustmentStage(
        index: Int? = null,
        onCreated: (String) -> Unit = {},
        onComplete: (String?) -> Unit = {},
    ) {
        val model = _state.value.previewModel ?: return
        val stack = _state.value.rigEdits.modifierStack?.let(io.github.psd2live.core.modifier.RigModifierStack::fromJson) ?: return
        val newId = stack.peekNextId()
        val selected = selectedObjectTargets()
        val meshTargets = selected.filter { it.startsWith("mesh:") }.map { io.github.psd2live.core.modifier.ModifierTarget("mesh", it.substringAfter(':')) }
        val deformerTargets = selected.filter { it.startsWith("warp:") || it.startsWith("rotation:") }
            .map { io.github.psd2live.core.modifier.ModifierTarget("deformer", it.substringAfter(':')) }
        val targets = (meshTargets + deformerTargets).ifEmpty {
            model.authored.rig.puppet.drawables.filter { it.mesh != null }.map { io.github.psd2live.core.modifier.ModifierTarget("mesh", it.id.raw) }
        }
        if (targets.isEmpty()) return
        editModifier("modifier_add", kotlinx.serialization.json.buildJsonObject {
            put("id", newId)
            put("type", io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE)
            put("config", kotlinx.serialization.json.JsonObject(emptyMap()))
            index?.let { put("index", it.coerceIn(0, stack.instances.size)) }
            put("targets", kotlinx.serialization.json.JsonArray(targets.map { target ->
                kotlinx.serialization.json.buildJsonObject {
                    put("kind", target.kind)
                    put("id", target.id)
                }
            }))
        }) { failure ->
            if (failure == null) {
                onCreated(newId)
                changeGeometryEditStage("modifier:$newId")
            }
            onComplete(failure)
        }
    }

    internal fun freezeEvaluatedIr(onComplete: (String?) -> Unit = {}) {
        editModifier("modifier_freeze_ir", kotlinx.serialization.json.JsonObject(emptyMap()), onComplete = onComplete)
    }

    internal fun extractModifierOverrides(instanceId: String, onComplete: (String?) -> Unit = {}) {
        editModifier("modifier_extract_overrides", kotlinx.serialization.json.buildJsonObject {
            put("id", instanceId)
        }, onComplete = onComplete)
    }

    internal fun pruneOrphanedModifierOverrides(instanceId: String, onComplete: (String?) -> Unit = {}) {
        editModifier("modifier_prune_orphaned_overrides", kotlinx.serialization.json.buildJsonObject {
            put("id", instanceId)
        }, onComplete = onComplete)
    }

    internal fun applyModifierFix(
        fix: io.github.psd2live.core.modifier.ModifierFixAction,
        stack: io.github.psd2live.core.modifier.RigModifierStack? = null,
        onComplete: (String?) -> Unit = {},
    ) = modifiers.applyModifierFix(fix, stack, onComplete)

    internal fun reportModifierError(message: String) {
        setErrorMessage(message)
    }

    internal fun editModifier(operation: String, request: kotlinx.serialization.json.JsonObject, expectedState: String? = modifierEditState(),
                              onComplete: (String?) -> Unit = {}) = modifiers.editModifier(operation, request, expectedState, onComplete)
    internal fun editModifiers(operations: List<io.github.psd2live.application.WorkspaceDocumentOperation>, expectedState: String? = modifierEditState(),
                               onComplete: (String?) -> Unit = {}) = modifiers.editModifiers(operations, expectedState, onComplete)
    internal fun upgradeModifier(instanceId: String, targetVersion: String? = null, onComplete: (String?) -> Unit = {}) =
        modifiers.upgradeModifier(instanceId, targetVersion, onComplete)
    internal fun upgradeAllModifiers(onComplete: (String?) -> Unit = {}) =
        modifiers.upgradeAllModifiers(onComplete)

    internal fun locateModifierContent(kind: String, id: String) {
        val model = _state.value.previewModel ?: return
        when (kind) {
            "mesh" -> selectLayer(model.rig.ownLayerIdByDrawableId[id] ?: model.rig.layerIdByDrawableId[id] ?: id)
            "deformer", "warp" -> selectDeformer(id)
            "layer" -> selectLayer(id)
            "parameter" -> { setParameterSearchQuery(id); requestSelectDockModule("parameters") }
            "part" -> {
                val parts = model.rig.puppet.parts.associateBy { it.id.raw }
                val meshes = linkedSetOf<String>()
                val seen = hashSetOf<String>()
                fun collect(part: String) {
                    if (!seen.add(part)) return
                    parts[part]?.children.orEmpty().forEach { child -> when (child) {
                        is io.github.psd2live.rig.model.OrgChild.Part -> collect(child.id.raw)
                        is io.github.psd2live.rig.model.OrgChild.Drawable -> meshes += model.rig.ownLayerIdByDrawableId[child.id.raw] ?: child.id.raw
                    } }
                }
                collect(id); if (meshes.isNotEmpty()) selectLayers(meshes)
            }
        }
    }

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

    /** Tools > Update Generated Rig is offered once the journal holds a checkpoint storing the generation it came from. */
    internal fun canUpdateGeneration(state: PSD2LiveState): Boolean =
        io.github.psd2live.application.WorkspaceGenerationUpdate.updatable(state.rigEdits)

    /** Merges what this build's generators make onto the user's edits through the shared command, as one undoable edit. */
    internal fun updateGeneration() {
        val current = _state.value
        if (current.isBusy || current.workspaceEditBusy || !canUpdateGeneration(current)) return
        val port: io.github.psd2live.application.WorkspaceGenerationUpdatePort = workspaceBackend ?: return
        val expected = workspaceBackend?.snapshot() ?: return
        updateState { it.copy(canvasEditBusy = true, statusText = tr("status.generationUpdate.working")) }
        scope.launch {
            try {
                val result = withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
                    expected.projectId, expected.state, MutationAuthor.USER)) {
                    port.updateGeneration(requireNotNull(expected.state), MutationAuthor.USER)
                }
                val issues = result.getValue("issues").jsonArray.size
                val message = when {
                    !result.getValue("updated").jsonPrimitive.boolean -> tr("status.generationUpdate.unchanged")
                    issues == 0 -> tr("status.generationUpdate.done")
                    else -> tr("status.generationUpdate.issues", issues)
                }
                // The canvas hint covers the status bar while editing: the log keeps the outcome.
                addLog(message, level = if (issues == 0) LogLevel.INFO else LogLevel.WARNING, tag = "Generation")
                updateState { it.copy(statusText = message) }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                setErrorMessage(failure.message ?: tr("status.generationUpdate.failed"))
            } finally {
                updateState { it.copy(canvasEditBusy = false) }
            }
        }
    }

    /**
     * Tools > Preview Generated Rig Update: the same update as a dry run ([io.github.psd2live.application.WorkspaceDocumentPort.previewRegeneration]),
     * reporting whether it would change the rig and what its merge could not carry over, without committing anything.
     */
    internal fun previewGenerationUpdate() {
        val current = _state.value
        if (current.isBusy || current.workspaceEditBusy || !canUpdateGeneration(current)) return
        val port: io.github.psd2live.application.WorkspaceDocumentPort = workspaceBackend ?: return
        val expected = workspaceBackend?.snapshot() ?: return
        updateState { it.copy(canvasEditBusy = true, statusText = tr("status.generationUpdate.previewing")) }
        scope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    port.previewRegeneration(requireNotNull(expected.state), listOf(io.github.psd2live.application.WorkspaceDocumentOperation(
                        io.github.psd2live.application.WorkspaceGenerationUpdate.OP, kotlinx.serialization.json.JsonObject(emptyMap()))))
                }
                val regenerations = result.getValue("checkpoints").jsonArray.map { it.jsonObject }
                    .filter { it.getValue("kind").jsonPrimitive.content == "regeneration" }
                val issues = regenerations.flatMap { it.getValue("issues").jsonArray }.map { it.jsonObject.getValue("target").jsonPrimitive.content }
                val message = when {
                    regenerations.isEmpty() -> tr("status.generationUpdate.unchanged")
                    issues.isEmpty() -> tr("status.generationUpdate.previewClean")
                    else -> tr("status.generationUpdate.previewIssues", issues.size, issues.distinct().take(3).joinToString(", "))
                }
                addLog(message, level = if (issues.isEmpty()) LogLevel.INFO else LogLevel.WARNING, tag = "Generation")
                updateState { it.copy(statusText = message) }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                setErrorMessage(failure.message ?: tr("status.generationUpdate.failed"))
            } finally {
                updateState { it.copy(canvasEditBusy = false) }
            }
        }
    }

    internal fun confirmDepthSplit(middleId: String) = paint.confirmDepthSplit(middleId)
    internal fun confirmMeshSplit(names: List<String>, sides: List<Side>) = paint.confirmMeshSplit(names, sides)

    fun requestCanvasPathTool() {
        editorForFocusedCanvas().activateTool(io.github.psd2live.ui.CanvasTool.CREATE_DEFORM_PATH)
    }

    /**
     * The editor of the canvas the panels are following. Structural tools stay on that canvas:
     * a preview canvas is switched to its own edit session instead of focusing some other edit canvas
     * and dropping the pick the hierarchy just made.
     */
    internal fun editorForFocusedCanvas(): CanvasEditor {
        val current = uiState.value
        val canvas = current.activeCanvas
        if (canvas.mode != CanvasMode.EDIT) {
            val layer = current.selectedLayerId
            val deformer = current.selectedDeformerId
            if (layer != null || deformer != null) {
                updateCanvasPresentation(current.activeWorkspace.id, canvas.id, CanvasMode.EDIT) {
                    it.copy(
                        selectedLayerId = layer,
                        selectedDeformerId = if (layer != null) null else deformer,
                    )
                }
            }
            setCanvasMode(canvas.id, CanvasMode.EDIT)
        }
        return canvasEditorFor(canvas.id)
    }
    /** Opaque document generation/version, captured when a gesture or dialog begins. */
    internal fun currentWorkspaceState(): String? = workspaceBackend?.stateToken()

    /** A completed authored gesture hands over frozen poses through the neutral preview port. */
    internal fun persistAuthoredPose() {
        val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return
        val state = currentWorkspaceState() ?: return
        val current = _state.value
        val poses = mapOf(current.activeWorkspace.id to io.github.psd2live.application.WorkspacePose(
            current.parameterValues.toMap(), current.lockedParameters.toSet()))
        port.commitAuthoredPoses(state, poses)
    }

    fun saveAuthoringEdits(expectedState: String, edits: kotlinx.serialization.json.JsonArray, onComplete: (String?) -> Unit) =
        saveWorkspaceEdit(onComplete) {
            val workspace: io.github.psd2live.application.WorkspaceRigPort = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
            workspace.authorRig(expectedState, edits, io.github.psd2live.project.MutationAuthor.USER)
        }

    internal fun saveDocumentEdits(expectedState: String, summary: String,
                                  edits: List<io.github.psd2live.application.WorkspaceDocumentOperation>, onComplete: (String?) -> Unit) =
        saveWorkspaceEdit(onComplete) {
            val workspace: io.github.psd2live.application.WorkspaceDocumentPort = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
            workspace.applyDocumentEdits(expectedState, summary, edits, io.github.psd2live.project.MutationAuthor.USER)
        }

    private val canvasGestures by lazy {
        CanvasGestureController({ _state.value }, { updateState(it) }, ::currentWorkspaceState, ::saveDocumentEdits)
    }
    internal fun applyWarpControlField(token: String, operation: String, request: kotlinx.serialization.json.JsonObject) = canvasGestures.applyWarpControlField(token, operation, request)
    internal fun endWarpControlField(token: String) = canvasGestures.endWarpControlField(token)

    internal fun saveWorkspaceEdit(onComplete: (String?) -> Unit, mutation: suspend () -> Unit) {
        if (_state.value.workspaceEditBusy || _state.value.editorDraftBusy) { onComplete("An editor operation is still being applied"); return }
        updateState { it.copy(canvasEditBusy = true) }
        scope.launch {
            var busyCleared = false
            try {
                val failure = try {
                    withContext(Dispatchers.Default) { mutation() }
                    null
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    failure.message ?: "Could not save editor changes"
                }
                // Clear busy before invoking onComplete so callbacks (e.g. an immediate save) see an idle workspace.
                updateState { it.copy(canvasEditBusy = false) }
                busyCleared = true
                // A failed completion callback cannot turn an already committed edit into a rejected one.
                onComplete(failure)
            } finally {
                if (!busyCleared) updateState { it.copy(canvasEditBusy = false) }
                runQueuedProjectSave()
            }
        }
    }

    // ---- Rig structure, clipping masks & delete modes ([SceneHierarchyController]) ----

    fun applyRigStaticLive(
        token: String,
        kind: String,
        id: String,
        vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>,
    ) = sceneHierarchy.applyRigStaticLive(token, kind, id, *fields)

    fun applyRigStaticNow(kind: String, id: String, vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>) =
        sceneHierarchy.applyRigStaticNow(kind, id, *fields)

    fun applyRigStructureLive(token: String, action: String, kind: String, id: String, fields: kotlinx.serialization.json.JsonObject) =
        sceneHierarchy.applyRigStructureLive(token, action, kind, id, fields)

    fun applyRigStructure(
        action: String,
        kind: String,
        id: String,
        fields: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
    ) = sceneHierarchy.applyRigStructure(action, kind, id, fields)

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

    fun saveParameterDefinition(
		action: String,
		id: String,
		name: String,
		min: Float,
		default: Float,
		max: Float,
		parameterKind: io.github.psd2live.document.ParameterKind = io.github.psd2live.document.ParameterKind.NORMAL,
		/** Whether the value wraps from its maximum back to its minimum (Cubism's parameter repeat). */
		repeat: Boolean = false,
		keyEdits: List<kotlinx.serialization.json.JsonObject> = emptyList(),
		expectedState: String? = null,
		parentGroupId: String? = null,
		onComplete: (String?) -> Unit,
	) {
        flushEditorFields()
        val expected = expectedState ?: currentWorkspaceState()
        if (expected == null) { onComplete("Project workspace unavailable"); return }
        require(action in setOf("create", "update", "delete")) { "Unknown parameter action: $action" }
        val definition = io.github.psd2live.application.WorkspaceDocumentOperation("parameter_$action",
            kotlinx.serialization.json.buildJsonObject {
                put("parameter_id", id)
                if (action != "delete") {
                    put("name", name); put("min", min); put("default", default); put("max", max)
                    put("kind", parameterKind.name)
                    put("repeat", repeat && parameterKind == io.github.psd2live.document.ParameterKind.NORMAL)
                }
            })
        val trailing = if (action == "delete") emptyList() else buildList {
            if (action == "create" && parentGroupId != null) add(kotlinx.serialization.json.buildJsonObject {
                put("op", "structure")
                put("edits", kotlinx.serialization.json.JsonArray(listOf(sceneHierarchy.structureEdit("move", "parameter", id,
                    kotlinx.serialization.json.buildJsonObject { put("parent_id", parentGroupId) }))))
            })
            addAll(keyEdits)
        }
        val edits = listOf(definition) + if (trailing.isEmpty()) emptyList() else listOf(
            io.github.psd2live.application.WorkspaceDocumentOperation("keyform_apply",
                kotlinx.serialization.json.buildJsonObject { put("changes", kotlinx.serialization.json.JsonArray(trailing)) }))
        saveDocumentEdits(expected, "${action.replaceFirstChar(Char::uppercase)} parameter $id", edits, onComplete)
    }

    /** Creates a parameter-panel folder (CMO3 CParameterGroup) at the panel root or under [parentGroupId]. */
    fun createParameterGroup(name: String, parentGroupId: String? = null) {
        val puppet = _state.value.previewModel?.rig?.puppet ?: return
        val id = puppet.freshParameterGroupId().raw
        applyRigStructure(
            "create",
            "param_group",
            id,
            kotlinx.serialization.json.buildJsonObject {
                put("name", kotlinx.serialization.json.JsonPrimitive(name))
                put("parent_id", parentGroupId?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
            },
        )
    }

    fun renameParameterGroup(groupId: String, name: String) {
        applyRigStructure(
            "rename",
            "param_group",
            groupId,
            kotlinx.serialization.json.buildJsonObject {
                put("name", kotlinx.serialization.json.JsonPrimitive(name))
            },
        )
    }

    fun deleteParameterGroup(groupId: String) {
        applyRigStructure("delete", "param_group", groupId)
    }

    fun setParameterGroupLabelColor(groupId: String, color: io.github.psd2live.rig.model.ParameterLabelColor) {
        applyRigStructure(
            "color",
            "param_group",
            groupId,
            kotlinx.serialization.json.buildJsonObject {
                when (color) {
                    io.github.psd2live.rig.model.ParameterLabelColor.None ->
                        put("label_type", kotlinx.serialization.json.JsonPrimitive("UNDEFINED"))
                    is io.github.psd2live.rig.model.ParameterLabelColor.Preset ->
                        put("label_type", kotlinx.serialization.json.JsonPrimitive(color.kind.cmo3Name))
                    is io.github.psd2live.rig.model.ParameterLabelColor.Custom -> {
                        put("label_type", kotlinx.serialization.json.JsonPrimitive("CUSTOM"))
                        put("color", kotlinx.serialization.json.JsonPrimitive(color.argb))
                    }
                }
            },
        )
    }

    /**
     * Moves a parameter or folder in the panel tree. [parentGroupId] null = root; [beforeId] null = append.
     * Flat parameter order is rewritten to tree preorder so CMO3 combined adjacency matches the panel.
     */
    fun moveParameterPanelNode(
        kind: String,
        id: String,
        parentGroupId: String?,
        beforeId: String?,
        beforeKind: String?,
    ) {
        applyRigStructure(
            "move",
            kind,
            id,
            kotlinx.serialization.json.buildJsonObject {
                put("parent_id", parentGroupId?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
                if (beforeId != null && beforeKind != null) {
                    put("before_id", kotlinx.serialization.json.JsonPrimitive(beforeId))
                    put("before_kind", kotlinx.serialization.json.JsonPrimitive(beforeKind))
                }
            },
        )
    }

    /** Links [horizontalId] + [partnerId] as a Cubism combined pair (2D pad), or unlinks them. */
    fun setParameterLink(horizontalId: String, partnerId: String, linked: Boolean) {
        applyRigStructure(
            "link",
            "parameter",
            horizontalId,
            kotlinx.serialization.json.buildJsonObject {
                put("partner_id", kotlinx.serialization.json.JsonPrimitive(partnerId))
                put("linked", kotlinx.serialization.json.JsonPrimitive(linked))
            },
        )
    }
	internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
	internal val pipeline = PSD2LivePipeline()
	private val preferences by lazy { AppPreferences.userNodeForPackage(PSD2LiveViewModel::class.java) }
	internal var workspaceBackend: WorkspaceBackend? = null
    private val projectLifecycle by lazy {
        ProjectLifecycleController({ _state.value }, { updateState(it) },
            { workspaceBackend?.hasUnsavedChanges() == true }, ::flushEditorFields, ::saveProjectNow, scope)
    }
    var confirmUnsavedChanges: (() -> Int)?
        get() = projectLifecycle.confirmUnsavedChanges
        set(value) { projectLifecycle.confirmUnsavedChanges = value }
    fun withSavedChanges(action: () -> Unit) = projectLifecycle.withSavedChanges(action)
    private fun withSavedChangesOrCancel(onCancel: () -> Unit, action: () -> Unit) = projectLifecycle.withSavedChangesOrCancel(onCancel, action)
    internal val queuedProjectSave: Boolean? get() = projectLifecycle.queuedProjectSave
    fun requestProjectSave(saveAs: Boolean = false) = projectLifecycle.requestProjectSave(saveAs)
    internal fun runQueuedProjectSave() = projectLifecycle.runQueuedProjectSave()
    fun clearProjectSaveError() = projectLifecycle.clearProjectSaveError()
    fun cancelProjectLocation() = projectLifecycle.cancelProjectLocation()
    fun saveProjectTo(path: Path) = projectLifecycle.saveProjectTo(path)

    internal suspend fun saveProjectNow(path: Path? = null): String {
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

    private suspend fun executeUserProject(
        action: suspend (io.github.psd2live.application.WorkspaceProjectLifecycle) -> WorkspaceMutationResult,
        discardRejectedDraft: Boolean = false,
    ): WorkspaceMutationResult {
        val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
        awaitProjectDrafts(workspace, discardRejectedDraft)
        // Discard follows the edit already in flight, just like source imports. Freeze the open
        // boundary after that edit, instead of racing its eventual commit with archive loading.
        if (discardRejectedDraft) _state.first { !it.workspaceEditBusy && !it.editorDraftBusy }
        val expected = workspace.snapshot()
        return withContext(io.github.psd2live.application.WorkspaceExecution(
            expected.projectId, expected.state, MutationAuthor.USER)) { action(workspace) }
    }

    private suspend fun awaitProjectDrafts(workspace: WorkspaceBackend, discardRejectedDraft: Boolean) {
        try { workspace.awaitEditorDrafts() }
        catch (failure: Exception) {
            // Awaiting a cancelled draft also throws CancellationException while this caller is
            // still active. Discard may leave that draft behind; cancelling this operation must stop it.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!discardRejectedDraft) throw failure
        }
    }
    internal suspend fun openProjectNow(path: Path, discardUnsaved: Boolean = false) =
        executeUserProject({ it.openProjectAt(path.toAbsolutePath().normalize(), discardUnsaved) },
            discardRejectedDraft = discardUnsaved)

    private var openingProjectJob: Job? = null
    internal suspend fun awaitOpeningProject() { openingProjectJob?.join() }
    private var recomputePreviewJob: Job? = null
    private var historyCompactionJob: Job? = null
    private var historySizeRefreshJob: Job? = null

    /** Pluggable bridge for detecting and converting legacy v1/v2 `.psd2live` projects to v3. */
    var legacyMigrationBridge: LegacyProjectMigrationBridge = DefaultLegacyProjectMigrationBridge

    /** Pluggable bridge for non-blocking history compaction actions (repack/prune/squash/shallow save). */
    var historyCompactionBridge: HistoryCompactionActionBridge = DefaultHistoryCompactionActionBridge

    fun openProject(path: Path) {
        if (openingProjectJob?.isActive == true) return
        val normalized = path.toAbsolutePath().normalize()
        val holder = instanceRegistry?.findInstanceHoldingProject(normalized)
        if (holder != null) {
            updateState { it.copy(projectConflictPrompt = ProjectConflictPromptState(normalized, holder)) }
            return
        }
        openProjectUnchecked(normalized)
    }

    private fun openProjectUnchecked(path: Path) {
        if (openingProjectJob?.isActive == true) return
        withSavedChanges {
            if (openingProjectJob?.isActive == true) return@withSavedChanges
            openingProjectJob = scope.launch {
                try {
                    val legacyVersion = withContext(Dispatchers.IO) { legacyMigrationBridge.detectLegacyVersion(path) }
                    if (legacyVersion != null) {
                        val normalized = path.toAbsolutePath().normalize()
                        val isV3Solidification = legacyVersion == io.github.psd2live.project.ProjectFormatV3.VERSION
                        if (openingProjectJob === coroutineContext[Job]) openingProjectJob = null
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
                        return@launch
                    }
                    val generation = _state.value.projectOpenGeneration
                    openProjectNow(path, discardUnsaved = true)
                    val openedGeneration = _state.value.projectOpenGeneration
                    if (openedGeneration != generation) {
                        leaveStartPage()
                    }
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

    fun dismissProjectConflict() {
        updateState { it.copy(projectConflictPrompt = null) }
    }

    fun focusConflictingInstance() {
        val prompt = _state.value.projectConflictPrompt ?: return
        updateState { it.copy(projectConflictPrompt = null) }
        focusRunningInstance(prompt.owner)
    }

    fun openConflictingProjectAsCopy() {
        val prompt = _state.value.projectConflictPrompt ?: return
        updateState { it.copy(projectConflictPrompt = null) }
        if (openingProjectJob?.isActive == true) return
        withSavedChanges {
            if (openingProjectJob?.isActive == true) return@withSavedChanges
            openingProjectJob = scope.launch {
                try {
                    val workspace = workspaceBackend as? DesktopWorkspace ?: return@launch
                    val generation = _state.value.projectOpenGeneration
                    executeUserProject({ workspace.openProjectAsCopy(prompt.file, discardUnsaved = true) }, discardRejectedDraft = true)
                    if (_state.value.projectOpenGeneration != generation) leaveStartPage()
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

    fun focusRunningInstance(instance: io.github.psd2live.application.RunningInstanceInfo) {
        if (instance.isCurrent) return
        scope.launch(Dispatchers.IO) {
            val focused = io.github.psd2live.application.InstanceIpcClient.requestFocus(instance)
            if (!focused) {
                instanceRegistry?.refresh()
            }
        }
    }

    fun launchNewWindow() {
        scope.launch(Dispatchers.IO) {
            val launched = io.github.psd2live.ui.utils.AppLauncher.launchNewWindow()
            if (!launched) {
                updateState { it.copy(errorMessage = tr("app.newWindowFailed")) }
            }
        }
    }

    fun dismissLegacyMigrationPrompt() {
        val prompt = _state.value.legacyMigrationPrompt ?: return
        recomputePreviewJob?.cancel()
        recomputePreviewJob = null
        if (prompt.inProgress) {
            openingProjectJob?.cancel()
            openingProjectJob = null
        }
        updateState { it.copy(legacyMigrationPrompt = null) }
    }

    fun keepUntrustedPluginsMaterialized() {
        if (trustingEmbeddedPluginsJob?.isActive == true) return
        (workspaceBackend as? DesktopWorkspace)?.keepUntrustedPluginsMaterialized()
        updateState { it.copy(untrustedPluginPrompt = null) }
    }

    fun trustPendingEmbeddedPlugins() {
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

    fun convertAndOpenLegacyProject(keepBackup: Boolean) {
        executeLegacyMigration(io.github.psd2live.migration.ProjectMigrationPath.LOSSLESS_SOLIDIFY, keepBackup)
    }

    fun executeLegacyMigration(
        path: io.github.psd2live.migration.ProjectMigrationPath,
        keepBackup: Boolean,
    ) {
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

    fun dismissHistoryCompactionBanner() {
        updateState { it.copy(historyCompactionBannerDismissedGeneration = it.projectOpenGeneration) }
    }

    fun triggerHistoryCompaction(action: HistoryCompactionAction, shallowTargetPath: Path? = null) {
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

    fun refreshProjectStorageLedger() {
        val cur = _state.value
        refreshProjectHistorySizeAsync(cur.projectFile?.let(Path::of), cur.projectOpenGeneration)
    }

    private val historyInspectLock = java.util.concurrent.locks.ReentrantLock()

    private fun refreshProjectHistorySizeAsync(projectFile: Path?, generation: Long) {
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
    internal fun installProjectState(state: PSD2LiveState, expected: PSD2LiveState? = null, dirty: Boolean = false,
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
    internal fun applySourceImport(expected: PSD2LiveState, document: io.github.psd2live.project.WorkspaceDocument,
                                   preview: RigPreviewModel, path: Path?, projectId: String) {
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

    internal fun applyCmo3Import(expected: PSD2LiveState, document: io.github.psd2live.project.WorkspaceDocument,
                               preview: RigPreviewModel, path: Path, projectId: String, replacing: Boolean) =
        applyImportedSource(expected, document, preview, path, path.fileName.toString(), projectId, replacing,
            tr("cmo3.imported", path.fileName.toString()))

    /** Domain reading, generation and history belong to the application; the GUI only projects a prepared import. */
    private fun applyImportedSource(expected: PSD2LiveState, document: io.github.psd2live.project.WorkspaceDocument,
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
    private fun mirrorInstalled(document: io.github.psd2live.project.WorkspaceDocument?) {
        val state = _state.value
        shownDocument = (document ?: state.analysis?.let { WorkspaceStateCodec.document(state) })?.let { state.projectOpenGeneration to it }
        discardEditorSessionDrafts()
    }
    private val pendingProjectSaves = java.util.concurrent.atomic.AtomicInteger()
    internal fun projectSaveStarted() { pendingProjectSaves.incrementAndGet(); updateState { it.copy(projectSaving = true, projectSaveError = null) } }
    internal fun projectSaveFailed(failure: Throwable, captured: PSD2LiveState) {
        val saving = pendingProjectSaves.decrementAndGet() > 0
        reportProjectSaveFailure(failure, captured, saving)
    }
    private fun reportProjectSaveFailure(failure: Throwable, captured: PSD2LiveState, saving: Boolean) {
        updateState { current ->
            if (current.projectId != captured.projectId || current.projectOpenGeneration != captured.projectOpenGeneration) {
                current.copy(projectSaving = saving)
            } else current.copy(projectSaving = saving, projectDirty = true, projectSaveError = workspaceFailureMessage(failure),
                logEntries = current.logEntries.appendingLog(listOf(AppLogEntry(source = LogSource.EDITOR, level = LogLevel.ERROR,
                    tag = "Project", message = tr("log.project.saveFailed", workspaceFailureMessage(failure))))))
        }
    }
    internal fun projectSaveFinished(path: Path, headId: String, captured: PSD2LiveState,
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
    internal fun markProjectAuxiliaryChanged() { updateState { it.copy(projectDirty = true, projectEditVersion = it.projectEditVersion + 1, projectAuxiliaryVersion = it.projectAuxiliaryVersion + 1) } }
    /**
     * Open field sessions, so a slider drag or a half-typed value commits once rather than per sample or
     * per keystroke. See [EditorFieldSessions].
     */
    internal val editorSessions = EditorFieldSessions { commitEditorChange() }
    private var editorDraftCount = 0
    /** Settings switches made while a field session is open; the draft replays them through the settings intent. */
    private val editorSettingsIntents = mutableListOf<kotlinx.serialization.json.JsonObject>()
    private var editorDraftHasDocumentEdits = false
    /** Settings the open session's draft gave up to another author's commit; they keep that value when it commits. */
    private val editorYieldedSettings = mutableSetOf<String>()
    /** Settings that commits changed while the open session held settings switches to replay. */
    private val editorTouchedSettings = mutableSetOf<String>()
    /** The last commit shown, by project load: the runtime document the editor's untouched fields mirror. */
    internal var shownDocument: Pair<Long, io.github.psd2live.project.WorkspaceDocument>? = null
    private class EditorSessionHold(val intents: List<kotlinx.serialization.json.JsonObject>, val yielded: Set<String>,
                                    val effects: List<Pair<kotlinx.serialization.json.JsonObject, suspend () -> Unit>>, val documentEdits: Boolean)
    private data class TakenDraft(val current: PSD2LiveState, val draft: io.github.psd2live.application.WorkspaceEditorDraft,
                                  val expected: io.github.psd2live.project.WorkspaceProjectSnapshot,
                                  val intents: List<kotlinx.serialization.json.JsonObject>, val effects: List<suspend () -> Unit>,
                                  val settingsOnly: Boolean)
    /** What each switch of the session does to the preview once it commits, by the changes it made. */
    private val editorSettingsEffects = mutableListOf<Pair<kotlinx.serialization.json.JsonObject, suspend () -> Unit>>()

    private fun beginEditorSession(token: String) {
        if (!editorSessions.anyOpen) {
            synchronized(stateLock) {
                editorSettingsIntents.clear(); editorSettingsEffects.clear(); editorDraftHasDocumentEdits = false
                editorYieldedSettings.clear(); editorTouchedSettings.clear()
            }
        }
        editorSessions.begin(token)
    }

    fun beginEditorGesture() = beginEditorSession(SLIDER_SESSION)
    fun endEditorGesture() = editorSessions.end(SLIDER_SESSION)

	/**
	 * A slider or pose drag. Its samples are the authored pose every view shows at once, held as one pending
	 * change; release commits that change once, cancel withdraws it.
	 */
	private data class ParameterScrub(
		val generation: Long,
		val workspaceId: String,
		val expectedState: String,
		val pending: PendingPose,
		val overrides: Map<ParameterId, Float> = emptyMap(),
		val autoKey: kotlinx.serialization.json.JsonObject? = null,
		val poseTarget: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
	)

	private val poseQueue = WorkspacePoseQueue()

	/** [workspaceId]'s pending changes in order; [after] skips those up to the commit being projected. */
	private fun pendingPoseValues(generation: Long, workspaceId: String, after: Long? = null): Map<ParameterId, Float> =
		poseQueue.values(generation, workspaceId, after)

	private fun pendingPoseValues(current: PSD2LiveState) = pendingPoseValues(current.projectOpenGeneration, current.activeWorkspace.id)

	/** Removes [commit]'s change once it is projected and returns what stays shown over the committed pose. */
	private fun consumePendingPose(generation: Long, workspaceId: String, commit: Long?): Map<ParameterId, Float> =
		poseQueue.consume(generation, workspaceId, commit)

	/**
	 * [state] advanced through the editor drafts queued before the pose (a settings switch committing, say): those
	 * are the user's own earlier edits, so the pose follows them rather than conflicting. Anything else since then
	 * leaves [state] as it is, and the commit conflicts as before.
	 */
	private suspend fun settledPoseState(state: String): String {
		val projectId = _state.value.projectId ?: return state
		val drafts = workspaceBackend as? io.github.psd2live.application.WorkspaceEditorDraftPort ?: return state
		return try { drafts.settleEditorDrafts(projectId, state) }
		catch (failure: Exception) { if (failure is kotlinx.coroutines.CancellationException) throw failure; state }
	}

	private fun ownPoseLineage(expected: String): String = poseQueue.lineage(expected)

	private fun publishPoseCommitBusy() {
		val busy = poseQueue.busy
		updateState { if (it.poseCommitBusy == busy) it else it.copy(poseCommitBusy = busy) }
		if (!busy && !_state.value.canvasEditBusy) runQueuedProjectSave()
	}

	/** Registers a change that a gesture fills in sample by sample before it is submitted. */
	private fun openPendingPose(): PendingPose = synchronized(stateLock) {
		val current = _state.value
		poseQueue.open(current.projectOpenGeneration, current.activeWorkspace.id, emptyMap(), registerEmpty = true)
	}

	/** Shows [values] at once as the authored pose of the active workspace and holds them until their commit lands. */
	private fun showPendingPose(values: Map<ParameterId, Float>): PendingPose = synchronized(stateLock) {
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
	private fun commitPose(pending: PendingPose, expected: String,
		commit: suspend (String) -> kotlinx.serialization.json.JsonObject,
		onCommitted: (kotlinx.serialization.json.JsonObject) -> Unit = {}): kotlinx.coroutines.Deferred<Boolean> {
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
	private fun projectWorkspacePose(generation: Long, workspaceId: String, values: Map<ParameterId, Float>,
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
	private fun discardPendingPose(pending: PendingPose) {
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
	private fun restoreCommittedPose(pending: PendingPose, message: String) {
		val reopened = _state.value.projectOpenGeneration != pending.generation
		val committed = if (reopened) null else runCatching { workspaceBackend?.authoredPose(pending.workspaceId) }.getOrNull()
		synchronized(stateLock) {
			poseQueue.discard(pending.generation, pending.workspaceId)
			if (reopened) return
			if (committed != null) projectWorkspacePose(pending.generation, pending.workspaceId, committed.values, committed.locked)
			updateState { it.copy(statusText = message) }
		}
	}

	@Volatile private var parameterScrub: ParameterScrub? = null
	/** A durable change [updateState] held back while the scrub ran; see [flushScrubDurableChange]. Under [stateLock]. */
	private var scrubDurableChange = false
	private val parameterScrubValues = mutableStateMapOf<ParameterId, Float>()
	private var _parameterScrubActive by mutableStateOf(false)
	val parameterScrubActive: Boolean get() = _parameterScrubActive || motionEditor.scrubbing

	fun parameterScrubValueOf(id: ParameterId): Float? = parameterScrubValues[id]

	fun beginParameterScrub() {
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

	fun endParameterScrub() {
		commitParameterScrub()
		editorSessions.end(SLIDER_SESSION)
	}

	fun endIkTargetScrub(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) {
		commitParameterScrub(kotlinx.serialization.json.buildJsonObject { put("ik_target", ikTargetRequest(id, target)) })
		editorSessions.end(SLIDER_SESSION)
	}
	fun cancelParameterScrub() {
		parameterScrub?.let { discardPendingPose(it.pending) }
		parameterScrub = null; parameterScrubValues.clear(); _parameterScrubActive = false
		livePoseChannel.clearScrubValues()
		io.github.psd2live.render.SkiaGpu.requestAllRedraws()
		flushScrubDurableChange()
		editorSessions.end(SLIDER_SESSION)
	}

	/** Tells the workspace of the durable change a finished scrub held back, with the state as it is now. */
	private fun flushScrubDurableChange() {
		val state = synchronized(stateLock) {
			if (!scrubDurableChange) return
			scrubDurableChange = false
			_state.value
		}
		(workspaceBackend as? DesktopWorkspace)?.projectPresentationChanged(state)
	}
	private fun ikTargetRequest(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) = kotlinx.serialization.json.buildJsonObject {
		put("bone_id", id)
		put("point", target?.let { kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(it.x), kotlinx.serialization.json.JsonPrimitive(it.y))) } ?: kotlinx.serialization.json.JsonNull)
		target?.let { put("enabled", it.enabled) }
	}
	internal fun editIkTarget(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) {
		submitParameterValues(emptyMap(), currentWorkspaceState() ?: return,
			kotlinx.serialization.json.buildJsonObject { put("ik_target", ikTargetRequest(id, target)) })
	}
	internal fun editBoneIk(id: String, settings: io.github.psd2live.document.SkeletonIkSettings) {
		submitParameterValues(emptyMap(), currentWorkspaceState() ?: return,
			kotlinx.serialization.json.buildJsonObject { putJsonObject("bone_ik") { put("bone_id", id); put("settings", settings.toJson()) } })
	}
	internal fun poseGestureTarget(id: String, x: Float, y: Float, ik: Boolean) {
		parameterScrub = parameterScrub?.copy(poseTarget = kotlinx.serialization.json.buildJsonObject {
			put("bone_id", id); put("target", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(x), kotlinx.serialization.json.JsonPrimitive(y)))); put("ik", ik)
		})
	}

	private fun commitParameterScrub(extras: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())) {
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

    /** Brackets one text/number field's editing session; [token] has to match the paired `end`. */
    fun beginEditorField(token: String) = beginEditorSession(token)

    /**
     * Ends a field session and records whatever it was holding.
     *
     * The edit is recorded before the session closes: closing it can ask the workspace to record an
     * editor change, and the object edit is the one that has to land first.
     */
    internal fun beginEditorSessionInternal(token: String) = beginEditorSession(token)
    internal fun editorChangedInternal(summary: String? = null) = editorChanged(summary)
    internal fun schedulePreviewRebuildInternal() = schedulePreviewRebuild()

    fun endEditorField(token: String) {
        sceneHierarchy.flushPendingRigEdit(token)
        editorSessions.end(token)
    }

    /** Closes every open field session so a save or a window close sees the value just typed. */
    fun flushEditorFields() {
		canvasGestures.flush()
		commitParameterScrub()
		editorSessions.flush()
		commitMotionKeyField()
	}

    private fun editorChanged(summary: String? = null) {
        val backend = workspaceBackend
        val taken = synchronized(stateLock) {
            editorDraftHasDocumentEdits = true
            if (editorSessions.anyOpen) null else takeEditorChangeLocked(backend)
        }
        if (taken != null && backend != null) submitTakenEditorChange(backend, taken, summary)
    }

    private fun takeEditorChangeLocked(backend: WorkspaceBackend?): TakenDraft? {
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

    private fun submitTakenEditorChange(
        backend: WorkspaceBackend,
        taken: TakenDraft,
        summary: String? = null,
    ): kotlinx.coroutines.Deferred<WorkspaceMutationResult> {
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

    internal fun commitEditorChange(summary: String? = null): kotlinx.coroutines.Deferred<WorkspaceMutationResult>? {
        val backend = workspaceBackend
        // The session's switches, what they yielded, what commits touched meanwhile, the draft and the commit it
        // mirrors are read in one section: a commit shown in between would otherwise go unrecorded.
        val taken = synchronized(stateLock) { takeEditorChangeLocked(backend) } ?: return null
        return submitTakenEditorChange(backend!!, taken, summary)
    }
    internal fun installSavedProjectData(expected: PSD2LiveState, before: io.github.psd2live.project.WorkspaceAuxiliaryData,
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

    internal fun editSavedProjectData(edit: io.github.psd2live.application.WorkspaceAuxiliaryEdit) {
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

    fun editHistoryAnnotation(id: String, title: String, note: String, hidden: Boolean) {
        editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.PutAnnotation(id, HistoryAnnotation(title, note, hidden)))
    }
    fun undoHistory() = stepHistory { history ->
        history.nodes.firstOrNull { it.id == history.headNodeId }?.parentId
    }
    fun redoHistory() = stepHistory { history ->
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
    private fun stepHistory(choose: (WorkspaceHistorySnapshot) -> String?) {
        if (_state.value.workspaceEditBusy) return
        checkoutHistorySelection { history -> history?.let(choose) }
    }
    fun setHistoryView(zoom: Float, x: Float, y: Float, search: String, showHidden: Boolean) {
        updateState { if (it.historyZoom == zoom && it.historyPanX == x && it.historyPanY == y && it.historySearch == search && it.historyShowHidden == showHidden) it
            else it.copy(historyZoom = zoom, historyPanX = x, historyPanY = y, historySearch = search, historyShowHidden = showHidden) }
    }

    /** Switches the history tree between the compact run view and the full per-node view. */
    fun setHistoryCompressed(compressed: Boolean) {
        updateState { if (it.historyCompressed == compressed) it else it.copy(historyCompressed = compressed) }
    }
    fun setHierarchyView(width: Float = _state.value.hierarchyWidth, collapsed: Boolean = _state.value.hierarchyCollapsed, search: String = _state.value.hierarchySearch) {
        val clampedWidth = width.coerceIn(100f, 600f)
        updateState { current ->
            val hidden = current.activeWorkspace.hiddenModules.toMutableSet().apply {
                // The skeleton tab shares the hierarchy's dock, so the two collapse together.
                if (collapsed) { add("hierarchy"); add("skeleton") } else { remove("hierarchy"); remove("skeleton") }
            }
            val layoutChanged = current.hierarchyWidth != clampedWidth || current.activeWorkspace.hiddenModules != hidden
            val searchChanged = current.hierarchySearch != search
            if (!layoutChanged && !searchChanged) current
            else current.copy(
                hierarchyWidth = clampedWidth,
                hierarchySearch = search,
            ).updateActiveWorkspace { it.copy(hiddenModules = hidden) }
        }
    }

    fun setHierarchySearch(search: String) {
        updateState {
            if (it.hierarchySearch == search) it
            else it.copy(hierarchySearch = search)
        }
    }
    fun setDrawOrderRulerWidth(width: Float, min: Float = 14f, max: Float = 100f) {
        val clamped = width.coerceIn(min, max)
        updateState {
            if (it.drawOrderRulerWidth == clamped) it
            else it.copy(drawOrderRulerWidth = clamped)
        }
    }

    fun setInspectorCollapsed(collapsed: Boolean) {
        updateState { current ->
            val hidden = current.activeWorkspace.hiddenModules.toMutableSet().apply {
                if (collapsed) addAll(INSPECTOR_DOCK_MODULES) else removeAll(INSPECTOR_DOCK_MODULES)
            }
            if (current.activeWorkspace.hiddenModules == hidden) current
            else current.updateActiveWorkspace { it.copy(hiddenModules = hidden) }
        }
    }

	fun requestSelectDockModule(moduleId: String) {
		updateState { it.copy(requestedDockModule = moduleId) }
	}

	fun clearDockModuleRequest() {
		updateState {
			if (it.requestedDockModule == null) it else it.copy(requestedDockModule = null)
		}
	}
    /**
     * Cameras a canvas holds locally and has not written yet (a wheel zoom waiting for the wheel to settle,
     * a pan still in flight), by [pendingCameraKey]. A mode or workspace switch folds them into the same
     * update, so the view neither jumps back nor loses the zoom when the viewport goes away first.
     */
    private val pendingCanvasCameras = java.util.concurrent.ConcurrentHashMap<String, TabCamera>()

    private fun pendingCameraKey(generation: Long, workspaceId: String, canvasId: String) = "$generation/$workspaceId/$canvasId"

    /** The camera [canvasId] shows but has not yet written with [setCanvasView]. */
    internal fun notePendingCanvasCamera(generation: Long, workspaceId: String, canvasId: String, camera: TabCamera) {
        pendingCanvasCameras[pendingCameraKey(generation, workspaceId, canvasId)] = camera
    }

    /** Takes [workspaceId]'s unwritten cameras out of the pending map; [withPendingCameras] applies them. */
    internal fun takePendingCameras(state: PSD2LiveState, workspaceId: String): Map<String, TabCamera> {
        val prefix = "${state.projectOpenGeneration}/$workspaceId/"
        val taken = mutableMapOf<String, TabCamera>()
        val iterator = pendingCanvasCameras.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.startsWith(prefix)) {
                taken[entry.key.removePrefix(prefix)] = entry.value
                iterator.remove()
            } else if (!entry.key.startsWith("${state.projectOpenGeneration}/")) iterator.remove()
        }
        return taken
    }

    internal fun PSD2LiveState.withPendingCameras(workspaceId: String, cameras: Map<String, TabCamera>): PSD2LiveState =
        if (cameras.isEmpty()) this else updateWorkspace(workspaceId) { workspace ->
            workspace.copy(canvases = workspace.canvases.map { canvas ->
                val camera = cameras[canvas.id]
                if (camera == null) canvas else canvas.updateSession { it.copy(camera = camera) }
            })
        }

    fun setCanvasView(
        zoom: Float, x: Float, y: Float,
        canvasId: String = _state.value.activeCanvas.id,
        mode: CanvasMode? = null,
    ) {
        val snapshot = _state.value
        pendingCanvasCameras.remove(pendingCameraKey(snapshot.projectOpenGeneration, snapshot.activeWorkspace.id, canvasId))
        val camera = TabCamera(zoom, x, y)
        // Writing back the camera the canvas already has must not dirty the project or wake every panel.
        val unchanged = snapshot.activeWorkspace.canvases.firstOrNull { it.id == canvasId }
            ?.let { it.session(mode ?: it.mode).camera == camera } == true
        if (unchanged) return
        updateState { current ->
            if (current.activeWorkspace.canvases.none { it.id == canvasId }) current
            else current.updateActiveWorkspace { workspace ->
                workspace.copy(
                    canvases = workspace.canvases.map { canvas ->
                        if (canvas.id == canvasId) canvas.updateSession(mode ?: canvas.mode) {
                            it.copy(camera = camera)
                        } else canvas
                    },
                )
            }
        }
    }

	/** Unsaved edits the last run left behind when it was killed; the window asks once whether to restore them. */
	internal val recoveryOffer = kotlinx.coroutines.flow.MutableStateFlow<SessionRecovery.Session?>(null)

	/** Restores [session]'s edits as an unsaved project; see [DesktopWorkspace.restoreSession]. */
	internal fun restoreRecoveredSession(session: SessionRecovery.Session) {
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

	internal fun discardRecoveredSession() {
		val offered = recoveryOffer.value
		recoveryOffer.value = null
		val recovery = (workspaceBackend as? DesktopWorkspace)?.sessionRecovery
		if (offered != null) recovery?.forget(offered) else recovery?.forget()
	}

    internal fun projectSaveFeedback(state: PSD2LiveState) = projectSaveFeedback(state,
        workspaceBackend?.stateToken(), workspaceBackend?.hasUnsavedChanges() == true, editorSessions.anyOpen)

    private var persistenceObservation: Job? = null
    private var embeddedPluginTrustObservation: Job? = null
    private var externalOnlyPluginObservation: Job? = null
    private var trustingEmbeddedPluginsJob: Job? = null
    private var instanceRegistry: io.github.psd2live.application.AppInstanceRegistry? = null
    private var instanceRegistryObservation: Job? = null
    private var instanceProjectSyncObservation: Job? = null

    internal fun attachInstanceRegistry(registry: io.github.psd2live.application.AppInstanceRegistry) {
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

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
    fun retryRecoveryPersistence() { workspaceBackend?.retryPersistence() }

	fun attachWorkspace(workspace: WorkspaceBackend) {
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
		runCatching {
			val snapshot = workspace.history()
			updateState { it.copy(historySnapshot = snapshot, projectDirty = it.projectDirty || (it.historySnapshot != null && it.historySnapshot.headNodeId != snapshot.headNodeId), projectEditVersion = it.projectEditVersion + if (it.historySnapshot?.headNodeId != snapshot.headNodeId) 1 else 0) }
		}
	}

	var lastExportDirectory: String?
		get() = runCatching { preferences.get(PREF_LAST_EXPORT_DIR, null) }.getOrNull()?.takeIf(String::isNotBlank)
		private set(value) {
			runCatching {
				if (value.isNullOrBlank()) preferences.remove(PREF_LAST_EXPORT_DIR)
				else preferences.put(PREF_LAST_EXPORT_DIR, value.trim())
			}
		}

	internal val _state = MutableStateFlow(PSD2LiveState(statusText = tr("status.ready")))
	val state: StateFlow<PSD2LiveState> = _state.asStateFlow()
	private val _uiState = mutableStateOf(_state.value)
	/** Same document [state] publishes, readable as Compose snapshot state so one frame cannot mix two copies. */
	val uiState: State<PSD2LiveState> get() = _uiState
	private val _sdkFrame = MutableStateFlow<PreviewFrame?>(null)
	val sdkFrame: StateFlow<PreviewFrame?> = _sdkFrame.asStateFlow()
    private val renderCoordinator = WorkspaceRenderCoordinator()
    private var sdkSourceModel: RigPreviewModel? = null
    private var sdkDisplayModel: RigPreviewModel? = null
    private val _layoutAnimationPreview = MutableStateFlow<LayoutAnimationPresentation?>(null)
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
    fun releaseCanvasFrame(renderKey: String) {
        clearPointer(renderKey)
        renderCoordinator.remove(renderKey)
        sdkSession.removeView(renderKey)
    }

	private var previewRebuildJob: Job? = null
	/** Changed under [stateLock] when a rebuild is scheduled or an editor draft takes over the preview. */
	private var previewRebuildToken = 0L
	private val previewMeshSettingsOverrides = mutableMapOf<String, MeshSettings>()
	private var previewMeshSettingsBaseline: RigPreviewModel? = null
	private var motionJob: Job? = null
	internal var processActiveMotion: String? by mutableStateOf(null)
	@Volatile internal var processFrameValues: Map<ParameterId, Float> = emptyMap()
	@Volatile internal var processPlaybackActive = false
	@Volatile internal var processPointerActive = false
	/** Shared by the animation panel and the animation editor. Initialized before [startMotionLoop]. */
	internal val motionEditor = MotionEditorState()
	private var activeWorkJob: Job? = null

	private val canvasPointers = mutableMapOf<String, Pair<Float, Float>>()
	private var pointerOwner: String? = null
	internal var pointerActive = false
	private var pointerX = 0f
	private var pointerY = 0f
	private var lastTick = System.nanoTime()
	private var lastSdkParameterPublishNanos = 0L
	private var lastSdkParameterCanvasId: String? = null
	internal fun refreshSdkSession(preview: RigPreviewModel) = synchronized(stateLock) {
		if (_state.value.previewModel !== preview) return@synchronized
		val display = _layoutAnimationPreview.value?.forState(_state.value) ?: preview
		invalidateSdkModel(preview, display)
		if (renderCoordinator.claimModelLoad(_state.value.previewLive)) sdkSession.load(display, renderCoordinator.presentation)
	}

	private fun invalidateSdkModel(source: RigPreviewModel, display: RigPreviewModel) {
		if (source !== display || sdkSourceModel !== sdkDisplayModel) {
			_sdkFrame.value = null
			renderCoordinator.clearFrames()
		}
		sdkSourceModel = source
		sdkDisplayModel = display
		val capturedAt = System.nanoTime()
		val origin = runCatching { workspaceBackend?.captureTextures()?.presentationOrigin(source) }.getOrNull()
		// Drafts without a matching committed capture still reject stale frames, but cannot report revision latency.
		val token = io.github.psd2live.util.PresentationToken(origin?.revision, origin?.state, capturedAt, observation = origin?.observation)
		renderCoordinator.invalidateModel(token)
	}

	internal fun ensureSdkSessionLoaded() = synchronized(stateLock) {
		val current = _state.value
		val preview = current.previewModel ?: return@synchronized
		val display = _layoutAnimationPreview.value?.forState(current) ?: preview
		if (sdkDisplayModel !== display) invalidateSdkModel(preview, display)
		if (renderCoordinator.claimModelLoad(current.previewLive)) sdkSession.load(display, renderCoordinator.presentation)
	}

	internal fun acceptSdkFrame(frame: PreviewFrame, nowNanos: Long = System.nanoTime()) {
		val current = state.value
		val canvas = if (frame.viewId.isNotEmpty()) findPreviewCanvasByViewId(current, frame.viewId) else null
		if (frame.viewId.isNotEmpty() && (canvas == null || !renderCoordinator.contains(frame.viewId))) return
		val animationEnabled = canvas?.presentation?.animationEnabled ?: current.animationEnabled
		if (!current.previewLive || frame.animationEnabled != (animationEnabled && !current.meshOnly)) return

		// The image and information overlays follow their own view's frame stream. Publishing every
		// frame through the document state makes every dock and every other canvas recompose.
		if (!renderCoordinator.publish(frame)) return
		if (canvas == null || canvas.id == current.activeCanvas.id) {
			_sdkFrame.value = frame
		}
		// The pose and the ready status publish together, so a software tick that checks the status under the
		// same lock either clears the pose before this frame sets it or sees the frame and leaves it.
		synchronized(stateLock) {
			if (canvas == null || canvas.id == current.previewControlCanvas().id) publishLivePose(current, frame)
			val activeAnimatedCanvas = canvas != null && canvas.id == current.previewControlCanvas().id &&
				animationEnabled && !current.meshOnly
			val canvasSwitched = lastSdkParameterCanvasId != frame.viewId
			val periodicPublish = !io.github.psd2live.render.SkiaGpu.hasActiveCompositor() &&
				(nowNanos - lastSdkParameterPublishNanos >= SDK_PARAMETER_PUBLISH_INTERVAL_NANOS)
			val publishParameters = activeAnimatedCanvas && (canvasSwitched || periodicPublish)
			if (publishParameters) {
				lastSdkParameterCanvasId = frame.viewId
				lastSdkParameterPublishNanos = nowNanos
			}
			frame.interactiveSnapshot?.let { snap ->
				if (nowNanos - lastInteractiveHudNanos >= 50_000_000L || snap.eventLabel != interactiveSnapshot?.eventLabel) {
					lastInteractiveHudNanos = nowNanos
					val prev = interactiveSnapshot
					val hudChanged = prev == null ||
						prev.hoveredHitAreaId != snap.hoveredHitAreaId ||
						prev.hoveredHitAreaName != snap.hoveredHitAreaName ||
						prev.hoveredMeshId != snap.hoveredMeshId ||
						prev.hoveredTouchPolicy != snap.hoveredTouchPolicy ||
						prev.hoveredOccluded != snap.hoveredOccluded ||
						prev.grabActive != snap.grabActive ||
						(snap.grabActive && kotlin.math.abs(prev.grabTension - snap.grabTension) >= 0.005f) ||
						prev.surfaceId != snap.surfaceId ||
						prev.surfaceOccluded != snap.surfaceOccluded ||
						prev.surfaceClicks != snap.surfaceClicks ||
						(snap.surfaceId != null && (
							kotlin.math.abs(prev.surfaceUvX - snap.surfaceUvX) >= 0.005f ||
								kotlin.math.abs(prev.surfaceUvY - snap.surfaceUvY) >= 0.005f
							)) ||
						prev.eventLabel != snap.eventLabel ||
						prev.graphInputs != snap.graphInputs ||
						prev.stateMachines != snap.stateMachines
					if (hudChanged) {
						interactiveSnapshot = snap
					}
				}
			}
			if (publishParameters || current.sdkStatus != "ready") {
				val applyStatus = {
					updateState { latest ->
						if (canvas == null || latest.activeWorkspace.id != current.activeWorkspace.id ||
							latest.previewControlCanvas().id != canvas.id || !previewFrameMatchesState(latest, frame.animationEnabled)) {
							if (latest.sdkStatus == "ready") latest else latest.copy(sdkStatus = "ready")
						} else {
							val values = if (publishParameters) parameterValuesAfterPreviewFrame(latest, frame.parameters)
								else latest.previewParameterValues
							if (latest.sdkStatus == "ready" && values == latest.previewParameterValues) latest
							else latest.copy(sdkStatus = "ready", previewParameterValues = values)
						}
					}
				}
				if (io.github.psd2live.render.SkiaGpu.isInsideRenderTurn()) {
					javax.swing.SwingUtilities.invokeLater(applyStatus)
				} else {
					applyStatus()
				}
			}
		}
	}

	private var cachedCoveredAuthoredRef: Map<ParameterId, Float>? = null
	private var cachedCoveredKeyArray: Array<ParameterId>? = null
	private var cachedCoveredResult: Boolean = false

	private fun isAuthoredCoveredBy(authored: Map<ParameterId, Float>, incoming: io.github.psd2live.rig.model.ParameterFloatMap): Boolean {
		if (authored.isEmpty()) return true
		if (cachedCoveredAuthoredRef === authored && cachedCoveredKeyArray === incoming.keyArray) {
			return cachedCoveredResult
		}
		val covered = incoming.coversAll(authored)
		cachedCoveredAuthoredRef = authored
		cachedCoveredKeyArray = incoming.keyArray
		cachedCoveredResult = covered
		return covered
	}

	/** The frame's pose for the panels: all of it while animating, the pointer's look while paused. */
	private fun publishLivePose(current: PSD2LiveState, frame: PreviewFrame) {
		val panel = current.previewPanelState()
		val tracked = canvasPointers[frame.viewId] != null && panel.mouseTrackingEnabled && !current.meshOnly && current.activeWorkspace.pose?.authoringPose != true
		val swinging = pausedPhysics
		setLivePose(when {
			frame.animationEnabled -> {
				val incoming = frame.parameters
				if (panel.parameterValues.isEmpty() ||
					(incoming is io.github.psd2live.rig.model.ParameterFloatMap && isAuthoredCoveredBy(panel.parameterValues, incoming))
				) {
					incoming
				} else {
					HashMap<ParameterId, Float>((panel.parameterValues.size + incoming.size) * 2).apply {
						putAll(panel.parameterValues)
						putAll(incoming)
					}
				}
			}
			tracked || swinging.isNotEmpty() -> {
				val locked = panel.lockedParameters
				val out = HashMap<ParameterId, Float>(16)
				for ((k, v) in frame.parameters) {
					if (k !in locked && ((tracked && k in POINTER_POSE_PARAMETERS) || k in swinging)) {
						out[k] = v
					}
				}
				out
			}
			else -> emptyMap()
		})
	}

	/** Toggles Preview-only physics playback without mutating project presets or modifier stack. */
	fun setPreviewPhysicsEnabled(enabled: Boolean) {
		if (_state.value.previewPhysicsEnabled == enabled) return
		updateState { it.copy(previewPhysicsEnabled = enabled) }
		if (!enabled) {
			pausedPhysics = emptyMap()
			if (!(_state.value.animationEnabled || _state.value.mouseTrackingEnabled)) {
				liveFramePose = emptyMap()
				setLivePose(emptyMap())
			}
		}
	}

	/** Whether Interactive Preview sandbox mode is active on preview canvases. */
	var previewInteractiveEnabled by mutableStateOf(false)
		private set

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
		private set

	private var lastInteractiveHudNanos: Long = 0L

	fun setPreviewInteractive(enabled: Boolean) {
		if (previewInteractiveEnabled == enabled) return
		if (enabled && io.github.psd2live.core.P2lrtPreviewSession.runtimeAvailable) {
			AppSettings.previewAdvanced = true
			if (sdkSession.active != PreviewBackend.P2LRT) {
				selectPreviewBackend(PreviewBackend.P2LRT)
			}
		}
		previewInteractiveEnabled = enabled
		if (!enabled) {
			interactiveSnapshot = null
		} else {
			sdkSession.sendInteractive(
				io.github.psd2live.core.PreviewInteractiveCommand.SetOverlayFlags(
					previewInteractiveShowColliders,
					previewInteractiveShowBounds,
				),
			)
		}
	}

	fun sendInteractiveCommand(command: io.github.psd2live.core.PreviewInteractiveCommand, viewId: String = "") {
		sdkSession.sendInteractive(command, viewId)
	}

	private val _previewBackend = MutableStateFlow(PreviewBackend.P2LRT)
	/** The runtime that draws the preview canvases: p2lrt by default, or Cubism comparison when selected and installed. */
	val previewBackend: StateFlow<PreviewBackend> = _previewBackend.asStateFlow()

	private val sdkSession: PreviewSessions = run {
        io.github.psd2live.application.RenderPreviewBridge.install()
        PreviewSessions(
        onFrame = { frame -> acceptSdkFrame(frame) },
		onStatus = { status ->
			if (status != "ready") { _sdkFrame.value = null; renderCoordinator.clearFrames() }
			updateState { it.copy(sdkStatus = status) }
			if (status == "ready") logPreviewRenderPath()
		},
		onBackend = { backend -> previewBackendChanged(backend) },
	) }
	private var loggedPreviewPath: String? = null

	private fun previewBackendChanged(backend: PreviewBackend) {
		_sdkFrame.value = null
		renderCoordinator.clearFrames()
		_previewBackend.value = backend
		sdkSession.cubismFailure?.let { reason ->
			addLog(tr("log.preview.cubismUnavailable", reason), level = LogLevel.WARNING, tag = "Render")
		}
	}

	/** Says once per change how the preview's frames reach the window. */
	private fun logPreviewRenderPath() {
		val path = "${sdkSession.active.name.lowercase()} · ${sdkSession.renderPath ?: return}"
		if (path == loggedPreviewPath) return
		loggedPreviewPath = path
		addLog(tr("log.renderer.preview", path), level = if (path.contains("readback")) LogLevel.WARNING else LogLevel.INFO, tag = "Render")
	}

	/** Switches the preview runtime; the loaded model plays on it at once. */
	fun selectPreviewBackend(backend: PreviewBackend) {
		AppSettings.previewBackend = backend
		sdkSession.select(backend)
		_previewBackend.value = sdkSession.active
	}

	/** Installs a user-downloaded Cubism SDK (`.zip`, directory or Core shared library) and optionally activates Cubism preview. */
	fun installCubismSdk(source: Path, activatePreview: Boolean = true): Result<io.github.psd2live.core.CubismSdkInstaller.Status> =
		runCatching {
			val status = io.github.psd2live.core.CubismSdkInstaller.install(source)
			addLog(
				tr("log.cubism.installed", status.versionText ?: "unknown", status.libraryPath?.toString().orEmpty()),
				level = LogLevel.INFO,
				tag = "Cubism",
			)
			if (activatePreview || AppSettings.previewBackend == PreviewBackend.CUBISM) {
				selectPreviewBackend(PreviewBackend.CUBISM)
			}
			status
		}.onFailure { err ->
			addLog(
				tr("log.cubism.installFailed", err.message ?: err.javaClass.simpleName),
				level = LogLevel.ERROR,
				tag = "Cubism",
			)
		}

	/** Removes the user-installed Cubism SDK from `~/.psd2live/cubism` and falls back to `p2lrt` if needed. */
	fun removeCubismSdk(): io.github.psd2live.core.CubismSdkInstaller.Status {
		val next = io.github.psd2live.core.CubismSdkInstaller.remove()
		if (!next.installed && _previewBackend.value == PreviewBackend.CUBISM) {
			selectPreviewBackend(PreviewBackend.P2LRT)
		}
		return next
	}

	/** Installs FFmpeg from a local archive, folder, or executable into `~/.psd2live/ffmpeg`. */
	fun installFfmpeg(source: Path): Result<io.github.psd2live.core.FfmpegInstaller.Status> =
		runCatching {
			val status = io.github.psd2live.core.FfmpegInstaller.install(source)
			addLog(
				tr("log.ffmpeg.installed", status.versionText ?: "unknown", status.executablePath?.toString().orEmpty()),
				level = LogLevel.INFO,
				tag = "FFmpeg",
			)
			status
		}.onFailure { err ->
			addLog(
				tr("log.ffmpeg.installFailed", err.message ?: err.javaClass.simpleName),
				level = LogLevel.ERROR,
				tag = "FFmpeg",
			)
		}

	/** Downloads and installs FFmpeg in the background, honoring saved proxy and GitHub mirror settings. */
	fun startFfmpegDownload() {
		if (io.github.psd2live.core.FfmpegInstaller.downloadStateFlow.value.active) return
		scope.launch(Dispatchers.IO) {
			val network = runCatching { textureEnhance.configStore.load() }.getOrNull()
			val result = runCatching {
				io.github.psd2live.core.FfmpegInstaller.downloadAndInstall(
					proxyUrl = network?.httpProxy,
					customMirrorPrefix = network?.customMirrorPrefix,
				)
			}
			withContext(Dispatchers.Main) {
				result.onSuccess { status ->
					addLog(
						tr("log.ffmpeg.installed", status.versionText ?: "unknown", status.executablePath?.toString().orEmpty()),
						level = LogLevel.INFO,
						tag = "FFmpeg",
					)
				}.onFailure { err ->
					if (err !is java.io.InterruptedIOException) {
						addLog(
							tr("log.ffmpeg.installFailed", err.message ?: err.javaClass.simpleName),
							level = LogLevel.ERROR,
							tag = "FFmpeg",
						)
					}
				}
			}
		}
	}

	/** Cancels an active FFmpeg download, if any. */
	fun cancelFfmpegDownload() {
		io.github.psd2live.core.FfmpegInstaller.cancelDownload()
	}

	/** Removes user-installed FFmpeg files under `~/.psd2live/ffmpeg`, keeping any system `PATH` installation intact. */
	fun removeFfmpeg(): io.github.psd2live.core.FfmpegInstaller.Status =
		io.github.psd2live.core.FfmpegInstaller.remove()

	fun setInputPath(path: String) {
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
	internal suspend fun openExternalFile(path: String) {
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
						val isV3Solidification = legacyVersion == io.github.psd2live.project.ProjectFormatV3.VERSION
						updateState {
							it.copy(
								legacyMigrationPrompt = LegacyMigrationPromptState(
									file = target,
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
									legacyMigrationBridge.previewRecomputeArchive(target)
								}
								updateState { current ->
									val active = current.legacyMigrationPrompt ?: return@updateState current
									if (active.file != target) current
									else current.copy(
										legacyMigrationPrompt = active.copy(
											recomputePreview = preview,
											recomputePreviewLoading = false,
										),
									)
								}
							}
						}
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

	fun openRecentFile(path: String) {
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

	fun forgetRecentFile(path: String) {
		AppSettings.forgetRecentFile(path)
		updateState { it.copy(recentFiles = AppSettings.recentFiles()) }
	}

	fun clearRecentFiles() {
		AppSettings.clearRecentFiles()
		updateState { it.copy(recentFiles = AppSettings.recentFiles()) }
	}

	/** Stores the field as typed: trimming here would fight the text field mid-edit. Readers trim. */
	fun setOutputPath(path: String) {
		val trimmed = path.trim()
		if (trimmed.isNotBlank()) {
			lastExportDirectory = trimmed
		}
		if (path == _state.value.outputPath) return
		updateState { it.copy(outputPath = path) }
	}

	/**
	 * The export folder [output] names, or null after reporting why not. A relative path would resolve against the
	 * app's working directory, which is nowhere the user chose, so it is refused like the MCP export refuses it.
	 */
	private fun exportDirectoryOf(output: String): Path? {
		val path = runCatching { Path.of(output) }.getOrNull()
		if (path == null || !path.isAbsolute) {
			updateState { it.copy(errorMessage = tr("dialog.outputAbsolute", output)) }
			return null
		}
		return path.normalize()
	}

	fun setAtlasSize(size: Int) {
		val minRequired = _state.value.minRequiredAtlasSize()
		val validSize = maxOf(size, minRequired)
		updateState {
			val derived = io.github.psd2live.document.atlas.AtlasPackConfig.fromLegacyScalars(
				rawPageSize = validSize,
				rawSafetyMarginPx = it.atlas.config.safetyMarginPx,
			)
			val nextAtlas = if (it.atlas.config.pageSize == derived.pageSize) it.atlas
				else it.atlas.copy(config = it.atlas.config.copy(pageSize = derived.pageSize))
			it.copy(atlasSize = validSize, atlas = nextAtlas)
		}
		schedulePreviewRebuild()
		editorChanged()
	}

	/** Applies the global mesh defaults in one rebuild (panel “no selection” mode). */
	fun setGlobalMeshSettings(settings: MeshSettings) {
        workspaceBackend?.takeUnless { editorSessions.anyOpen }?.let { workspace ->
            val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
            runWorkspaceCommand { state -> port.updateProjectSettings(state, kotlinx.serialization.json.buildJsonObject {
                put("meshOuterMargin", settings.outerMargin.coerceIn(0f, 32f)); put("meshEdgeMode", settings.edgeMode.name)
                put("meshEdgeWidth", settings.edgeWidth.coerceIn(0.5f, 32f)); put("meshMaxEdgeDistance", settings.maxEdgeDistance.coerceIn(1.5f, 128f))
                put("meshSpacing", settings.maxEdgeDistance.toInt().coerceIn(16, 128)); put("meshInteriorDensity", settings.interiorDensity.coerceIn(6f, 256f))
                put("meshFillAlgorithm", settings.fillAlgorithm.name); put("meshSuppressBoundaryDiagonals", settings.suppressBoundaryDiagonals)
                put("meshFillParameters", io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeFillParameters(settings.fillParameters))
                put("meshWrap", settings.wrap.coerceIn(io.github.psd2live.core.MeshWrap.range))
            }) }
            return
        }
		updateState {
			it.copy(
				meshOuterMargin = settings.outerMargin.coerceIn(0f, 32f),
				meshEdgeMode = settings.edgeMode,
				meshEdgeWidth = settings.edgeWidth.coerceIn(0.5f, 32f),
				meshMaxEdgeDistance = settings.maxEdgeDistance.coerceIn(1.5f, 128f),
				meshSpacing = settings.maxEdgeDistance.toInt().coerceIn(16, 128),
				meshInteriorDensity = settings.interiorDensity.coerceIn(6f, 256f),
				meshFillAlgorithm = settings.fillAlgorithm,
				meshSuppressBoundaryDiagonals = settings.suppressBoundaryDiagonals,
				meshFillParameters = settings.fillParameters,
				meshWrap = settings.wrap.coerceIn(io.github.psd2live.core.MeshWrap.range),
			)
		}
		schedulePreviewRebuild()
		editorChanged()
	}

	/** Switches what every mesh length is measured in; the meshes are rebuilt like any global mesh change. */
	fun setMeshUnits(units: io.github.psd2live.document.MeshUnits) {
		if (state.value.meshUnits == units) return
        workspaceBackend?.takeUnless { editorSessions.anyOpen }?.let { workspace ->
            val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
            runWorkspaceCommand { state -> port.updateProjectSettings(state,
                kotlinx.serialization.json.buildJsonObject { put("meshUnits", units.name) }) }
            return
        }
		updateState { it.copy(meshUnits = units) }
		schedulePreviewRebuild()
		editorChanged()
	}

	/** Switches what mesh outlines are traced from; the meshes are rebuilt like any global mesh change. */
	fun setMeshTrace(trace: io.github.psd2live.document.MeshTrace) {
		if (state.value.meshTrace == trace) return
        workspaceBackend?.takeUnless { editorSessions.anyOpen }?.let { workspace ->
            val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
            runWorkspaceCommand { state -> port.updateProjectSettings(state,
                kotlinx.serialization.json.buildJsonObject { put("meshTrace", trace.name) }) }
            return
        }
		updateState { it.copy(meshTrace = trace) }
		schedulePreviewRebuild()
		editorChanged()
	}

	/** Switches whether meshes cover every pixel with any alpha; the meshes are rebuilt like any global mesh change. */
	fun setMeshAlphaCoverage(enabled: Boolean) {
		if (state.value.meshAlphaCoverage == enabled) return
        workspaceBackend?.takeUnless { editorSessions.anyOpen }?.let { workspace ->
            val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
            runWorkspaceCommand { state -> port.updateProjectSettings(state,
                kotlinx.serialization.json.buildJsonObject { put("meshAlphaCoverage", enabled) }) }
            return
        }
		updateState { it.copy(meshAlphaCoverage = enabled) }
		schedulePreviewRebuild()
		editorChanged()
	}

	fun setPartMeshSettings(layerId: String, settings: MeshSettings) {
		clearMeshSettingsPreviewState(layerId)
        workspaceBackend?.let { workspace ->
            val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
            runWorkspaceCommand { state -> port.setLayerMeshSettings(state, layerId, meshSettingFields(settings), false) }
            return
        }
		updateState { it.copy(meshOverrides = it.meshOverrides + (layerId to settings)) }
		schedulePreviewRebuild()
	    editorChanged()
	}

	fun resetPartMeshSettings(layerId: String) {
		clearMeshSettingsPreviewState(layerId)
        workspaceBackend?.let { workspace ->
            val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
            runWorkspaceCommand(after = { offerMeshSplitAfterMeshSettings(layerId) }) { state -> port.setLayerMeshSettings(state, layerId, null, true) }
            return
        }
		updateState { it.copy(meshOverrides = it.meshOverrides - layerId) }
		schedulePreviewRebuild()
	    editorChanged()
		scope.launch { previewRebuildJob?.join(); offerMeshSplitAfterMeshSettings(layerId) }
	}

	fun previewPartMeshSettings(layerId: String, settings: MeshSettings) {
		val changed = synchronized(stateLock) {
			if (previewMeshSettingsOverrides[layerId] == settings) false else {
				if (previewMeshSettingsOverrides.isEmpty()) previewMeshSettingsBaseline = _state.value.previewModel
				previewMeshSettingsOverrides[layerId] = settings
				true
			}
		}
		if (changed) schedulePreviewRebuild()
	}

	fun cancelPartMeshSettingsPreview(layerId: String) {
		var removed = false
		val baseline = synchronized(stateLock) {
			if (previewMeshSettingsOverrides.remove(layerId) != null) removed = true
			if (previewMeshSettingsOverrides.isEmpty()) {
				previewMeshSettingsBaseline.also { previewMeshSettingsBaseline = null }
			} else null
		}
		if (!removed) return
		if (baseline != null) {
			previewRebuildJob?.cancel()
			updateState {
				it.copy(
					previewModel = baseline,
					analysis = baseline.analysis,
					rigEdits = baseline.config.rigEdits,
					progress = 1f,
					statusText = tr("status.layerChangesApplied"),
					errorMessage = null,
				)
			}
			refreshSdkSession(baseline)
		} else {
			schedulePreviewRebuild()
		}
	}

	fun confirmPartMeshSettingsPreview(layerId: String, settings: MeshSettings) {
        workspaceBackend?.let { workspace ->
            cancelPartMeshSettingsPreview(layerId)
            val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
            runWorkspaceCommand(after = { offerMeshSplitAfterMeshSettings(layerId) }) { state ->
                port.setLayerMeshSettings(state, layerId, meshSettingFields(settings), false)
            }
            return
        }
		val currentPreview = _state.value.previewModel
		val previewIsReady = synchronized(stateLock) {
			val ready = previewMeshSettingsOverrides[layerId] == settings &&
				currentPreview?.config?.meshOverrides?.get(layerId) == settings
			previewMeshSettingsOverrides.remove(layerId)
			if (previewMeshSettingsOverrides.isEmpty()) previewMeshSettingsBaseline = null
			ready
		}
		if (previewIsReady && currentPreview != null) {
			updateState {
				it.copy(
					meshOverrides = it.meshOverrides + (layerId to settings),
					rigEdits = currentPreview.config.rigEdits,
				)
			}
			editorChanged()
			offerMeshSplitAfterMeshSettings(layerId)
		} else {
			setPartMeshSettings(layerId, settings)
			scope.launch { previewRebuildJob?.join(); offerMeshSplitAfterMeshSettings(layerId) }
		}
	}

	private fun clearMeshSettingsPreviewState(layerId: String) {
		synchronized(stateLock) {
			previewMeshSettingsOverrides.remove(layerId)
			if (previewMeshSettingsOverrides.isEmpty()) previewMeshSettingsBaseline = null
		}
	}

    fun setHeadStrength(strength: Float) = editPresetSettings(buildJsonObject { put("headStrength", strength.coerceIn(0f, 4f)) })

    fun setBodyStrength(strength: Float) = editPresetSettings(buildJsonObject { put("bodyStrength", strength.coerceIn(0f, 4f)) })

    fun setRigTuning(id: String, value: Float) = editPresetSettings(buildJsonObject {
        put("rigTuning", io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeRigTuning(_state.value.rigTuning.with(id, value)))
    })

    /** Puts the rig values [ids] back to their defaults. */
    fun resetRigTuning(ids: List<String>) = editPresetSettings(buildJsonObject {
        val defaults = io.github.psd2live.document.settings.RigTuning()
        val reset = ids.fold(_state.value.rigTuning) { t, id -> t.with(id, defaults.toMap().getValue(id)) }
        put("rigTuning", io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeRigTuning(reset))
    })

    private fun editRig(change: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = editPresetSettings(buildJsonObject {
        putJsonObject(io.github.psd2live.document.settings.WorkspaceSettingsCodec.RIG, change)
    })

    /** Switches the rig module [id] on or off; the modules that build on it go with it ([io.github.psd2live.document.settings.RigModules.dependents]). */
    fun setRigModule(id: String, on: Boolean) = editRig {
        putJsonObject("modules") {
            putJsonObject(id) { put("on", on) }
            if (!on) io.github.psd2live.document.settings.RigModules.dependents(id).forEach { putJsonObject(it.id) { put("on", false) } }
        }
    }

    fun setRigModuleValue(id: String, knob: String, value: Float) = editRig {
        val range = requireNotNull(io.github.psd2live.document.settings.RigModules.module(id)?.knob(knob)).range
        putJsonObject("modules") { putJsonObject(id) { putJsonObject("values") { put(knob, value.coerceIn(range)) } } }
    }

    /**
     * Starts the head turn from the style [index] (0 the default, then [io.github.psd2live.core.fit.TurnStyle.PRESETS]):
     * every other value of `face.depth-turn` goes back to its default, so the style shows as it is.
     */
    fun applyTurnStyle(index: Int) = editRig {
        val module = io.github.psd2live.document.settings.RigModules.FACE_DEPTH_TURN
        putJsonObject("modules") { putJsonObject(module.id) { putJsonObject("values") {
            for (knob in module.knobs) put(knob.id, if (knob.id == "style") index.toFloat().coerceIn(knob.range) else knob.default)
        } } }
    }

    /** Builds [area] with the base [id], at the values it had if it already did. */
    fun setRigBase(area: String, id: String) = editRig { putJsonObject("bases") { putJsonObject(area) { put("base", id) } } }

    fun setRigBaseValue(area: String, knob: String, value: Float) = editRig {
        val base = _state.value.recipe.base(area)
        val range = requireNotNull(base.knob(knob)).range
        putJsonObject("bases") { putJsonObject(area) { put("base", base.id); putJsonObject("values") { put(knob, value.coerceIn(range)) } } }
    }

    /**
     * Switches every module on or off at once, as one history step: [on] lists those to keep on. A module's values stay
     * as they were.
     */
    fun setRigModules(on: Set<String>) = editRig {
        putJsonObject("modules") {
            for (module in io.github.psd2live.document.settings.RigModules.modules) putJsonObject(module.id) { put("on", module.id in on) }
        }
    }

    /**
     * Moves [feature]'s [handle] to ([move] canvas pixels from where the fit put it), or returns it there when null: one
     * change of the rig recipe, one history step ([io.github.psd2live.document.settings.FeatureHandles]).
     */
    fun moveFeatureHandle(feature: String, handle: String, move: Pair<Float, Float>?) = editRig {
        putJsonObject("moves") {
            putJsonObject(feature) {
                if (move == null) put(handle, kotlinx.serialization.json.JsonNull)
                else put(handle, kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(move.first)); add(kotlinx.serialization.json.JsonPrimitive(move.second))
                })
            }
        }
    }

    /** Puts every handle of [features] back where the art's fit put it, as one history step. */
    fun resetFeatureMoves(features: Collection<String>) = editRig {
        putJsonObject("moves") { for (feature in features) put(feature, kotlinx.serialization.json.JsonNull) }
    }

    /** A project saved before rig modules builds with the newest bases and every module from now on. */
    fun upgradeRig() = editRig {}

    /** Every area back on its default base and every module on at its defaults. */
    fun resetRig() = editRig {
        putJsonObject("bases") { io.github.psd2live.document.settings.RigModules.areas.forEach { put(it.id, kotlinx.serialization.json.JsonNull) } }
        putJsonObject("modules") { io.github.psd2live.document.settings.RigModules.modules.forEach { put(it.id, kotlinx.serialization.json.JsonNull) } }
    }

    fun setRigModulesExpanded(expanded: Boolean) = updateState { it.copy(rigModulesExpanded = expanded) }

    /** Opens or folds one area's card in the rig modules folder. */
    fun toggleRigArea(area: String) = updateState {
        it.copy(rigAreasExpanded = if (area in it.rigAreasExpanded) it.rigAreasExpanded - area else it.rigAreasExpanded + area)
    }

	fun setTexturePadding(padding: Int) {
		val clamped = padding.coerceIn(0, 32)
		updateState {
			val nextAtlas = if (it.atlas.config.safetyMarginPx == clamped) it.atlas
				else it.atlas.copy(config = it.atlas.config.copy(safetyMarginPx = clamped))
			it.copy(texturePadding = clamped, atlas = nextAtlas)
		}
		schedulePreviewRebuild()
	    editorChanged()
	}

	fun setAlphaThreshold(threshold: Int) {
		updateState { it.copy(alphaThreshold = threshold.coerceIn(0, 255)) }
		schedulePreviewRebuild()
	    editorChanged()
	}

    fun setMouthOutlineEnabled(enabled: Boolean) = editPresetSettings(buildJsonObject { put("mouthOutlineEnabled", enabled) })

    fun setMouthShapeCurve(shape: String, curve: io.github.psd2live.document.MouthCurve) {
        require(shape in io.github.psd2live.document.MouthCurve.presets + "custom")
        editPresetSettings(buildJsonObject {
            put("mouthShape", shape)
            putJsonArray("mouthCurve") { curve.points.forEach { point ->
                add(buildJsonObject { put("x", point.x); put("y", point.y) })
            } }
        })
    }

    fun setMouthThickness(thickness: Float) = editPresetSettings(buildJsonObject { put("mouthThickness", thickness.coerceIn(0.5f, 8f)) })
    fun setSeeThroughBrows(enabled: Boolean) = editPresetSettings(buildJsonObject { put("seeThroughBrows", enabled) })
    fun setSeeThroughEyes(enabled: Boolean) = editPresetSettings(buildJsonObject { put("seeThroughEyes", enabled) })
    fun setSeeThroughOpacity(opacity: Float) = editPresetSettings(buildJsonObject {
        put("seeThroughOpacity", opacity.coerceIn(io.github.psd2live.core.SeeThroughLayers.OPACITY_RANGE))
    })

    fun setMouthColor(color: Int?) {
        require(color == null || color in 0..0xFFFFFF)
        editPresetSettings(buildJsonObject { put("mouthColor", color?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull) })
    }

    /** All preset controls project settings patches; only the application prepares the rig and releases poses. */
    private fun editPresetSettings(changes: kotlinx.serialization.json.JsonObject, after: suspend () -> Unit = {}) {
        val backend = workspaceBackend
        var shouldRebuildPreview = false
        var taken: TakenDraft? = null
        synchronized(stateLock) {
            val current = _state.value
            val settings = io.github.psd2live.application.WorkspaceSettingsIntent.patchSettings(
                WorkspaceStateCodec.settings(current), changes, current.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL)
            if (settings == WorkspaceStateCodec.settings(current)) return
            editorSettingsIntents.add(changes)
            editorSettingsEffects.add(changes to after)
            updateState { WorkspaceStateCodec.decode(settings, it) }
            if (editorSessions.anyOpen) {
                shouldRebuildPreview = true
            } else {
                taken = takeEditorChangeLocked(backend)
            }
        }
        val pending = taken
        if (shouldRebuildPreview) {
            schedulePreviewRebuild()
        } else if (pending != null && backend != null) {
            submitTakenEditorChange(backend, pending, "Updated model presets")
        }
    }


	/** Awaited form of [editPresetSettings] for a sequence that must see the commit; false when not applicable. */
	private suspend fun applySettingsIntentNow(changes: kotlinx.serialization.json.JsonObject): Boolean {
		val workspace = workspaceBackend?.takeUnless { editorSessions.anyOpen || _state.value.workspaceEditBusy } ?: return false
		val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
		val expected = workspace.snapshot()
		val projectId = expected.projectId ?: return false
		val settled = workspace.settleEditorDrafts(projectId, expected.state)
		withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(projectId, settled, MutationAuthor.USER)) {
			port.updateProjectSettings(settled, changes)
		}
		return true
	}

    fun setMeshOnly(enabled: Boolean) = editPresetSettings(buildJsonObject { put("meshOnly", enabled) }) {
        if (enabled) { resetPreviewPhysics(); stopProcessMotion() }
    }

    fun setFeatureDisplacementEnabled(enabled: Boolean) = editPresetSettings(buildJsonObject { put("featureDisplacementEnabled", enabled) })

    fun setMotionBasic(enabled: Boolean) = editPresetSettings(buildJsonObject { put("motionBasic", enabled) }) {
        if (!enabled) closePresetGroupMotion(skeleton = false)
    }

    /** Closes the editor on, and stops, a generated motion of the group just switched off. */
    private fun closePresetGroupMotion(skeleton: Boolean) {
        val names = MotionClips.BUILTIN_NAMES.filter { MotionClips.isSkeletonPreset(it) == skeleton }
        if (names.any { motionEditor.clipId == MotionEditorState.presetClipId(it) }) closeMotionEditorClip()
        if (names.any { it.equals(processActiveMotion, ignoreCase = true) }) stopProcessMotion()
    }

    fun setMotionIdle(enabled: Boolean) = editPresetSettings(buildJsonObject { put("motionIdle", enabled) })

    fun setMotionBlink(enabled: Boolean) = editPresetSettings(buildJsonObject { put("motionBlink", enabled) })

    fun setMotionNod(enabled: Boolean) {
        if (!enabled) stopProcessMotion("nod")
        editPresetSettings(buildJsonObject { put("motionNod", enabled) }) { if (enabled) triggerMotion("Nod") }
    }

    fun setMotionShake(enabled: Boolean) {
        if (!enabled) stopProcessMotion("shake")
        editPresetSettings(buildJsonObject { put("motionShake", enabled) }) { if (enabled) triggerMotion("Shake") }
    }

    fun setMotionSkeleton(enabled: Boolean) = editPresetSettings(buildJsonObject { put("motionSkeleton", enabled) }) {
        if (!enabled) closePresetGroupMotion(skeleton = true)
    }

    fun setGeneratePhysics(enabled: Boolean) = editPresetSettings(buildJsonObject { put("generatePhysics", enabled) }) {
        if (!enabled) resetPreviewPhysics()
    }

	fun setPhysicsFrontHair(enabled: Boolean) = setPresetPhysics(PhysicsGenerator.FRONT_HAIR_ID, enabled)
	fun setPhysicsBackHair(enabled: Boolean) = setPresetPhysics(PhysicsGenerator.BACK_HAIR_ID, enabled)
	fun setPhysicsEyeJelly(enabled: Boolean) = setPresetPhysics(PhysicsGenerator.EYE_JELLY_ID, enabled)

	private fun setPresetPhysics(id: String, enabled: Boolean) {
		submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Enabled(id, enabled))
	}

	// region Physics groups

	private var physicsCatalogCache: Pair<List<Any?>, List<PhysicsGroup>>? = null

	/** Every physics group of the current model, as export sees it; see [PhysicsCatalog.groups]. */
	fun physicsGroups(state: PSD2LiveState = _state.value): List<PhysicsGroup> {
		val model = state.previewModel ?: return emptyList()
		if (state.rigEdits.modifierStack != null) return PhysicsCatalog.groups(model, model.config.copy(rigEdits = state.rigEdits))
		val externalAtlas = state.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL
		val key = listOf(model.analysis, model.rig.puppet, state.rigEdits.interiorEffects, state.rigEdits.physicsEdits, state.rigEdits.disabledPhysicsIds, state.rigEdits.physicsOrder,
			state.rigEdits.skeleton, state.rigEdits.swingEdits, state.physicsFrontHair, state.physicsBackHair, state.physicsEyeJelly,
			state.hairSimulationFront, state.hairSimulationBack, externalAtlas, model.config.recipe)
		physicsCatalogCache?.let { (k, groups) -> if (k == key) return groups }
		val groups = PhysicsCatalog.groups(if (externalAtlas) PhysicsGenerator.Presets(false, false, false)
			else PhysicsGenerator.Presets.present(model.analysis, model.config),
			PhysicsGenerator.Presets(state.physicsFrontHair, state.physicsBackHair, state.physicsEyeJelly),
			state.rigEdits, model.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }, model.rig.puppet)
		physicsCatalogCache = key to groups
		return groups
	}

	/** Makes [edit] the version of its group; a slider drag inside a gesture commits once. */
	fun putPhysicsGroup(edit: RigPhysicsEdit) {
		submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Put(edit))
	}

	fun setPhysicsGroupEnabled(id: String, enabled: Boolean) {
		submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Enabled(id, enabled))
	}

	/** Deletes a user group, or returns a replaced generated one to its generated values. */
	fun removePhysicsGroup(id: String) {
		if (_state.value.rigEdits.physicsEdits.none { it.id == id }) return
		submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Delete(id))
	}

	/** Adds a new pendulum, a copy of [from] without its outputs when given, and returns its ID. */
	fun createPhysicsGroup(from: RigPhysicsEdit? = null, onCreated: (String) -> Unit = {}) {
		submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Create(
			from?.let { tr("physics.copyName", it.name) } ?: tr("physics.newName"), from?.id), onCreated)
	}

	/** Moves [id] [by] places in the evaluation order. */
	fun movePhysicsGroup(id: String, by: Int) = submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Move(id, by))

	/** The project's one frame rate, [RigEditOverlay.UNLIMITED_FPS] for the display's: preview, parameters and physics. */
	fun setProjectFps(fps: Int) = submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Fps(fps))

	/** Sets each output's scale so the swing measured in [peaks] just reaches its parameter's end. */
	fun fitPhysicsScales(id: String, peaks: Map<Int, Float>) {
		submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.FitObserved(id, peaks.toMap()))
	}

	fun applyPhysicsPreset(id: String, preset: io.github.psd2live.core.PhysicsPresets.Preset) {
		submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Preset(id, preset))
	}

	/** Imports a physics3.json's groups as user groups and returns the first one's ID. */
	fun importPhysics(path: String, onCreated: (String) -> Unit = {}) {
		val port: io.github.psd2live.application.WorkspacePhysicsPort = workspaceBackend ?: return
		var report: kotlinx.serialization.json.JsonObject? = null
		runWorkspaceCommand(after = {
			val imported = report?.get("imported")?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
			addLog(tr("physics.import.done", imported.size, java.nio.file.Path.of(path).fileName), tag = "Physics")
			report?.get("disabled")?.jsonArray?.takeIf { it.isNotEmpty() }?.let { disabled ->
				addLog(tr("physics.import.disabled", disabled.joinToString { it.jsonPrimitive.content }), level = LogLevel.WARNING, tag = "Physics")
			}
			report?.get("missing_parameters")?.jsonObject?.forEach { (group, missing) ->
				addLog(tr("physics.import.missing", group, missing.jsonArray.joinToString { it.jsonPrimitive.content }), level = LogLevel.WARNING, tag = "Physics")
			}
			imported.firstOrNull()?.let(onCreated)
		}) { state ->
			val result = port.importPhysics(path, state); report = result.second; result.first
		}
	}

	private fun submitPhysicsIntent(intent: io.github.psd2live.application.WorkspacePhysicsIntent, onCreated: (String) -> Unit = {}) {
		val workspace = workspaceBackend ?: return
		if (editorSessions.anyOpen && intent !is io.github.psd2live.application.WorkspacePhysicsIntent.Create) {
			val current = _state.value
			val model = current.previewModel ?: return
			val prepared = runCatching {
				val document = WorkspaceStateCodec.document(current)
				val operation = io.github.psd2live.application.WorkspacePhysicsIntents.operation(document, model, intent)
				io.github.psd2live.application.WorkspacePhysicsEdits.apply(operation, document, model)
			}.getOrElse { failure -> setErrorMessage(failure.message); return }
			updateState { it.copy(rigEdits = prepared.rigEdits,
				generatePhysics = prepared.settings["generatePhysics"]?.jsonPrimitive?.boolean ?: it.generatePhysics,
				physicsFrontHair = prepared.settings["physicsFrontHair"]?.jsonPrimitive?.boolean ?: it.physicsFrontHair,
				physicsBackHair = prepared.settings["physicsBackHair"]?.jsonPrimitive?.boolean ?: it.physicsBackHair,
				physicsEyeJelly = prepared.settings["physicsEyeJelly"]?.jsonPrimitive?.boolean ?: it.physicsEyeJelly) }
			scheduleRuntimeBundleUpdate()
			editorChanged()
			return
		}
		val port: io.github.psd2live.application.WorkspacePhysicsPort = workspace
		var created: String? = null
		runWorkspaceCommand(after = { created?.let(onCreated) }) { state ->
			val result = port.editPhysics(intent, state)
			created = result.second["created"]?.jsonPrimitive?.content
			result.first
		}
	}

	/** Rest values for the outputs of [ids] (every group when null) so a switched-off group lets go. */
	private fun physicsRestValues(state: PSD2LiveState, overlay: RigEditOverlay, ids: Set<String>? = null): Map<ParameterId, Float> {
		val parameters = state.previewModel?.rig?.puppet?.parameters?.associateBy { it.id.raw } ?: return emptyMap()
		return physicsGroups(state.copy(rigEdits = overlay)).filter { ids == null || it.id in ids }
			.flatMap { it.setting.outputParameters }.mapNotNull { parameters[it] }
			.filter { it.id !in state.lockedParameters }.associate { it.id to it.default }
	}

	// endregion

	// region Authored motions

	val motionClips: List<MotionClip> get() = MotionCatalog.entries(_state.value.rigEdits)

	/**
	 * The clip the editor has open, if it still exists (an undo can remove it). A generated motion opens as
	 * its override once edited, else as its tracks as its settings make them (see [MotionEditorState.presetClipId]).
	 */
	fun editingMotionClip(state: PSD2LiveState = _state.value): MotionClip? {
		val id = motionEditor.clipId ?: return null
		MotionEditorState.presetOf(id)?.let { return presetMotionClip(state, it) }
		return MotionCatalog.entries(state.rigEdits).firstOrNull { it.id == id }
	}

	private class PresetClip(val name: String, val skeleton: io.github.psd2live.document.SkeletonSpec?, val settings: MotionPresetSettings, val clip: MotionClip,
		val renames: Map<String, String>)
	@Volatile private var presetClipCache: PresetClip? = null

	/** [name] as the editor and the playback see it; null once deleted or when the rig cannot play it. */
	internal fun presetMotionClip(state: PSD2LiveState, name: String): MotionClip? {
		val settings = (state.rigEdits.motionPresets[name] ?: MotionPresetSettings())
			.copy(natural = state.previewModel?.config?.let(MotionPresetSettings::natural) == true)
		if (settings.deleted || !state.motionPresetGroupOn(name)) return null
		MotionClips.overrideOf(state.rigEdits.motionClips, name)?.let { return it }
		val skeleton = state.rigEdits.skeleton
		// The idle expands its poses onto the bones; the editor reads it every frame while it plays.
		val renames = emptyMap<String, String>()
		presetClipCache?.takeIf { it.name == name && it.skeleton === skeleton && it.settings == settings && it.renames == renames }?.let { return it.clip }
		val clip = MotionPresets.clip(MotionEditorState.presetClipId(name), name, skeleton, settings, renames).takeIf { it.curves.isNotEmpty() }
		if (clip != null) presetClipCache = PresetClip(name, skeleton, settings, clip, renames)
		return clip
	}

	fun motionPresetSettings(name: String): MotionPresetSettings = _state.value.rigEdits.motionPresets[name] ?: MotionPresetSettings()

	private fun editMotionPreset(name: String, action: String, values: Map<String, Float> = emptyMap(), disabled: Boolean? = null) {
		val state = currentWorkspaceState() ?: return
		val request = kotlinx.serialization.json.buildJsonObject {
			put("builtin", name); put("action", action)
			if (values.isNotEmpty()) putJsonObject("values") { values.forEach { (id, value) -> put(id, value) } }
			disabled?.let { put("disabled", it) }
		}
		saveDocumentEdits(state, "Edit generated motion", listOf(io.github.psd2live.application.WorkspaceDocumentOperation("motion_preset", request))) {
			failure -> if (failure != null) updateState { it.copy(statusText = failure) }
		}
	}

	fun setMotionPresetValue(name: String, knobId: String, value: Float) {
		val knob = MotionPresets.knobs(name).firstOrNull { it.id == knobId } ?: return
		if (value.isFinite()) editMotionPreset(name, "update", mapOf(knobId to value.coerceIn(knob.min, knob.max)))
	}
	fun resetMotionPreset(name: String) = editMotionPreset(name, "reset")
	fun deleteMotionPreset(name: String) {
		if (motionEditor.clipId == MotionEditorState.presetClipId(name)) closeMotionEditorClip()
		stopProcessMotion(name)
		editMotionPreset(name, "delete")
	}
	fun restoreMotionPreset(name: String) = editMotionPreset(name, "restore")
	fun setMotionPresetEnabled(name: String, enabled: Boolean) {
		if (!enabled) stopProcessMotion(name)
		editMotionPreset(name, "update", disabled = !enabled)
	}

	/**
	 * The panel's play button: plays or pauses [clipId] the way the editor's own button does, opening it in
	 * the editor first, so both show the same motion, playhead and state.
	 */
	fun toggleMotionPlayback(clipId: String) {
		if (motionEditor.clipId == clipId) {
			setMotionEditorPlaying(!motionEditor.playing)
			return
		}
		openMotionInEditor(clipId, focus = false)
		setMotionEditorPlaying(true)
	}

	internal fun motionParameterRanges(): Map<String, ClosedFloatingPointRange<Float>> =
		_state.value.previewModel?.rig?.puppet?.parameters?.associate { it.id.raw to it.min..it.max }.orEmpty()

	/** The values a key may hold: the range, or a repeating parameter's turns past it. */
	internal fun motionKeyLimits(): Map<String, ClosedFloatingPointRange<Float>> =
		io.github.psd2live.core.MotionLoops.keyLimits(_state.value.previewModel?.rig?.puppet?.parameters.orEmpty())

	/** A transient drag projection; completed edits use the application timeline commands. */
	private fun previewMotionClips(transform: (List<MotionClip>) -> List<MotionClip>) {
		val current = _state.value
		val before = MotionCatalog.entries(current.rigEdits)
		val next = transform(before)
		if (next == before) return
		updateState { it.copy(rigEdits = MotionCatalog.replacing(it.rigEdits, next)) }
	}

	/**
	 * One change to the clip [id]. A generated motion that is not yet edited gets its override here, in the
	 * same step. The clip keeps its id and what it overrides whatever [transform] returns: a drag transforms
	 * the clip it started from, which may be the generated one.
	 */
	internal fun previewMotionClip(id: String, transform: (MotionClip) -> MotionClip) {
		val preset = MotionEditorState.presetOf(id)
		if (preset == null) {
			previewMotionClips { clips ->
				clips.map { if (it.id == id) transform(it).copy(id = it.id, builtin = it.builtin) else it }
			}
			return
		}
		val generated = presetMotionClip(_state.value, preset) ?: return
		previewMotionClips { clips ->
			val existing = MotionClips.overrideOf(clips, preset)
			if (existing != null) clips.map { if (it.id == existing.id) transform(it).copy(id = it.id, builtin = it.builtin) else it }
			else {
				val next = transform(generated).copy(id = MotionClips.newId(clips, _state.value.timelineAids.clips.keys), name = preset, builtin = preset)
				if (next.copy(id = generated.id) == generated) clips else clips + next
			}
		}
	}

	/** A new clip, blank or a copy of a generated motion as it plays now, opened in the editor. */
	fun createMotionClip(fromBuiltin: String? = null): String {
		val id = MotionClips.newId(motionClips, _state.value.timelineAids.clips.keys)
		saveMotionOperation("create", kotlinx.serialization.json.buildJsonObject {
			put("id", id); put("name", fromBuiltin ?: tr("animation.newMotionName")); fromBuiltin?.let { put("from_builtin", it) }
		}) { openMotionInEditor(id) }
		return id
	}

	fun duplicateMotionClip(id: String) {
		if (motionClips.none { it.id == id }) return
		val nextId = MotionClips.newId(motionClips, _state.value.timelineAids.clips.keys)
		saveMotionOperation("duplicate", kotlinx.serialization.json.buildJsonObject { put("id", id); put("new_id", nextId) }) { openMotionInEditor(nextId) }
	}

	fun renameMotionClip(id: String, name: String) {
		val trimmed = name.trim()
		if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) return
		val clip = motionClips.firstOrNull { it.id == id } ?: return
		if (clip.builtin != null || clip.name == trimmed) return
		saveMotionOperation("rename", kotlinx.serialization.json.buildJsonObject { put("id", id); put("name", trimmed) })
	}

	fun deleteMotionClip(id: String) {
		if (motionClips.none { it.id == id }) return
		stopProcessMotion()
		saveMotionOperation("delete", kotlinx.serialization.json.buildJsonObject { put("id", id) })
		if (motionEditor.clipId == id) closeMotionEditorClip()
	}

	/** Loop, duration, FPS, fades or the export switch; a shorter duration drops the keys past it. */
	fun updateMotionClipProperties(id: String, transform: (MotionClip) -> MotionClip) {
		val clip = motionClips.firstOrNull { it.id == id } ?: editingMotionClip()?.takeIf { it.id == id } ?: return
		val next = transform(clip)
		motionController.editTimeline("properties", kotlinx.serialization.json.buildJsonObject {
			put("loop", next.loop); put("duration", next.duration); put("fps", next.fps)
			put("fade_in", next.fadeIn); put("fade_out", next.fadeOut); put("enabled", next.enabled)
		}, clip)
	}

	private fun saveMotionOperation(mode: String, fields: kotlinx.serialization.json.JsonObject, completed: () -> Unit = {}) {
		val state = currentWorkspaceState() ?: return
		saveDocumentEdits(state, "Edit motion", listOf(io.github.psd2live.application.WorkspaceDocumentOperation("motion_$mode", fields))) { failure ->
			if (failure == null) completed() else updateState { it.copy(statusText = failure) }
		}
	}

	/** Opens a generated motion in the editor; it becomes an override only once a key changes. */
	fun editBuiltinMotion(name: String) = openMotionInEditor(MotionEditorState.presetClipId(name))

	/** Drops the override so the generated motion plays and exports again. */
	fun resetBuiltinMotion(name: String) {
		val clip = MotionClips.overrideOf(motionClips, name) ?: return
		deleteMotionClip(clip.id)
	}

	internal sealed interface AnimationAuthoringModal {
		data object ControllerRecorder : AnimationAuthoringModal
		data class ApplyTemplate(val template: io.github.psd2live.core.MotionTemplate, val fileName: String) : AnimationAuthoringModal
		data class BakePhysics(val source: MotionClip) : AnimationAuthoringModal
		data object BakeLipSync : AnimationAuthoringModal
	}

	internal var animationAuthoringModal by mutableStateOf<AnimationAuthoringModal?>(null)

	internal fun closeAnimationAuthoringModal() {
		val wasRecorder = animationAuthoringModal == AnimationAuthoringModal.ControllerRecorder
		animationAuthoringModal = null
		if (wasRecorder) requestCanvasFocus(_state.value.activeCanvas.id)
	}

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
	internal fun applyMotionTemplate(
		template: io.github.psd2live.core.MotionTemplate,
		clipName: String,
		mappings: Map<String, String>,
		onResult: (String?) -> Unit,
	) = motionController.applyMotionTemplate(template, clipName, mappings, onResult)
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
	private fun configurePlayback(
		mode: String,
		fields: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
		expectedState: String? = currentWorkspaceState(),
	): Boolean = motionController.configurePlayback(mode, fields, expectedState)
	internal fun applyPlaybackFrame(frame: kotlinx.serialization.json.JsonObject, commandsSeen: Long? = null) =
		motionController.applyPlaybackFrame(frame, commandsSeen)
	internal fun applyPlaybackFrameData(frame: io.github.psd2live.application.PlaybackFrameData, commandsSeen: Long? = null) =
		motionController.applyPlaybackFrameData(frame, commandsSeen)
	private fun stopPlaybackForAuthoring() = motionController.stopPlaybackForAuthoring()
	fun togglePreviewPlayback() = motionController.togglePreviewPlayback()
	private fun syncPlaybackSession() = motionController.syncPlaybackSession()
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

	/** Commit an edited armature as one undoable project change and rebuild its derived rig. */
	fun setSkeleton(spec: io.github.psd2live.document.SkeletonSpec, expectedState: String? = currentWorkspaceState(),
		onComplete: (String?) -> Unit = {}) = editSkeleton("Edit skeleton", io.github.psd2live.application.WorkspaceDocumentOperation("skeleton_put",
			kotlinx.serialization.json.buildJsonObject { put("spec", spec.toJson()) }), expectedState, onComplete)

	/** Removes the armature as one undoable project change; a new one can be created afterwards. */
	fun deleteSkeleton(expectedState: String? = currentWorkspaceState(), onComplete: (String?) -> Unit = {}) =
		editSkeleton("Delete skeleton", io.github.psd2live.application.WorkspaceDocumentOperation("skeleton_delete",
			kotlinx.serialization.json.JsonObject(emptyMap())), expectedState, onComplete)

	private fun editSkeleton(summary: String, operation: io.github.psd2live.application.WorkspaceDocumentOperation,
		expectedState: String?, onComplete: (String?) -> Unit) {
		if (expectedState == null) { onComplete("Project workspace unavailable"); return }
		val started = _state.value
		var committedState: String? = null
		saveWorkspaceEdit({ failure ->
			if (failure != null) updateState {
				if (it.projectId == started.projectId && it.projectOpenGeneration == started.projectOpenGeneration &&
					it.activeWorkspace.id == started.activeWorkspace.id) it.copy(statusText = failure) else it
			}
			// Entering Edit may reset the authored pose; its command must wait for this edit to finish.
			scope.launch {
				_state.first { !it.workspaceEditBusy }
				val confirmed = committedState
				val actual = currentWorkspaceState()
				val outcome = failure ?: if (confirmed != null && confirmed != actual)
					io.github.psd2live.application.WorkspaceConflict(confirmed, actual ?: "unloaded").message else null
				onComplete(outcome)
			}
		}) {
			val workspace: io.github.psd2live.application.WorkspaceDocumentPort = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
			committedState = workspace.applyDocumentEdits(expectedState, summary, listOf(operation), MutationAuthor.USER).state
		}
	}

	fun setSkeletonPoseMetadata(spec: io.github.psd2live.document.SkeletonSpec) = setSkeleton(spec)

	fun setExportCmo3(enabled: Boolean) {
		updateState { it.copy(exportCmo3 = enabled) }
	    editorChanged()
	}

	fun setExportMoc3(enabled: Boolean) {
		updateState { it.copy(exportMoc3 = enabled) }
	    editorChanged()
	}

	fun setExportCan3(enabled: Boolean) {
		updateState { it.copy(exportCan3 = enabled) }
	    editorChanged()
	}

	fun setExportJson(enabled: Boolean) {
		updateState { it.copy(exportJson = enabled) }
	    editorChanged()
	}

	fun setRuntimeTarget(target: io.github.psd2live.document.RuntimeTarget) {
		updateState { it.copy(runtimeTarget = target) }
		schedulePreviewRebuild()
		editorChanged()
	}

	fun setExportHiddenParts(enabled: Boolean) {
		updateState { it.copy(exportHiddenParts = enabled) }
		editorChanged()
	}

	fun setExportHiddenDrawables(enabled: Boolean) {
		updateState { it.copy(exportHiddenDrawables = enabled) }
		editorChanged()
	}

	fun setExportGuideImageParts(enabled: Boolean) {
		updateState { it.copy(exportGuideImageParts = enabled) }
		editorChanged()
	}

	fun setExportIncludePhysics(enabled: Boolean) {
		updateState { it.copy(exportIncludePhysics = enabled) }
		editorChanged()
	}

	fun setExportIncludeUserData(enabled: Boolean) {
		updateState { it.copy(exportIncludeUserData = enabled) }
		editorChanged()
	}

	fun setExportIncludeDisplayInfo(enabled: Boolean) {
		updateState { it.copy(exportIncludeDisplayInfo = enabled) }
		editorChanged()
	}

	fun setExportPixelsPerUnit(value: Float?) {
		updateState { it.copy(exportPixelsPerUnit = value?.takeIf { v -> v > 0f }) }
		editorChanged()
	}

	fun setDynamicsSubExpanded(expanded: Boolean) {
		updateState { it.copy(dynamicsSubExpanded = expanded) }
	}

	fun setSimulationPresetsExpanded(expanded: Boolean) {
		updateState { it.copy(simulationPresetsExpanded = expanded) }
	}

	fun setStrengthSubExpanded(expanded: Boolean) {
		updateState { it.copy(strengthSubExpanded = expanded) }
	}

	/** Back to the default presets; hair simulations stay until their classic sway is restored. */
    fun resetModelPresetsToDefault() {
        updateState { it.copy(strengthSubExpanded = false, dynamicsSubExpanded = false) }
        editPresetSettings(io.github.psd2live.application.WorkspaceSettingsIntent.presetDefaults())
    }

	fun setLanguage(language: AppLanguage) {
		val ready = tr("status.ready")
		I18n.setLanguage(language)
		// The window is rebuilt for the new language (see main); the idle status line is state, so it is re-read here.
		updateState { it.copy(currentLanguage = language, statusText = if (it.statusText == ready) tr("status.ready") else it.statusText) }
		schedulePreviewRebuild()
	}

	private val zoomScaleSteps = listOf(1.0f, 1.15f, 1.25f, 1.35f, 1.5f, 1.75f, 2.0f, 2.25f, 2.5f)

	fun setUiScale(scale: Float) {
		val clamped = (kotlin.math.round(scale.coerceIn(0.75f, 3.0f) * 100) / 100f)
		AppSettings.uiScale = clamped
		updateState { it.copy(uiScale = clamped) }
	}

	fun setFontScale(scale: Float) {
		val clamped = (kotlin.math.round(scale.coerceIn(0.85f, 1.5f) * 100) / 100f)
		AppSettings.fontScale = clamped
		updateState { it.copy(fontScale = clamped) }
	}

	fun setTheme(id: String) {
		val colors = ThemeCatalog.resolve(id, _state.value.customThemes)
		AppSettings.themeId = id
		AppSettings.rememberLastThemeId(colors.isDark, id)
		updateState { it.copy(themeId = id, toolColors = colors) }
	}

	fun setCanvasBackground(background: CanvasBackground) {
		AppSettings.canvasBackground = background
		updateState { it.copy(canvasBackground = background) }
	}

	/** Flips between the dark and the light theme used last, so a custom theme survives the round trip. */
	fun toggleDarkTheme() {
		val state = _state.value
		val target = AppSettings.lastThemeId(!state.darkTheme)
		val exists = ThemeCatalog.isBuiltIn(target) || state.customThemes.any { it.id == target }
		val resolved = if (exists && ThemeCatalog.resolve(target, state.customThemes).isDark != state.darkTheme) target
			else if (state.darkTheme) ThemeCatalog.LIGHT_ID else ThemeCatalog.DARK_ID
		setTheme(resolved)
	}

	/** Copies theme [fromId] into a new custom theme and selects it. */
	fun duplicateTheme(fromId: String) {
		val state = _state.value
		val source = state.customThemes.firstOrNull { it.id == fromId }
		val baseName = source?.name ?: tr(ThemeCatalog.builtIn(fromId).nameKey)
		val theme = CustomTheme(
			id = ThemeCatalog.newCustomId(),
			name = tr("theme.custom.copyName", baseName),
			baseId = source?.baseId ?: ThemeCatalog.builtIn(fromId).id,
			overrides = source?.overrides ?: emptyMap(),
		)
		saveCustomThemes(state.customThemes + theme)
		setTheme(theme.id)
	}

	/** Applied at once but written out after a pause, since a colour drag sends an edit per frame. */
	fun updateCustomTheme(theme: CustomTheme) {
		val themes = _state.value.customThemes.map { if (it.id == theme.id) theme else it }
		saveCustomThemes(themes, debounce = true)
		if (_state.value.themeId == theme.id) {
			val colors = theme.resolve()
			updateState { it.copy(toolColors = colors) }
		}
	}

	fun deleteCustomTheme(id: String) {
		val removed = _state.value.customThemes.firstOrNull { it.id == id } ?: return
		saveCustomThemes(_state.value.customThemes - removed)
		if (_state.value.themeId == id) setTheme(removed.baseId)
	}

	/** Adds a theme pasted as [ThemeCodec] text and selects it; false when [text] is not a theme. */
	fun importTheme(text: String): Boolean {
		val decoded = ThemeCodec.decode(text, ThemeCatalog.newCustomId()) ?: return false
		val theme = if (decoded.name.isBlank()) decoded.copy(name = tr("theme.custom.imported")) else decoded
		saveCustomThemes(_state.value.customThemes + theme)
		setTheme(theme.id)
		return true
	}

	private var customThemeSaveJob: Job? = null

	private fun saveCustomThemes(themes: List<CustomTheme>, debounce: Boolean = false) {
		updateState { it.copy(customThemes = themes) }
		customThemeSaveJob?.cancel()
		if (debounce) {
			customThemeSaveJob = scope.launch {
				delay(400)
				AppSettings.saveCustomThemes(themes)
			}
		} else {
			AppSettings.saveCustomThemes(themes)
		}
	}

	fun zoomIn() {
		val current = _state.value.uiScale
		val next = zoomScaleSteps.firstOrNull { it > current + 0.03f } ?: (current + 0.25f).coerceAtMost(3.0f)
		setUiScale(next)
	}

	fun zoomOut() {
		val current = _state.value.uiScale
		val next = zoomScaleSteps.asReversed().firstOrNull { it < current - 0.03f } ?: (current - 0.25f).coerceAtLeast(0.75f)
		setUiScale(next)
	}

	fun resetZoom() {
		val def = AppSettings.defaultUiScale()
		setUiScale(def)
		setFontScale(1.0f)
	}

	/**
	 * Restores the interaction preferences that [AppSettings.resetToDefaults] clears on disk.
	 *
	 * Deliberately not routed through setters that mark the project dirty: a global UI preference
	 * is not part of the project, and "Reset Defaults" must not leave an opened project looking unsaved.
	 */
	fun resetInteractionPrefs() {
		restorePrompts()
	}

	/** Turns [prompt] on or off ("Don't show again"); a global preference, so the project stays clean. */
	fun setPromptEnabled(prompt: AppPrompt, enabled: Boolean) {
		AppSettings.setPromptEnabled(prompt, enabled)
		val updated = if (enabled) _state.value.mutedPrompts - prompt else _state.value.mutedPrompts + prompt
		updateState { it.copy(mutedPrompts = updated) }
		if (psdGuideDelegate.isInitialized()) psdGuide.syncPrompts(updated)
	}

	/** Turns every prompt muted with "Don't show again" back on. */
	fun restorePrompts() {
		AppPrompt.entries.forEach { AppSettings.setPromptEnabled(it, true) }
		updateState { it.copy(mutedPrompts = emptySet()) }
		if (psdGuideDelegate.isInitialized()) psdGuide.syncPrompts(emptySet())
	}

	fun openSettings() = showStartPage(StartSection.SETTINGS)

	/** Opens the settings section on [topic]. */
	internal fun openSettings(topic: SettingsTopic) {
		settingsTopic = topic
		showStartPage(StartSection.SETTINGS)
	}

	/** Leaving the settings page: a shortcut being recorded is dropped and the canvas takes the keys again. */
	private fun endSettingsPage() {
		updateState {
			it.copy(
				// A capture left dangling would swallow every key from here on.
				keyCapture = null,
				focusCanvasRequest = it.focusCanvasRequest + 1,
			)
		}
	}

	// ---- Texture workspace (Immediate-Mode, [AtlasWorkspaceController]) ----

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
	fun placeTextureTiles(
		snapshot: TextureSnapshot,
		placed: Map<String, io.github.psd2live.application.atlas.WorkspaceAtlasTile>,
		refusal: String = "texture.scale.collides",
	): Boolean = atlasWorkspace.placeTextureTiles(snapshot, placed, refusal)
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
	fun scaleTextureDensity(
		snapshot: TextureSnapshot,
		layerIds: List<String>,
		factor: Float,
		origins: Map<String, Pair<Int, Int>> = emptyMap(),
	) = atlasWorkspace.scaleTextureDensity(snapshot, layerIds, factor, origins)
	internal fun discardUncommittedTextureEdits() = atlasWorkspace.discardUncommittedTextureEdits()
	fun setTextureLock(snapshot: TextureSnapshot, layerIds: List<String>, lock: Boolean) = atlasWorkspace.setTextureLock(snapshot, layerIds, lock)
	fun setLayerCanvasRect(snapshot: TextureSnapshot, layerId: String, rect: io.github.psd2live.document.LayerCanvasRect) =
		atlasWorkspace.setLayerCanvasRect(snapshot, layerId, rect)
	fun replaceLayerImage(snapshot: TextureSnapshot, layerId: String, file: java.io.File) = atlasWorkspace.replaceLayerImage(snapshot, layerId, file)
	fun setAtlasConfig(
		snapshot: TextureSnapshot,
		pageSize: Int? = null,
		maxPages: Int? = null,
		padding: Int? = null,
		bleedEdgeColors: Boolean? = null,
		rotationMode: io.github.psd2live.document.atlas.AtlasRotationMode? = null,
		compressUniformRegions: Boolean? = null,
		allowHollowNesting: Boolean? = null,
		shrinkTailPage: Boolean? = null,
	) = atlasWorkspace.setAtlasConfig(
		snapshot = snapshot,
		pageSize = pageSize,
		maxPages = maxPages,
		padding = padding,
		bleedEdgeColors = bleedEdgeColors,
		rotationMode = rotationMode,
		compressUniformRegions = compressUniformRegions,
		allowHollowNesting = allowHollowNesting,
		shrinkTailPage = shrinkTailPage,
	)
	fun arrangeAtlas(
		snapshot: TextureSnapshot,
		selection: List<String> = emptyList(),
		onlySelection: Boolean = _state.value.textureWorkspace.arrangeSelectionOnly,
	) = atlasWorkspace.arrangeAtlas(snapshot, selection, onlySelection)
	fun setAtlasAuto(snapshot: TextureSnapshot, auto: Boolean) = atlasWorkspace.setAtlasAuto(snapshot, auto)
	fun resetAtlasConfig(snapshot: TextureSnapshot) = atlasWorkspace.resetAtlasConfig(snapshot)
	internal suspend fun awaitTextureEdits() = atlasWorkspace.awaitTextureEdits()
	internal suspend fun commitTextureEditNow(state: String, edit: io.github.psd2live.application.atlas.WorkspaceTextureEdit):
		io.github.psd2live.application.atlas.WorkspaceTextureResult = atlasWorkspace.commitTextureEditNow(state, edit)
	fun saveAtlasPage(snapshot: TextureSnapshot, page: Int, file: java.io.File) = atlasWorkspace.saveAtlasPage(snapshot, page, file)

	// ---- Keyboard shortcuts & workspace tabs ([KeymapAndWorkspaceController]) ----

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

	internal fun requestCanvasFocus(canvasId: String) {
		focusCanvas(canvasId)
		updateState { it.copy(focusCanvasRequest = it.focusCanvasRequest + 1) }
	}

	/**
	 * Switches [canvasId] between editing and preview. The camera goes along: both modes look at the
	 * model through it, so a switch never moves the view. A camera the canvas holds but has not written
	 * yet is taken first, in the same update.
	 */
	fun setCanvasMode(canvasId: String, mode: CanvasMode) {
		val before = _state.value
		val switching = before.activeWorkspace.canvases.firstOrNull { it.id == canvasId }?.let { it.mode != mode } == true
		val pending = if (!switching) null else pendingCanvasCameras.remove(
			pendingCameraKey(before.projectOpenGeneration, before.activeWorkspace.id, canvasId))
		var changed = false
		updateState { current ->
			val canvas = current.activeWorkspace.canvases.firstOrNull { it.id == canvasId } ?: return@updateState current
			if (canvas.mode == mode) current.updateActiveWorkspace { it.copy(activeCanvasId = canvasId) }
			else {
				changed = true
				val camera = pending ?: canvas.camera
				val next = current.updateActiveWorkspace { workspace ->
					workspace.copy(
						activeCanvasId = canvasId,
						canvases = workspace.canvases.map { pane ->
							if (pane.id == canvasId) pane
								.updateSession(pane.mode) { it.copy(camera = camera) }
								.updateSession(mode) { it.copy(camera = camera) }
								.copy(mode = mode)
							else pane
						},
					)
				}
                next
			}
		}
		if (mode == CanvasMode.PREVIEW) ensureSdkSessionLoaded()
		if (!_state.value.previewLive) {
			pointerActive = false
			stopProcessMotion()
		}
	}

	/** Docks another canvas. [focus] makes it the one zoom shortcuts and the editor follow. */
	fun addCanvas(mode: CanvasMode, focus: Boolean = true): String {
		leaveStartPage()
		val id = "canvas:${java.util.UUID.randomUUID()}"
		val pane = CanvasWindowState(id = id, mode = mode)
		updateState { current ->
			current.updateActiveWorkspace { workspace ->
				workspace.copy(
					canvases = workspace.canvases + pane,
					activeCanvasId = if (focus) id else workspace.activeCanvasId,
				)
			}
		}
		if (mode == CanvasMode.PREVIEW) ensureSdkSessionLoaded()
		return id
	}

	fun closeCanvas(canvasId: String) {
		val current = _state.value
		val workspace = current.activeWorkspace
		if (workspace.canvases.none { it.id == canvasId }) return
		if (workspace.canvases.size <= 1) {
			updateState { it.copy(statusText = tr("status.canvasLast")) }
			return
		}
		synchronized(canvasEditors) { canvasEditors[workspace.id to canvasId] }?.commitSkeletonDraft()
		updateState { state ->
			state.updateActiveWorkspace { ws ->
				val remaining = ws.canvases.filterNot { it.id == canvasId }
				ws.copy(
					canvases = remaining,
					activeCanvasId = if (ws.activeCanvasId == canvasId) remaining.first().id else ws.activeCanvasId,
					hiddenModules = ws.hiddenModules - canvasId,
				)
			}
		}
		synchronized(canvasEditors) { canvasEditors.remove(workspace.id to canvasId) }?.resetPaintSession()
		if (!_state.value.previewLive) {
			pointerActive = false
			stopProcessMotion()
		}
	}

	/**
	 * Shows or hides one dock module in the active workspace.
	 * Showing a module that is not in the layout asks the dock to place it.
	 */
	fun setModuleVisible(module: String, visible: Boolean) {
		if (visible) leaveStartPage()
		updateState { current ->
			current.updateActiveWorkspace { workspace ->
				val hidden = if (visible) workspace.hiddenModules - module else workspace.hiddenModules + module
				val place = if (visible) (workspace.placeModules + module).distinct() else workspace.placeModules
				workspace.copy(hiddenModules = hidden, placeModules = place)
			}
		}
		if (isCanvasModule(module) && !_state.value.previewLive) {
			pointerActive = false
			stopProcessMotion()
		}
	}

	fun showHistoryModule() = setModuleVisible("history", true)

	/**
	 * Hides the panels docked on [side] of the canvases, or shows them again. Hiding remembers which
	 * were shown; showing brings those back, or else what the preset shows there, or else all of them.
	 */
	fun toggleSidebar(side: SidebarSide) {
		val workspace = _state.value.activeWorkspace
		val modules = workspace.sidebars()[side] ?: return
		val shown = modules.filter { it !in workspace.hiddenModules }
		val next = if (shown.isNotEmpty()) {
			workspace.copy(
				hiddenModules = workspace.hiddenModules + modules,
				sidebarRestore = workspace.sidebarRestore + (side.name to shown.toSet()),
			)
		} else {
			val restore = workspace.sidebarRestore[side.name].orEmpty().intersect(modules.toSet())
				.ifEmpty { (modules - workspace.preset.hiddenModules).toSet() }
				.ifEmpty { modules.toSet() }
			workspace.copy(
				hiddenModules = workspace.hiddenModules - restore,
				sidebarRestore = workspace.sidebarRestore - side.name,
			)
		}
		updateState { current -> current.updateWorkspace(workspace.id) { next } }
	}

	fun setPlaceModules(modules: List<String>) {
		updateState { current ->
			if (current.activeWorkspace.placeModules == modules) current
			else current.updateActiveWorkspace { it.copy(placeModules = modules) }
		}
	}

	/** Remembers the dock tree. Called on a debounce from the dock, so it does not bump the edit version twice per pixel. */
	fun setWorkspaceLayout(workspaceId: String, layoutJson: String) {
		var changed = false
		updateState { current ->
			val workspace = current.workspaces.firstOrNull { it.id == workspaceId } ?: return@updateState current
			if (workspace.layoutJson == layoutJson) current
			else {
				changed = true
				current.updateWorkspace(workspaceId) { it.copy(layoutJson = layoutJson) }
			}
		}
	}

	/** Returns the active workspace to its preset's arrangement; its canvases are kept. */
	fun resetWorkspaceArrangement() {
		updateState { current ->
			current.updateActiveWorkspace {
				it.copy(layoutJson = null, placeModules = emptyList(), hiddenModules = it.preset.hiddenModules, sidebarRestore = emptyMap())
			}
		}
	}

	/** Focus an existing visible edit canvas without changing the workspace layout. */
	fun ensureEditCanvas() {
		val workspace = _state.value.activeWorkspace
		val existing = workspace.activeCanvas.takeIf { it.mode == CanvasMode.EDIT && it.id !in workspace.hiddenModules }
			?: workspace.canvases.firstOrNull { it.mode == CanvasMode.EDIT && it.id !in workspace.hiddenModules }
		if (existing != null) focusCanvas(existing.id)
	}

	/** Makes sure a preview canvas is on screen. [focus] selects it. */
	fun ensurePreviewCanvas(focus: Boolean = false) {
		val workspace = _state.value.activeWorkspace
		val existing = workspace.canvases.firstOrNull { it.mode == CanvasMode.PREVIEW }
		if (existing != null) {
			if (existing.id in workspace.hiddenModules) setModuleVisible(existing.id, true)
			if (focus) focusCanvas(existing.id)
			ensureSdkSessionLoaded()
		} else {
			addCanvas(CanvasMode.PREVIEW, focus = focus)
		}
	}

	/**
	 * Shows a canvas of [mode] and focuses it. A hidden canvas is reused before a new one is added,
	 * switching its mode when none has [mode], so a blank workspace does not keep an unused canvas.
	 */
	fun showCanvas(mode: CanvasMode) {
		val workspace = _state.value.activeWorkspace
		val hidden = workspace.canvases.filter { it.id in workspace.hiddenModules }
		val canvas = workspace.canvases.firstOrNull { it.mode == mode && it.id !in workspace.hiddenModules }
			?: hidden.firstOrNull { it.mode == mode }
			?: hidden.firstOrNull()
			?: run {
				addCanvas(mode)
				return
			}
		if (canvas.id in workspace.hiddenModules) setModuleVisible(canvas.id, true)
		if (canvas.mode != mode) setCanvasMode(canvas.id, mode) else focusCanvas(canvas.id)
		if (mode == CanvasMode.PREVIEW) ensureSdkSessionLoaded()
	}

	fun canvasTitle(canvas: CanvasWindowState, workspace: EditorWorkspace = _state.value.activeWorkspace): String {
		val index = workspace.canvases.indexOfFirst { it.id == canvas.id }
		val mode = tr(if (canvas.mode == CanvasMode.EDIT) "tab.edit" else "tab.preview")
		val base = tr("dock.canvas")
		return if (workspace.canvases.size > 1 && index >= 0) "$base ${index + 1} · $mode" else "$base · $mode"
	}

	/** Applies view toggles to one canvas. Defaults to the canvas the editor is following. */
	fun setCanvasViewOptions(
		canvasId: String = _state.value.activeCanvas.id,
		options: TabViewOptions,
		mode: CanvasMode? = null,
	) {
		val normalized = options.normalized()
		var changed = false
		updateState { current ->
			val canvas = current.activeWorkspace.canvases.firstOrNull { it.id == canvasId } ?: return@updateState current
			val targetMode = mode ?: canvas.mode
			if (canvas.session(targetMode).view == normalized) current
			else {
				changed = true
				current.updateCanvas(canvasId) { it.updateSession(targetMode) { session -> session.copy(view = normalized) } }
			}
		}
	}

	/**
	 * Swaps the edit session's display toggles to [mode]'s own set. Each hierarchy mode remembers
	 * what the user left it with; a mode's preset only seeds its first visit.
	 */
    fun switchHierarchyModeView(mode: EditHierarchyMode, canvasId: String = state.value.activeCanvas.id,
        workspaceId: String = state.value.activeWorkspace.id) {
        // Re-entering the mode the view already belongs to is common (a mode menu pick, a tutorial step); skip the update.
        val session = _state.value.workspaces.firstOrNull { it.id == workspaceId }
            ?.canvases?.firstOrNull { it.id == canvasId }?.editSession ?: return
        if (session.withHierarchyView(mode) == session) return
        updateState { current ->
            current.updateWorkspace(workspaceId) { workspace ->
                workspace.copy(canvases = workspace.canvases.map {
                    if (it.id == canvasId) it.updateSession(CanvasMode.EDIT) { session ->
                        session.withHierarchyView(mode)
                    } else it
                })
            }
        }
    }

	/** Rewrites one canvas's edit-session display toggles and returns what they were before. */
	fun updateEditViewOptions(canvasId: String, workspaceId: String, transform: (TabViewOptions) -> TabViewOptions): TabViewOptions? {
		var before: TabViewOptions? = null
		updateState { current ->
			current.updateWorkspace(workspaceId) { workspace ->
				workspace.copy(canvases = workspace.canvases.map {
					if (it.id == canvasId) it.updateSession(CanvasMode.EDIT) { session ->
						before = session.view
						session.copy(view = transform(session.view).normalized())
					} else it
				})
			}
		}
		return before
	}

	/** Restores one canvas's display options to the defaults for its mode. */
	fun resetCanvasViewOptions(canvasId: String = _state.value.activeCanvas.id, mode: CanvasMode? = null) {
		var changed = false
		updateState { current ->
			val canvas = current.activeWorkspace.canvases.firstOrNull { it.id == canvasId } ?: return@updateState current
			val targetMode = mode ?: canvas.mode
			val defaults = targetMode.defaultViewOptions()
			if (canvas.session(targetMode).view == defaults) current
			else {
				changed = true
				current.updateCanvas(canvasId) { it.updateSession(targetMode) { session -> session.copy(view = defaults) } }
			}
		}
	}

	fun addLog(
		message: String,
		level: LogLevel = LogLevel.INFO,
		source: LogSource = LogSource.SYSTEM,
		tag: String = "",
		imageBytes: ByteArray? = null,
		imageLabel: String? = null,
		detail: String? = null,
	) {
		val entry = AppLogEntry(
			source = source,
			level = level,
			tag = tag,
			message = message,
			detail = detail,
			imageBytes = imageBytes,
			imageLabel = imageLabel,
		)
		addLog(listOf(entry))
	}

	/** Logs every MCP tool call with the renders it returned, and clients connecting and leaving. */
	val agentCallObserver = object : io.github.psd2live.agent.AgentCallObserver {
		override fun onCall(record: io.github.psd2live.agent.AgentCallRecord) = addLog(agentCallLogEntries(record))
		override fun onSessionEvent(event: io.github.psd2live.agent.AgentSessionEvent) =
			addLog(agentSessionLogEntries(event))
	}

	/** Logs the MCP endpoint starting, stopping and failing, from the state it is in now on. */
	fun watchAgentMcp(status: kotlinx.coroutines.flow.StateFlow<io.github.psd2live.agent.AgentMcpStatus>) {
		scope.launch {
			var last: io.github.psd2live.agent.AgentMcpStatus? = null
			status.collect { next ->
				val previous = last
				last = next
				when (next) {
					is io.github.psd2live.agent.AgentMcpStatus.Running -> {
						instanceRegistry?.updateMcp(next.connection.endpoint, next.connection.profile.key)
						addLog(tr("log.ai.running", next.connection.endpoint, next.connection.profile.key),
							level = LogLevel.SUCCESS, source = LogSource.MCP_SERVER, tag = "Server")
					}
					is io.github.psd2live.agent.AgentMcpStatus.Failed -> {
						instanceRegistry?.updateMcp(null, null)
						addLog(tr("log.ai.failed", next.message),
							level = LogLevel.ERROR, source = LogSource.MCP_SERVER, tag = "Server")
					}
					io.github.psd2live.agent.AgentMcpStatus.Stopped -> {
						instanceRegistry?.updateMcp(null, null)
						if (previous != null) addLog(tr("log.ai.stopped"),
							level = LogLevel.WARNING, source = LogSource.MCP_SERVER, tag = "Server")
					}
				}
			}
		}
	}

	fun addLog(entries: List<AppLogEntry>) {
		if (entries.isEmpty()) return
		updateState { current ->
			current.copy(logEntries = current.logEntries.appendingLog(entries))
		}
	}

	fun clearLogs() {
		updateState { it.copy(logEntries = emptyList()) }
	}

	internal fun PSD2LiveState.withLog(
		message: String,
		level: LogLevel = LogLevel.INFO,
		tag: String = "System",
	): PSD2LiveState {
		val entry = AppLogEntry(source = LogSource.SYSTEM, level = level, tag = tag, message = message)
		return copy(logEntries = logEntries.appendingLog(listOf(entry)))
	}

	private fun PSD2LiveState.withLogs(
		messages: List<String>,
		level: LogLevel = LogLevel.INFO,
		tag: String = "System",
	): PSD2LiveState {
		val entries = messages.map { AppLogEntry(source = LogSource.SYSTEM, level = level, tag = tag, message = it) }
		return copy(logEntries = logEntries.appendingLog(entries))
	}

	fun setLogPanelExpanded(expanded: Boolean) {
		updateState { current ->
			val hidden = current.activeWorkspace.hiddenModules.toMutableSet().apply {
				if (expanded) remove("log") else add("log")
			}
			if (current.activeWorkspace.hiddenModules == hidden) current
			else current.updateActiveWorkspace { it.copy(hiddenModules = hidden) }
		}
	}

	fun setLogPanelHeight(height: Float) {
		val clamped = height.coerceIn(80f, 450f)
		var changed = false
		updateState {
			if (it.logPanelHeight == clamped) it
			else {
				changed = true
				it.copy(logPanelHeight = clamped)
			}
		}
	}

	fun openLightbox(imageBytes: ByteArray, title: String? = null) {
		updateState { it.copy(lightboxImage = imageBytes, lightboxTitle = title) }
	}

	fun closeLightbox() {
		updateState { it.copy(lightboxImage = null, lightboxTitle = null) }
	}

	fun updateHistorySnapshot(snapshot: WorkspaceHistorySnapshot) {
		// Commits publish from several threads: a snapshot read before a later commit must not land after it.
		val backend = workspaceBackend as? DesktopWorkspace
		updateState {
			val head = backend?.currentHistoryHead()
			if (head != null && head != snapshot.headNodeId) return@updateState it
			it.copy(historySnapshot = snapshot, projectDirty = it.projectDirty || (it.historySnapshot != null && it.historySnapshot.headNodeId != snapshot.headNodeId), projectEditVersion = it.projectEditVersion + if (it.historySnapshot?.headNodeId != snapshot.headNodeId) 1 else 0)
		}
	}

	fun selectHistoryNode(nodeId: String?) {
		updateState { it.copy(selectedHistoryNodeId = nodeId) }
	}

	fun checkoutHistoryNode(nodeId: String) = checkoutHistorySelection { nodeId }

	private fun checkoutHistorySelection(choose: (WorkspaceHistorySnapshot?) -> String?) {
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
				runCatching { workspaceBackend?.awaitEditorDrafts() }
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
	fun setAnimationEnabled(enabled: Boolean) {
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


	fun setParameterSearchQuery(query: String) {
		updateState { it.copy(parameterSearchQuery = query) }
	}

	// ---- Selection, visibility, deletion & reparenting ([SceneHierarchyController]) ----

	internal fun noteSelectionAnchor(layerId: String?) = sceneHierarchy.noteSelectionAnchor(layerId)
	fun selectLayer(layerId: String?, additive: Boolean = false, subtractive: Boolean = false) =
		sceneHierarchy.selectLayer(layerId, additive, subtractive)
	fun selectLayers(layerIds: Collection<String>, additive: Boolean = false) = sceneHierarchy.selectLayers(layerIds, additive)
	fun deselectLayers(layerIds: Collection<String>) = sceneHierarchy.deselectLayers(layerIds)
	fun beginClipMaskPick(sourceDrawableId: String) = sceneHierarchy.beginClipMaskPick(sourceDrawableId)
	internal fun tryApplyClipMaskPick(layerId: String): Boolean = sceneHierarchy.tryApplyClipMaskPick(layerId)
	fun selectLayerRange(orderedLayerIds: List<String>, clickedId: String) = sceneHierarchy.selectLayerRange(orderedLayerIds, clickedId)
	fun toggleLayerSelection(layerId: String) = sceneHierarchy.toggleLayerSelection(layerId)
	private fun selectOnCanvas(workspaceId: String, canvasId: String, mode: CanvasMode, layerId: String?) =
		sceneHierarchy.selectOnCanvas(workspaceId, canvasId, mode, layerId)
	fun selectDeformer(deformerId: String?) = sceneHierarchy.selectDeformer(deformerId)
	fun setAutoDetectMeshSplitsOnImport(enabled: Boolean) = setPromptEnabled(AppPrompt.MESH_SPLITS_ON_IMPORT, enabled)
	fun setHoveredItem(layerId: String?, deformerId: String?) = sceneHierarchy.setHoveredItem(layerId, deformerId)
	fun setDeformerVisibility(deformerId: String, visible: Boolean) = sceneHierarchy.setDeformerVisibility(deformerId, visible)
	fun toggleLayerVisibility(layerId: String) = sceneHierarchy.toggleLayerVisibility(layerId)
	fun setLayerVisibility(layerId: String, visible: Boolean) = sceneHierarchy.setLayerVisibility(layerId, visible)
	fun setAllLayersVisibility(visible: Boolean) = sceneHierarchy.setAllLayersVisibility(visible)
	fun invertLayerVisibility() = sceneHierarchy.invertLayerVisibility()
	fun isolateLayer(layerId: String) = sceneHierarchy.isolateLayer(layerId)
	private fun editCanvasVisibility(intent: io.github.psd2live.application.CanvasVisibilityIntent) = sceneHierarchy.editCanvasVisibility(intent)
	private fun revealCanvasLayers(state: String?, workspaceId: String, canvasId: String, layerIds: Collection<String>): String? =
		sceneHierarchy.revealCanvasLayers(state, workspaceId, canvasId, layerIds)
	internal fun applyCanvasVisibility(
		expected: PSD2LiveState,
		address: io.github.psd2live.application.CanvasAddress,
		value: io.github.psd2live.application.CanvasVisibility,
		changed: Boolean,
	) = sceneHierarchy.applyCanvasVisibility(expected, address, value, changed)
	fun deleteLayer(layerId: String) = sceneHierarchy.deleteLayer(layerId)

    private fun meshSettingFields(settings: MeshSettings) = kotlinx.serialization.json.buildJsonObject {
        put("outerMargin", settings.outerMargin); put("edgeMode", settings.edgeMode.name); put("edgeWidth", settings.edgeWidth)
        put("maxEdgeDistance", settings.maxEdgeDistance); put("interiorDensity", settings.interiorDensity)
        put("fillAlgorithm", settings.fillAlgorithm.name); put("suppressBoundaryDiagonals", settings.suppressBoundaryDiagonals)
        put("fillParameters", io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeFillParameters(settings.fillParameters))
        put("wrap", settings.wrap)
        settings.alphaCoverage?.let { put("alphaCoverage", it) }
        settings.alphaThreshold?.let { put("alphaThreshold", it) }
    }

    internal fun runWorkspaceCommand(after: suspend () -> Unit = {}, onFinished: () -> Unit = {}, action: suspend (String) -> WorkspaceMutationResult) {
        // The command would act on a state the running edit is about to replace; say so rather than drop it.
        if (_state.value.workspaceEditBusy) { onFinished(); setErrorMessage(tr("error.workspaceCommandBusy")); return }
        flushEditorFields()
        val workspace = requireNotNull(workspaceBackend)
        val expected = workspace.snapshot()
        updateState { it.copy(canvasEditBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val settled = workspace.settleEditorDrafts(requireNotNull(expected.projectId), expected.state)
                withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(expected.projectId, settled, MutationAuthor.USER)) {
                    action(settled)
                }
                after()
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                updateState { it.copy(errorMessage = failure.message) }
            } finally { onFinished(); updateState { it.copy(canvasEditBusy = false) } }
        }
    }
	/** A hierarchy drag commits one structure journal edit; old v1 parentOverrides are never rewritten. */
    internal data class SkeletonReparent(val child: String, val parent: String?, val state: String)
    internal val pendingSkeletonReparent: SkeletonReparent? get() = sceneHierarchy.pendingSkeletonReparent
    internal fun resolveSkeletonReparent(apply: Boolean) = sceneHierarchy.resolveSkeletonReparent(apply)
    fun reparentItem(childId: String, newParentId: String?) = sceneHierarchy.reparentItem(childId, newParentId)

	/** Where system files dragged over the window would land: the panels under the pointer register their zones. */
	val fileDrops = FileDropRouter(fallback = { carried ->
		carried.opens?.let { FileDropIntent.Open(it, tr("drop.intent.open", openedName(it))) }
	}, hint = ::fileDropHint)

	private fun openedName(action: io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction): String = when (action) {
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenProject -> action.file.name
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenPsd -> action.file.name
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenCmo3 -> action.file.name
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.SetOutputDir -> tr("drop.intent.outputDir", action.dir.name)
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.Unsupported -> ""
	}

	/** What the pointer says where no target takes the files. */
	private fun fileDropHint(carried: CarriedFiles): String? = when {
		carried.unknown -> null
		carried.material != null -> tr("drop.hint.material")
		carried.rasters.isNotEmpty() && _state.value.previewModel == null -> tr("error.importLayerBusy")
		carried.rasters.isNotEmpty() || carried.materials -> tr("drop.hint.target")
		else -> tr("drop.hint.unsupported")
	}

	/** Files dropped from the system at window pixel ([x], [y]): whatever the target there does with them. */
	fun dropFiles(files: List<java.io.File>, x: Float?, y: Float?) {
		val carried = CarriedFiles(files)
		perform(carried, fileDrops.drop(carried, x, y))
	}

	/** What a drop of [carried] does at its target ([intent]; null: nothing, with a hint). Files and materials alike. */
	private fun perform(carried: CarriedFiles, intent: FileDropIntent?) {
		val material = carried.material
		when (intent) {
			null -> fileDropHint(carried)?.let(::setStatusText)
			is FileDropIntent.Open -> openDropped(intent.action)
			is FileDropIntent.ImportMaterials -> importMaterials(carried.files.map { it.toPath() }, intent.folderId)
			is FileDropIntent.InsertLayers -> if (material != null) materials.placeMaterialInHierarchy(material.id, intent.insertion)
				else importLayersFromFiles(carried.rasters, intent.insertion)
			is FileDropIntent.PlaceOnCanvas -> if (material != null) placeMaterial(material.id, intent.centre.first, intent.centre.second, reference = false)
				else importLayersFromFiles(carried.rasters, io.github.psd2live.application.ImageLayerInsertion(centre = intent.centre))
			is FileDropIntent.SetReference -> when {
				// In the layer stack it is in the model: a layer kept as reference.
				intent.mode == ReferenceMode.LAYER && material != null -> placeMaterial(material.id, reference = true)
				intent.mode == ReferenceMode.LAYER -> importLayersFromFiles(carried.rasters.take(1), io.github.psd2live.application.ImageLayerInsertion(), asReference = true)
				material != null -> setLayoutReference(material.id, under = intent.mode == ReferenceMode.BACKGROUND)
				else -> importMaterials(carried.rasters.take(1).map { it.toPath() }, null, asReference = true, under = intent.mode == ReferenceMode.BACKGROUND)
			}
			is FileDropIntent.ReplaceImage -> if (material != null) replaceLayerWithMaterial(intent.layerId, material.id) else carried.rasters.firstOrNull()?.let { file ->
				val options = _state.value.textureWorkspace
				atlasWorkspace.queueTextureEdits(listOf(io.github.psd2live.application.atlas.WorkspaceTextureEdit.ReplaceImage(intent.layerId,
					io.github.psd2live.application.atlas.WorkspaceTextureImage.File(file.toPath().toAbsolutePath()), options.replaceFit, options.replaceRebuildMesh)))
			}
			is FileDropIntent.Refuse -> Unit
		}
	}

	/** Opens what dropped files stand for: a project, a PSD or layout, a CMO3, or the output folder. */
	private fun openDropped(action: io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction) {
		when (action) {
			is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenProject -> openProject(action.file.toPath())
			is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenPsd -> {
				if (action.file.extension.equals("psd", true)) openPsdGuide(action.file.toPath(), action.outputDir?.toPath())
				else withSavedChanges {
					action.outputDir?.let { setOutputPath(it.absolutePath) }
					setInputPath(action.file.absolutePath)
					analyze(discardUnsaved = true)
				}
			}
			is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenCmo3 ->
				importCmo3(action.file.toPath(), io.github.psd2live.core.import.Cmo3ImportMode.NEW)
			is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.SetOutputDir -> {
				setOutputPath(action.dir.absolutePath)
				setStatusText(tr("status.outputDirSet", action.dir.name))
			}
			is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.Unsupported -> setErrorMessage(action.message)
		}
	}

	/**
	 * Imports transparent rasters as layers where [insertion] puts them, each with its mesh, and selects
	 * the last one for the transform tool.
	 */
    internal suspend fun importImagesNow(files: List<java.io.File>, insertion: io.github.psd2live.application.ImageLayerInsertion,
                                         expected: WorkspaceProjectSnapshot): WorkspaceMutationResult {
        val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
        val port: io.github.psd2live.application.WorkspaceSourcePort = workspace
        return withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
            expected.projectId, expected.state, MutationAuthor.USER)) {
            port.importImages(requireNotNull(expected.state), files.map { it.toPath().toAbsolutePath().normalize() }, insertion)
        }
    }

    fun importLayersFromFiles(files: List<java.io.File>, insertion: io.github.psd2live.application.ImageLayerInsertion, asReference: Boolean = false) {
        if (files.isEmpty()) return
        val current = _state.value
        val expected = workspaceBackend?.snapshot()
        if (current.previewModel == null || current.isBusy || expected?.loaded != true) {
            setStatusText(tr("error.importLayerBusy"))
            return
        }
        val workspaceId = current.activeWorkspace.id
        val canvasId = current.activeCanvas.id
        scope.launch {
            try {
                updateState { it.copy(statusText = tr("status.importingLayers", files.size)) }
                val result = importImagesNow(files, insertion.copy(reference = asReference), expected)
                // The import is committed with its meshes: select the last image in object mode, where the transform
                // handles move, scale and rotate it like any mesh (undo removes the import).
                if (workspaceBackend?.snapshot()?.state != result.state || _state.value.activeWorkspace.id != workspaceId) return@launch
                val ids = result.affectedLayerIds
                val placeId = ids.lastOrNull() ?: return@launch
                val revealed = revealCanvasLayers(result.state, workspaceId, canvasId, ids)
                if (workspaceBackend?.snapshot()?.state != revealed || _state.value.activeWorkspace.id != workspaceId) return@launch
                if (_state.value.activeCanvas.id == canvasId && _state.value.activeCanvas.mode != CanvasMode.EDIT) setCanvasMode(canvasId, CanvasMode.EDIT)
                canvasEditorFor(canvasId).selectImportedLayer(placeId)
                selectOnCanvas(workspaceId, canvasId, CanvasMode.EDIT, placeId)
                if (!asReference) offerImportMeshSplit(ids)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                setErrorMessage(failure.message ?: tr("error.importLayerFailed"))
            }
        }
    }

	// ---- Layout: materials, placement and generation (the same document edits MCP makes) ----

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

	fun selectReference(id: String?, canvasId: String = _state.value.activeCanvas.id, workspaceId: String = _state.value.activeWorkspace.id) {
		updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) {
			it.copy(selectedReferenceId = id, selectedLayerId = null, selectedLayerIds = emptySet(), selectedDeformerId = null)
		}
		sceneHierarchy.clearSelectionAnchor()
	}

	/** Computes a live [AssetReferenceGraph] from the authoritative document and evaluated preview model. */
	internal fun assetReferenceGraph(state: PSD2LiveState = _state.value): io.github.psd2live.application.asset.AssetReferenceGraph? {
		val doc = (workspaceBackend as? DesktopWorkspace)?.host?.runtime?.state?.value?.capture?.document
			?: state.analysis?.source?.let { WorkspaceStateCodec.document(state) }
			?: return null
		return io.github.psd2live.application.asset.AssetReferenceGraph.build(doc, state.previewModel)
	}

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

	private fun layoutEdit(summary: String, operation: String, request: kotlinx.serialization.json.JsonObject) = materials.layoutEdit(summary, operation, request)

	fun importMaterials(files: List<java.nio.file.Path>, folderId: String?, asReference: Boolean = false, under: Boolean = false) = materials.importMaterials(files, folderId, asReference, under)

	/** Opens the material picker and adds the chosen file as a reference image. */
	fun addReferenceImage() {
		val files = io.github.psd2live.ui.utils.NativeFilePicker.chooseMaterialFiles()
		if (files.isNotEmpty()) importMaterials(files.take(1).map { it.toPath() }, null, asReference = true)
	}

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

	internal suspend fun compareHd(id: String, scale: Int, origin: Pair<Int, Int>?, pose: Map<ParameterId, Float>) =
		requireNotNull(workspaceBackend).captureObservation().observeAuthoring(buildJsonObject {
			put("kind", "hd"); put("layer_id", id); put("scale", scale)
			origin?.let { putJsonArray("origin") { add(JsonPrimitive(it.first)); add(JsonPrimitive(it.second)) } }
			putJsonObject("parameters") { pose.forEach { (parameter, value) -> put(parameter.raw, value) } }
		})
	fun setMaterialResolution(id: String, width: Int, height: Int) = materials.setMaterialResolution(id, width, height)

	fun setMaterialDensity(id: String, density: Float) = materials.setMaterialDensity(id, density)

	internal fun splitSvgMaterial(
		id: String?,
		layerId: String?,
		groups: List<io.github.psd2live.application.WorkspaceVectorSplit.SvgPartSummary>,
		density: Float,
		placeLayers: Boolean,
	) = materials.splitSvgMaterial(id, layerId, groups, density, placeLayers)

	fun requestSvgResolution(materialId: String) {
		updateState { it.copy(svgResolutionMaterialId = materialId) }
	}

	fun dismissSvgResolution() {
		updateState { it.copy(svgResolutionMaterialId = null) }
	}

	fun requestSvgSplit(materialId: String, layerId: String? = null) {
		updateState { it.copy(svgSplitRequest = SvgSplitRequest(materialId = materialId, layerId = layerId)) }
	}

	fun dismissSvgSplit() {
		updateState { it.copy(svgSplitRequest = null) }
	}

	fun makeAssetUnique(layerIds: Collection<String>) = assetLibrary.makeAssetUnique(layerIds)
	fun purgeUnusedAssets() = materials.purgeUnusedAssets()
	fun openTextureEnhance(
		enhanceScope: io.github.psd2live.application.assetbridge.EnhanceScope =
			io.github.psd2live.application.assetbridge.EnhanceScope.AllBitmapLayers,
	) = assetLibrary.openTextureEnhance(enhanceScope)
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
	fun commitArtMeshSplit(
		layerId: String,
		curves: List<io.github.psd2live.core.SplitCutCurve>,
		names: List<String>,
		rebuildMode: io.github.psd2live.core.SplitMeshRebuildMode,
		onCommitted: () -> Unit = {},
	) = assetLibrary.commitArtMeshSplit(layerId, curves, names, rebuildMode, onCommitted)

	// ---- Draw order, hit areas, colliders, dynamic surfaces & classification ([SceneHierarchyController]) ----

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
	internal fun previewHitTest(
		model: RigPreviewModel,
		geometry: io.github.psd2live.rig.model.RigDeformedGeometry,
		worldX: Float,
		worldY: Float,
	): io.github.psd2live.document.RigHitArea? = sceneHierarchy.previewHitTest(model, geometry, worldX, worldY)
	fun setLayerClassification(layerId: String, override: LayerClassificationOverride) =
		sceneHierarchy.setLayerClassification(layerId, override)

	fun toggleParameterLock(id: ParameterId, currentValue: Float? = null) {
		val current = _state.value
		val parameter = current.previewModel?.rig?.puppet?.parameters?.firstOrNull { it.id == id } ?: return
		val locked = id !in current.lockedParameters
		editPreviewSession(kotlinx.serialization.json.buildJsonObject {
			put("mode", "set"); putJsonObject("locks") { put(id.raw, locked) }
			if (locked) putJsonObject("values") { put(id.raw, (currentValue ?: current.parameterValues[id] ?: parameter.default).coerceIn(parameter.min, parameter.max)) }
		})
	}
	/** Locks and resets queue behind the authored values already shown, so neither can overtake the other. */
	private fun editPreviewSession(request: kotlinx.serialization.json.JsonObject) {
		val state = currentWorkspaceState() ?: return
		val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return
		commitPose(showPendingPose(emptyMap()), state, { expected ->
			port.setPreviewSession(kotlinx.serialization.json.JsonObject(request + ("state" to kotlinx.serialization.json.JsonPrimitive(expected))))
		})
	}

	fun setParameterValue(id: ParameterId, value: Float) = setParameterValues(mapOf(id to value))

    /** Panel input selects the destination axis even when its value already equals the shown key. */
    fun setParameterValuesFromPanel(values: Map<ParameterId, Float>) {
        val selected = values.filterValues(Float::isFinite).keys
        if (selected.isEmpty()) return
        for (canvas in uiState.value.activeWorkspace.canvases) {
            if (canvas.mode == CanvasMode.EDIT) canvasEditorFor(canvas.id).selectDeformationParameters(selected)
        }
        setParameterValues(values)
    }

    fun setParameterValueFromPanel(id: ParameterId, value: Float) = setParameterValuesFromPanel(mapOf(id to value))

	@Volatile private var cachedParametersSource: List<io.github.psd2live.rig.model.Parameter>? = null
	private var cachedParametersById: Map<ParameterId, io.github.psd2live.rig.model.Parameter> = emptyMap()

	private fun parametersById(model: RigPreviewModel?): Map<ParameterId, io.github.psd2live.rig.model.Parameter> {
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
	fun setParameterValues(values: Map<ParameterId, Float>) = setParameterValues(values, currentAutoKey())

	internal fun setParameterValues(values: Map<ParameterId, Float>, autoKey: kotlinx.serialization.json.JsonObject?) {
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

	private fun currentAutoKey(): kotlinx.serialization.json.JsonObject? = editingMotionClip().takeIf { motionEditor.autoKey }?.let { clip ->
		kotlinx.serialization.json.buildJsonObject { put("clip_id", clip.id); put("time", motionEditor.livePlayhead.coerceIn(0f, clip.duration)); put("snap", motionEditor.snapToFrames) }
	}
	private fun submitParameterValues(values: Map<ParameterId, Float>, expectedState: String,
		extras: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()), autoKey: kotlinx.serialization.json.JsonObject? = currentAutoKey()) {
		if (values.isNotEmpty()) stopPlaybackForAuthoring()
		submitParameterValues(showPendingPose(values), expectedState, extras, autoKey)
	}

	private fun submitParameterValues(pending: PendingPose, expectedState: String,
		extras: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
		autoKey: kotlinx.serialization.json.JsonObject? = currentAutoKey()): kotlinx.coroutines.Deferred<Boolean>? {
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

	private fun updateParameterScrub(values: Map<ParameterId, Float>): Boolean {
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
	internal fun parameterScrubPose(current: PSD2LiveState, values: Map<ParameterId, Float>): Map<ParameterId, Float> {
		val pending = pendingPoseValues(current)
		val shown = if (pending.isEmpty()) values else values + pending
		val scrub = parameterScrub ?: return shown
		return if (scrub.generation == current.projectOpenGeneration && scrub.workspaceId == current.activeWorkspace.id && scrub.overrides.isNotEmpty())
			shown + scrub.overrides else shown
	}

	private var parameterSnapJob: Job? = null
	private var parameterSnapNoticeJob: Job? = null
	private val _parameterSnapNotice = MutableStateFlow<String?>(null)
	/** Brief non-intrusive notice shown on the edit canvas when deformation snaps parameters to nearest keys. */
	val parameterSnapNotice: StateFlow<String?> = _parameterSnapNotice.asStateFlow()

	private fun showParameterSnapNotice(targets: Map<ParameterId, Float>, puppet: io.github.psd2live.rig.model.PuppetModel) {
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

	/** True while a snap-to-nearest-key animation is running. */
	val isSnappingParameters: Boolean get() = parameterSnapJob?.isActive == true

	/**
	 * If the current pose sits between keys on any axis of [kind]/[id], animates those parameters to
	 * the nearest key (Cubism-style) then invokes [onReady]. Returns true when a snap animation
	 * started; false when already on-key (and [onReady] has already been called).
	 */
	fun snapToNearestKeys(kind: String, id: String, onReady: () -> Unit): Boolean {
		val puppet = _state.value.previewModel?.rig?.puppet ?: return false
		val axes = puppet.keyformAxesFor(kind, id)
		return snapAxesToNearestKeys(axes, onReady)
	}

	/** Same as [snapToNearestKeys] for the union of axes across several edit targets. */
	fun snapTargetsToNearestKeys(targets: List<Pair<String, String>>, onReady: () -> Unit): Boolean {
		val puppet = _state.value.previewModel?.rig?.puppet ?: return false
		if (targets.isEmpty()) return false
		val axes = targets.flatMap { (kind, id) -> puppet.keyformAxesFor(kind, id) }
			.distinctBy { it.parameterId to it.keys.contentHashCode() }
		return snapAxesToNearestKeys(axes, onReady)
	}

	/**
	 * Glue welds where the meshes rest, as Cubism's glue: when the pose is off its defaults, animates every parameter
	 * back to its default, as [snapToNearestKeys] does, then invokes [onReady]. Returns true when an animation started;
	 * false when the pose already rests.
	 */
	fun snapPoseToDefaults(onReady: () -> Unit): Boolean {
		val puppet = _state.value.previewModel?.rig?.puppet ?: return false
		val pose = _state.value.parameterValues
		val targets = puppet.parameters.filter { parameter ->
			pose[parameter.id]?.let { kotlin.math.abs(it - parameter.default) >= io.github.psd2live.rig.model.EPS_KEY } == true
		}.associate { it.id to it.default }
		if (targets.isEmpty()) return false
		val expectedState = currentWorkspaceState() ?: return false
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

	fun snapAxesToNearestKeys(axes: List<io.github.psd2live.rig.model.KeyformAxis>, onReady: () -> Unit): Boolean {
		val puppet = _state.value.previewModel?.rig?.puppet ?: return false
        return snapAxesToNearestKeysOnModel(axes, puppet, onReady)
    }

    internal fun snapAxesToNearestKeysOnModel(axes: List<io.github.psd2live.rig.model.KeyformAxis>, puppet: io.github.psd2live.rig.model.PuppetModel,
                                            onReady: () -> Unit): Boolean {
		if (axes.isEmpty()) return false
		val pose = _state.value.parameterValues
		val defaults = puppet.parameters.associate { it.id to it.default }
		val targets = io.github.psd2live.core.nearestKeyPose(axes, pose, defaults)
		if (targets.isEmpty()) return false
		val expectedState = currentWorkspaceState() ?: return false
		showParameterSnapNotice(targets, puppet)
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
	 * Eases [targets] in as the authored pose every view shows, then commits them once. The frames are a pending
	 * change, so a commit landing meanwhile keeps them; a cancelled snap returns to the committed pose.
	 */
	private suspend fun animateParameterValues(targets: Map<ParameterId, Float>, durationMs: Long, state: String) {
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
	fun unbindParameterFromSelection(id: ParameterId) {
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

	fun resetParameter(id: ParameterId) {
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

	private fun samePoseValues(a: Map<ParameterId, Float>, b: Map<ParameterId, Float>): Boolean {
		if (a === b) return true
		if (a.size != b.size) return false
		for ((id, av) in a) {
			val bv = b[id] ?: return false
			if (kotlin.math.abs(av - bv) > 1e-5f) return false
		}
		return true
	}

	private fun resetMotionDynamics() {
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
    internal fun projectAuthoredPose(expected: PSD2LiveState, pose: io.github.psd2live.application.WorkspacePose,
                                    changed: Boolean, commit: PendingPoseCommit? = null,
                                    documentProjection: () -> Unit) = synchronized(stateLock) {
        checkPoseProjection(expected)
        documentProjection()
        applyPreviewSession(_state.value, pose, changed, commit)
    }

    private fun checkPoseProjection(expected: PSD2LiveState) {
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
    internal fun applyPreviewSession(expected: PSD2LiveState, pose: io.github.psd2live.application.WorkspacePose,
                                     persistedChange: Boolean, commit: PendingPoseCommit? = null) = synchronized(stateLock) {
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
    internal fun projectWorkspacePoses(expected: PSD2LiveState, poses: Map<String, io.github.psd2live.application.WorkspacePose>) = synchronized(stateLock) {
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

	fun resetAllParameters() {
		editPreviewSession(kotlinx.serialization.json.buildJsonObject { put("mode", "reset") })
	}

	fun resetPreviewParameters() {
		resetAllParameters()
	}

	private fun pruneParameterSnapshotPreview(current: PSD2LiveState) {
		val hover = parameterSnapshotHover ?: return
		if (hover.generation != current.projectOpenGeneration || hover.workspaceId != current.activeWorkspace.id ||
			hover.canvasId != current.activeCanvas.id || current.previewModel == null ||
			current.parameterSnapshots.none { it.id == hover.snapshotId }) parameterSnapshotHover = null
	}

	internal fun previewParameterSnapshot(id: String): ParameterSnapshotPreview? {
		val current = _state.value
		if (current.previewModel == null || current.parameterSnapshots.none { it.id == id }) return null
		return ParameterSnapshotPreview(id, current.projectOpenGeneration, current.activeWorkspace.id,
			current.activeCanvas.id).also { parameterSnapshotHover = it }
	}

	internal fun clearParameterSnapshotPreview(preview: ParameterSnapshotPreview) {
		if (parameterSnapshotHover === preview) parameterSnapshotHover = null
	}

	internal fun parameterSnapshotPreviewFor(canvasId: String): ParameterSnapshot? {
		val hover = parameterSnapshotHover ?: return null
		val current = _state.value
		if (hover.generation != current.projectOpenGeneration || hover.workspaceId != current.activeWorkspace.id ||
			hover.canvasId != canvasId || hover.canvasId != current.activeCanvas.id) return null
		return current.parameterSnapshots.firstOrNull { it.id == hover.snapshotId }
	}

	/** Saves every parameter as the parameters panel shows it, the live pose included while previewing. */
	fun saveParameterSnapshot(name: String = "") {
        val values = shownParameterValues() ?: return
        editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.CreateSnapshot(java.util.UUID.randomUUID().toString(), name, values))
    }

    fun overwriteParameterSnapshot(id: String) {
        val values = shownParameterValues() ?: return
        editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.UpdateSnapshot(id, values = values))
    }

	/** Loads a saved pose onto the parameters it still names; locked parameters keep their value. */
	fun applyParameterSnapshot(id: String) {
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

	fun renameParameterSnapshot(id: String, name: String) {
        editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.UpdateSnapshot(id, name = name))
    }

    fun deleteParameterSnapshot(id: String) {
        editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.DeleteSnapshot(id))
    }

	/**
	 * Guides set while an edit, a pose commit or a gesture was still running: an auxiliary write would issue a
	 * new state and reject that edit, so the canvases show these until [commitCanvasGuides] can save them.
	 */
	private var pendingCanvasGuides by mutableStateOf<Pair<Long, List<io.github.psd2live.project.CanvasGuide>>?>(null)
	private var canvasGuideCommit: kotlinx.coroutines.Job? = null
	/** The guides set on the clear before last, for one step of [restoreClearedCanvasGuides]. Session only. */
	var clearedCanvasGuides by mutableStateOf<Pair<Long, List<io.github.psd2live.project.CanvasGuide>>?>(null)
		private set

	/** The guides the edit canvases show: the ones still waiting to be saved, else the project's. */
	fun canvasGuides(state: PSD2LiveState): List<io.github.psd2live.project.CanvasGuide> =
		pendingCanvasGuides?.takeIf { it.first == state.projectOpenGeneration }?.second ?: state.canvasGuides

	/** Replaces the edit canvases' ruler guides, as saved project data beside the snapshots, once no edit is running. */
	fun setCanvasGuides(guides: List<io.github.psd2live.project.CanvasGuide>) {
		val current = _state.value
		if (current.analysis == null || guides == canvasGuides(current)) return
		pendingCanvasGuides = current.projectOpenGeneration to guides
		if (canvasGuideCommit?.isActive != true) canvasGuideCommit = scope.launch { commitCanvasGuides() }
	}

	fun clearCanvasGuides() {
		val current = _state.value
		val guides = canvasGuides(current)
		if (guides.isEmpty()) return
		clearedCanvasGuides = current.projectOpenGeneration to guides
		setCanvasGuides(emptyList())
	}

	/** Puts back the guides the last clear removed, beside any drawn since. */
	fun restoreClearedCanvasGuides() {
		val (generation, cleared) = clearedCanvasGuides ?: return
		clearedCanvasGuides = null
		val current = _state.value
		if (generation != current.projectOpenGeneration) return
		setCanvasGuides(cleared.fold(canvasGuides(current)) { guides, guide ->
			if (guides.any { it.id == guide.id }) guides else io.github.psd2live.ui.CanvasGuides.put(guides, guide) })
	}

	private fun workspaceIdle(state: PSD2LiveState) = !state.workspaceEditBusy && !state.editorDraftBusy
	private fun canvasEditorsIdle() = editorsSnapshot().none { it.busy || it.inGesture }

	private suspend fun commitCanvasGuides() {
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
	internal fun aidCanvas(state: PSD2LiveState = _state.value): CanvasWindowState? {
		val workspace = state.activeWorkspace
		return workspace.activeCanvas.takeIf { it.mode == CanvasMode.EDIT && it.id !in workspace.hiddenModules }
			?: workspace.canvases.firstOrNull { it.mode == CanvasMode.EDIT && it.id !in workspace.hiddenModules }
	}

	/** Turns the onion skin of [aidCanvas] on or off, or changes its settings. */
	fun setOnionSkin(update: (io.github.psd2live.ui.CanvasAidOptions) -> io.github.psd2live.ui.CanvasAidOptions) {
		val canvas = aidCanvas() ?: return
		setCanvasViewOptions(canvas.id, canvas.view.copy(aids = update(canvas.view.aids)), CanvasMode.EDIT)
	}

	/** The random pose's settings, and the pose it replaced while one is shown. Session only. */
	internal val randomPose = RandomPoseControls()

	/**
	 * Sets the unlocked parameters of the scope to random values in their ranges, to look for the combinations
	 * that break. The first random pose remembers the values it replaced, so [restoreRandomPose] puts them back
	 * however many follow. The pose is authored like a slider's, without keying an open motion.
	 */
	fun applyRandomPose(canvasId: String) {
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
	internal fun randomPoseRestorable(restore: RandomPoseRestore, state: PSD2LiveState = _state.value) =
		restore.generation == state.projectOpenGeneration && restore.workspaceId == state.activeWorkspace.id &&
			state.previewModel != null

	/** Puts back the pose the first random pose replaced. */
	fun restoreRandomPose() {
		val saved = randomPose.restore ?: return
		randomPose.restore = null
		val current = _state.value
		if (!randomPoseRestorable(saved, current)) return
		val known = current.previewModel?.rig?.puppet?.parameters?.mapTo(HashSet()) { it.id } ?: return
		setParameterValues(saved.values.filterKeys { it in known && it !in current.lockedParameters }, autoKey = null)
	}

	/** Every parameter as the parameters panel shows it, the live pose included while previewing. */
	internal fun shownParameterValues(): Map<ParameterId, Float>? {
		val current = _state.value
		val parameters = current.previewModel?.rig?.puppet?.parameters ?: return null
		val live = current.activeCanvas.mode == CanvasMode.PREVIEW && current.activeWorkspace.pose?.authoringPose != true && current.previewLive && (current.animationEnabled || current.mouseTrackingEnabled ||
			current.previewPhysicsActive)
		val pose = if (live) livePose.value else emptyMap()
		return parameters.associate { it.id to (pose[it.id] ?: current.parameterValues[it.id] ?: it.default) }
	}

	fun unlockAllParameters() {
		val locked = _state.value.lockedParameters
		if (locked.isNotEmpty()) editPreviewSession(kotlinx.serialization.json.buildJsonObject { put("mode", "set"); putJsonObject("locks") { locked.forEach { put(it.raw, false) } } })
	}

	fun setMouseTrackingEnabled(enabled: Boolean) {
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

	fun setSmoothMouseTracking(enabled: Boolean) {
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

	fun updatePointer(screenNormX: Float, screenNormY: Float, owner: String? = null) {
        if (owner != null) canvasPointers[owner] = screenNormX.coerceIn(-1f, 1f) to screenNormY.coerceIn(-1f, 1f)
        pointerOwner = owner
		pointerActive = true
		pointerX = screenNormX.coerceIn(-1f, 1f)
		pointerY = screenNormY.coerceIn(-1f, 1f)
		sendPlaybackPointer(pointerX to -pointerY)
	}

	/** Only the coordinates: the next clock frame evaluates them, so a mouse move costs no frame or state update. */
	private fun sendPlaybackPointer(pointer: Pair<Float, Float>?) {
		val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return
		try { port.playbackPointer(pointer) } catch (_: IllegalArgumentException) { /* A non-finite pointer is not tracked. */ }
	}

	fun clearPointer(owner: String? = null) {
        if (owner != null) canvasPointers.remove(owner) else canvasPointers.clear()
        if (owner != null && pointerOwner != owner) return
        pointerOwner = null
		pointerActive = false
		processPointerActive = false
		sendPlaybackPointer(null)
	}

	fun clearErrorMessage() {
		updateState { it.copy(errorMessage = null) }
	}

	fun setErrorMessage(message: String?) {
		updateState { it.copy(errorMessage = message) }
	}

	fun setStatusText(text: String) {
		updateState { it.copy(statusText = text) }
	}

	fun clearExportSuccess() {
		updateState { it.copy(exportSuccess = null, focusCanvasRequest = it.focusCanvasRequest + 1) }
	}

    /** Model > Reload PSD: refresh textures in this project; starting over from a PSD still goes through analyze. */
    fun reloadPsd(path: Path) {
        if (_state.value.isBusy || _state.value.projectSaving || _state.value.analysis == null) return
        flushEditorFields()
        endSwing()
        previewRebuildJob?.cancel()
        activeWorkJob = scope.launch {
            try {
                val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
                workspace.awaitEditorDrafts()
                _state.first { !it.workspaceEditBusy }
                val expected = workspace.snapshot()
                updateState { it.copy(isAnalyzing = true, isIndeterminateProgress = true, errorMessage = null, statusText = tr("status.analyzing")) }
                val result = withContext(io.github.psd2live.application.WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) {
                    workspace.reloadPsd(expected.state, path.toAbsolutePath().normalize().toString())
                }
                updateState { it.copy(statusText = tr(if (result.applied) "psdReload.completed" else "psdReload.unchanged")) }
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                val detail = workspaceFailureMessage(failure)
                updateState { it.withLog(tr("log.failed", detail), level = LogLevel.ERROR, tag = "Analysis")
                    .copy(errorMessage = detail, statusText = tr("status.failed", detail)) }
            } finally { updateState { it.copy(isAnalyzing = false, isIndeterminateProgress = false) } }
        }
    }

    internal fun rememberExternalPsd(path: String) = updateState { it.copy(externalPsdPath = path) }

    fun analyze(discardUnsaved: Boolean = false, checkImportedMeshSplits: Boolean = true) {
        if (_state.value.isBusy || _state.value.projectSaving) return
        val rawInput = _state.value.inputPath.trim()
        if (rawInput.isEmpty()) { updateState { it.copy(errorMessage = tr("dialog.inputRequired")) }; return }
        val input = Path.of(rawInput)
        val name = input.fileName.toString()
        // A layout manifest (or a zip holding one) opens as a Layout project to arrange before generating.
        val layout = name.endsWith(".json", true) || name.endsWith(".zip", true)
        if (!Files.isRegularFile(input) || !(layout || name.endsWith(".psd", true))) {
            updateState { it.copy(errorMessage = tr("dialog.inputInvalid", input)) }; return
        }
        val path = input.toAbsolutePath().normalize().toString()
        val choices = startChoices
        startWorkspaceImport(discardUnsaved, tr("status.analyzing"), afterImport = {
            leaveStartPage()
            openWorkspacePreset(if (layout) WorkspacePreset.LAYOUT else WorkspacePreset.EDIT)
            if (!layout) {
                if (choices.initialMode() != io.github.psd2live.application.WorkspaceInitialModifiers.EMPTY)
                    paint.importPresetContinuation.start(_state.value.projectOpenGeneration, choices)
                if (checkImportedMeshSplits) {
                    offerImportMeshSplit(_state.value.previewModel?.analysis?.source?.layers.orEmpty().map { it.id.raw })
                }
                paint.resumeMeshSplits()
            }
        }) { if (layout) it.importLayout(path, discardUnsaved) else it.importPsd(path, discardUnsaved,
            io.github.psd2live.application.WorkspaceInitialModifiers.EMPTY) }
    }

    private val psdGuideDelegate = lazy { PsdGuideState(scope) }
    internal val psdGuide by psdGuideDelegate

    internal fun openPsdGuide(path: Path, outputDirectory: Path? = null) {
        val target = path.toAbsolutePath().normalize()
        if (!_state.value.showPsdImportGuide && AppPage.PSD_GUIDE !in openPages) {
            importPsdWithDefaults(target, outputDirectory)
            return
        }
        val host = (workspaceBackend as? DesktopWorkspace)?.host ?: return
        psdGuide.request(target, outputDirectory, host, _state.value.mutedPrompts)
        showPage(AppPage.PSD_GUIDE, PSD_GUIDE_CONTENT)
    }

    internal fun discardPsdGuide() {
        if (!psdGuide.discard((workspaceBackend as? DesktopWorkspace)?.host, _state.value.mutedPrompts)) return
        openPages = openPages - AppPage.PSD_GUIDE
        if (_state.value.analysis == null) showStartPage() else showWorkspace()
    }

    internal fun skipPsdGuideOnce() = finishPsdGuideWithDefaults(disableGuide = false)

    internal fun disablePsdGuideAndImport() = finishPsdGuideWithDefaults(disableGuide = true)

    private fun finishPsdGuideWithDefaults(disableGuide: Boolean) {
        val workspace = workspaceBackend as? DesktopWorkspace ?: return
        if (psdGuide.busy || psdGuide.saving || _state.value.isBusy || _state.value.projectSaving) return
        val draft = psdGuide.guide ?: return
        withSavedChanges {
            if (psdGuide.busy || psdGuide.saving || psdGuide.guide !== draft) return@withSavedChanges
            if (disableGuide) setPromptEnabled(AppPrompt.PSD_IMPORT_GUIDE, false)
            flushEditorFields()
            endSwing()
            previewRebuildJob?.cancel()
            psdGuide.installDefaults(
                host = workspace.host,
                autoSplit = _state.value.autoDetectMeshSplitsOnImport,
                before = { preparePsdGuideExecution(workspace) },
                onSuccess = { completePsdGuideInstall(draft.path, psdGuide.outputDirectory) },
            )
        }
    }

    private fun importPsdWithDefaults(target: Path, outputDirectory: Path?) {
        val workspace = workspaceBackend as? DesktopWorkspace ?: return
        if (psdGuide.busy || psdGuide.saving || _state.value.isBusy || _state.value.projectSaving) return
        withSavedChanges {
            if (psdGuide.busy || psdGuide.saving || _state.value.isBusy || _state.value.projectSaving) return@withSavedChanges
            flushEditorFields()
            endSwing()
            previewRebuildJob?.cancel()
            psdGuide.importWithDefaults(
                path = target,
                outputDirectory = outputDirectory,
                host = workspace.host,
                autoSplit = _state.value.autoDetectMeshSplitsOnImport,
                before = { preparePsdGuideExecution(workspace) },
                onSuccess = { completePsdGuideInstall(target, outputDirectory) },
                onError = ::setErrorMessage,
            )
        }
    }

    internal fun createPsdGuideProject(onCompleted: (() -> Unit)? = null) {
        val workspace = workspaceBackend as? DesktopWorkspace ?: return
        if (psdGuide.busy || psdGuide.saving || _state.value.isBusy || _state.value.projectSaving) return
        val draft = psdGuide.guide ?: return
        val candidate = psdGuide.finalCandidate ?: return
        withSavedChanges {
            if (psdGuide.guide !== draft || psdGuide.finalCandidate !== candidate) return@withSavedChanges
            flushEditorFields()
            endSwing()
            previewRebuildJob?.cancel()
            psdGuide.install(
                workspace.host,
                before = { preparePsdGuideExecution(workspace) },
                onSuccess = {
                    completePsdGuideInstall(draft.path, psdGuide.outputDirectory)
                    onCompleted?.invoke()
                },
            )
        }
    }

    private suspend fun preparePsdGuideExecution(
        workspace: DesktopWorkspace,
    ): io.github.psd2live.application.WorkspaceExecution {
        awaitProjectDrafts(workspace, true)
        _state.first { !it.workspaceEditBusy }
        val expected = workspace.snapshot()
        return io.github.psd2live.application.WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)
    }

    private fun completePsdGuideInstall(inputPath: Path, outputDirectory: Path?) {
        outputDirectory?.let { setOutputPath(it.toAbsolutePath().toString()) }
        setInputPath(inputPath.toString())
        psdGuide.clear()
        openPages = openPages - AppPage.PSD_GUIDE
        leaveStartPage()
        openWorkspacePreset(WorkspacePreset.EDIT)
    }

    /** Both adapters invoke the same application source capability; only this entry owns GUI confirmation. */
    fun importCmo3(path: Path, mode: io.github.psd2live.core.import.Cmo3ImportMode) {
        if (_state.value.isBusy || _state.value.projectSaving) return
        if (mode == io.github.psd2live.core.import.Cmo3ImportMode.NEW && _state.value.analysis != null) {
            withSavedChanges { startCmo3Import(path, mode, discardUnsaved = true) }
        } else startCmo3Import(path, mode, discardUnsaved = false)
    }

    private fun startCmo3Import(path: Path, mode: io.github.psd2live.core.import.Cmo3ImportMode, discardUnsaved: Boolean) =
        startWorkspaceImport(discardUnsaved, tr("cmo3.importing"), afterImport = {
            if (mode == io.github.psd2live.core.import.Cmo3ImportMode.NEW) leaveStartPage()
        }) {
            it.importCmo3(path.toAbsolutePath().normalize(), mode, discardUnsaved)
        }

    private fun startWorkspaceImport(discardUnsaved: Boolean, status: String, afterImport: () -> Unit = {},
                                     action: suspend (io.github.psd2live.application.WorkspaceSourcePort) -> Unit) {
        flushEditorFields()
        endSwing()
        previewRebuildJob?.cancel()
        activeWorkJob = scope.launch {
            try {
                val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
                awaitProjectDrafts(workspace, discardUnsaved)
                _state.first { !it.workspaceEditBusy }
                val expected = workspace.snapshot()
                updateState { it.copy(isAnalyzing = true, isIndeterminateProgress = true, errorMessage = null, statusText = status) }
                withContext(io.github.psd2live.application.WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) { action(workspace) }
                updateState { it.copy(isAnalyzing = false, isIndeterminateProgress = false) }
                afterImport()
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                val detail = workspaceFailureMessage(failure)
                updateState { it.withLog(tr("log.failed", detail), level = LogLevel.ERROR, tag = "Analysis")
                    .copy(errorMessage = detail, statusText = tr("status.failed", detail)) }
            } finally { updateState { it.copy(isAnalyzing = false, isIndeterminateProgress = false) } }
        }
    }

	fun generateRig(
		targetOutputPath: String? = null,
		mode: io.github.psd2live.application.ModelExportMode = io.github.psd2live.application.ModelExportMode.CONFIGURED,
	) {
		if (!targetOutputPath.isNullOrBlank()) setOutputPath(targetOutputPath)
		val current = _state.value
		if (current.analysis == null) {
			updateState { it.copy(errorMessage = tr("error.noPsdLoaded")) }; return
		}
		var output = current.outputPath.trim()
		if (output.isEmpty()) {
			val input = runCatching { Path.of(current.inputPath).toAbsolutePath().normalize() }.getOrNull()
			if (input?.fileName == null) {
				updateState { it.copy(errorMessage = tr("dialog.outputRequired")) }; return
			}
			output = input.parent.resolve(input.fileName.toString().substringBeforeLast('.') + "-psd2live").toString()
			setOutputPath(output)
		}
		if (mode == io.github.psd2live.application.ModelExportMode.CONFIGURED && !current.exportCmo3 && !current.exportMoc3) {
			updateState { it.copy(errorMessage = tr("dialog.exportFormatRequired")) }; return
		}
		val directory = exportDirectoryOf(output) ?: return
		lastExportDirectory = directory.toString()
		launchWorkspaceExport(false, { port, state -> port.exportModel(state, directory.toString(), mode = mode) }) { result ->
			val files = result.getValue("files").jsonArray
			val warnings = result.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }
			updateState { state ->
				state.withLogs(listOf(tr("log.outputFiles")) + files.map {
					"• " + it.jsonObject.getValue("path").jsonPrimitive.content + " (" +
						it.jsonObject.getValue("bytes").jsonPrimitive.content + " bytes)"
				}, level = LogLevel.INFO, tag = "Export").let {
					if (warnings.isEmpty()) it else it.withLogs(listOf(tr("log.warnings")) + warnings.map { text -> "• $text" },
						level = LogLevel.WARNING, tag = "Export")
				}.copy(progress = 1f, statusText = tr("status.completed", files.size, warnings.size))
			}
			reportExportSuccess(ExportSuccess(tr("dialog.exportSuccess", files.size), directory.toString(),
				tr("log.warnings").takeIf { warnings.isNotEmpty() }, warnings))
		}
	}

	fun openExportDialog(kind: ExportDialogKind = ExportDialogKind.MOC3) {
		updateState { it.copy(exportDialogKind = kind) }
	}

	fun closeExportDialog() {
		updateState {
			it.copy(
				exportDialogKind = null,
				focusCanvasRequest = it.focusCanvasRequest + 1,
			)
		}
	}

	fun openExportPsdDialog() {
		if (_state.value.analysis == null) return
		updateState { it.copy(showExportPsdDialog = true) }
	}

	fun closeExportPsdDialog() {
		updateState { it.copy(showExportPsdDialog = false) }
	}

	/** Opens the export dialog of one neutral target (File > Export as). */
	fun openOtherExport(targetId: String) {
		if (_state.value.previewModel == null) return
		updateState { it.copy(otherExportTarget = targetId) }
	}

	fun closeOtherExport() {
		updateState { it.copy(otherExportTarget = null, focusCanvasRequest = it.focusCanvasRequest + 1) }
	}

	/** Motion clips an export can render, by id and name, compiled from the current rig. */
	internal fun exportClipChoices(): List<Pair<String, String>> {
		val preview = _state.value.previewModel ?: return emptyList()
		return runCatching { io.github.psd2live.core.RigIrCompiler.compile(preview).clips.map { it.id to it.name } }.getOrDefault(emptyList())
	}

	/** Settings changed in an export-as dialog, by target and key, kept while the app runs; the rest stay at their defaults. */
	private val otherExportEdits = androidx.compose.runtime.mutableStateMapOf<Pair<String, String>, String>()

	internal fun otherExportSetting(target: io.github.psd2live.format.compile.ExportTarget, key: String): String? =
		otherExportEdits[target.id to key]

	/** Sets one of [target]'s settings; null restores its default. */
	internal fun setOtherExportSetting(target: io.github.psd2live.format.compile.ExportTarget, key: String, value: String?) {
		if (value == null) otherExportEdits.remove(target.id to key) else otherExportEdits[target.id to key] = value
	}

	/** The settings to send for [target]: only the ones the user changed. */
	internal fun otherExportSettings(target: io.github.psd2live.format.compile.ExportTarget): Map<String, String> =
		target.settings.mapNotNull { setting -> otherExportEdits[target.id to setting.key]?.let { setting.key to it } }.toMap()

	/** The neutral targets offered beside the Cubism export. */
	internal fun otherExportTargets(): List<io.github.psd2live.format.compile.ExportTarget> =
		io.github.psd2live.core.ExportService.registry(exportConfig()).targets.filter { it.id != "moc3" && it.id != "cmo3" }

	/** What [target]'s settings start from before the user changes them: the project's export settings where it reads them. */
	internal fun exportTargetDefaults(target: io.github.psd2live.format.compile.ExportTarget): Map<String, String> =
		io.github.psd2live.core.ExportService.options(target, "model", exportConfig()).settings

	private fun exportConfig(): PipelineConfig = _state.value.previewModel?.config ?: PipelineConfig()

	/** Exports the committed rig through [targetId] into a folder named after the target under the output path. */
	internal fun exportOtherFormat(targetId: String, settings: Map<String, String>) {
		val root = _state.value.outputPath.trim().takeIf { it.isNotBlank() }
			?: run { updateState { it.copy(errorMessage = tr("export.other.noOutput")) }; return }
		val name = (_state.value.projectSourceName ?: "model").substringBeforeLast('.')
		val target = (exportDirectoryOf(root) ?: return).resolve("$name-$targetId")
		launchWorkspaceExport(false, { port, state -> port.exportTarget(state, targetId, target.toString(), settings) }) { result ->
			val count = result.getValue("files").jsonArray.size
			val losses = result["losses"]?.jsonArray.orEmpty().map { it.jsonObject }
				.distinctBy { it["note"]?.jsonPrimitive?.content }
				.map { "${tr("export.loss.${it["handling"]?.jsonPrimitive?.content}")}: ${it["note"]?.jsonPrimitive?.content}" }
			addLog(tr("export.other.done", count, target.toString()), level = LogLevel.SUCCESS, tag = "Export")
			if (losses.isNotEmpty()) updateState { it.withLogs(listOf(tr("export.other.losses", losses.size)) + losses.map { line -> "• $line" },
				level = LogLevel.WARNING, tag = "Export") }
			updateState { it.copy(progress = 1f, statusText = tr("export.other.done", count, target.fileName.toString())) }
			reportExportSuccess(ExportSuccess(tr("export.other.success", tr("export.target.$targetId"), count), target.toString(),
				tr("export.other.losses", losses.size).takeIf { losses.isNotEmpty() }, losses))
		}
	}

	fun exportPsd(targetPath: Path, scale: Int = 1, includeGeneratedLayers: Boolean = true) {
		if (_state.value.analysis == null) {
			updateState { it.copy(errorMessage = tr("error.noPsdLoaded")) }; return
		}
		val target = targetPath.toAbsolutePath().normalize()
		launchWorkspaceExport(true, { port, state -> port.exportPsd(state, target.toString(), scale, includeGeneratedLayers) }) { result ->
			addLog(tr("log.exportPsdSuccess", target.fileName.toString(), result.getValue("layers").jsonPrimitive.int,
				result.getValue("bytes").jsonPrimitive.long), level = LogLevel.SUCCESS, tag = "Export")
			updateState { it.copy(progress = 1f, statusText = tr("exportPsd.completed", target.fileName.toString())) }
			reportExportSuccess(ExportSuccess(tr("exportPsd.success", target.fileName.toString()), target.parent.toString()))
		}
	}

	/**
	 * Every GUI export ends here: the export's dialog closes and, unless the user turned it off, the export-success
	 * dialog reports what was written and offers its folder. With it off, the log and status bar still say so.
	 */
	private fun reportExportSuccess(success: ExportSuccess) {
		updateState {
			it.copy(exportDialogKind = null, showExportPsdDialog = false, otherExportTarget = null,
				exportSuccess = success.takeIf { _ -> AppPrompt.EXPORT_SUCCESS !in it.mutedPrompts },
				focusCanvasRequest = it.focusCanvasRequest + 1)
		}
	}

	private fun launchWorkspaceExport(psd: Boolean,
		action: suspend (io.github.psd2live.application.WorkspaceOutputPort, String) -> kotlinx.serialization.json.JsonObject,
		succeeded: (kotlinx.serialization.json.JsonObject) -> Unit) {
		val workspace = workspaceBackend ?: return
		flushEditorFields()
		val expected = workspace.snapshot()
		if (!expected.loaded || expected.projectId == null) return
		val generation = _state.value.projectOpenGeneration
		activeWorkJob?.cancel()
		val exportJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
			val owner = kotlinx.coroutines.currentCoroutineContext()[Job]
			fun currentExport() = activeWorkJob === owner && _state.value.projectId == expected.projectId &&
				_state.value.projectOpenGeneration == generation
			if (!currentExport()) return@launch
			val completion = io.github.psd2live.application.WorkspaceJobCompletion()
			// Indeterminate until the export reports a fraction: export targets render and encode without
			// reporting, and a bar stuck at 0 read as a hang.
			updateState { it.copy(isGenerating = !psd, isExportingPsd = psd, showExportPsdDialog = false,
				progress = 0f, isIndeterminateProgress = true, errorMessage = null, exportSuccess = null,
				statusText = tr("status.generating")) }
			try {
				val settled = workspace.settleEditorDrafts(expected.projectId, expected.state)
				val progress = io.github.psd2live.application.WorkspaceJobContext { fraction, message ->
					if (currentExport()) updateState { it.copy(progress = fraction, isIndeterminateProgress = false, statusText = message) }
				}
				val result = withContext(Dispatchers.Default + completion + progress +
					io.github.psd2live.application.WorkspaceExecution(expected.projectId, settled, MutationAuthor.USER)) {
					action(workspace, settled)
				}
				if (currentExport()) succeeded(result)
			} catch (failure: Throwable) {
				val committed = completion.result
				if (committed != null) { if (currentExport()) succeeded(committed.data) }
				else {
					if (failure is kotlinx.coroutines.CancellationException) throw failure
					val detail = workspaceFailureMessage(failure)
					if (currentExport()) updateState { it.withLog(tr("log.failed", detail), level = LogLevel.ERROR, tag = "Export")
						.copy(statusText = tr("status.failed", detail), errorMessage = detail) }
				}
			} finally { if (currentExport()) updateState { it.copy(isGenerating = false, isExportingPsd = false, isIndeterminateProgress = false) } }
		}
		activeWorkJob = exportJob
		exportJob.start()
	}

	/** Fast incremental update or CPU rebuild used by the authenticated Agent transaction boundary. */
	internal suspend fun buildAgentWorkspacePreview(source: SourceArt, config: PipelineConfig): RigPreviewModel =
		runInterruptible(Dispatchers.Default) {
			val current = _state.value.previewModel
			if (current != null && pipeline.canFastUpdateRig(current, source, config)) {
				pipeline.updateRigEdits(current, config)
			} else if (current != null && (current.analysis.source === source || current.analysis.source == source) &&
				current.config.copy(parentOverrides = config.parentOverrides, rigEdits = config.rigEdits, drawOrderOverrides = config.drawOrderOverrides,
					hairSimulationFront = config.hairSimulationFront, hairSimulationBack = config.hairSimulationBack) == config
			) {
				pipeline.rebuildPreview(current, config)
			} else {
				pipeline.buildPreview(source, config)
			}
		}

    internal suspend fun sampleAgentMotion(bundle: io.github.psd2live.core.CubismRuntimeBundle,
                                          parameters: List<ParameterId>, frames: Int, fps: Int,
                                          progress: (Float) -> Unit, cancelled: () -> Boolean): List<Map<ParameterId, Float>> =
        sdkSession.sampleMotionAwait(bundle, parameters, "AgentObservation", frames, fps, progress, cancelled)

	/**
	 * Shows one already-built authoritative commit atomically in Compose and the preview. Under Immediate-Mode SSOT,
	 * [next] is the single source of truth; a state already showing another project load is left alone.
	 */
	internal fun showWorkspaceCommit(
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
				selectedLayerId = current.selectedLayerId?.takeIf { selected ->
					preview.analysis.layers.any { it.source.id.raw == selected }
				},
				selectedLayerIds = current.selectedLayerIds.filterTo(LinkedHashSet()) { selected ->
					preview.analysis.layers.any { it.source.id.raw == selected }
				},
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
	private fun dropSettingsIntents(keys: Set<String>) {
		if (keys.isEmpty()) return
		synchronized(stateLock) {
			if (editorSettingsIntents.isEmpty()) return
			val kept = editorSettingsIntents.mapNotNull { intent -> kotlinx.serialization.json.JsonObject(intent - keys).takeIf { it.isNotEmpty() } }
			editorSettingsIntents.clear(); editorSettingsIntents.addAll(kept)
			editorYieldedSettings.addAll(keys)
		}
	}

	/** A queued draft gave up [fields] to another author's commit; the editor shows that commit's values. */
	internal fun reportDraftYielded(view: PSD2LiveState, fields: List<String>) = updateState { current ->
		if (current.projectId != view.projectId || current.projectOpenGeneration != view.projectOpenGeneration) current
		else current.withLog(level = LogLevel.WARNING, tag = "Workspace", message = tr("log.editorDraftConflict", fields.joinToString(", ")))
	}

	/** Ends what the open editor sessions still held: a replaced document (a checkout, a project load) discards it. */
	internal fun discardEditorSessionDrafts() = synchronized(stateLock) {
		editorSettingsIntents.clear(); editorSettingsEffects.clear(); editorYieldedSettings.clear(); editorTouchedSettings.clear()
		editorDraftHasDocumentEdits = false
		sceneHierarchy.clearPendingRigEdits()
	}

	internal fun refreshWorkspaceRenderer(preview: RigPreviewModel) = synchronized(stateLock) {
		// Publication belongs to the runtime commit. Renderer activation must not restore an old model.
		if (_state.value.previewModel === preview) refreshSdkSession(preview)
	}

	private fun scheduleRuntimeBundleUpdate() {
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

	private fun schedulePreviewRebuild() {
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

	private fun buildPreviewConfig(state: PSD2LiveState): PipelineConfig {
		val config = state.buildConfig()
		val previews = synchronized(stateLock) { previewMeshSettingsOverrides.toMap() }
		if (previews.isEmpty()) return config
		return config.copy(meshOverrides = config.meshOverrides + previews)
	}

	@Volatile internal var latestLiveParameters: Map<ParameterId, Float> = emptyMap()

	internal var compositorActiveCheck: () -> Boolean = { io.github.psd2live.render.SkiaGpu.hasActiveCompositor() }

	internal val livePoseChannel = LivePoseChannel()
	internal val liveHoverChannel = LiveHoverChannel()
	private val compositedParameterPanels = java.util.concurrent.atomic.AtomicInteger(0)
	internal val compositedTimelinePanels = java.util.concurrent.atomic.AtomicInteger(0)

	fun liveHoveredLayerId(): String? =
		if (compositorActiveCheck()) liveHoverChannel.hoveredLayerId else _state.value.hoveredLayerId

	fun liveHoveredDeformerId(): String? =
		if (compositorActiveCheck()) liveHoverChannel.hoveredDeformerId else _state.value.hoveredDeformerId

	fun liveHoverVersion(): Long = liveHoverChannel.version

	internal fun registerCompositedParameterPanel(): () -> Unit {
		compositedParameterPanels.incrementAndGet()
		return { compositedParameterPanels.decrementAndGet() }
	}

	internal fun registerCompositedTimelinePanel(): () -> Unit {
		compositedTimelinePanels.incrementAndGet()
		return { compositedTimelinePanels.decrementAndGet() }
	}

	private val _livePoseActiveState = mutableStateOf(false)
	/** Coarse state that flips only when live playback starts or stops, never per frame. */
	val livePoseActive: androidx.compose.runtime.State<Boolean> get() = _livePoseActiveState

	private val _livePoseDrivenIdsState = mutableStateOf<Set<ParameterId>>(emptySet())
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

	fun liveParameterValueNonSnapshot(id: ParameterId, authoredFallback: Float): Float =
		livePoseChannel.readValue(id, authoredFallback)

	internal val _livePose = MutableStateFlow<Map<ParameterId, Float>>(emptyMap())
	private val _livePoseShown = MutableStateFlow<Map<ParameterId, Float>>(emptyMap())
	/**
	 * Per-parameter mirror of [livePoseShown] for Compose. Reading [livePoseOf] only invalidates the caller when
	 * that parameter's live value changes, so the parameters list does not recompose every row on every frame.
	 */
	private val _livePoseSnapshot: SnapshotStateMap<ParameterId, Float> = mutableStateMapOf()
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
	private var livePoseShownNanos = 0L
	private val livePoseShowScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

	/**
	 * What every view shows for the active workspace: the authored pose (with changes still committing), the
	 * evaluated frame and open motion over it ([livePose]), and the slider being dragged on top — the same order the
	 * parameter sliders read it in.
	 */
	internal fun shownPose(current: PSD2LiveState, live: Map<ParameterId, Float> = livePose.value): Map<ParameterId, Float> {
		val scrub = parameterScrub?.takeIf { it.generation == current.projectOpenGeneration && it.workspaceId == current.activeWorkspace.id }
		val base = if (live.isEmpty()) current.parameterValues else current.parameterValues + live
		return if (scrub == null || scrub.overrides.isEmpty()) base else base + scrub.overrides
	}

	/** Compose-readable shown live value for [id]; reading it only invalidates when that entry changes. */
	fun livePoseOf(id: ParameterId): Float? = _livePoseSnapshot[id]

	/** The evaluated frame's part of [livePose]: animation, the pointer's look or paused physics. */
	@Volatile internal var liveFramePose: Map<ParameterId, Float> = emptyMap()
	/**
	 * The timeline's part of [livePose]: while a motion is selected the preview poses its curves at the playhead,
	 * playing or not, so the sliders of those parameters follow the playhead like the canvases do.
	 */
	@Volatile internal var motionFramePose: Map<ParameterId, Float> = emptyMap()

	private fun setLivePose(next: Map<ParameterId, Float>) {
		liveFramePose = next
		emitLivePose()
	}

	@JvmName("updateMotionFramePose")
	internal fun setMotionFramePose(next: Map<ParameterId, Float>) {
		if (next == motionFramePose) return
		motionFramePose = next
		emitLivePose()
	}

	private var lastDrivenKeyArray: Array<ParameterId>? = null

	/** Publish the frame and timeline poses to the StateFlow readers, and in time to what the panels show. */
	internal fun emitLivePose() {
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
	private fun showLivePose() {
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
	/** When the preview's frame pump last advanced the motion clock; the fallback loop stays out while it runs. */
	private var lastPumpTickNanos = 0L
	val activeMotionName: String? get() = processActiveMotion

	/** Plays a one-shot or starts idle on the shared process clock. */
	fun triggerMotion(name: String) {
		configurePlayback("trigger", kotlinx.serialization.json.buildJsonObject { put("name", name) })
	}

	internal fun stopProcessMotion(name: String? = null) {
		if (name != null && !name.equals(processActiveMotion, true)) return
		if (processActiveMotion == null) return
		processActiveMotion = null
		scope.launch { configurePlayback("stop_motion", kotlinx.serialization.json.buildJsonObject { name?.let { put("name", it) } }) }
	}

	private fun startMotionLoop() {
		// The preview's frame pump drives the clock (see [requestSdkFrame]), so motion, follow and physics
		// step with the frames the preview shows. This loop keeps them going when no pump runs.
		motionJob = scope.launch {
			while (isActive) {
				if (System.nanoTime() - lastPumpTickNanos > PUMP_IDLE_NANOS) tickMotion()
				delay((frameIntervalNanos(_state.value.rigEdits.physicsFps).takeIf { it > 0 } ?: UNLIMITED_TICK_NANOS) / 1_000_000L)
			}
		}
	}

    private val previewFrameRecovery = PreviewFrameRecovery()
    private fun tickMotion() {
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

	private var lastMergeBaseKeys: Array<ParameterId>? = null
	private var lastMergeOverlayKeys: Array<ParameterId>? = null
	private var lastMergeSlots: IntArray = IntArray(0)

	private fun mergeClampedCached(
		base: io.github.psd2live.rig.model.ParameterFloatMap,
		overlay: io.github.psd2live.rig.model.ParameterFloatMap,
		parameters: List<io.github.psd2live.rig.model.Parameter>,
	): io.github.psd2live.rig.model.ParameterFloatMap? {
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

	private fun advanceMotionFrame() {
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

	private fun stepSoftwarePhysics(playing: Boolean, state: PSD2LiveState, model: RigPreviewModel,
		inputs: Map<ParameterId, Float>, dt: Float): Map<ParameterId, Float> {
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
	internal fun resetPreviewPhysics() {
		if (!processPhysicsActive) return
		processPhysicsActive = false
		val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return
		scope.launch {
			val expected = currentWorkspaceState() ?: return@launch
			try { port.previewPhysics(kotlinx.serialization.json.buildJsonObject { put("state", expected); put("dt", 0); put("reset", true) }) }
			catch (_: io.github.psd2live.application.WorkspaceConflict) { /* A replacement owns its own fresh clock. */ }
		}
	}

	/**
	 * The physics outputs a paused preview shows over the edit pose. Cubism's update would also advance the
	 * paused motion, so the preview runs physics here, on the engine checked against the SDK frame by frame,
	 * and hands the outputs to the renderer with the pose.
	 */
	internal var pausedPhysics: Map<ParameterId, Float> = emptyMap()
	/** True once the paused physics has come to rest; the preview then stops asking for frames. */
	@Volatile var pausedPhysicsSettled = true
		private set

	private fun stepPausedPhysics(current: PSD2LiveState, model: RigPreviewModel?, on: Boolean, tracking: Boolean, dt: Float) {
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

	fun computeLiveParameters(model: RigPreviewModel, current: PSD2LiveState = _state.value,
		blink: Float = 1f, motion: Map<ParameterId, Float> = emptyMap()): Map<ParameterId, Float> =
		io.github.psd2live.core.boundedPreviewPose(processFrameValues.ifEmpty { current.parameterValues } + motion, model.rig.puppet.parameters)

	private fun findPreviewCanvasByViewId(snapshot: PSD2LiveState, viewId: String): CanvasWindowState? {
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

	fun requestSdkFrame(
		width: Int,
		height: Int,
		scale: Float,
		offsetX: Float,
		offsetY: Float,
		deltaTime: Float = 1f / 60f,
		frameTimeNanos: Long = System.nanoTime(),
        viewId: String = "",
		gpu: io.github.psd2live.render.WindowGpu? = null,
	) {
		var snapshot = _state.value
		var canvas = if (viewId.isNotEmpty()) findPreviewCanvasByViewId(snapshot, viewId) else null
		if (viewId.isNotEmpty() && canvas == null) return
		if (snapshot.previewModel == null) return
		// The canvas the panels follow drives the clock, once per frame it asks for.
		val drivesClock = canvas == null || canvas.id == snapshot.previewControlCanvas().id
		if (drivesClock) {
			lastPumpTickNanos = System.nanoTime()
			tickMotion()
		}
		val latest = _state.value
		if (latest.projectOpenGeneration != snapshot.projectOpenGeneration || latest.activeWorkspace.id != snapshot.activeWorkspace.id) return
		snapshot = latest
		canvas = canvas?.let { previous -> snapshot.activeWorkspace.canvases.firstOrNull { it.id == previous.id && it.mode == CanvasMode.PREVIEW } ?: return }
		val useActiveCanvasFields = canvas == null || canvas.id == snapshot.activeCanvas.id
		val presAnim = if (useActiveCanvasFields) snapshot.animationEnabled else canvas!!.presentation.animationEnabled
		val presTracking = if (useActiveCanvasFields) snapshot.mouseTrackingEnabled else canvas!!.presentation.mouseTrackingEnabled
		val presParams = if (useActiveCanvasFields) snapshot.parameterValues else canvas!!.presentation.parameterValues
		val presLocked = if (useActiveCanvasFields) snapshot.lockedParameters else canvas!!.presentation.lockedParameters
		val inPreview = snapshot.previewLive
		if (inPreview) {
			ensureSdkSessionLoaded()
		}
		val isAnim = inPreview && presAnim && !snapshot.meshOnly
		val tracking = inPreview && presTracking && !snapshot.meshOnly && snapshot.activeWorkspace.pose?.authoringPose != true
		val useInteractiveP2lrt = previewInteractiveEnabled && sdkSession.active == PreviewBackend.P2LRT && !snapshot.meshOnly
		val useNativeCubismClock = sdkSession.active == PreviewBackend.CUBISM &&
			isAnim &&
			motionEditor.clipId == null &&
			snapshot.activeWorkspace.pose?.authoringPose != true
		val rawPointer = canvasPointers[viewId] ?: (if (pointerActive) pointerX to pointerY else null)
		val nativePointerActive = (sdkSession.active == PreviewBackend.CUBISM || useInteractiveP2lrt) && tracking && rawPointer != null
		val reqPointerX = if (nativePointerActive && rawPointer != null) rawPointer.first else 0f
		val reqPointerY = if (nativePointerActive && rawPointer != null) -rawPointer.second else 0f
		val effectiveOverrides = if (useNativeCubismClock || useInteractiveP2lrt) {
			if (presLocked.isEmpty()) emptyMap() else presParams.filterKeys { it in presLocked }
		} else {
			val liveParams = latestLiveParameters
			val canReuseLiveDirect = isAnim &&
				presLocked.isEmpty() &&
				!snapshot.meshOnly &&
				parameterScrub == null &&
				liveParams is io.github.psd2live.rig.model.ParameterFloatMap &&
				isAuthoredCoveredBy(presParams, liveParams)
			if (canReuseLiveDirect) {
				liveParams
			} else {
				val pose = parameterValuesForPreview(
					snapshot, presAnim, parameterScrubPose(snapshot, presParams),
					presLocked, liveParams,
				)
				// Playing, the pose already carries the session frame and its physics; paused, the frame adds open motion curves and active tracking.
				val framed = if (isAnim) {
					pose
				} else {
					var out = pose
					if (motionEditor.clipId != null && motionFramePose.isNotEmpty()) {
						out = out + if (presLocked.isEmpty()) motionFramePose else motionFramePose.filterKeys { it !in presLocked }
					}
					if (tracking && (pointerActive || processPointerActive) && processFrameValues.isNotEmpty()) {
						out = out + processFrameValues.filterKeys { it in POINTER_POSE_PARAMETERS && it !in presLocked }
					}
					out
				}
				parameterScrubPose(snapshot, if (!isAnim && snapshot.activeWorkspace.pose?.authoringPose != true && pausedPhysics.isNotEmpty()) framed + pausedPhysics else framed)
			}
		}
		sdkSession.render(
			PreviewRenderRequest(
				width = width,
				height = height,
				scale = scale,
				offsetX = offsetX,
				offsetY = offsetY,
				deltaTime = deltaTime,
				pointerX = reqPointerX,
				pointerY = reqPointerY,
				animationEnabled = isAnim,
				nativeClock = useNativeCubismClock,
				parameterOverrides = effectiveOverrides,
				parameterDefinitions = snapshot.previewModel?.rig?.puppet?.parameters.orEmpty(),
				pointerTrackingEnabled = nativePointerActive,
				lockedParameters = presLocked,
				frameTimeNanos = frameTimeNanos,
                viewId = viewId,
				gpu = io.github.psd2live.application.RenderPreviewBridge.wrapWindow(gpu),
				advanced = AppSettings.previewAdvanced || useInteractiveP2lrt,
				physics = snapshot.previewPhysicsActive,
				interactive = useInteractiveP2lrt,
			),
		)
	}

	private val isClosed = java.util.concurrent.atomic.AtomicBoolean(false)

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
        io.github.psd2live.ui.views.MaterialThumbnails.clear()
        io.github.psd2live.ui.views.texture.AtlasPageThumbnails.clear()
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
		runCatching {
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

	private companion object {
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
		/** Cubism's force priority: a triggered motion always replaces the one playing. */
		const val MOTION_PRIORITY_FORCE = 3
		const val PREF_LAST_EXPORT_DIR = "last_export_dir"
		/** The token every slider shares; the call sites predate the per-field tokens and stay untouched. */
		const val SLIDER_SESSION = "slider"
	}
}

/**
 * The paused preview's pointer pose, with tracking owning the look axes rather than adding to an old edit.
 */
internal fun pausedPointerPose(values: Map<ParameterId, Float>, x: Float, y: Float): Map<ParameterId, Float> {
	return io.github.psd2live.core.pointerPreviewPose(values, x, y, StandardParameters.all, x != 0f || y != 0f)
}

internal fun mergeUnlockedParameterValues(
	current: Map<ParameterId, Float>,
	incoming: Map<ParameterId, Float>,
	locked: Set<ParameterId>,
): Map<ParameterId, Float> {
	if (incoming.isEmpty()) return current
	val merged = current.toMutableMap()
	var changed = false
	for ((id, value) in incoming) {
		if (id !in locked && merged[id] != value) {
			merged[id] = value
			changed = true
		}
	}
	return if (changed) merged else current
}

internal fun parameterValuesForPreview(
	state: PSD2LiveState,
	liveParams: Map<ParameterId, Float> = emptyMap(),
): Map<ParameterId, Float> = parameterValuesForPreview(
	state, state.animationEnabled, state.parameterValues, state.lockedParameters, liveParams,
)

internal fun parameterValuesForPreview(
	state: PSD2LiveState,
	animationEnabled: Boolean,
	parameterValues: Map<ParameterId, Float>,
	lockedParameters: Set<ParameterId>,
	liveParams: Map<ParameterId, Float>,
): Map<ParameterId, Float> {
	if (!animationEnabled || !state.previewLive) {
		return parameterValues
	}
	if (state.meshOnly) {
		val defaults = state.previewModel?.rig?.puppet?.parameters?.associate { it.id to it.default } ?: emptyMap()
		return defaults + parameterValues.filterKeys { it in lockedParameters }
	}

	// The session frame carries the idle, motion, tracking and physics; locked inspector values stay authoritative.
	if (lockedParameters.isEmpty()) {
		return when {
			parameterValues.isEmpty() -> liveParams
			liveParams.isEmpty() -> parameterValues
			liveParams is io.github.psd2live.rig.model.ParameterFloatMap && liveParams.coversAll(parameterValues) -> liveParams
			else -> parameterValues + liveParams
		}
	}
	return parameterValues + liveParams.filterKeys { it !in lockedParameters }
}

internal fun parameterValuesAfterPreviewFrame(
	state: PSD2LiveState,
	incoming: Map<ParameterId, Float>,
): Map<ParameterId, Float> {
	val base = state.previewParameterValues.ifEmpty { state.parameterValues }
	return if (state.animationEnabled && !state.meshOnly) {
		mergeUnlockedParameterValues(base, incoming, state.lockedParameters)
	} else if (state.meshOnly) {
		val defaults = state.previewModel?.rig?.puppet?.parameters?.associate { it.id to it.default } ?: emptyMap()
		mergeUnlockedParameterValues(base, defaults, state.lockedParameters)
	} else {
		base
	}
}

/**
 * Parameters the pointer drives. A paused preview still follows the mouse, and the live map holds
 * nothing but those angles then -- merging the whole map would overwrite the pose the user is
 * inspecting (breath, mouth, eyes) with the neutral values a paused motion reports.
 */
internal val POINTER_POSE_PARAMETERS = setOf(
	StandardParameters.ANGLE_X,
	StandardParameters.ANGLE_Y,
	StandardParameters.BODY_X,
	StandardParameters.BODY_Y,
	StandardParameters.EYE_BALL_X,
	StandardParameters.EYE_BALL_Y,
)

internal fun parameterValuesAfterSoftwareFrame(
	state: PSD2LiveState,
	incoming: Map<ParameterId, Float>,
	pointerActive: Boolean,
): Map<ParameterId, Float> {
	val base = state.previewParameterValues.ifEmpty { state.parameterValues }
	return when {
		state.meshOnly -> {
			val defaults = state.previewModel?.rig?.puppet?.parameters?.associate { it.id to it.default } ?: emptyMap()
			mergeUnlockedParameterValues(base, defaults, state.lockedParameters)
		}
		state.sdkStatus != "ready" && state.animationEnabled ->
			mergeUnlockedParameterValues(base, incoming, state.lockedParameters)
		// A paused preview still follows the pointer, but with the pointer gone the live map reads
		// neutral: publishing the edit pose itself is what keeps a parameter the user is inspecting
		// from being flattened to zero, and keeps the canvas off a stale animated map.
		state.sdkStatus != "ready" && !state.animationEnabled && !pointerActive -> state.parameterValues
		state.sdkStatus != "ready" && !state.animationEnabled -> {
			// Merge onto the current edit values, never onto the previous preview pose, or a
			// parameter edited while paused would be masked by the map published a tick earlier.
			val tracked = mergeUnlockedParameterValues(
				state.parameterValues,
				incoming.filterKeys { it in POINTER_POSE_PARAMETERS },
				state.lockedParameters,
			)
			// A parked pointer merges to the pose already published; returning the old map keeps a
			// paused preview from copying an identical one on every tick.
			if (tracked == base) base else tracked
		}
		else -> base
	}
}

/** Origin of a display-only Layout model. Match the authored model by identity so a stale job cannot replace it. */
internal class LayoutAnimationPresentation(private val source: PSD2LiveState, private val model: RigPreviewModel) {
	fun forState(state: PSD2LiveState): RigPreviewModel? =
		model.takeIf { showsLayoutAnimationPreview(state) && sameLayoutAnimationInputs(source, state) }
}

private fun showsLayoutAnimationPreview(state: PSD2LiveState): Boolean =
	state.activeWorkspace.preset == WorkspacePreset.LAYOUT && state.previewLive && state.previewModel != null &&
		state.layout.generation.generated && state.layout.generation.pendingLayerIds.isNotEmpty()

private fun sameLayoutAnimationInputs(before: PSD2LiveState?, after: PSD2LiveState?): Boolean =
	before?.previewModel === after?.previewModel && before?.projectOpenGeneration == after?.projectOpenGeneration &&
		before?.layout?.generation == after?.layout?.generation &&
		before?.layout?.referenceLayerIds == after?.layout?.referenceLayerIds &&
		before?.parentOverrides == after?.parentOverrides

internal fun previewFrameMatchesState(
	state: PSD2LiveState,
	frameAnimationEnabled: Boolean,
): Boolean = state.previewLive &&
	(frameAnimationEnabled == (state.animationEnabled && !state.meshOnly))

/**
 * Invokes [operation] (`motion_bake_physics` or `motion_bake_lip_sync`) through [WorkspaceOperations],
 * forwards coroutine cancellation to `job_cancel`, and returns the resulting `clip_id`.
 */
internal suspend fun executeWorkspaceBakeOperation(
	workspace: WorkspaceBackend,
	projectId: String,
	state: String,
	operation: String,
	fields: kotlinx.serialization.json.JsonObject,
	defaultError: String,
): String = io.github.psd2live.application.WorkspaceOperations(workspace).use { operations ->
	val context = io.github.psd2live.application.WorkspaceOperationContext(io.github.psd2live.project.MutationAuthor.USER)
	val request = kotlinx.serialization.json.buildJsonObject {
		fields.forEach { (key, value) -> put(key, value) }
		put("state", state)
		put("project_id", projectId)
		put("request_id", java.util.UUID.randomUUID().toString())
	}
	val registry = operations.registry
	val started = registry.invoke(operation, request, context).data
	val jobRef = kotlinx.serialization.json.buildJsonObject { put("id", started.getValue("id").jsonPrimitive.content) }
	var job = started
	try {
		while (!job.getValue("terminal").jsonPrimitive.boolean) {
			job = registry.invoke("job_wait", jobRef, context).data
		}
	} catch (cancelled: kotlinx.coroutines.CancellationException) {
		withContext(kotlinx.coroutines.NonCancellable) {
			runCatching { registry.invoke("job_cancel", jobRef, context) }
		}
		throw cancelled
	}
	check(job.getValue("status").jsonPrimitive.content == "completed") {
		job["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
			?: job["message"]?.jsonPrimitive?.contentOrNull
			?: defaultError
	}
	job.getValue("result").jsonObject.getValue("clip_id").jsonPrimitive.content
}
