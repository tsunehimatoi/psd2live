package io.github.psd2live.ui.state

import io.github.psd2live.core.finished
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.core.idRenames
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
import io.github.psd2live.document.MotionPresetSettings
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

    internal var pendingMeshSplit by mutableStateOf<MeshSplitOffer?>(null)
        private set
    internal var pendingMeshSplitBatch by mutableStateOf<MeshSplitBatchOffer?>(null)
        private set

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

    internal var swingSession by mutableStateOf<SwingSession?>(null)
        private set
    private var swingPlayer: Job? = null
    private var swingDraftJob: Job? = null
    internal var swingPreviewValues by mutableStateOf(emptyMap<ParameterId, Float>())
        private set

    /**
     * Starts a swing session on Warps or meshes; a target already swung (or wrapped for a swing) edits that
     * swing. The canvas switches to edit mode, where the handles live.
     */
    internal fun beginSwing(targets: List<String>) {
        val state = _state.value
        if (state.previewModel == null) return
        if (targets.isEmpty() || state.workspaceEditBusy) return
        endSwing()
        setCanvasMode(state.activeCanvas.id, CanvasMode.EDIT)
        // One canvas session at a time: a pending placement would fight over the corner and the pointer.
        if (canvasEditor.placement != null) canvasEditor.cancelPlacement()
        runSwingControl("begin", kotlinx.serialization.json.buildJsonObject {
            put("targets", kotlinx.serialization.json.JsonArray(targets.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            put("preset", SwingPreset.HAIR.name)
        })
    }

    /** Leaves the session without recording anything. */
    internal fun endSwing() {
        val session = swingSession
        swingDraftJob?.cancel(); swingPlayer?.cancel(); swingPlayer = null
        if (session != null) {
            scope.launch {
                val state = currentWorkspaceState() ?: return@launch
                runCatching { workspaceBackend?.controlSwingPreview(kotlinx.serialization.json.buildJsonObject {
                    put("state", state); put("mode", "cancel"); put("session_id", session.sessionId)
                }, MutationAuthor.USER) }
            }
            clearSwingProjection(session)
        }
        swingSession = null
    }

    /** Replaces the draft and refreshes the canvas preview and handles. */
    internal fun updateSwing(draft: RigSwingEdit) {
        val session = swingSession ?: return
        session.draft = draft
        session.error = null
        session.motion = session.motion.coerceIn(0, draft.motions.size - 1)
        runSwingControl("update", kotlinx.serialization.json.buildJsonObject { put("draft", draft.toJson()) })
    }

    /** Rebuilds the handles for the pose on screen, so they stay on the art when other parameters move. */
    internal fun refreshSwingGizmo() {
        val session = swingSession ?: return
        val (puppet, prepared) = session.preview ?: return
        session.gizmo = io.github.psd2live.core.SwingGizmo.of(puppet, prepared, values = canvasPose(_state.value), motion = session.motion)
    }

    /** Takes the settings a handle produced; the handles work on the wrap, the draft keeps the picked targets. */
    internal fun updateSwingSettings(settings: RigSwingEdit) {
        val draft = swingSession?.draft ?: return
        updateSwing(settings.copy(id = draft.id, name = draft.name, targets = draft.targets))
    }

    /** Sets which directions the draft moves in. */
    internal fun setSwingKinds(kinds: List<SwingKind>) {
        if (swingSession == null) return
        if (kinds.isEmpty()) return
        runSwingControl("kinds", kotlinx.serialization.json.buildJsonObject { put("kinds", kotlinx.serialization.json.JsonArray(kinds.map { kotlinx.serialization.json.JsonPrimitive(it.name) })) })
    }

    /** Sets the number of segment parameters in [motion]. */
    internal fun setSwingSegments(motion: Int, segments: Int) {
        if (swingSession == null) return
        runSwingControl("segments", kotlinx.serialization.json.buildJsonObject { put("motion", motion); put("segments", segments) })
    }

    /** Selects the direction the canvas handles edit. */
    internal fun selectSwingMotion(motion: Int) {
        if (swingSession == null) return
        runSwingControl("select", kotlinx.serialization.json.buildJsonObject { put("motion", motion) })
    }

    /** Starts every direction of the draft from [preset]'s shape, with its pendulums sized again. */
    internal fun setSwingPreset(preset: SwingPreset) {
        if (swingSession == null) return
        runSwingControl("preset", kotlinx.serialization.json.buildJsonObject { put("preset", preset.name) })
    }

    /** Gives every direction a pendulum sized from the target, or takes them all away. */
    internal fun setSwingPhysicsEnabled(enabled: Boolean) {
        if (swingSession == null) return
        runSwingControl("physics", kotlinx.serialization.json.buildJsonObject { put("enabled", enabled) })
    }

    private fun runSwingControl(mode: String, fields: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())) {
        val port = workspaceBackend as? WorkspaceSwingPort ?: return
        val session = swingSession
        val expected = if (mode == "begin") workspaceBackend?.snapshot() else session?.expectation
        if (expected == null) return
        swingDraftJob?.cancel()
        val committing = mode == "commit"
        if (committing) { session?.busy = true; updateState { it.copy(canvasEditBusy = true) } }
        swingDraftJob = scope.launch {
            try {
                withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) {
                    if (committing && session != null) port.controlSwingPreview(kotlinx.serialization.json.buildJsonObject {
                        put("state", expected.state); put("mode", "update"); put("session_id", session.sessionId); put("draft", session.draft.toJson())
                    }, MutationAuthor.USER)
                    port.controlSwingPreview(kotlinx.serialization.json.JsonObject(fields + kotlinx.serialization.json.buildJsonObject {
                        put("state", expected.state); put("mode", mode); session?.let { put("session_id", it.sessionId) }
                    }), MutationAuthor.USER)
                }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                swingSession?.error = failure.message ?: tr("swing.failed")
                if (swingSession == null) updateState { it.copy(statusText = failure.message ?: tr("swing.failed")) }
            } finally {
                if (committing) { session?.busy = false; updateState { it.copy(canvasEditBusy = false) } }
            }
        }
    }

    private fun clearSwingProjection(session: SwingSession) {
        if (canvasEditor.preview === session.preview?.first) canvasEditor.preview = null
        swingPreviewValues = emptyMap()
    }

    /**
     * The pose the edit canvases show and resolve edits at: the one the sliders show ([shownPose]) plus a swing draft.
     * Playback, swing and stale panel values can name parameters the model no longer has or sit past a range, and the
     * shared geometry commands reject both, so the pose is kept to the model.
     */
	internal fun canvasPose(
		current: PSD2LiveState,
		live: Map<ParameterId, Float> = livePose.value,
	): Map<ParameterId, Float> {
		canvasEditors[current.activeWorkspace.id to current.activeCanvas.id]?.capturedEditPose?.let { return it }
		val trial = interior.poseFor(current)
		val effectiveLive = if (motionEditor.scrubbing) livePose.value else live
		val pose = shownPose(current, effectiveLive) + swingPreviewValues + trial
		val parameters =
			interior.modelFor(current)?.parameters
				?: current.previewModel?.rig?.puppet?.parameters
				?: return pose
		val known = parameters.mapTo(HashSet()) { it.id }
		return io.github.psd2live.core.boundedPreviewPose(pose.filterKeys { it in known }, parameters)
	}

    internal fun applySwingPreview(preview: io.github.psd2live.application.WorkspaceSwingPreview) {
        val current = _state.value
        if (preview.report.getValue("workspace_id").jsonPrimitive.content != current.activeWorkspace.id) return
        val id = preview.report.getValue("session_id").jsonPrimitive.content
        if (preview.report.getValue("status").jsonPrimitive.content != "active" || preview.report.getValue("stale").jsonPrimitive.boolean) {
            val session = swingSession?.takeIf { it.sessionId == id } ?: return
            clearSwingProjection(session); swingSession = null
            swingPlayer?.cancel(); swingPlayer = null
            return
        }
        val session = swingSession?.takeIf { it.sessionId == id }
            ?: SwingSession(preview.existingId, preview.draft, workspaceBackend?.snapshot(), id).also { swingSession = it }
        session.draft = preview.draft; session.motion = preview.motion; session.playing = preview.playing
        session.error = null; session.preview = preview.model.rig.puppet to preview.prepared
        canvasEditor.preview = preview.model.rig.puppet; swingPreviewValues = preview.values
        refreshSwingGizmo()
        if (preview.playing && swingPlayer?.isActive != true) swingPlayer = scope.launch {
            while (isActive && swingSession?.sessionId == id) {
                delay(16)
                val frame = workspaceBackend?.swingPreviewFrame(id) ?: break
                applySwingPreview(frame)
            }
        }
        else if (!preview.playing) { swingPlayer?.cancel(); swingPlayer = null }
    }

    /** The application session supplies playback frames on its own clock. */
    internal fun playSwing(play: Boolean) {
        if (swingSession == null) return
        runSwingControl("play", kotlinx.serialization.json.buildJsonObject { put("enabled", play) })
    }

    /** Records the session's swing as one history node and ends the session. */
    internal fun commitSwing() {
        if (swingSession == null) return
        runSwingControl("commit")
    }

    /** Deletes the edited swing; [bake] first keeps its current forms as ordinary keys. */
    internal fun deleteSwing(bake: Boolean) {
        val session = swingSession ?: return
        val id = session.existingId ?: return
        if (bake && io.github.psd2live.core.SwingCatalog.owner(_state.value.rigEdits, id) != null) {
            val expected = modifierEditState() ?: return
            endSwing()
            editModifier("modifier_apply", kotlinx.serialization.json.buildJsonObject { put("id", id) }, expected)
            return
        }
        runSwingMutation(session) { workspace, state -> workspace.deleteSwing(id, bake, state, io.github.psd2live.project.MutationAuthor.USER) }
    }

    private fun runSwingMutation(
        session: SwingSession,
        mutation: suspend (WorkspaceSwingPort, String) -> io.github.psd2live.project.WorkspaceMutationResult,
    ) {
        if (_state.value.workspaceEditBusy || session.busy) return
        swingDraftJob?.cancel(); swingPlayer?.cancel(); swingPlayer = null
        clearSwingProjection(session)
        session.busy = true
        updateState { it.copy(canvasEditBusy = true) }
        scope.launch {
            try {
                val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
                val expected = requireNotNull(session.expectation) { "Project workspace unavailable" }
                withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
                    expected.projectId, expected.state, io.github.psd2live.project.MutationAuthor.USER)) {
                    mutation(workspace, expected.state)
                }
                if (swingSession === session) swingSession = null
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                if (swingSession === session) workspaceBackend?.swingPreviewFrame(session.sessionId)?.let(::applySwingPreview)
                session.error = failure.message ?: tr("swing.failed")
            } finally {
                session.busy = false
                updateState { it.copy(canvasEditBusy = false) }
            }
        }
    }
    // The application owns live scenes; these fields project only the current workspace's returned frames.
    @Volatile internal var simulationSessionId: String? = null
        private set
    private var simStepping: kotlinx.coroutines.Job? = null
    @Volatile private var simulationEpoch = 0L
    private var pendingSimulationDelta = 0f
    private val _simulationFrames = MutableStateFlow<io.github.psd2live.core.sim.SimulatedFrame?>(null)
    /** The live simulation's latest frame, for the canvas; null while none runs or it is still preparing. */
    val simulationFrames: StateFlow<io.github.psd2live.core.sim.SimulatedFrame?> = _simulationFrames.asStateFlow()
    private val _simulationStatus = MutableStateFlow<SimulationStatus>(SimulationStatus.Idle)
    val simulationStatus: StateFlow<SimulationStatus> = _simulationStatus.asStateFlow()
    private var simPreparing: kotlinx.coroutines.Job? = null

    /** What the simulation panel shows under the list. */
    sealed interface SimulationStatus {
        data object Idle : SimulationStatus
        data object Preparing : SimulationStatus
        data class Running(val notes: List<String>) : SimulationStatus
        data class Failed(val message: String) : SimulationStatus
    }

    /**
     * The simulation being baked and how far along, 0..1; null while none is. A batch bakes [count]
     * simulations one after another, [index] of them done.
     */
    data class SimulationBaking(val id: String, val progress: Float, val index: Int = 0, val count: Int = 1) {
        val overall: Float get() = (index + progress) / count
    }

    private val _simulationBaking = MutableStateFlow<SimulationBaking?>(null)
    val simulationBaking: StateFlow<SimulationBaking?> = _simulationBaking.asStateFlow()
    /** A project being opened or saved: what it is doing and how far along, 0..1; null while none is. */
    data class ProjectProgress(val text: String, val fraction: Float)

    private val _projectProgress = MutableStateFlow<ProjectProgress?>(null)
    val projectProgress: StateFlow<ProjectProgress?> = _projectProgress.asStateFlow()
    /** Called from worker threads per buffer read; only a new stage or a whole percent reaches the status bar. */
    internal fun reportProjectProgress(text: String, fraction: Float) = _projectProgress.update { current ->
        val next = fraction.coerceIn(0f, 1f)
        if (current != null && current.text == text && (next * 100).toInt() <= (current.fraction * 100).toInt()) current
        else ProjectProgress(text, next)
    }
    internal fun clearProjectProgress() { _projectProgress.value = null }
    /** Per simulation, how its bake follows the reference over the motions last checked; a running check is absent. */
    private val _simulationChecks = MutableStateFlow<Map<String, SimulationCheck>>(emptyMap())
    val simulationChecks: StateFlow<Map<String, SimulationCheck>> = _simulationChecks.asStateFlow()
    private var simChecking: kotlinx.coroutines.Job? = null
    private var simBaking: kotlinx.coroutines.Job? = null

    /**
     * Simulations waiting for the background bake, each with whether it bakes afresh (the Bake buttons) or,
     * after an edit, only when missing or stale and from its old pendulum. Touched on the main thread only.
     */
    private val simBakeQueue = LinkedHashMap<String, Boolean>()
    /** The simulations the running bake round is computing; a new request for one of them restarts the round. */
    private var simBakeRound: Set<String> = emptySet()
    @Volatile private var simBakeRestart = false

    /**
     * Bakes simulation [id] in the background into parameters, keyforms and pendulums; editing goes on
     * meanwhile and the bake lands as its own history node once done. Progress arrives in [simulationBaking],
     * a failure in [simulationStatus].
     */
    internal fun bakeSimulation(id: String) {
        if (io.github.psd2live.core.sim.SimulationCatalog.owner(_state.value.rigEdits, id) != null) {
            editModifier("simulation_bake", kotlinx.serialization.json.buildJsonObject { put("id", id) })
            return
        }
        if (_state.value.rigEdits.simEdits.none { it.id == id }) return
        queueSimulationBakes(listOf(id), fresh = true)
    }

    /**
     * Queues [ids] for the background bake. A round bakes everything queued one after another, each on the
     * rig with the bakes before it, and commits the round as one history node on whatever version is current
     * then; a simulation whose setup changed while it baked is baked again instead of committed stale.
     */
    private fun queueSimulationBakes(ids: Collection<String>, fresh: Boolean) {
        if (ids.isEmpty() || _state.value.previewModel == null) return
        ids.forEach { simBakeQueue[it] = fresh || simBakeQueue[it] == true }
        if (ids.any { it in simBakeRound }) simBakeRestart = true
        if (simBaking?.isActive == true) return
        simBaking = scope.launch {
            val self = coroutineContext[kotlinx.coroutines.Job]
            try {
                while (simBakeQueue.isNotEmpty()) {
                    val round = LinkedHashMap(simBakeQueue)
                    simBakeQueue.clear()
                    simBakeRound = round.keys
                    simBakeRestart = false
                    try {
                        bakeRound(round)
                    } catch (restart: kotlinx.coroutines.CancellationException) {
                        if (!simBakeRestart || self?.isActive != true) throw restart
                        round.forEach { (id, fresh) -> simBakeQueue[id] = fresh || simBakeQueue[id] == true }
                    } catch (failure: Exception) {
                        _simulationStatus.value = SimulationStatus.Failed(failure.message ?: failure.toString())
                    }
                }
            } finally {
                // A cancelled runner may finish after a new one started; the queue is the new one's then.
                if (simBaking === self) {
                    simBakeRound = emptySet()
                    simBakeQueue.clear()
                    _simulationBaking.value = null
                }
            }
        }
    }

    /** Waits until the background bake has committed or dropped everything queued. */
    internal suspend fun awaitSimulationBakes() {
        while (true) withContext(Dispatchers.Main) { simBaking?.takeIf { it.isActive } }?.join() ?: return
    }

    /** Bakes [round] off the main thread, then commits what is still current; see [queueSimulationBakes]. */
    private suspend fun bakeRound(round: Map<String, Boolean>) {
        val start = _state.value
        val model = start.previewModel ?: return
        val snapshot = workspaceBackend?.snapshot() ?: return
        // An edit's bake waits only when it is missing or stale; the Bake buttons always bake.
        val ids = withContext(Dispatchers.Default) {
            round.keys.filter { id ->
                val edit = start.rigEdits.simEdits.firstOrNull { it.id == id && it.enabled } ?: return@filter false
                round.getValue(id) || edit.bake == null || io.github.psd2live.algorithms.simulation.SimBake.stale(RigIrMapper.toIr(model.rig.puppet), edit)
            }
        }
        if (ids.isEmpty()) return
        _simulationBaking.value = SimulationBaking(ids.first(), 0f, 0, ids.size)
        val (bakes, failures) = withContext(Dispatchers.Default) {
            val job = coroutineContext[kotlinx.coroutines.Job]
            val cancelled = { job?.isCancelled == true || simBakeRestart }
            var overlay = start.rigEdits
            val bakes = LinkedHashMap<String, io.github.psd2live.algorithms.simulation.SimBakeResult>()
            val failures = ArrayList<String>()
            ids.forEachIndexed { index, id ->
                val progress = { value: Float -> _simulationBaking.value = SimulationBaking(id, value, index, ids.size) }
                try {
                    if (round.getValue(id)) {
                        val bake = io.github.psd2live.core.sim.SimAuthoring.bake(overlay,
                            io.github.psd2live.core.sim.SimAuthoring.AuthoredRigs(model::authoredPuppet), id, progress, cancelled)
                        overlay = io.github.psd2live.core.sim.SimAuthoring.withBake(overlay, id, bake)
                        bakes[id] = bake
                    } else {
                        val (next, failure) = io.github.psd2live.core.sim.SimAuthoring.rebaked(overlay,
                            io.github.psd2live.core.sim.SimAuthoring.AuthoredRigs(model::authoredPuppet), id, progress, cancelled, autoBake = true)
                        if (cancelled()) throw kotlinx.coroutines.CancellationException("Bake cancelled")
                        if (failure != null) failures += "$id: $failure"
                        else next.simEdits.single { it.id == id }.bake?.takeIf { next !== overlay }?.let { bakes[id] = it }
                        overlay = next
                    }
                } catch (failure: IllegalArgumentException) {
                    failures += "$id: ${failure.message ?: failure}"
                }
                if (cancelled()) throw kotlinx.coroutines.CancellationException("Bake cancelled")
            }
            bakes to failures
        }
        if (failures.isNotEmpty()) _simulationStatus.value = SimulationStatus.Failed(failures.joinToString("\n"))
        if (bakes.isNotEmpty()) commitBakes(bakes, round, snapshot.projectId, model.rig.puppet)
    }

    /**
     * Commits [bakes] as one history node once no other edit is applying, on the version current then. A
     * simulation deleted meanwhile is dropped; one whose setup changed is queued again instead.
     */
    private suspend fun commitBakes(bakes: Map<String, io.github.psd2live.algorithms.simulation.SimBakeResult>, round: Map<String, Boolean>,
                                    projectId: String?, baked: io.github.psd2live.rig.model.PuppetModel) {
        while (true) {
            _state.first { !it.workspaceEditBusy }
            val workspace = workspaceBackend ?: return
            val expected = workspace.snapshot()
            val head = _state.value
            val puppet = head.previewModel?.rig?.puppet
            if (expected.projectId != projectId || puppet == null) return
            val present = bakes.filterKeys { id -> head.rigEdits.simEdits.any { it.id == id } }
            // The rig the round started on needs no check; on a newer one each bake must still match its setup.
            val changed = if (puppet === baked) emptySet() else withContext(Dispatchers.Default) {
                present.filter { (id, bake) ->
                    bake.fingerprint != io.github.psd2live.algorithms.simulation.SimBake.fingerprint(RigIrMapper.toIr(puppet), head.rigEdits.simEdits.first { it.id == id })
                }.keys
            }
            changed.forEach { id -> simBakeQueue[id] = round.getValue(id) || simBakeQueue[id] == true }
            val current = present - changed
            if (current.isEmpty()) return
            if (_state.value.workspaceEditBusy) continue
            updateState { it.copy(canvasEditBusy = true) }
            try {
                withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
                    expected.projectId, expected.state, io.github.psd2live.project.MutationAuthor.USER)) {
                    workspace.putSimulationBakes(current, expected.state)
                }
                return
            } catch (conflict: io.github.psd2live.application.WorkspaceConflict) {
                continue
            } catch (switched: io.github.psd2live.application.WorkspaceProjectConflict) {
                return
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                _simulationStatus.value = SimulationStatus.Failed(failure.message ?: failure.toString())
                return
            } finally {
                updateState { it.copy(canvasEditBusy = false) }
            }
        }
    }

    /** The enabled simulations a bake would change: unbaked or stale ones, or every one when all are up to date. */
    internal fun simulationsToBake(current: PSD2LiveState = _state.value): List<String> {
        val puppet = current.previewModel?.rig?.puppet ?: return emptyList()
        val enabled = io.github.psd2live.core.sim.SimulationCatalog.entries(current.rigEdits).filter { it.enabled }
        val outdated = enabled.filter { it.bake == null || io.github.psd2live.core.sim.SimulationCatalog.stale(current.rigEdits, puppet, it) }
        return (outdated.ifEmpty { enabled }).map { it.id }
    }

    /**
     * Bakes [simulationsToBake] in the background, one after another, each on the rig with the bakes before
     * it, and commits them together as one history node. A simulation that fails keeps its old bake and is reported.
     */
    internal fun bakeAllSimulations() {
        val ids = simulationsToBake()
        val (generated, ordinary) = ids.partition { io.github.psd2live.core.sim.SimulationCatalog.owner(_state.value.rigEdits, it) != null }
        if (generated.isNotEmpty()) {
            val expected = modifierEditState() ?: return
            saveDocumentEdits(expected, "Bake simulations", generated.map { id ->
                io.github.psd2live.application.WorkspaceDocumentOperation("simulation_bake", kotlinx.serialization.json.buildJsonObject { put("id", id) })
            }) { failure -> if (failure != null) setErrorMessage(failure) else queueSimulationBakes(ordinary, fresh = true) }
        } else queueSimulationBakes(ordinary, fresh = true)
    }

    /** Removes every simulation's bake as one history node. */
    internal fun clearAllSimulationBakes() {
        val ids = io.github.psd2live.core.sim.SimulationCatalog.entries(_state.value.rigEdits).filter { it.bake != null }.map { it.id }
        if (ids.isEmpty()) return
        runSimulationMutation("Cleared simulation bakes") { workspace, state -> workspace.putSimulationBakes(ids.associateWith { null }, state) }
    }

    /** Stops the background bake and drops what was queued, and stops a bake running inside a workspace edit. */
    internal fun cancelSimulationBake() {
        simBakeCancelled = true
        simBakeQueue.clear()
        simBakeRound = emptySet()
        simBaking?.cancel()
        simBaking = null
        _simulationBaking.value = null
    }

    @Volatile private var simBakeCancelled = false

    /**
     * Runs [bake] for simulation [id] with its progress shown in [simulationBaking] and the status bar's Cancel
     * wired to its second argument; for bakes that run inside a workspace edit.
     */
    internal fun <T> trackSimulationBake(id: String, bake: (progress: (Float) -> Unit, cancelled: () -> Boolean) -> T): T {
        simBakeCancelled = false
        _simulationBaking.value = SimulationBaking(id, 0f)
        try {
            return bake({ _simulationBaking.value = SimulationBaking(id, it) }, { simBakeCancelled })
        } finally {
            _simulationBaking.value = null
        }
    }

    /** Removes simulation [id]'s bake: its parameters, keys and pendulums go with it. */
    internal fun clearSimulationBake(id: String) =
        runSimulationMutation("Cleared simulation bake $id") { workspace, state -> workspace.putSimulationBake(id, null, state) }

    /** Runs simulation [id] live in the preview, or stops it with null. */
    internal fun setSimulationPreview(id: String?) {
        if (_state.value.simulationPreviewId == id) return
        simPreparing?.cancel()
        simStepping?.cancel(); simStepping = null
        val previous = simulationSessionId
        simulationSessionId = null; simulationEpoch++; pendingSimulationDelta = 0f
        _simulationFrames.value = null
        _simulationStatus.value = SimulationStatus.Idle
        updateState { it.copy(simulationPreviewId = id) }
        if (previous != null) scope.launch(Dispatchers.Default) {
            val state = currentWorkspaceState() ?: return@launch
            try { workspaceBackend?.controlSimulationPreview(kotlinx.serialization.json.buildJsonObject {
                put("state", state); put("mode", "stop"); put("session_id", previous)
            }) } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { /* A switched project/workspace owns its own preview. */ }
        }
        if (id != null) startSimulationPreview(id)
    }

    /** The preview canvases on screen, in docking order. */
    private fun previewCanvases(): List<CanvasWindowState> {
        val workspace = _state.value.activeWorkspace
        return workspace.canvases.filter { it.mode == CanvasMode.PREVIEW && it.id !in workspace.hiddenModules }
    }

    /** How the first preview canvas on screen shows the running reference simulation. */
    internal fun simulationView(): SimulationView =
        previewCanvases().firstOrNull()?.session(CanvasMode.PREVIEW)?.view?.simulationView ?: SimulationView.REFERENCE

    /** Shows the running reference simulation as [view] on the first preview canvas on screen. */
    internal fun setSimulationView(view: SimulationView) {
        val canvas = previewCanvases().firstOrNull() ?: return
        setCanvasViewOptions(canvas.id, canvas.session(CanvasMode.PREVIEW).view.copy(simulationView = view), CanvasMode.PREVIEW)
    }

    /** Simulation [id]'s reference running beside its export: two preview canvases, the export on the first, the reference on the second. */
    internal fun showSimulationSideBySide(id: String) {
        if (_state.value.simulationPreviewId != id) setSimulationPreview(id)
        ensurePreviewCanvas()
        repeat((2 - previewCanvases().size).coerceAtLeast(0)) { addCanvas(CanvasMode.PREVIEW, focus = false) }
        val canvases = previewCanvases().takeIf { it.size >= 2 } ?: return
        val (export, reference) = canvases
        setCanvasViewOptions(export.id, export.session(CanvasMode.PREVIEW).view.copy(simulationView = SimulationView.EXPORT), CanvasMode.PREVIEW)
        setCanvasViewOptions(reference.id, reference.session(CanvasMode.PREVIEW).view.copy(simulationView = SimulationView.REFERENCE), CanvasMode.PREVIEW)
        ensureSdkSessionLoaded()
    }

    /** Plays motion [name] from rest through the reference simulation and the export's pendulums together, to compare them on it. */
    internal fun playSimulationMotion(name: String) {
        restartSimulationPreview()
        resetPreviewPhysics()
        triggerMotion(name)
    }

    /** Plays [motions] through baked simulation [id] and its reference, off the frame thread, and keeps how the bake follows. */
    internal fun checkSimulation(id: String, motions: List<String>) {
        val current = _state.value
        val model = current.previewModel ?: return
        val overlay = current.rigEdits
        simChecking?.cancel()
        _simulationChecks.update { it + (id to SimulationCheck(motions, emptyList(), running = true)) }
        simChecking = scope.launch(Dispatchers.Default) {
            val job = coroutineContext[kotlinx.coroutines.Job]
            val result = try {
                val results = io.github.psd2live.core.sim.SimulationCatalog.compare(model, overlay, id, motions,
                    cancelled = { job?.isCancelled == true })
                SimulationCheck(motions, results.map { io.github.psd2live.algorithms.simulation.SimMotionCheck(it.motion, it.check) })
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { SimulationCheck(motions, emptyList(), error = failure.message ?: failure.toString()) }
            _simulationChecks.update { it + (id to result) }
        }
    }

    /** Puts the live simulation back at rest. */
    internal fun restartSimulationPreview() {
        val id = simulationSessionId ?: run {
            _state.value.simulationPreviewId?.let(::startSimulationPreview)
            return
        }
        val current = _state.value; val model = current.previewModel ?: return
        val state = currentWorkspaceState() ?: return
        simStepping?.cancel(); pendingSimulationDelta = 0f
        simPreparing?.cancel()
        val epoch = simulationEpoch
        simPreparing = scope.launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { workspaceBackend?.controlSimulationPreview(kotlinx.serialization.json.buildJsonObject {
                put("state", state); put("mode", "restart"); put("session_id", id)
                putJsonObject("values") { simulationPose(current, model).forEach { (parameter, value) -> put(parameter.raw, value) } }
            }) } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { if (simulationEpoch == epoch) _simulationStatus.value = SimulationStatus.Failed(failure.message ?: "Could not restart simulation") }
        }.also { it.start() }
    }

    private fun startSimulationPreview(id: String) {
        if (simPreparing?.isActive == true) return
        val current = _state.value; val model = current.previewModel ?: return
        val state = currentWorkspaceState() ?: return
        val epoch = simulationEpoch
        _simulationStatus.value = SimulationStatus.Preparing
        simPreparing = scope.launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                workspaceBackend?.controlSimulationPreview(kotlinx.serialization.json.buildJsonObject {
                    put("state", state); put("mode", "start"); put("simulation_id", id)
                    putJsonObject("values") { simulationPose(current, model).forEach { (parameter, value) -> put(parameter.raw, value) } }
                })
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (simulationEpoch == epoch) _simulationStatus.value = SimulationStatus.Failed(failure.message ?: "Could not prepare simulation")
            }
        }.also { it.start() }
    }

    internal fun applySimulationPreview(preview: io.github.psd2live.application.WorkspaceSimulationPreview) {
        val current = _state.value
        if (preview.report.getValue("project_id").jsonPrimitive.content != current.projectId ||
            preview.report.getValue("workspace_id").jsonPrimitive.content != current.activeWorkspace.id ||
            preview.model.rig.puppet !== current.previewModel?.rig?.puppet ||
            preview.report.getValue("state").jsonPrimitive.content != currentWorkspaceState()) return
        val id = preview.report.getValue("session_id").jsonPrimitive.content
        if (preview.report.getValue("stale").jsonPrimitive.boolean || preview.report.getValue("status").jsonPrimitive.content == "stopped") {
            if (simulationSessionId != id) return
            simulationSessionId = null; _simulationFrames.value = null; _simulationStatus.value = SimulationStatus.Idle
            updateState { it.copy(simulationPreviewId = null) }
            return
        }
        simulationSessionId = id
        _simulationFrames.value = preview.frame
        _simulationStatus.value = SimulationStatus.Running(preview.notes)
        if (current.simulationPreviewId != preview.frame.simulationId) updateState { it.copy(simulationPreviewId = preview.frame.simulationId) }
    }

    private val _simulationAutoBake = MutableStateFlow(AppSettings.simulationAutoBake)
    /** Whether panel edits bake again in their history node; MCP puts keep each simulation's own setting. */
    val simulationAutoBake: StateFlow<Boolean> = _simulationAutoBake.asStateFlow()

    internal fun setSimulationAutoBake(on: Boolean) {
        AppSettings.simulationAutoBake = on
        _simulationAutoBake.value = on
    }

    /** The simulation selected in the Simulation panel and targeted by the canvas obstacle tool. */
    internal var selectedSimulationId by mutableStateOf<String?>(null)

    /**
     * Creates or replaces [edit] as one history node at once; with [simulationAutoBake] on, a missing or stale
     * bake then follows in the background as its own node.
     */
    internal fun putSimulation(edit: io.github.psd2live.algorithms.simulation.RigSimEdit) {
        val payload = edit.copy(textureDirections = emptyList()).toJson()
        if (_state.value.rigEdits.modifierStack != null) {
            editModifier("simulation_put", payload)
            return
        }
        val autoBake = _simulationAutoBake.value
        runSimulationMutation("Set simulation ${edit.id}", then = { if (autoBake) queueSimulationBakes(listOf(edit.id), fresh = false) }) { workspace, state ->
            workspace.putSimulation(payload, state, null, autoBake = false).first
        }
    }

    /**
     * Updates capsule obstacles ([colliders]) of simulation [simId] as one history node via `simulation_put`.
     * Explicitly includes `"obstacles"` (even when empty) so clearing the last obstacle persists cleanly.
     */
    internal fun putSimulationObstacles(simId: String, colliders: List<io.github.psd2live.algorithms.simulation.SimCollider>) {
        val current = _state.value
        val sim = io.github.psd2live.core.sim.SimulationCatalog.entries(current.rigEdits).firstOrNull { it.id == simId } ?: return
        if (sim.colliders == colliders) return
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("id", kotlinx.serialization.json.JsonPrimitive(simId))
            put("obstacles", kotlinx.serialization.json.JsonArray(colliders.map { it.toJson() }))
        }
        if (current.rigEdits.modifierStack != null) {
            editModifier("simulation_put", payload)
            return
        }
        val autoBake = _simulationAutoBake.value
        runSimulationMutation("Update simulation obstacles $simId", then = { if (autoBake) queueSimulationBakes(listOf(simId), fresh = false) }) { workspace, state ->
            workspace.putSimulation(payload, state, null, autoBake = false).first
        }
    }

    /** Activates canvas capsule obstacle editing for simulation [simId]. */
    internal fun beginSimulationObstacleEdit(simId: String) {
        val current = _state.value
        if (current.previewModel == null) return
        selectedSimulationId = simId
        setCanvasMode(current.activeCanvas.id, CanvasMode.EDIT)
        canvasEditorFor(current.activeCanvas.id).activateTool(io.github.psd2live.ui.CanvasTool.SIM_OBSTACLE)
    }

    /**
     * Patches painted cloth texture directions (`texture_directions`) of simulation [simId] as one history node
     * via `simulation_put`. Passing an empty array clears all painted directions on the simulation.
     */
    internal fun putSimulationTextureDirections(simId: String, patch: kotlinx.serialization.json.JsonArray) {
        val current = _state.value
        val sim = io.github.psd2live.core.sim.SimulationCatalog.entries(current.rigEdits).firstOrNull { it.id == simId } ?: return
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("id", kotlinx.serialization.json.JsonPrimitive(sim.id))
            put(io.github.psd2live.core.sim.SimTextureDirections.FIELD, patch)
        }
        if (current.rigEdits.modifierStack != null) {
            editModifier("simulation_put", payload)
            return
        }
        val autoBake = _simulationAutoBake.value
        runSimulationMutation("Update simulation texture directions $simId", then = { if (autoBake) queueSimulationBakes(listOf(simId), fresh = false) }) { workspace, state ->
            workspace.putSimulation(payload, state, null, autoBake = false).first
        }
    }

    /** Updates painted cloth/hair collision map (`collision_paint`) of simulation [simId] as one history node via `simulation_put`. */
    internal fun putSimulationCollisionPaint(simId: String, entries: List<io.github.psd2live.core.sim.SimMeshCollisionPaint>) {
        val current = _state.value
        val sim = io.github.psd2live.core.sim.SimulationCatalog.entries(current.rigEdits).firstOrNull { it.id == simId } ?: return
        if (sim.collisionPaint == entries) return
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("id", kotlinx.serialization.json.JsonPrimitive(sim.id))
            put(io.github.psd2live.core.sim.SimCollisionPaint.FIELD, io.github.psd2live.core.sim.SimCollisionPaint.encode(entries))
        }
        if (current.rigEdits.modifierStack != null) {
            editModifier("simulation_put", payload)
            return
        }
        val autoBake = _simulationAutoBake.value
        runSimulationMutation("Update simulation collision paint $simId", then = { if (autoBake) queueSimulationBakes(listOf(simId), fresh = false) }) { workspace, state ->
            workspace.putSimulation(payload, state, null, autoBake = false).first
        }
    }

    /** Updates freehand polyline barrier walls (`walls`) of simulation [simId] as one history node via `simulation_put`. */
    internal fun putSimulationWalls(simId: String, walls: List<io.github.psd2live.algorithms.simulation.SimWallCollider>) {
        val current = _state.value
        val sim = io.github.psd2live.core.sim.SimulationCatalog.entries(current.rigEdits).firstOrNull { it.id == simId } ?: return
        if (sim.walls == walls) return
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("id", kotlinx.serialization.json.JsonPrimitive(sim.id))
            put("walls", kotlinx.serialization.json.JsonArray(walls.map { it.toJson() }))
        }
        if (current.rigEdits.modifierStack != null) {
            editModifier("simulation_put", payload)
            return
        }
        val autoBake = _simulationAutoBake.value
        runSimulationMutation("Update simulation walls $simId", then = { if (autoBake) queueSimulationBakes(listOf(simId), fresh = false) }) { workspace, state ->
            workspace.putSimulation(payload, state, null, autoBake = false).first
        }
    }

    /** Activates canvas cloth collision paint brush for simulation [simId]. */
    internal fun beginSimulationCollisionPaint(simId: String) {
        val current = _state.value
        if (current.previewModel == null) return
        selectedSimulationId = simId
        setCanvasMode(current.activeCanvas.id, CanvasMode.EDIT)
        canvasEditorFor(current.activeCanvas.id).activateTool(io.github.psd2live.ui.CanvasTool.SIM_COLLISION_PAINT)
    }

    /** Activates canvas cloth texture-direction brush for simulation [simId]. */
    internal fun beginSimulationTextureDirectionEdit(simId: String) {
        val current = _state.value
        if (current.previewModel == null) return
        selectedSimulationId = simId
        setCanvasMode(current.activeCanvas.id, CanvasMode.EDIT)
        canvasEditorFor(current.activeCanvas.id).activateTool(io.github.psd2live.ui.CanvasTool.SIM_TEXTURE_DIRECTION)
    }

    /**
     * Names output [outputId] (a parameter or pendulum of simulation [simId]'s bake) [name]; blank or
     * [defaultName] goes back to the name after the body. One history node, nothing baked again.
     */
    internal fun renameSimulationOutput(simId: String, outputId: String, name: String, defaultName: String) {
        val sim = io.github.psd2live.core.sim.SimulationCatalog.entries(_state.value.rigEdits).firstOrNull { it.id == simId } ?: return
        val owner = io.github.psd2live.core.sim.SimulationCatalog.owner(_state.value.rigEdits, simId)
        val index = owner?.localOutputName(outputId)?.removePrefix("physics:")?.toIntOrNull()
        val key = index?.let { sim.bake?.pendulums?.getOrNull(it)?.id } ?: outputId
        val trimmed = name.trim()
        val names = if (trimmed.isEmpty() || trimmed == defaultName) sim.outputNames - key else sim.outputNames + (key to trimmed)
        if (names != sim.outputNames) putSimulation(sim.copy(outputNames = names))
    }

    /**
     * Writes mode [baked] (as simulation [simId]'s bake names it) as [output] says: its ID, range and gain.
     * One history node, nothing baked again; the default setting clears it.
     */
    internal fun setSimulationOutput(simId: String, baked: String, output: io.github.psd2live.algorithms.simulation.SimOutput) {
        val sim = io.github.psd2live.core.sim.SimulationCatalog.entries(_state.value.rigEdits).firstOrNull { it.id == simId } ?: return
        val outputs = if (output.isDefault) sim.outputs - baked else sim.outputs + (baked to output)
        if (outputs != sim.outputs) putSimulation(sim.copy(outputs = outputs))
    }

    internal fun deleteSimulation(id: String) {
        if (_state.value.simulationPreviewId == id) setSimulationPreview(null)
        runSimulationMutation("Deleted simulation $id") { workspace, state -> workspace.deleteSimulation(id, state) }
    }

    private val _modelPresetReport = MutableStateFlow<kotlinx.serialization.json.JsonObject?>(null)
    /** What the last model preset made: its simulations, the garments it read and each bake. */
    val modelPresetReport: StateFlow<kotlinx.serialization.json.JsonObject?> = _modelPresetReport.asStateFlow()

    /** Applies [preset] to every recognized part, or with [selectedOnly] to the selected layers, as one history node. */
    internal fun applyModelPreset(preset: io.github.psd2live.core.sim.ModelPresets.Preset, selectedOnly: Boolean) {
        val current = _state.value
        val layers = if (selectedOnly) current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) } else emptySet()
        if (selectedOnly && layers.isEmpty()) return
        _simulationStatus.value = SimulationStatus.Idle
        runSimulationMutation("Applied model preset ${preset.jsonName}", mutation = modelPresetMutation(preset, layers))
    }

    /**
     * Applies [preset] to [layers] (empty: every recognized part), keeping its report; the simulations it made
     * that bake on their own are then baked in the background, as their own history node.
     */
    private fun modelPresetMutation(
        preset: io.github.psd2live.core.sim.ModelPresets.Preset,
        layers: Set<String>,
    ): suspend (WorkspaceSimulationPort, String) -> io.github.psd2live.project.WorkspaceMutationResult = { workspace, state ->
        val (result, report) = workspace.applyModelPreset(preset, layers, state, io.github.psd2live.project.MutationAuthor.USER, autoBake = false)
        _modelPresetReport.value = report
        val made = (report["simulations"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
        withContext(Dispatchers.Main) {
            queueSimulationBakes(_state.value.rigEdits.simEdits.filter { it.id in made && it.autoBake }.map { it.id }, fresh = false)
        }
        result
    }

    /** Drops the [front] or back hair simulation preset and brings back the legacy sway, running when [sway]. */
    internal fun restoreClassicHair(front: Boolean, sway: Boolean = true) {
        if (_state.value.simulationPreviewId in io.github.psd2live.core.sim.ModelPresets.PRESET_SIMS) setSimulationPreview(null)
        runSimulationMutation("Restored classic hair sway") { workspace, state ->
            workspace.restoreClassicHair(front, state, io.github.psd2live.project.MutationAuthor.USER, sway)
        }
    }

    /** Removes every clothing simulation preset. */
    internal fun removeClothingPresets() {
        if (_state.value.simulationPreviewId in io.github.psd2live.core.sim.ModelPresets.CLOTHING_SIMS.values) setSimulationPreview(null)
        _simulationStatus.value = SimulationStatus.Idle
        _modelPresetReport.value = null
        runSimulationMutation("Removed clothing simulation presets") { workspace, state ->
            workspace.removeClothingPresets(state, io.github.psd2live.project.MutationAuthor.USER)
        }
    }

    /** A new simulation of the meshes of the selected layers; returns its ID, or null with nothing selected. */
    internal fun createSimulationFromSelection(kind: io.github.psd2live.algorithms.simulation.SimKind): String? {
        val current = _state.value
        val model = current.previewModel ?: return null
        val layers = current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }
        // The selected layers' own meshes, and pasted copies selected as themselves.
        val meshes = model.rig.puppet.drawables.filter { d -> d.mesh != null && (model.rig.ownLayerIdByDrawableId[d.id.raw] ?: d.id.raw) in layers }
            .map { it.id.raw }.sorted()
        if (meshes.isEmpty()) return null
        val id = io.github.psd2live.core.sim.SimAuthoring.nextId(current.rigEdits, meshes)
        val available = model.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }
        putSimulation(io.github.psd2live.algorithms.simulation.RigSimEdit(id, id, kind, meshes, inputs = io.github.psd2live.algorithms.simulation.RigSimEdit.defaultInputs(available, kind)))
        return id
    }

    /** Opens the weight brush on [drawableId]'s group of [kind]: selects the mesh's layer and puts the canvas in Edit. */
    internal fun beginVertexGroupPaint(drawableId: String, kind: io.github.psd2live.rig.model.VertexGroupKind) {
        val current = _state.value
        val model = current.previewModel ?: return
        val layer = model.rig.layerIdByDrawableId[drawableId] ?: return
        selectLayer(layer)
        setCanvasMode(current.activeCanvas.id, CanvasMode.EDIT)
        canvasEditor.weightGroupKind = kind
        canvasEditor.activateTool(io.github.psd2live.ui.CanvasTool.WEIGHT_PAINT)
    }

    /** Runs [mutation] in the background, then [then] on the main thread when it succeeded. */
    private fun runSimulationMutation(
        summary: String,
        expected: io.github.psd2live.project.WorkspaceProjectSnapshot? = workspaceBackend?.snapshot(),
        then: () -> Unit = {},
        mutation: suspend (WorkspaceSimulationPort, String) -> io.github.psd2live.project.WorkspaceMutationResult,
    ) {
        if (_state.value.workspaceEditBusy) return
        updateState { it.copy(canvasEditBusy = true) }
        scope.launch { if (performSimulationMutation(summary, mutation, expected)) then() }
    }

    /**
     * Runs [mutation] on the project workspace; the caller has set canvasEditBusy, which this clears. Returns
     * whether it succeeded.
     */
    private suspend fun performSimulationMutation(
        summary: String,
        mutation: suspend (WorkspaceSimulationPort, String) -> io.github.psd2live.project.WorkspaceMutationResult,
        expected: io.github.psd2live.project.WorkspaceProjectSnapshot? = workspaceBackend?.snapshot(),
    ): Boolean {
        try {
            val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
            val captured = requireNotNull(expected) { "Project workspace unavailable" }
            withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
                captured.projectId, captured.state, io.github.psd2live.project.MutationAuthor.USER)) {
                mutation(workspace, captured.state)
            }
            return true
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            _simulationStatus.value = SimulationStatus.Failed(failure.message ?: summary)
            return false
        } finally {
            updateState { it.copy(canvasEditBusy = false) }
        }
    }

    /** The pose the live simulation follows: the playing preview's, or the paused edit pose with its physics. */
    private fun simulationPose(current: PSD2LiveState, model: RigPreviewModel): Map<ParameterId, Float> =
        if (current.previewLive && current.animationEnabled && !current.meshOnly && latestLiveParameters.isNotEmpty()) latestLiveParameters
        else parameterScrubPose(current, current.previewPanelState().parameterValues) + pausedPhysics

    private fun stepSimulationPreview(current: PSD2LiveState, model: RigPreviewModel?, dt: Float) {
        if (_simulationStatus.value is SimulationStatus.Failed) return
        val id = current.simulationPreviewId ?: return
        if (model == null || io.github.psd2live.core.sim.SimulationCatalog.entries(current.rigEdits).none { it.id == id }) {
            _simulationFrames.value = null
            return
        }
        val session = simulationSessionId
        if (session == null) {
            if (_simulationStatus.value !is SimulationStatus.Failed) startSimulationPreview(id)
            return
        }
        pendingSimulationDelta = (pendingSimulationDelta + dt).coerceAtMost(0.2f)
        if (simStepping?.isActive == true || simPreparing?.isActive == true) return
        val state = currentWorkspaceState() ?: return
        val elapsed = pendingSimulationDelta; pendingSimulationDelta = 0f
        val steps = kotlin.math.ceil(elapsed / 0.05f).toInt().coerceAtLeast(1)
        simStepping = scope.launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { workspaceBackend?.stepSimulationPreview(kotlinx.serialization.json.buildJsonObject {
                put("state", state); put("session_id", session); put("dt", elapsed / steps); put("steps", steps)
                putJsonObject("values") { simulationPose(current, model).forEach { (parameter, value) -> put(parameter.raw, value) } }
            }) } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (conflict: io.github.psd2live.application.WorkspaceConflict) {
                if (simulationSessionId == session) {
                    simulationSessionId = null; _simulationFrames.value = null; _simulationStatus.value = SimulationStatus.Idle
                }
            } catch (failure: Exception) {
                if (simulationSessionId == session) _simulationStatus.value = SimulationStatus.Failed(failure.message ?: "Could not step simulation")
            }
        }.also { it.start() }
    }

    /** False while a live simulation needs frames, so the paused preview keeps pumping. */
    val previewSettled: Boolean get() = pausedPhysicsSettled && (_state.value.simulationPreviewId == null || _simulationStatus.value is SimulationStatus.Failed)

    private enum class MeshSplitTrigger { IMPORT, MESH_SETTINGS, LAYER_MENU, MODEL_MENU }

    /** A missing layer list means the whole model. An import always supplies its own layer IDs. */
    private data class MeshSplitRequest(val trigger: MeshSplitTrigger, val layerIds: List<String>? = null)

    private val meshSplitQueue = ArrayDeque<MeshSplitRequest>()
    private var activeMeshSplitRequest: MeshSplitRequest? = null
    private val meshSplitCheck by lazy { MeshSplitCheck(scope) }
    private val meshSplitChecking get() = meshSplitCheck.running
    private var meshSplitApplying = false
    /** Start presets being brought to the model: splits wait for them, since they replace the model. */
    private var presetsApplying = false
    private val importPresetContinuation = ImportPresetContinuation()
    private val meshSplitsBlocked get() = meshSplitChecking || meshSplitApplying || presetsApplying ||
        pendingMeshSplit != null || pendingMeshSplitBatch != null

    private val stateLock = Any()
    internal val lifecycle = io.github.psd2live.application.WorkspaceLifecycleCoordinator()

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
                    importPresetContinuation.clear()
                    meshSplitCheck.cancel()
                    pendingMeshSplit = null
                    pendingMeshSplitBatch = null
                    meshSplitQueue.clear()
                    activeMeshSplitRequest = null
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
                simulationEpoch++; simPreparing?.cancel(); simStepping?.cancel()
                simulationSessionId = null; pendingSimulationDelta = 0f
                _simulationFrames.value = null; _simulationStatus.value = SimulationStatus.Idle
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
                    simulationEpoch++; simPreparing?.cancel(); simStepping?.cancel()
                    simulationSessionId = null; pendingSimulationDelta = 0f
                    _simulationFrames.value = null; _simulationStatus.value = SimulationStatus.Idle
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
                importPresetContinuation.clear()
                meshSplitCheck.cancel()
                simulationEpoch++; simPreparing?.cancel(); simStepping?.cancel()
                simulationSessionId = null; pendingSimulationDelta = 0f
                _simulationFrames.value = null; _simulationStatus.value = SimulationStatus.Idle
                pendingMeshSplit = null
                pendingMeshSplitBatch = null
                meshSplitQueue.clear()
                activeMeshSplitRequest = null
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
    private val canvasEditors = mutableMapOf<Pair<String, String>, CanvasEditor>()
    private var editorGeneration = -1L
    private fun editorsSnapshot(): List<CanvasEditor> = synchronized(canvasEditors) { canvasEditors.values.toList() }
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
    private fun resetCanvasPaintSessions() {
        pendingDepthSplit = null
        pendingMeshFillStroke = null
        editorsSnapshot().forEach { it.resetPaintSession() }
    }

    suspend fun applyCommittedPaint(updatedPreview: RigPreviewModel, summary: String) {
        updateState {
            it.copy(
                previewModel = updatedPreview,
                analysis = updatedPreview.analysis,
                rigEdits = updatedPreview.config.rigEdits,
                previewModelDirty = true,
                projectDirty = true,
            ).withLog(tr("editor.paint.applied", summary), level = LogLevel.INFO, tag = "Paint")
        }
        refreshSdkSession(updatedPreview)
        commitEditorChange(summary)?.await()
    }

    /** Paint tools resume from the authoritative model only after their queued commit has completed. */
    internal fun capturePaintExpectation(): io.github.psd2live.project.WorkspaceProjectSnapshot? =
        workspaceBackend?.snapshot()?.takeIf { it.loaded }

    internal fun beginPaintSession(layerId: String): io.github.psd2live.application.WorkspacePaintSession? {
        val backend = workspaceBackend ?: return null
        val expected = backend.snapshot().takeIf { it.loaded } ?: return null
        val material = layerId.removePrefix(io.github.psd2live.application.WorkspacePaintSession.MATERIAL_PREFIX).takeIf { it != layerId }
        // A lip outline has no pixels of its own: the mouth layer and the mouth settings draw it on every build.
        val layer = _state.value.previewModel?.rig?.layerIdByDrawableId?.get(layerId) ?: layerId
        if (material == null && io.github.psd2live.core.MouthLipLayer.isLipId(layer)) {
            setErrorMessage(tr("editor.paint.generatedLip")); return null
        }
        return try { if (material != null) backend.beginMaterialPaintSession(material) else backend.beginPaintSession(expected.state, layerId) }
        catch (failure: Exception) { setErrorMessage(failure.message ?: "Could not begin paint session"); null }
    }

    internal fun savePaintSession(session: io.github.psd2live.application.WorkspacePaintSession,
        rebuildMesh: Boolean, preserveSourceRaster: Boolean, summary: String, onCommitted: () -> Unit) {
        if (_state.value.workspaceEditBusy || _state.value.editorDraftBusy) {
            setErrorMessage("An editor operation is still being applied"); return
        }
        val backend = workspaceBackend ?: run { setErrorMessage("Project workspace unavailable"); return }
        val sessionState = session.sessionState
        // A material session outlives the edits made while it was open: it commits against the state now current.
        val state = if (session.paintsMaterial) backend.snapshot().state else session.workspaceState
        updateState { it.copy(canvasEditBusy = true) }
        scope.launch {
            try {
                withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
                    session.projectId, state, MutationAuthor.USER)) {
                    backend.commitPaintSession(state, session.id, sessionState, rebuildMesh, preserveSourceRaster, MutationAuthor.USER)
                }
                updateState { it.withLog(tr("editor.paint.applied", summary), level = LogLevel.INFO, tag = "Paint") }
                onCommitted()
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                setErrorMessage(failure.message ?: "Could not save paint changes")
            } finally { updateState { it.copy(canvasEditBusy = false) } }
        }
    }

    internal fun savePaintRaster(request: io.github.psd2live.application.WorkspacePaintRaster,
                                 expected: io.github.psd2live.project.WorkspaceProjectSnapshot?,
                                 summary: String, onCommitted: () -> Unit) {
        if (_state.value.workspaceEditBusy || _state.value.editorDraftBusy) {
            setErrorMessage("An editor operation is still being applied"); return
        }
        val workspace = workspaceBackend ?: run { setErrorMessage("Project workspace unavailable"); return }
        val captured = expected ?: run { setErrorMessage("Paint session has no captured workspace state"); return }
        updateState { it.copy(canvasEditBusy = true) }
        scope.launch {
            try {
                withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
                    captured.projectId, captured.state, MutationAuthor.USER)) {
                    workspace.commitPaintRaster(captured.state, request)
                }
                updateState { it.withLog(tr("editor.paint.applied", summary), level = LogLevel.INFO, tag = "Paint") }
                onCommitted()
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                setErrorMessage(failure.message ?: "Could not save paint changes")
            } finally { updateState { it.copy(canvasEditBusy = false) } }
        }
    }

    private fun offerImportMeshSplit(layerIds: List<String>) {
        if (layerIds.isEmpty() || !_state.value.autoDetectMeshSplitsOnImport) return
        enqueueMeshSplit(MeshSplitRequest(MeshSplitTrigger.IMPORT, layerIds))
    }

    private fun offerMeshSplitAfterMeshSettings(layerId: String) =
        enqueueMeshSplit(MeshSplitRequest(MeshSplitTrigger.MESH_SETTINGS, listOf(layerId)))

    private fun enqueueMeshSplit(request: MeshSplitRequest) {
        if (request == activeMeshSplitRequest || request in meshSplitQueue) return
        meshSplitQueue.addLast(request)
        resumeMeshSplits()
    }

    /** Scan all source layers on demand from the Model menu. */
    internal fun requestMeshSplitScan() = enqueueMeshSplit(MeshSplitRequest(MeshSplitTrigger.MODEL_MENU))

    private fun reportMeshSplitCheckFailure(failure: Throwable) {
        val message = tr("error.meshSplitCheckFailed", workspaceFailureMessage(failure))
        updateState { it.withLog(message, level = LogLevel.ERROR, tag = "MeshSplit").copy(errorMessage = message) }
    }

    /** The source layers among [layerIds] whose mesh falls apart into several pieces and can still be split. */
    private suspend fun detectMeshSplits(preview: RigPreviewModel, layerIds: List<String>, fromImport: Boolean): List<MeshSplitOffer> {
        val expected = workspaceBackend?.snapshot()
        return withContext(Dispatchers.Default) {
            val context = kotlinx.coroutines.currentCoroutineContext()
            layerIds.mapNotNull { id ->
                context.ensureActive()
                val plan = io.github.psd2live.application.WorkspacePartitionEdits.componentPlan(preview, id) { context.ensureActive() }
                    ?: return@mapNotNull null
                val source = preview.analysis.source.layers.firstOrNull { it.id.raw == id }
                    ?: preview.analysis.layers.first { it.source.id.raw == id }.source
                MeshSplitOffer(id, source.name, plan, preview, expected, fromImport)
            }
        }
    }

    internal fun applyMeshSplitBatch(decisions: List<LayerSplitDecision>) {
        val offer = pendingMeshSplitBatch ?: return
        confirmMeshSplits(offer.preview, decisions)
    }

    internal fun dismissMeshSplitBatch() {
        if (pendingMeshSplitBatch != null) dismissMeshSplit()
    }

    internal fun dismissMeshSplit() {
        pendingMeshSplit = null
        pendingMeshSplitBatch = null
        activeMeshSplitRequest = null
        resumeMeshSplits()
    }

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
            state.previewModel != null && !state.meshOnly && state.rigEdits.importedCmo3 == null

    /** Brings the open model to the start page's presets, then shows the edit workspace. */
    fun applyStartChoicesToCurrent() {
        if (!startPresetsApplyToCurrent()) return
        applyStartPresets(startChoices)
        leaveStartPage()
        openWorkspacePreset(WorkspacePreset.EDIT)
    }

    /** Brings the model to [choices] in the background: after a PSD import, or from the start page. */
    private fun applyStartPresets(choices: StartPresetChoices) {
        if (presetsApplying) return
        presetsApplying = true
        scope.launch {
            try {
                applyPresetChoices(choices)
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                setErrorMessage(workspaceFailureMessage(failure))
            } finally {
                presetsApplying = false
                resumeMeshSplits()
            }
        }
    }

    /**
     * Brings the model presets to [choices], changing only what differs: the rig, motion and sway switches as
     * one history step, then each hair or clothing simulation as its own, once the preview has been rebuilt.
     */
    private suspend fun applyPresetChoices(choices: StartPresetChoices) {
        val current = _state.value
        if (current.previewModel == null || current.meshOnly || current.rigEdits.importedCmo3 != null) return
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
            if (exists && wanted == HairMode.SIMULATION && !simulated) steps += "Applied model preset ${preset.jsonName}" to modelPresetMutation(preset, emptySet())
            if (simulated && wanted != HairMode.SIMULATION) steps += "Restored classic hair sway" to { workspace, head ->
                workspace.restoreClassicHair(front, head, io.github.psd2live.project.MutationAuthor.USER, wanted == HairMode.CLASSIC)
            }
        }
        if (parts.clothing && choices.clothing && !clothingNow) {
            val preset = io.github.psd2live.core.sim.ModelPresets.Preset.CLOTHING
            steps += "Applied model preset ${preset.jsonName}" to modelPresetMutation(preset, emptySet())
        }
        if (clothingNow && !choices.clothing) steps += "Removed clothing simulation presets" to { workspace, head ->
            _modelPresetReport.value = null
            workspace.removeClothingPresets(head, io.github.psd2live.project.MutationAuthor.USER)
        }
        if (steps.isEmpty()) return
        workspaceBackend?.awaitEditorDrafts()
        awaitPreviewRebuild()
        _simulationStatus.value = SimulationStatus.Idle
        for ((summary, mutation) in steps) {
            if (_state.value.workspaceEditBusy) return
            updateState { it.copy(canvasEditBusy = true) }
            performSimulationMutation(summary, mutation)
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

    internal fun requestMeshSplit(layerId: String) {
        if (pendingMeshSplit?.layerId == layerId || pendingMeshSplitBatch?.splits?.any { it.layerId == layerId } == true) return
        enqueueMeshSplit(MeshSplitRequest(MeshSplitTrigger.LAYER_MENU, listOf(layerId)))
    }

    internal data class DepthSplitOffer(
        val preview: RigPreviewModel,
        val sourceId: String,
        val workspaceId: String,
        val canvasId: String,
        val initialMiddleId: String?,
        val expected: io.github.psd2live.project.WorkspaceProjectSnapshot,
    )

    internal var pendingDepthSplit by mutableStateOf<DepthSplitOffer?>(null)
        private set

    /** The context target is the only copied mesh; all other selected meshes stay between its slices. */
    internal fun depthSplitMiddleIds(drawableId: String): List<String> {
        val current = _state.value
        val preview = current.previewModel ?: return emptyList()
        val selected = current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }
        fun isSelected(id: String) = id in selected || preview.rig.layerIdByDrawableId[id] in selected
        if (!isSelected(drawableId)) return emptyList()
        return preview.rig.puppet.drawables.filter {
            it.id.raw != drawableId && it.mesh != null && isSelected(it.id.raw)
        }.map { it.id.raw }
    }

    internal fun requestDepthSplit(drawableId: String) {
        val current = _state.value
        if (current.isBusy || current.workspaceEditBusy) return
        val preview = current.previewModel ?: return
        if (preview.rig.puppet.drawables.none { it.id.raw == drawableId && it.mesh != null }) return
        if (canvasEditor.paintSession?.isDirty == true) {
            setErrorMessage(tr("editor.depthSplit.pendingPaint")); return
        }
        val expected = workspaceBackend?.snapshot() ?: return
        val middleIds = depthSplitMiddleIds(drawableId)
        if (middleIds.isNotEmpty()) {
            pendingDepthSplit = null
            createDepthSplit(DepthSplitOffer(preview, drawableId, current.activeWorkspace.id,
                current.activeCanvas.id, middleIds.first(), expected), middleIds)
            return
        }
        val others = preview.rig.puppet.drawables.filter { it.id.raw != drawableId && it.mesh != null }
        val selected = others.firstOrNull { it.id.raw in current.selectedLayerIds ||
            preview.rig.layerIdByDrawableId[it.id.raw] in current.selectedLayerIds }
        val neck = others.firstOrNull { d -> preview.analysis.layers.any {
            it.source.id.raw == preview.rig.layerIdByDrawableId[d.id.raw] && it.semantic.tag == SemanticTag.NECK
        } }
        pendingDepthSplit = DepthSplitOffer(preview, drawableId, current.activeWorkspace.id,
            current.activeCanvas.id, selected?.id?.raw ?: neck?.id?.raw, expected)
    }

    internal fun dismissDepthSplit() { pendingDepthSplit = null }

    internal data class MeshFillStrokeOffer(
        val workspaceId: String,
        val editor: CanvasEditor,
        val session: PaintSession,
        val sampledColor: Int?,
    ) {
        val layerName get() = session.layerName
    }

    internal var pendingMeshFillStroke by mutableStateOf<MeshFillStrokeOffer?>(null)
        private set

    internal fun requestPaintFillStroke(editor: CanvasEditor) {
        val current = _state.value
        if (current.isBusy || current.workspaceEditBusy) return
        val session = editor.paintSession ?: return
        val sampled = editor.samplePaintDominantColor()
        pendingMeshFillStroke = MeshFillStrokeOffer(
            workspaceId = current.activeWorkspace.id,
            editor = editor,
            session = session,
            sampledColor = sampled,
        )
    }

    internal fun dismissMeshFillStroke() { pendingMeshFillStroke = null }

    internal fun applyPaintFillStroke(options: io.github.psd2live.core.MeshFillStrokeOptions) {
        val offer = pendingMeshFillStroke ?: return
        pendingMeshFillStroke = null
        val current = _state.value
        if (current.projectId != offer.session.handle.projectId || current.activeWorkspace.id != offer.workspaceId) return
        offer.editor.applyContourFillStroke(options, expectedSession = offer.session)
    }

    // --- Objects: copy and paste, mesh duplication, find and replace, ID conversion ([WorkspaceObjectEdits]) ---

    /** The copied objects as `kind:id`, for the next paste; editor state, never saved. */
    internal var objectClipboard by mutableStateOf<List<String>>(emptyList())
        private set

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

    internal var objectDialog by mutableStateOf<ObjectDialog?>(null)
        private set

    internal fun openObjectDialog(dialog: ObjectDialog) { if (_state.value.previewModel != null) objectDialog = dialog }
    internal fun dismissObjectDialog() { objectDialog = null }

    /** The selected objects as `kind:id`: the meshes of the selected layers, then the selected deformer. */
    internal fun selectedObjectTargets(): List<String> {
        val current = _state.value
        val preview = current.previewModel ?: return emptyList()
        val layers = current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }
        val meshes = preview.rig.puppet.drawables.filter { d -> d.mesh != null && (d.id.raw in layers || preview.rig.ownLayerIdByDrawableId[d.id.raw] in layers) }
            .map { "mesh:${it.id.raw}" }
        val deformer = current.selectedDeformerId?.let { id -> preview.rig.puppet.deformers.firstOrNull { it.id.raw == id } }
            ?.let { "${if (it is Deformer.Warp) "warp" else "rotation"}:${it.id.raw}" }
        return meshes + listOfNotNull(deformer)
    }

    /** True when either the in-memory clipboard or the shared cross-project clipboard holds Rig objects. */
    internal fun hasObjectClipboard(): Boolean =
        objectClipboard.isNotEmpty() || io.github.psd2live.project.CrossProjectClipboard.shared.latestObjectMeta() != null

    /** Copies [targets] (default: the selection); false when there is nothing to copy. */
    internal fun copyObjects(targets: List<String> = selectedObjectTargets()): Boolean {
        if (targets.isEmpty()) { setErrorMessage(tr("objectOps.nothingSelected")); return false }
        val unique = targets.distinct()
        objectClipboard = unique
        updateState { it.copy(statusText = tr("objectOps.copied", objectClipboard.size)) }
        val workspace = workspaceBackend as? DesktopWorkspace
        if (workspace != null) {
            scope.launch(Dispatchers.IO) {
                runCatching { workspace.copyObjectsToCrossProjectClipboard(unique) }
            }
        }
        return true
    }

    /**
     * Pastes the copied objects as one undoable edit, under [parent] (`warp:ID` / `rotation:ID`; default: under the
     * originals' parent). Uses fast in-project paste when copying within the same project, and falls back to the
     * shared cross-project clipboard package when pasting from another project or window.
     */
    internal fun pasteObjects(parent: String? = null): Boolean {
        val currentProjectId = _state.value.projectId
        val sharedMeta = io.github.psd2live.project.CrossProjectClipboard.shared.latestObjectMeta()
        val useCrossProject = sharedMeta != null && (
            (sharedMeta.sourceProjectId != null && sharedMeta.sourceProjectId != currentProjectId) ||
                objectClipboard.isEmpty()
            )
        if (useCrossProject) {
            val workspace = workspaceBackend as? DesktopWorkspace ?: return false
            scope.launch {
                try {
                    val outcome = workspace.pasteObjectsFromCrossProjectClipboard(parent, tr("objectOps.pastedCrossProject", 1))
                    val status = if (outcome.createdParameterCount > 0) {
                        tr("objectOps.pastedCrossProjectWithParams", outcome.pastedCount, outcome.createdParameterCount)
                    } else {
                        tr("objectOps.pastedCrossProject", outcome.pastedCount)
                    }
                    updateState { it.copy(statusText = status) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    setErrorMessage(failure.message ?: failure.javaClass.simpleName)
                }
            }
            return true
        }
        val puppet = _state.value.previewModel?.rig?.puppet ?: return false
        val present = objectClipboard.filter { target -> io.github.psd2live.application.WorkspaceObjectEdits.objects(puppet)
            .any { "${it.first}:${it.second}" == target } }
        if (present.isEmpty()) { setErrorMessage(tr("objectOps.nothingToPaste")); return false }
        val request = kotlinx.serialization.json.buildJsonObject {
            put("sources", strings(present)); parent?.let { put("parent", it) }
        }
        objectEdit(tr("objectOps.pasted", present.size), io.github.psd2live.application.WorkspaceObjectEdits.PASTE, request)
        return true
    }

    /** The selected meshes besides [source]: what a mesh duplication from [source] would change. */
    internal fun meshDuplicationTargets(source: String): List<String> =
        selectedObjectTargets().filter { it.startsWith("mesh:") && it != "mesh:$source" }

    internal fun duplicateMesh(source: String, targets: List<String> = meshDuplicationTargets(source)) {
        if (targets.isEmpty()) return
        objectEdit(tr("objectOps.meshDuplicated", targets.size), io.github.psd2live.application.WorkspaceObjectEdits.MESH_DUPLICATE,
            kotlinx.serialization.json.buildJsonObject { put("source", "mesh:$source"); put("targets", strings(targets)) })
    }

    /** What a find or replace with [request] matches on the shown rig; the dialog's live list. */
    internal fun findObjects(request: kotlinx.serialization.json.JsonObject): Result<List<io.github.psd2live.application.WorkspaceObjectEdits.Match>> {
        val model = _state.value.previewModel ?: return Result.success(emptyList())
        return runCatching { io.github.psd2live.application.WorkspaceObjectEdits.find(model, request) }
    }

    internal fun replaceObjects(request: kotlinx.serialization.json.JsonObject, count: Int) {
        // A replace of IDs converts them: the editor's own references follow as for Convert IDs.
        val converted = findObjects(request).getOrNull().orEmpty().filter { it.field == "id" }
            .map { io.github.psd2live.core.RigIdConversion.Rename(it.kind, it.id, it.after) }
        val follow = followConvertedIds(converted)
        objectEdit(tr("objectOps.renamed", count), io.github.psd2live.application.WorkspaceObjectEdits.RENAME, request) { objectDialog = null; follow() }
    }

    /** Converts each `kind:id` key of [renames] to its value, with every reference, as one undoable edit. */
    internal fun convertObjectIds(renames: Map<String, String>) {
        if (renames.isEmpty()) return
        val follow = followConvertedIds(renames.map { (target, id) ->
            io.github.psd2live.core.RigIdConversion.Rename(target.substringBefore(':'), target.substringAfter(':'), id) })
        objectEdit(tr("objectOps.converted", renames.size), io.github.psd2live.application.WorkspaceObjectEdits.CONVERT_ID,
            kotlinx.serialization.json.buildJsonObject {
                put("renames", kotlinx.serialization.json.JsonArray(renames.map { (target, id) ->
                    kotlinx.serialization.json.buildJsonObject { put("target", target); put("id", id) } }))
            }) { objectDialog = null; follow() }
    }

    /**
     * What makes the editor's own references - the pose and each workspace's, deformer visibility, the object
     * clipboard - name [renames]' objects by their new IDs once the conversion commits; saved poses and timeline aids
     * follow in the runtime with the commit itself. The pose is read now, before the rebuilt model drops values of
     * parameters it no longer has.
     */
    private fun followConvertedIds(renames: List<io.github.psd2live.core.RigIdConversion.Rename>): () -> Unit {
        if (renames.isEmpty()) return {}
        val parameters = renames.filter { it.kind == "parameter" }.associate { ParameterId(it.from) to ParameterId(it.to) }
        val deformers = renames.filter { it.namespace == "deformer" }.associate { it.from to it.to }
        val objects = renames.associate { "${it.kind}:${it.from}" to "${it.kind}:${it.to}" }
        fun <V> Map<ParameterId, V>.renamed() = if (parameters.isEmpty()) this else mapKeys { parameters[it.key] ?: it.key }
        fun Set<ParameterId>.renamed() = if (parameters.isEmpty()) this else mapTo(HashSet()) { parameters[it] ?: it }
        val before = _state.value
        val values = before.parameterValues.renamed(); val preview = before.previewParameterValues.renamed()
        val locked = before.lockedParameters.renamed()
        val poses = before.workspaces.associate { w -> w.id to w.pose?.let { p -> p.copy(parameterValues = p.parameterValues.renamed(),
            lockedParameters = p.lockedParameters.renamed(), previewParameterValues = p.previewParameterValues.renamed()) } }
        return {
            objectClipboard = objectClipboard.map { objects[it] ?: it }
            updateState { s -> s.copy(
                parameterValues = if (parameters.isEmpty()) s.parameterValues else s.parameterValues + values.filterKeys { it in parameters.values },
                previewParameterValues = if (parameters.isEmpty()) s.previewParameterValues else s.previewParameterValues + preview.filterKeys { it in parameters.values },
                lockedParameters = if (parameters.isEmpty()) s.lockedParameters else s.lockedParameters + locked.filter { it in parameters.values },
                deformerVisibility = if (deformers.isEmpty()) s.deformerVisibility else s.deformerVisibility.mapKeys { deformers[it.key] ?: it.key },
                workspaces = if (parameters.isEmpty()) s.workspaces else s.workspaces.map { w -> poses[w.id]?.let { w.copy(pose = it) } ?: w },
            ) }
        }
    }

    private fun objectEdit(summary: String, operation: String, request: kotlinx.serialization.json.JsonObject, done: () -> Unit = {}) {
        val workspace = workspaceBackend?.takeUnless { editorSessions.anyOpen } ?: return
        val port: io.github.psd2live.application.WorkspaceDocumentPort = workspace
        runWorkspaceCommand(after = { done(); updateState { it.copy(statusText = summary) } }) { state ->
            port.applyDocumentEdits(state, summary, listOf(io.github.psd2live.application.WorkspaceDocumentOperation(operation, request)), MutationAuthor.USER)
        }
    }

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

    internal fun confirmDepthSplit(middleId: String) {
        val offer = pendingDepthSplit ?: return
        if (_state.value.workspaceEditBusy) return
        pendingDepthSplit = null
        createDepthSplit(offer, listOf(middleId))
    }

    private fun createDepthSplit(offer: DepthSplitOffer, middleIds: List<String>) {
        if (_state.value.previewModel !== offer.preview) {
            setErrorMessage(tr("editor.depthSplit.changed")); return
        }
        val port: io.github.psd2live.application.WorkspaceSourcePort = workspaceBackend ?: return
        // Named from the split itself (StableIds), as the command would name it.
        val frontLayerId = io.github.psd2live.core.StableIds.fresh(io.github.psd2live.core.StableIds.stem("depth:", offer.sourceId, middleIds)) { id ->
            offer.preview.analysis.layers.any { it.source.id.raw == id } }
        val request = kotlinx.serialization.json.buildJsonObject {
            put("source_id", offer.sourceId)
            put("front_layer_id", frontLayerId)
            put("middle_ids", kotlinx.serialization.json.JsonArray(middleIds.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            val name = offer.preview.rig.puppet.drawables.single { it.id.raw == offer.sourceId }.name
            put("names", kotlinx.serialization.json.JsonArray(listOf(tr("editor.depthSplit.backName", name),
                tr("editor.depthSplit.frontName", name)).map { kotlinx.serialization.json.JsonPrimitive(it) }))
        }
        updateState { it.copy(canvasEditBusy = true, statusText = tr("editor.depthSplit.working")) }
        scope.launch {
            try {
                val result = withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
                    offer.expected.projectId, offer.expected.state, MutationAuthor.USER)) {
                    port.splitDepth(requireNotNull(offer.expected.state), request)
                }
                // Both slices replace the source layer; the front is the one to paint.
                revealCanvasLayers(result.state, offer.workspaceId, offer.canvasId, result.affectedLayerIds)
                updateCanvasPresentation(offer.workspaceId, offer.canvasId, CanvasMode.EDIT) {
                    it.copy(selectedLayerId = frontLayerId, selectedLayerIds = setOf(frontLayerId), selectedDeformerId = null)
                }
                if (_state.value.activeWorkspace.id == offer.workspaceId && _state.value.activeCanvas.id == offer.canvasId) {
                    setCanvasMode(offer.canvasId, CanvasMode.EDIT)
                    val editor = canvasEditorFor(offer.canvasId)
                    editor.activateTool(io.github.psd2live.ui.CanvasTool.PAINT_ERASER)
                    editor.startPaintSession(frontLayerId, forceReload = true)
                    requestCanvasFocus(offer.canvasId)
                }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                setErrorMessage(failure.message ?: tr("editor.depthSplit.failed"))
            } finally {
                updateState { it.copy(canvasEditBusy = false) }
            }
        }
    }

    /** Run pending checks before applying the start presets to a newly imported PSD. */
    private fun resumeMeshSplits() {
        checkNextMeshSplit()
        val choices = importPresetContinuation.take(_state.value.projectOpenGeneration,
            meshSplitsBlocked || meshSplitQueue.isNotEmpty()) ?: return
        val expected = currentWorkspaceState() ?: return
        presetsApplying = true
        saveDocumentEdits(expected, tr("modifier.switch"), listOf(io.github.psd2live.application.WorkspaceDocumentOperation(
            "modifier_initialize", kotlinx.serialization.json.buildJsonObject {
                put("modifiers", choices.initialMode().name.lowercase())
                if (choices.initialMode() == io.github.psd2live.application.WorkspaceInitialModifiers.CUSTOM)
                    put("preset", kotlinx.serialization.json.Json.encodeToJsonElement(
                        io.github.psd2live.application.WorkspaceInitialPreset.serializer(), choices.initialPreset()))
            }))) { failure ->
            presetsApplying = false
            if (failure != null) setErrorMessage(failure)
            resumeMeshSplits()
        }
    }

    private fun checkNextMeshSplit() {
        if (meshSplitsBlocked) return
        while (meshSplitQueue.isNotEmpty()) {
            val request = meshSplitQueue.removeFirst()
            val fromImport = request.trigger == MeshSplitTrigger.IMPORT
            if (fromImport && !_state.value.autoDetectMeshSplitsOnImport) continue
            val preview = _state.value.previewModel ?: continue
            val manual = request.trigger == MeshSplitTrigger.MODEL_MENU || request.trigger == MeshSplitTrigger.LAYER_MENU
            if (preview.config.rigEdits.importedCmo3 != null) {
                if (manual) setErrorMessage(tr("editor.meshSplit.authored"))
                continue
            }
            val layerIds = request.layerIds ?: preview.analysis.source.layers.map { it.id.raw }
            val previousStatus = _state.value.statusText
            val scanningStatus = tr("start.splits.scanning")
            if (manual || fromImport) setStatusText(scanningStatus)
            activeMeshSplitRequest = request
            meshSplitCheck.start(
                action = { detectMeshSplits(preview, layerIds, fromImport) },
                completed = { offers ->
                    if (_state.value.previewModel !== preview) {
                        meshSplitQueue.addFirst(request)
                    } else when {
                        offers.size == 1 -> pendingMeshSplit = offers.single()
                        offers.size > 1 -> pendingMeshSplitBatch = MeshSplitBatchOffer(preview, offers)
                        request.trigger == MeshSplitTrigger.MODEL_MENU -> setStatusText(tr("start.splits.none"))
                        request.trigger == MeshSplitTrigger.LAYER_MENU -> setStatusText(tr("editor.meshSplit.none"))
                        else -> Unit
                    }
                },
                failed = { reportMeshSplitCheckFailure(it) },
                finished = {
                    if (_state.value.statusText == scanningStatus) setStatusText(previousStatus)
                    if (pendingMeshSplit == null && pendingMeshSplitBatch == null) activeMeshSplitRequest = null
                    resumeMeshSplits()
                },
            )
            return
        }
    }

    internal fun confirmMeshSplit(names: List<String>, sides: List<Side>) {
        val offer = pendingMeshSplit ?: return
        confirmMeshSplits(offer.preview, listOf(LayerSplitDecision(offer, names, sides)))
    }

    private fun confirmMeshSplits(preview: RigPreviewModel, decisions: List<LayerSplitDecision>) {
        val valid = validSplitDecisions(decisions)
        if (valid.isEmpty()) return
        val request = activeMeshSplitRequest
        val generation = _state.value.projectOpenGeneration
        meshSplitApplying = true
        pendingMeshSplit = null
        pendingMeshSplitBatch = null
        scope.launch {
            try {
                if (_state.value.projectOpenGeneration != generation) return@launch
                if (_state.value.previewModel !== preview) {
                    if (request != null) meshSplitQueue.addFirst(request)
                } else {
                    applyMeshSplits(valid)
                }
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                setErrorMessage(workspaceFailureMessage(failure))
            } finally {
                meshSplitApplying = false
                activeMeshSplitRequest = null
                resumeMeshSplits()
            }
        }
    }

    /** The decisions that name every piece, each name once. */
    private fun validSplitDecisions(decisions: List<LayerSplitDecision>) = decisions.filter { d ->
        d.names.size == d.offer.plan.components.size &&
        d.sides.size == d.names.size &&
        d.names.all { it.isNotBlank() } &&
        d.names.map(String::trim).distinct().size == d.names.size
    }

    /** Splits each chosen layer into its pieces as one history step. */
    private suspend fun applyMeshSplits(validDecisions: List<LayerSplitDecision>) {
        val workspace = requireNotNull(workspaceBackend) { "Workspace is not ready" }
        val expected = requireNotNull(validDecisions.first().offer.expected) { "Partition offer has no captured workspace state" }
        require(validDecisions.all { it.offer.expected?.state == expected.state }) { "Partition offers belong to different states" }
        val port: io.github.psd2live.application.WorkspaceSourcePort = workspace
        val requests = validDecisions.map { decision -> kotlinx.serialization.json.buildJsonObject {
            put("layer_id", decision.offer.layerId)
            put("names", kotlinx.serialization.json.JsonArray(decision.names.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            put("sides", kotlinx.serialization.json.JsonArray(decision.sides.map { kotlinx.serialization.json.JsonPrimitive(it.name.lowercase()) }))
        } }
        withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) {
            port.splitMeshComponents(requireNotNull(expected.state), requests)
        }
    }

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
    private fun persistAuthoredPose() {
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

    private fun saveWorkspaceEdit(onComplete: (String?) -> Unit, mutation: suspend () -> Unit) {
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

    /** What each open field session will record once it ends; the last value written wins. */
    private val pendingRigEdits = mutableMapOf<String, kotlinx.serialization.json.JsonObject>()

    /**
     * Live-previews one object property on the puppet and holds the edit for the end of its field session.
     *
     * This is what the inspector's fields call on every change. The preview is patched immediately — the
     * canvas is what the user is watching, and a colour or opacity that only landed on blur would feel
     * broken — while the document edit waits in [pendingRigEdits] until [endEditorField], so a drag or a
     * typed number becomes one history node instead of one per sample or keystroke.
     *
     * The opening of the session is implicit: the first change on a token starts it, so a call site needs
     * only the pairing `onEditEnd`.
     *
     * @param token identifies the field; the matching `endEditorField` must use the same string.
     * @param fields the `static` action's own fields, e.g. `"opacity" to JsonPrimitive(0.5f)`.
     */
    fun applyRigStaticLive(
        token: String,
        kind: String,
        id: String,
        vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>,
    ) {
        val edit = structureEdit("static", kind, id, kotlinx.serialization.json.JsonObject(linkedMapOf(*fields)))
        beginEditorSession(token)
        pendingRigEdits[token] = edit
        patchPreview(edit)
    }

    /**
     * Records one object property change with no session around it.
     *
     * For the controls where a single interaction *is* the whole edit — a checkbox, a dropdown row — so
     * there is nothing to coalesce and waiting for a blur would just delay the node. Continuous controls
     * use [applyRigStaticLive] instead.
     */
    fun applyRigStaticNow(kind: String, id: String, vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>) {
        recordStructure(structureEdit("static", kind, id, kotlinx.serialization.json.JsonObject(linkedMapOf(*fields))))
    }

    /**
     * The same, for the `rename`, `visibility`, `move` and `bind` actions, which carry fields of their own.
     */
    fun applyRigStructureLive(token: String, action: String, kind: String, id: String, fields: kotlinx.serialization.json.JsonObject) {
        val edit = structureEdit(action, kind, id, fields)
        beginEditorSession(token)
        pendingRigEdits[token] = edit
        patchPreview(edit)
    }

    /** Applies the pending edit to the puppet in place, which is what makes the field feel immediate. */
    private fun patchPreview(edit: kotlinx.serialization.json.JsonObject) {
        val current = _state.value.previewModel ?: return
        val patched = runCatching { RigStructureEdits.apply(current.rig.puppet, listOf(edit)) }.getOrNull()
            ?.let { io.github.psd2live.core.SeeThroughLayers.refresh(it, current) } ?: return
        updateState {
            it.copy(
                previewModel = it.previewModel?.copy(rig = it.previewModel.rig.copy(puppet = patched)) ?: current,
                previewModelDirty = true,
                projectDirty = true,
            )
        }
    }

    private fun structureEdit(action: String, kind: String, id: String, fields: kotlinx.serialization.json.JsonObject) =
        kotlinx.serialization.json.JsonObject(
            linkedMapOf(
                "action" to kotlinx.serialization.json.JsonPrimitive(action),
                "kind" to kotlinx.serialization.json.JsonPrimitive(kind),
                "id" to kotlinx.serialization.json.JsonPrimitive(id),
            ) + fields,
        )

    /**
     * Records one object property change in the document, as the single history node for the field session
     * that produced it.
     *
     * Call this when the session **ends**, not while it is open: the inspector already patches the puppet
     * for immediate feedback, and the funnel would read a mid-typing commit as a no-op against that
     * patched preview — see [PSD2LiveState.previewModelDirty]. Ending the session is what makes the
     * command describe a change the document has not seen.
     *
     * @param action a `structure` action: `rename`, `visibility`, `move`, `bind`, `static`, or `delete`.
     * @param fields the action's own fields, e.g. `{"opacity": 0.5}` for `static`.
     */
    fun applyRigStructure(
        action: String,
        kind: String,
        id: String,
        fields: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
    ) {
        recordStructure(structureEdit(action, kind, id, fields))
    }

    /**
     * Deletes deformers innermost-first (unwrap: children bake into the parent and re-home).
     * Clears hierarchy overrides and selection for the removed ids.
     */
    fun deleteDeformers(idsInnermostFirst: List<String>) {
        if (idsInnermostFirst.isEmpty()) return
        val puppet = _state.value.previewModel?.rig?.puppet ?: return
        val byId = puppet.deformers.associateBy { it.id.raw }
        val edits = idsInnermostFirst.mapNotNull { id ->
            val d = byId[id] ?: return@mapNotNull null
            val kind = when (d) {
                is Deformer.Warp -> "warp"
                is Deformer.Rotation -> "rotation"
            }
            structureEdit("delete", kind, id, kotlinx.serialization.json.JsonObject(emptyMap()))
        }
        if (edits.isEmpty()) return
        val removed = idsInnermostFirst.toSet()
        // The journal's delete is the whole edit: old v1 parent overrides stay in the document, as the build reads
        // them before the journal replays. Only the selection is the editor's own.
        updateState { current ->
            current.copy(selectedDeformerId = if (current.selectedDeformerId in removed) null else current.selectedDeformerId)
        }
        val expected = currentWorkspaceState() ?: return
        val command = kotlinx.serialization.json.JsonObject(
            linkedMapOf(
                "op" to kotlinx.serialization.json.JsonPrimitive("structure"),
                "edits" to kotlinx.serialization.json.JsonArray(edits),
            ),
        )
        saveAuthoringEdits(expected, kotlinx.serialization.json.JsonArray(listOf(command))) {}
    }

    private fun recordStructure(edit: kotlinx.serialization.json.JsonObject) {
        recordStructures(listOf(edit))
    }

    private fun recordStructures(edits: List<kotlinx.serialization.json.JsonObject>) {
        if (edits.isEmpty()) return
        val expected = currentWorkspaceState() ?: return
        val command = kotlinx.serialization.json.JsonObject(
            linkedMapOf(
                "op" to kotlinx.serialization.json.JsonPrimitive("structure"),
                "edits" to kotlinx.serialization.json.JsonArray(edits),
            ),
        )
        saveAuthoringEdits(expected, kotlinx.serialization.json.JsonArray(listOf(command))) {}
    }

    /**
     * Applies [maskDrawableId] to one or more [targetDrawableIds] as a single history node.
     * When [replace] is false, [maskDrawableId] is appended to existing authored masks; when true, it replaces them.
     * When [invert] is non-null, `invert_mask` is updated in the same edit.
     */
    fun applyClipMask(
        targetDrawableIds: List<String>,
        maskDrawableId: String,
        replace: Boolean = false,
        invert: Boolean? = null,
    ) {
        val preview = _state.value.previewModel ?: return
        val drawables = preview.rig.puppet.drawables
        val byId = drawables.associateBy { it.id.raw }
        val mask = byId[maskDrawableId] ?: return
        val authoredById = drawables.associate { it.id.raw to preview.rig.authoredMasksOf(it) }

        fun wouldCycle(targetId: String, candidateMaskId: String): Boolean {
            if (targetId == candidateMaskId) return true
            val visited = HashSet<String>()
            val queue = ArrayDeque<String>()
            queue.add(candidateMaskId)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (!visited.add(cur)) continue
                for (m in authoredById[cur]?.maskedBy.orEmpty()) {
                    if (m.raw == targetId) return true
                    if (m.raw !in visited) queue.add(m.raw)
                }
            }
            return false
        }

        val edits = mutableListOf<kotlinx.serialization.json.JsonObject>()
        for (targetId in targetDrawableIds.distinct()) {
            val authored = authoredById[targetId] ?: continue
            if (wouldCycle(targetId, mask.id.raw)) continue
            val oldIds = authored.maskedBy.map { it.raw }
            val nextIds = if (replace) listOf(mask.id.raw) else (oldIds + mask.id.raw).distinct()
            val nextInvert = invert ?: authored.invertMask
            if (nextIds == oldIds && nextInvert == authored.invertMask) continue
            val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
                "masked_by" to kotlinx.serialization.json.JsonArray(nextIds.map { kotlinx.serialization.json.JsonPrimitive(it) }),
            )
            if (nextInvert != authored.invertMask) {
                fields["invert_mask"] = kotlinx.serialization.json.JsonPrimitive(nextInvert)
            }
            edits += structureEdit("static", "mesh", targetId, kotlinx.serialization.json.JsonObject(fields))
        }
        recordStructures(edits)
    }

    /** Removes a single [maskDrawableId] from [targetDrawableId]; resets `invert_mask` if no masks remain. */
    fun removeClipMask(targetDrawableId: String, maskDrawableId: String) {
        val preview = _state.value.previewModel ?: return
        val target = preview.rig.puppet.drawables.firstOrNull { it.id.raw == targetDrawableId } ?: return
        val authored = preview.rig.authoredMasksOf(target)
        val oldIds = authored.maskedBy.map { it.raw }
        val nextIds = oldIds.filterNot { it == maskDrawableId }
        if (nextIds == oldIds) return
        val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "masked_by" to kotlinx.serialization.json.JsonArray(nextIds.map { kotlinx.serialization.json.JsonPrimitive(it) }),
        )
        if (nextIds.isEmpty() && authored.invertMask) {
            fields["invert_mask"] = kotlinx.serialization.json.JsonPrimitive(false)
        }
        recordStructures(listOf(structureEdit("static", "mesh", targetDrawableId, kotlinx.serialization.json.JsonObject(fields))))
    }

    /** Clears all authored clipping masks (and resets `invert_mask`) for [targetDrawableIds] in one history node. */
    fun clearClipMasks(targetDrawableIds: List<String>) {
        val preview = _state.value.previewModel ?: return
        val byId = preview.rig.puppet.drawables.associateBy { it.id.raw }
        val edits = mutableListOf<kotlinx.serialization.json.JsonObject>()
        for (targetId in targetDrawableIds.distinct()) {
            val target = byId[targetId] ?: continue
            val authored = preview.rig.authoredMasksOf(target)
            if (authored.maskedBy.isEmpty() && !authored.invertMask) continue
            val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
                "masked_by" to kotlinx.serialization.json.JsonArray(emptyList()),
                "invert_mask" to kotlinx.serialization.json.JsonPrimitive(false),
            )
            edits += structureEdit("static", "mesh", targetId, kotlinx.serialization.json.JsonObject(fields))
        }
        recordStructures(edits)
    }

    /** Toggles `invert_mask` for all masked drawables in [targetDrawableIds] in one history node. */
    fun setInvertMask(targetDrawableIds: List<String>, invert: Boolean) {
        val preview = _state.value.previewModel ?: return
        val byId = preview.rig.puppet.drawables.associateBy { it.id.raw }
        val edits = mutableListOf<kotlinx.serialization.json.JsonObject>()
        for (targetId in targetDrawableIds.distinct()) {
            val target = byId[targetId] ?: continue
            val authored = preview.rig.authoredMasksOf(target)
            if (authored.maskedBy.isEmpty() || authored.invertMask == invert) continue
            val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
                "invert_mask" to kotlinx.serialization.json.JsonPrimitive(invert),
            )
            edits += structureEdit("static", "mesh", targetId, kotlinx.serialization.json.JsonObject(fields))
        }
        recordStructures(edits)
    }

    /** Selects one or more drawables by their drawable IDs, mapping each to its hierarchy layer ID. */
    fun selectDrawables(drawableIds: List<String>) {
        val preview = _state.value.previewModel ?: return
        val layerIds = drawableIds.mapNotNull { id ->
            val isCopy = id in preview.rig.seeThroughCopies || id in preview.rig.copiedDrawableIds
            if (isCopy) id
            else preview.rig.ownLayerIdByDrawableId[id]
                ?: id.takeIf { preview.rig.puppet.drawables.any { d -> d.id.raw == id } }
        }.distinct()
        if (layerIds.isEmpty()) return
        selectionAnchorId = layerIds.first()
        updateState { current ->
            current.copy(
                selectedLayerId = layerIds.first(),
                selectedLayerIds = layerIds.toCollection(LinkedHashSet()),
                selectedDeformerId = null,
            )
        }
    }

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
                put("edits", kotlinx.serialization.json.JsonArray(listOf(structureEdit("move", "parameter", id,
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
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
	internal val pipeline = PSD2LivePipeline()
	private val preferences by lazy { AppPreferences.userNodeForPackage(PSD2LiveViewModel::class.java) }
	private var workspaceBackend: WorkspaceBackend? = null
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
                        if (openingProjectJob === coroutineContext[Job]) openingProjectJob = null
                        updateState {
                            it.copy(
                                legacyMigrationPrompt = LegacyMigrationPromptState(
                                    file = path.toAbsolutePath().normalize(),
                                    detectedVersion = legacyVersion,
                                ),
                            )
                        }
                        return@launch
                    }
                    val generation = _state.value.projectOpenGeneration
                    openProjectNow(path, discardUnsaved = true)
                    val openedGeneration = _state.value.projectOpenGeneration
                    if (openedGeneration != generation) {
                        leaveStartPage()
                        val openedDoc = synchronized(stateLock) {
                            shownDocument?.takeIf { it.first == openedGeneration }?.second
                        }
                        if (openedDoc != null && legacyMigrationBridge.requiresDocumentSolidification(openedDoc)) {
                            val normalized = path.toAbsolutePath().normalize()
                            val model = _state.value.previewModel
                            if (openingProjectJob === coroutineContext[Job]) openingProjectJob = null
                            updateState {
                                it.copy(
                                    legacyMigrationPrompt = LegacyMigrationPromptState(
                                        file = normalized,
                                        detectedVersion = io.github.psd2live.project.ProjectFormatV3.VERSION,
                                        requiresSolidification = true,
                                        recomputePreviewLoading = model != null,
                                    ),
                                )
                            }
                            if (model != null) {
                                recomputePreviewJob?.cancel()
                                recomputePreviewJob = scope.launch {
                                    val preview = withContext(Dispatchers.Default) {
                                        runCatching { legacyMigrationBridge.previewRecompute(openedDoc, model) }.getOrNull()
                                    }
                                    updateState { current ->
                                        val active = current.legacyMigrationPrompt ?: return@updateState current
                                        if (current.projectOpenGeneration != openedGeneration || active.file != normalized) {
                                            current
                                        } else {
                                            current.copy(
                                                legacyMigrationPrompt = active.copy(
                                                    recomputePreview = preview,
                                                    recomputePreviewLoading = false,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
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
                    val normalizedTarget = migrated.targetFile.toAbsolutePath().normalize()
                    val alreadyOpen = prompt.requiresSolidification && !prompt.isLegacyContainer &&
                        _state.value.projectFile?.let { Path.of(it).toAbsolutePath().normalize() } == normalizedTarget
                    if (!alreadyOpen) {
                        updateState { it.copy(legacyMigrationPrompt = null, errorMessage = null) }
                        openProjectNow(migrated.targetFile, discardUnsaved = true)
                    }
                    if (alreadyOpen || _state.value.projectOpenGeneration != generation) {
                        val postOp = io.github.psd2live.migration.ProjectMigrationGateway.documentOperationFor(path)
                        val port = workspaceBackend
                        val snap = port?.snapshot()
                        if (postOp != null && port != null && snap != null) {
                            updateState { it.copy(canvasEditBusy = true, errorMessage = null) }
                            val edited = try {
                                withContext(
                                    Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
                                        snap.projectId,
                                        snap.state,
                                        MutationAuthor.USER,
                                    ),
                                ) {
                                    port.applyDocumentEdits(snap.state, "Migrate project (${path.wire})", listOf(postOp), MutationAuthor.USER)
                                }
                            } finally {
                                updateState { it.copy(canvasEditBusy = false) }
                            }
                            withContext(
                                Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
                                    edited.projectId,
                                    edited.state,
                                    MutationAuthor.USER,
                                ),
                            ) {
                                port.saveProject()
                            }
                        }
                        updateState { it.copy(legacyMigrationPrompt = null) }
                        migrationCommitted = true
                    }
                }
                if (migrationCommitted) {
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
        liveHoverChannel.clear()
        motionEditor.scrubbing = false
        timelineGestures.clear()
        pendingMotionKeyField = null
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
            rigEdits = document.rigEdits, generationSource = document.generationSource,
            meshSource = document.meshSource,
            textureOverrides = document.textureOverrides, layout = document.layout,
            layerOverrides = document.layerOverrides, documentLayerVisibility = document.layerVisibility,
            deletedLayerIds = document.deletedLayerIds, parentOverrides = document.parentOverrides, meshOverrides = document.meshOverrides,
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
            showProjectLocationDialog = false, statusText = status, errorMessage = null,
        )
        if (replacing) {
            previewRebuildJob?.cancel()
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
    private val editorSessions = EditorFieldSessions { commitEditorChange() }
    private var editorDraftCount = 0
    /** Settings switches made while a field session is open; the draft replays them through the settings intent. */
    private val editorSettingsIntents = mutableListOf<kotlinx.serialization.json.JsonObject>()
    private var editorDraftHasDocumentEdits = false
    /** Settings the open session's draft gave up to another author's commit; they keep that value when it commits. */
    private val editorYieldedSettings = mutableSetOf<String>()
    /** Settings that commits changed while the open session held settings switches to replay. */
    private val editorTouchedSettings = mutableSetOf<String>()
    /** The last commit shown, by project load: the runtime document the editor's untouched fields mirror. */
    private var shownDocument: Pair<Long, io.github.psd2live.project.WorkspaceDocument>? = null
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
    fun endEditorField(token: String) {
        pendingRigEdits.remove(token)?.let(::recordStructure)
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
        editorDraftHasDocumentEdits = true
        if (editorSessions.anyOpen) return
        commitEditorChange(summary)
    }

    private fun commitEditorChange(summary: String? = null): kotlinx.coroutines.Deferred<WorkspaceMutationResult>? {
        val backend = workspaceBackend
        // The session's switches, what they yielded, what commits touched meanwhile, the draft and the commit it
        // mirrors are read in one section: a commit shown in between would otherwise go unrecorded.
        val taken = synchronized(stateLock) {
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
            TakenDraft(captured, io.github.psd2live.application.WorkspaceEditorDraft(document, origin, yielded), expected,
                intents, effects, !session.documentEdits && intents.isNotEmpty())
        }
        val workspace: io.github.psd2live.application.WorkspaceEditorDraftPort = backend!!
        val (current, draft, expected) = taken
        val intents = taken.intents
        val effects = taken.effects
        val settingsOnly = taken.settingsOnly
        val result = if (settingsOnly) workspace.submitEditorSettingsDraft(expected.projectId!!, expected.state, draft, intents,
            summary ?: "Updated model presets", MutationAuthor.USER)
        else workspace.submitEditorDraft(expected.projectId!!, expected.state, draft, intents,
            summary ?: "Workspace changed in the editor", MutationAuthor.USER)
        synchronized(stateLock) {
            editorDraftCount++
            updateState { it.copy(editorDraftBusy = true) }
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

    private fun editSavedProjectData(edit: io.github.psd2live.application.WorkspaceAuxiliaryEdit) {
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
    private fun takePendingCameras(state: PSD2LiveState, workspaceId: String): Map<String, TabCamera> {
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

    private fun PSD2LiveState.withPendingCameras(workspaceId: String, cameras: Map<String, TabCamera>): PSD2LiveState =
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

	private val _state = MutableStateFlow(PSD2LiveState(statusText = tr("status.ready")))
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
	private var processActiveMotion: String? by mutableStateOf(null)
	@Volatile private var processFrameValues: Map<ParameterId, Float> = emptyMap()
	@Volatile private var processPlaybackActive = false
	@Volatile private var processPointerActive = false
	/** Shared by the animation panel and the animation editor. Initialized before [startMotionLoop]. */
	internal val motionEditor = MotionEditorState()
	private var activeWorkJob: Job? = null

	private val canvasPointers = mutableMapOf<String, Pair<Float, Float>>()
	private var pointerOwner: String? = null
	private var pointerActive = false
	private var pointerX = 0f
	private var pointerY = 0f
	private var lastTick = System.nanoTime()
	private var lastSdkParameterPublishNanos = 0L
	private var lastSdkParameterCanvasId: String? = null
	private fun refreshSdkSession(preview: RigPreviewModel) = synchronized(stateLock) {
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

	private fun ensureSdkSessionLoaded() = synchronized(stateLock) {
		val current = _state.value
		val preview = current.previewModel ?: return@synchronized
		val display = _layoutAnimationPreview.value?.forState(current) ?: preview
		if (sdkDisplayModel !== display) invalidateSdkModel(preview, display)
		if (renderCoordinator.claimModelLoad(current.previewLive)) sdkSession.load(display, renderCoordinator.presentation)
	}

	internal fun acceptSdkFrame(frame: PreviewFrame, nowNanos: Long = System.nanoTime()) {
		val current = state.value
		val canvas = current.activeWorkspace.canvases.firstOrNull {
			it.mode == CanvasMode.PREVIEW &&
			"${current.projectOpenGeneration}/${current.activeWorkspace.id}/${it.id}/PREVIEW" == frame.viewId
		}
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
		}
	}

	/** The frame's pose for the panels: all of it while animating, the pointer's look while paused. */
	private fun publishLivePose(current: PSD2LiveState, frame: PreviewFrame) {
		val panel = current.previewPanelState()
		val tracked = canvasPointers[frame.viewId] != null && panel.mouseTrackingEnabled && !current.meshOnly && current.activeWorkspace.pose?.authoringPose != true
		val swinging = pausedPhysics
		setLivePose(when {
			frame.animationEnabled -> panel.parameterValues + frame.parameters
			tracked || swinging.isNotEmpty() -> frame.parameters.filterKeys {
				it !in panel.lockedParameters && ((tracked && it in POINTER_POSE_PARAMETERS) || it in swinging)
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
		updateState { it.copy(atlasSize = validSize) }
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
                put("meshFillParameters", io.github.psd2live.document.WorkspaceSettingsCodec.encodeFillParameters(settings.fillParameters))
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
        put("rigTuning", io.github.psd2live.document.WorkspaceSettingsCodec.encodeRigTuning(_state.value.rigTuning.with(id, value)))
    })

    /** Puts the rig values [ids] back to their defaults. */
    fun resetRigTuning(ids: List<String>) = editPresetSettings(buildJsonObject {
        val defaults = io.github.psd2live.document.RigTuning()
        val reset = ids.fold(_state.value.rigTuning) { t, id -> t.with(id, defaults.toMap().getValue(id)) }
        put("rigTuning", io.github.psd2live.document.WorkspaceSettingsCodec.encodeRigTuning(reset))
    })

    private fun editRig(change: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = editPresetSettings(buildJsonObject {
        putJsonObject(io.github.psd2live.document.WorkspaceSettingsCodec.RIG, change)
    })

    /** Switches the rig module [id] on or off; the modules that build on it go with it ([io.github.psd2live.document.RigModules.dependents]). */
    fun setRigModule(id: String, on: Boolean) = editRig {
        putJsonObject("modules") {
            putJsonObject(id) { put("on", on) }
            if (!on) io.github.psd2live.document.RigModules.dependents(id).forEach { putJsonObject(it.id) { put("on", false) } }
        }
    }

    fun setRigModuleValue(id: String, knob: String, value: Float) = editRig {
        val range = requireNotNull(io.github.psd2live.document.RigModules.module(id)?.knob(knob)).range
        putJsonObject("modules") { putJsonObject(id) { putJsonObject("values") { put(knob, value.coerceIn(range)) } } }
    }

    /**
     * Starts the head turn from the style [index] (0 the default, then [io.github.psd2live.core.fit.TurnStyle.PRESETS]):
     * every other value of `face.depth-turn` goes back to its default, so the style shows as it is.
     */
    fun applyTurnStyle(index: Int) = editRig {
        val module = io.github.psd2live.document.RigModules.FACE_DEPTH_TURN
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
            for (module in io.github.psd2live.document.RigModules.modules) putJsonObject(module.id) { put("on", module.id in on) }
        }
    }

    /**
     * Moves [feature]'s [handle] to ([move] canvas pixels from where the fit put it), or returns it there when null: one
     * change of the rig recipe, one history step ([io.github.psd2live.document.FeatureHandles]).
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
        putJsonObject("bases") { io.github.psd2live.document.RigModules.areas.forEach { put(it.id, kotlinx.serialization.json.JsonNull) } }
        putJsonObject("modules") { io.github.psd2live.document.RigModules.modules.forEach { put(it.id, kotlinx.serialization.json.JsonNull) } }
    }

    fun setRigModulesExpanded(expanded: Boolean) = updateState { it.copy(rigModulesExpanded = expanded) }

    /** Opens or folds one area's card in the rig modules folder. */
    fun toggleRigArea(area: String) = updateState {
        it.copy(rigAreasExpanded = if (area in it.rigAreasExpanded) it.rigAreasExpanded - area else it.rigAreasExpanded + area)
    }

	fun setTexturePadding(padding: Int) {
		updateState { it.copy(texturePadding = padding.coerceIn(0, 32)) }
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
        val current = _state.value
        val settings = io.github.psd2live.application.WorkspaceSettingsIntent.patchSettings(
            WorkspaceStateCodec.settings(current), changes, current.rigEdits.importedCmo3 != null)
        if (settings == WorkspaceStateCodec.settings(current)) return
        synchronized(stateLock) {
            editorSettingsIntents.add(changes)
            editorSettingsEffects.add(changes to after)
        }
        updateState { WorkspaceStateCodec.decode(settings, it) }
        if (editorSessions.anyOpen) {
            schedulePreviewRebuild()
        } else commitEditorChange("Updated model presets")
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
		val key = listOf(model.analysis, model.rig.puppet, state.rigEdits.interiorEffects, state.rigEdits.physicsEdits, state.rigEdits.disabledPhysicsIds, state.rigEdits.physicsOrder,
			state.rigEdits.skeleton, state.rigEdits.swingEdits, state.physicsFrontHair, state.physicsBackHair, state.physicsEyeJelly,
			state.hairSimulationFront, state.hairSimulationBack, state.rigEdits.importedCmo3, model.config.recipe)
		physicsCatalogCache?.let { (k, groups) -> if (k == key) return groups }
		val groups = PhysicsCatalog.groups(if (state.rigEdits.importedCmo3 != null) PhysicsGenerator.Presets(false, false, false)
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
		val renames = state.rigEdits.idRenames.parameters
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
	private fun previewMotionClip(id: String, transform: (MotionClip) -> MotionClip) {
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
		editTimeline("properties", kotlinx.serialization.json.buildJsonObject {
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
		private set

	internal fun closeAnimationAuthoringModal() {
		val wasRecorder = animationAuthoringModal == AnimationAuthoringModal.ControllerRecorder
		animationAuthoringModal = null
		if (wasRecorder) requestCanvasFocus(_state.value.activeCanvas.id)
	}

	internal fun openControllerRecorderDialog() {
		if (_state.value.previewModel == null) return
		animationAuthoringModal = AnimationAuthoringModal.ControllerRecorder
	}

	internal fun canBakePhysics(clip: MotionClip): Boolean =
		!clip.id.startsWith("preset:") && motionClips.any { it.id == clip.id }

	internal fun openBakePhysicsDialog(clip: MotionClip) {
		if (_state.value.previewModel == null) return
		if (!canBakePhysics(clip)) {
			setErrorMessage(tr("animation.bakePhysics.authoredOnly"))
			return
		}
		animationAuthoringModal = AnimationAuthoringModal.BakePhysics(clip)
	}

	internal fun openBakeLipSyncDialog() {
		if (_state.value.previewModel == null) return
		animationAuthoringModal = AnimationAuthoringModal.BakeLipSync
	}

	internal fun nextGeneratedMotionId(): String =
		MotionClips.newId(motionClips, _state.value.timelineAids.clips.keys)

	internal fun uniqueGeneratedMotionName(preferred: String): String =
		MotionClips.uniqueName(motionClips, preferred)

	internal fun previewControllerPose(controller: io.github.psd2live.core.ParameterController, x: Float, y: Float) {
		val parameters = _state.value.previewModel?.rig?.puppet?.parameters ?: return
		val values = runCatching { controller.pose(x, y, parameters) }.getOrNull() ?: return
		setParameterValues(values, autoKey = null)
	}

	internal fun commitGeneratedMotionClip(clip: MotionClip, onComplete: (String?) -> Unit = {}) {
		val state = currentWorkspaceState() ?: run {
			onComplete(tr("error.workspaceCommandBusy"))
			return
		}
		saveDocumentEdits(
			state,
			"Create animation: ${clip.name}",
			listOf(io.github.psd2live.application.WorkspaceDocumentOperation(
				"motion_put",
				kotlinx.serialization.json.buildJsonObject { put("clip", MotionClips.toJson(clip)) },
			)),
		) { failure ->
			if (failure == null) {
				openMotionInEditor(clip.id)
			} else {
				updateState { it.copy(statusText = failure) }
			}
			onComplete(failure)
		}
	}

	internal fun saveClipAsTemplate(clip: MotionClip) {
		val parameters = _state.value.previewModel?.rig?.puppet?.parameters ?: return
		val template = try {
			io.github.psd2live.core.MotionTemplate.capture(clip, parameters)
		} catch (failure: Exception) {
			setErrorMessage(failure.message ?: tr("animation.template.saveFailed"))
			return
		}
		val path = io.github.psd2live.ui.utils.NativeFilePicker.chooseSaveJsonFile(
			title = tr("animation.template.saveTitle"),
			defaultName = "${clip.name}.json",
		) ?: return
		scope.launch {
			try {
				val jsonText = prettyJson.encodeToString(template.toJson()) + "\n"
				withContext(Dispatchers.IO) { java.nio.file.Files.writeString(java.nio.file.Path.of(path), jsonText) }
				updateState { it.copy(statusText = tr("animation.template.saved", clip.name)) }
			} catch (failure: Exception) {
				if (failure is kotlinx.coroutines.CancellationException) throw failure
				setErrorMessage(failure.message ?: tr("animation.template.saveFailed"))
			}
		}
	}

	internal fun openApplyTemplateDialog() {
		if (_state.value.previewModel == null) return
		val path = io.github.psd2live.ui.utils.NativeFilePicker.chooseJsonFile(title = tr("animation.template.chooseFile")) ?: return
		scope.launch {
			try {
				val file = java.nio.file.Path.of(path)
				val template = withContext(Dispatchers.IO) {
					val raw = kotlinx.serialization.json.Json.parseToJsonElement(java.nio.file.Files.readString(file))
					io.github.psd2live.core.MotionTemplate.fromJson(raw as? kotlinx.serialization.json.JsonObject
						?: error("Template file must contain a JSON object"))
				}
				animationAuthoringModal = AnimationAuthoringModal.ApplyTemplate(template, file.fileName.toString())
			} catch (failure: Exception) {
				if (failure is kotlinx.coroutines.CancellationException) throw failure
				setErrorMessage(failure.message ?: tr("animation.template.loadFailed"))
			}
		}
	}

	internal fun applyMotionTemplate(
		template: io.github.psd2live.core.MotionTemplate,
		clipName: String,
		mappings: Map<String, String>,
		onResult: (String?) -> Unit,
	) {
		val parameters = _state.value.previewModel?.rig?.puppet?.parameters ?: run {
			onResult(tr("animation.editor.noModel"))
			return
		}
		val id = nextGeneratedMotionId()
		val name = uniqueGeneratedMotionName(clipName.trim().ifEmpty { template.name })
		val clip = try {
			template.instantiate(id, name, parameters, mappings)
		} catch (failure: Exception) {
			onResult(failure.message ?: tr("animation.template.loadFailed"))
			return
		}
		commitGeneratedMotionClip(clip, onResult)
	}

	private var motionBakeJob: Job? = null

	/** Cancels any active physics or lip-sync workspace bake job. */
	internal fun cancelMotionBake() {
		motionBakeJob?.cancel()
	}

	private fun releaseMotionBake(job: Job) {
		if (motionBakeJob !== job) return
		motionBakeJob = null
		updateState { it.copy(canvasEditBusy = false) }
	}

	/**
	 * Runs a workspace motion-bake operation ([operation]) via [WorkspaceOperations], mirroring CLI/MCP
	 * `job_wait`/`job_cancel` semantics, and opens the resulting clip in the timeline editor.
	 */
	private fun runWorkspaceBakeOperation(
		operation: String,
		fields: kotlinx.serialization.json.JsonObject,
		defaultError: String,
		onResult: (String?) -> Unit,
	) {
		val workspace = workspaceBackend ?: run {
			onResult(tr("animation.editor.noModel"))
			return
		}
		val requestedView = _state.value
		val projectId = requestedView.projectId ?: run {
			onResult(tr("animation.editor.noModel"))
			return
		}
		if (requestedView.workspaceEditBusy || requestedView.editorDraftBusy) {
			onResult(tr("error.workspaceCommandBusy"))
			return
		}
		updateState { it.copy(canvasEditBusy = true, errorMessage = null) }
		val launched = scope.launch(start = CoroutineStart.LAZY) {
			val job = coroutineContext[Job]!!
			try {
				val clipId = withContext(Dispatchers.Default) {
					val expected = workspace.snapshot()
					if (expected.projectId != projectId) throw io.github.psd2live.application.WorkspaceProjectConflict(projectId, expected.projectId)
					val settledState = workspace.settleEditorDrafts(projectId, expected.state)
					executeWorkspaceBakeOperation(workspace, projectId, settledState, operation, fields, defaultError)
				}
				releaseMotionBake(job)
				val completed = workspace.captureQueries()
				val completedSnapshot = completed.snapshot()
				if (completedSnapshot.projectId != projectId) return@launch
				val workspaceClips = completed.motionClips()
				if (workspaceClips.none { it.id == clipId }) return@launch
				var projected = false
				var shouldSeek = false
				updateState { current ->
					projected = workspaceBackend === workspace && current.projectId == projectId &&
						current.projectOpenGeneration == requestedView.projectOpenGeneration
					if (!projected) return@updateState current
					shouldSeek = selectMotionInEditor(clipId)
					val edits = if (MotionCatalog.entries(current.rigEdits).any { it.id == clipId }) current.rigEdits
						else MotionCatalog.replacing(current.rigEdits, workspaceClips)
					current.copy(rigEdits = edits, requestedDockModule = "animationEditor")
				}
				if (!projected) return@launch
				if (shouldSeek) {
					// Playback takes the host's history lock. Call it after releasing the UI state lock,
					// and use the captured result state so the seek cannot land in a replacement project.
					runCatching {
						workspace.controlPlayback(kotlinx.serialization.json.buildJsonObject {
							put("state", completedSnapshot.state); put("mode", "seek"); put("clip_id", clipId); put("time", 0f)
						})
					}
				}
				onResult(null)
			} catch (cancelled: kotlinx.coroutines.CancellationException) {
				throw cancelled
			} catch (failure: Exception) {
				releaseMotionBake(job)
				onResult(failure.message ?: defaultError)
			}
		}
		motionBakeJob = launched
		launched.invokeOnCompletion {
			// Cancellation can complete the job before its body runs. Release from the UI scope in either case.
			scope.launch {
				releaseMotionBake(launched)
				runQueuedProjectSave()
			}
		}
		launched.start()
	}

	/** Bakes pendulum physics from authored [source] via `motion_bake_physics` into a standalone editable clip. */
	internal fun bakePhysicsToMotion(source: MotionClip, fps: Int, tailSeconds: Float, onResult: (String?) -> Unit) {
		if (_state.value.previewModel == null) {
			onResult(tr("animation.editor.noModel"))
			return
		}
		if (!canBakePhysics(source)) {
			onResult(tr("animation.bakePhysics.authoredOnly"))
			return
		}
		runWorkspaceBakeOperation(
			io.github.psd2live.application.PHYSICS_MOTION_BAKE,
			kotlinx.serialization.json.buildJsonObject {
				put("source_clip_id", source.id)
				put("fps", fps)
				put("tail_seconds", tailSeconds)
				put("name", "${source.name} Physics")
			},
			tr("animation.bakePhysics.failed"), onResult,
		)
	}

	/** Bakes WAV amplitude from [wavPath] via `motion_bake_lip_sync` onto [parameterId]. */
	internal fun bakeLipSyncToMotion(
		wavPath: java.nio.file.Path,
		parameterId: String,
		fps: Int,
		gain: Float,
		onResult: (String?) -> Unit,
	) {
		val parameters = _state.value.previewModel?.rig?.puppet?.parameters ?: run {
			onResult(tr("animation.editor.noModel"))
			return
		}
		val parameter = parameters.firstOrNull { it.id.raw == parameterId } ?: run {
			onResult(tr("animation.lipSync.missingParam", parameterId))
			return
		}
		runWorkspaceBakeOperation(
			io.github.psd2live.application.AUDIO_LIP_SYNC_BAKE,
			kotlinx.serialization.json.buildJsonObject {
				put("audio_path", wavPath.toAbsolutePath().normalize().toString())
				put("mouth_parameter_id", parameterId)
				put("closed_value", parameter.min)
				put("fps", fps)
				put("gain", gain)
				put("name", tr("animation.lipSync.defaultClipName"))
			},
			tr("animation.lipSync.failed"), onResult,
		)
	}

	/** Opens [id] in the editor; [focus] brings the editor's dock forward. */
	fun openMotionInEditor(id: String, focus: Boolean = true) {
		// The process clock poses the canvases and sliders at the playhead of the motion now open.
		if (selectMotionInEditor(id) && editingMotionClip() != null)
			configurePlayback("seek", kotlinx.serialization.json.buildJsonObject { put("clip_id", id); put("time", 0f) })
		if (focus) requestSelectDockModule("animationEditor")
	}

	private fun selectMotionInEditor(id: String): Boolean {
		val opened = motionEditor.clipId != id
		if (opened) {
			motionEditor.autoKey = false
			motionEditor.playing = false
			motionEditor.selection = emptySet()
			motionEditor.focusedCurve = null
			motionEditor.playhead = 0f
			motionEditor.clipId = id
		}
		return opened
	}

	/** Selects the editor's curve for [parameterId] of the open clip. */
	fun focusMotionCurve(parameterId: String?) {
		motionEditor.focusedCurve = parameterId
	}

	fun closeMotionEditorClip() {
		val open = motionEditor.clipId != null
		motionEditor.autoKey = false
		motionEditor.playing = false
		motionEditor.syncPlayheadSnapshot()
		motionEditor.clipId = null
		motionEditor.selection = emptySet()
		motionEditor.focusedCurve = null
		// Release the timeline's pose so the next clock frame does not reopen the motion it carries.
		if (open) configurePlayback("animation", kotlinx.serialization.json.buildJsonObject { put("enabled", _state.value.animationEnabled) })
		setMotionFramePose(emptyMap())
	}

	private fun motionKeyJson(key: MotionKey) = kotlinx.serialization.json.buildJsonObject {
		put("time", key.time); put("value", key.value); put("interpolation", key.interpolation.name)
		put("out", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(key.outHandle.x), kotlinx.serialization.json.JsonPrimitive(key.outHandle.y))))
		put("in", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(key.inHandle.x), kotlinx.serialization.json.JsonPrimitive(key.inHandle.y))))
	}
	private fun motionSelectionJson(selection: Set<MotionKeyRef>) = kotlinx.serialization.json.buildJsonArray {
		selection.forEach { ref -> add(kotlinx.serialization.json.buildJsonObject { put("parameter", ref.parameterId); put("time", ref.time) }) }
	}
	private fun editTimeline(mode: String, fields: kotlinx.serialization.json.JsonObject, source: MotionClip? = editingMotionClip(), expectedState: String? = currentWorkspaceState()) {
		val clip = source ?: return
		val state = expectedState ?: return
		saveDocumentEdits(state, "Edit timeline", timelineEdits(mode, fields, clip)) { failure -> if (failure != null) updateState { it.copy(statusText = failure) } }
	}

	/** The timeline [mode] edit of [clip]; a generated motion not yet edited gets its override first. */
	private fun timelineEdits(mode: String, fields: kotlinx.serialization.json.JsonObject, clip: MotionClip): List<io.github.psd2live.application.WorkspaceDocumentOperation> {
		val untouched = clip.id.startsWith("preset:")
		val materialized = if (untouched) clip.copy(id = MotionClips.newId(motionClips, _state.value.timelineAids.clips.keys)) else clip
		return buildList {
			if (untouched) add(io.github.psd2live.application.WorkspaceDocumentOperation("motion_put", kotlinx.serialization.json.buildJsonObject { put("clip", MotionClips.toJson(materialized)) }))
			add(io.github.psd2live.application.WorkspaceDocumentOperation("motion_" + mode,
				kotlinx.serialization.json.JsonObject(fields + ("id" to kotlinx.serialization.json.JsonPrimitive(materialized.id)))))
		}
	}

	fun toggleMotionAutoKey() {
		if (editingMotionClip() != null) motionEditor.autoKey = !motionEditor.autoKey
	}

	fun setMotionAutoKey(enabled: Boolean) {
		motionEditor.autoKey = enabled && editingMotionClip() != null
	}


	/** A curve for [parameterId], keyed at the playhead with the pose the preview shows. */
	fun addMotionCurve(parameterId: String) {
		val clip = editingMotionClip() ?: return
		motionEditor.focusedCurve = parameterId
		if (clip.curve(parameterId) != null) return
		val time = motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		editTimeline("set_key", kotlinx.serialization.json.buildJsonObject { put("parameter", parameterId); put("key", motionKeyJson(MotionKey(time, currentMotionParameterValue(parameterId)))) })
		motionEditor.selection = setOf(MotionKeyRef(parameterId, time))
	}

	/** Curves for each of [parameterIds] the clip lacks, keyed at the playhead with the pose shown, in one edit. */
	fun addMotionCurves(parameterIds: List<String>) {
		val clip = editingMotionClip() ?: return
		val missing = parameterIds.filter { clip.curve(it) == null }.ifEmpty { return }
		val time = motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		editTimeline("pose", kotlinx.serialization.json.buildJsonObject {
			put("time", time); putJsonObject("values") { missing.forEach { put(it, currentMotionParameterValue(it)) } }
		})
		motionEditor.selection = missing.mapTo(HashSet()) { MotionKeyRef(it, time) }
	}

	fun removeMotionCurve(parameterId: String) {
		editTimeline("remove_curve", kotlinx.serialization.json.buildJsonObject { put("parameter", parameterId) })
		motionEditor.selection = motionEditor.selection.filterTo(HashSet()) { it.parameterId != parameterId }
		if (motionEditor.focusedCurve == parameterId) motionEditor.focusedCurve = null
	}

	/** The current authored workspace value, never a cached preview frame. */
	private fun currentMotionParameterValue(parameterId: String): Float {
		val state = _state.value.previewPanelState()
		val id = ParameterId(parameterId)
		return state.parameterValues[id]
			?: state.previewModel?.rig?.puppet?.parameters?.firstOrNull { it.id == id }?.default ?: 0f
	}

	/**
	 * The key [keyCurrentPose] writes on [curve]: its own value where the preview still shows it, so an untouched
	 * track keeps a repeating axis's turns, else the shown value at the turn nearest the curve.
	 */
	private fun posedKeyValue(curve: io.github.psd2live.algorithms.motion.MotionCurve, time: Float, parameter: io.github.psd2live.rig.model.Parameter?): Float {
		val raw = MotionClips.sample(curve, time)
		val shown = currentMotionParameterValue(curve.parameterId)
		val played = parameter?.let { io.github.psd2live.core.boundedPreviewPose(mapOf(it.id to raw), listOf(it)).getValue(it.id) } ?: raw
		val span = parameter?.let { it.max - it.min }?.takeIf { it > 0f } ?: 1f
		return if (kotlin.math.abs(played - shown) <= 1e-5f * span) raw else io.github.psd2live.core.MotionLoops.unwrapped(shown, raw, parameter)
	}

	/** A key at [time] on [parameterId], at [value] or the curve's value there. */
	fun setMotionKey(parameterId: String, time: Float, value: Float? = null) {
		val clip = editingMotionClip() ?: return
		if (parameterId in openMotionAids().frozen) return
		val at = time.coerceIn(0f, clip.duration)
		val ref = MotionKeyRef(parameterId, at)
		val curve = clip.curve(parameterId)
		val existing = curve?.keys?.firstOrNull(ref::matches)
		val v = value ?: curve?.let { MotionClips.sample(it, at) } ?: currentMotionParameterValue(parameterId)
		editTimeline("set_key", kotlinx.serialization.json.buildJsonObject { put("parameter", parameterId); put("key", motionKeyJson(existing?.copy(value = v) ?: MotionKey(at, v))) })
		motionEditor.selection = setOf(ref)
	}

	/** Keys every curve of the open clip at the playhead with the pose the preview shows now. */
	fun keyCurrentPose() {
		val clip = editingMotionClip() ?: return
		val time = motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		val frozen = openMotionAids().frozen
		val curves = clip.curves.filter { it.parameterId !in frozen }.ifEmpty { return }
		val parameters = _state.value.previewModel?.rig?.puppet?.parameters.orEmpty().associateBy { it.id.raw }
		editTimeline("pose", kotlinx.serialization.json.buildJsonObject {
			put("time", time); putJsonObject("values") { curves.forEach { curve -> put(curve.parameterId, posedKeyValue(curve, time, parameters[curve.parameterId])) } }
		})
		motionEditor.selection = curves.mapTo(HashSet()) { MotionKeyRef(it.parameterId, time) }
	}

	fun insertSavedSkeletonPose(name: String) {
		val current = _state.value
		val saved = current.rigEdits.skeleton?.savedPoses?.get(name) ?: return
		val clip = editingMotionClip() ?: return
		val parameters = current.previewModel?.rig?.puppet?.parameters.orEmpty().associateBy { it.id.raw }
		val values = saved.mapNotNull { (id, value) -> parameters[id]?.let { id to value.coerceIn(it.min, it.max) } }.toMap()
		val time = motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		editTimeline("pose", kotlinx.serialization.json.buildJsonObject { put("time", time); putJsonObject("values") { values.forEach { (id, value) -> put(id, value) } } })
		motionEditor.selection = values.keys.mapTo(linkedSetOf()) { MotionKeyRef(it, time) }
	}

	fun deleteSelectedMotionKeys() {
		val selection = motionEditor.selection.takeIf { it.isNotEmpty() } ?: return
		editTimeline("delete_keys", kotlinx.serialization.json.buildJsonObject { put("selection", motionSelectionJson(selection)) })
		motionEditor.selection = emptySet()
	}

	private data class MotionKeyFieldEdit(
		val generation: Long,
		val expectedState: String,
		val clip: MotionClip,
		val selection: Set<MotionKeyRef>,
		val transform: (String, MotionKey) -> MotionKey,
	)

	private var pendingMotionKeyField: MotionKeyFieldEdit? = null

	/** Keystrokes update the field's draft. Blur, idle, a step button or project save commits it once. */
	internal fun stageMotionKeyField(transform: (String, MotionKey) -> MotionKey) {
		val pending = pendingMotionKeyField
		if (pending != null) {
			pendingMotionKeyField = pending.copy(transform = transform)
			return
		}
		val clip = editingMotionClip() ?: return
		val selection = motionEditor.selection.takeIf { it.isNotEmpty() } ?: return
		val expected = currentWorkspaceState() ?: return
		pendingMotionKeyField = MotionKeyFieldEdit(_state.value.projectOpenGeneration, expected, clip, selection, transform)
	}

	internal fun commitMotionKeyField() {
		val edit = pendingMotionKeyField ?: return
		pendingMotionKeyField = null
		if (_state.value.projectOpenGeneration != edit.generation) return
		applyMotionKeyEdit(edit.clip, edit.selection, edit.expectedState, edit.transform)
	}

	/** Edits the selected keys in place, for menu or other single-step actions. */
	fun updateSelectedMotionKeys(transform: (String, MotionKey) -> MotionKey) {
		val clip = editingMotionClip() ?: return
		val selection = motionEditor.selection.takeIf { it.isNotEmpty() } ?: return
		val expected = currentWorkspaceState() ?: return
		applyMotionKeyEdit(clip, selection, expected, transform)
	}

	private fun applyMotionKeyEdit(clip: MotionClip, selection: Set<MotionKeyRef>, expected: String,
	                               transform: (String, MotionKey) -> MotionKey) {
		val ranges = motionKeyLimits()
		val moved = mutableSetOf<MotionKeyRef>()
		val replacements = mutableListOf<kotlinx.serialization.json.JsonObject>()
		MotionKeyEdits.mapKeys(clip, selection) { id, key ->
			val edited = transform(id, key)
			val range = ranges[id]
			edited.copy(
				time = edited.time.coerceIn(0f, clip.duration),
				value = if (range != null) edited.value.coerceIn(range) else edited.value,
			).also { next ->
				moved += MotionKeyRef(id, next.time)
				if (next != key) replacements += kotlinx.serialization.json.buildJsonObject {
					put("parameter", id); put("from_time", key.time); put("key", motionKeyJson(next))
				}
			}
		}
		if (replacements.isEmpty()) return
		editTimeline("replace_keys", kotlinx.serialization.json.buildJsonObject { put("keys", kotlinx.serialization.json.JsonArray(replacements)) },
			source = clip, expectedState = expected)
		if (editingMotionClip()?.id == clip.id && motionEditor.selection == selection) motionEditor.selection = moved
	}

	private var lastSyncedMotionClipId: String? = null

	fun copySelectedMotionKeys() {
		val clip = editingMotionClip() ?: return
		val copied = MotionKeyEdits.copy(clip, motionEditor.selection)
		motionEditor.clipboard = copied
		if (copied.isNotEmpty()) {
			val payload = kotlinx.serialization.json.buildJsonObject {
				putJsonArray("keys") {
					copied.forEach { (id, key) ->
						add(kotlinx.serialization.json.buildJsonObject {
							put("parameter", id)
							put("key", motionKeyJson(key))
						})
					}
				}
			}
			runCatching {
				val meta = io.github.psd2live.project.CrossProjectClipboard.shared.writeMotionClip(_state.value.projectId, payload)
				lastSyncedMotionClipId = meta.clipId
			}
		}
	}

	private fun syncMotionClipboardFromShared() {
		val envelope = io.github.psd2live.project.CrossProjectClipboard.shared.readLatestMotionClip() ?: return
		if (envelope.meta.clipId == lastSyncedMotionClipId) return
		lastSyncedMotionClipId = envelope.meta.clipId
		val decoded = runCatching {
			envelope.payload["keys"]?.jsonArray.orEmpty().mapNotNull { el ->
				val obj = el.jsonObject
				val parameterId = obj["parameter"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
				val keyObj = obj["key"]?.jsonObject ?: return@mapNotNull null
				val outArr = keyObj["out"]?.jsonArray
				val inArr = keyObj["in"]?.jsonArray
				val interpolation = keyObj["interpolation"]?.jsonPrimitive?.contentOrNull
					?.let { name -> runCatching { io.github.psd2live.algorithms.motion.MotionInterpolation.valueOf(name) }.getOrNull() }
					?: io.github.psd2live.algorithms.motion.MotionInterpolation.BEZIER
				val key = MotionKey(
					time = keyObj.getValue("time").jsonPrimitive.float,
					value = keyObj.getValue("value").jsonPrimitive.float,
					interpolation = interpolation,
					outHandle = if (outArr != null && outArr.size == 2) MotionHandle(outArr[0].jsonPrimitive.float, outArr[1].jsonPrimitive.float) else MotionHandle(),
					inHandle = if (inArr != null && inArr.size == 2) MotionHandle(inArr[0].jsonPrimitive.float, inArr[1].jsonPrimitive.float) else MotionHandle(),
				)
				parameterId to key
			}
		}.getOrNull() ?: return
		if (decoded.isNotEmpty()) motionEditor.clipboard = decoded
	}

	fun pasteMotionKeys() {
		syncMotionClipboardFromShared()
		val keys = motionEditor.clipboard.takeIf { it.isNotEmpty() } ?: return
		val clip = editingMotionClip() ?: return
		val at = motionEditor.livePlayhead
		val (next, pasted) = MotionKeyEdits.paste(clip, keys, at)
		editTimeline("paste_keys", kotlinx.serialization.json.buildJsonObject {
			put("time", at); putJsonArray("keys") { keys.forEach { (id, key) -> add(kotlinx.serialization.json.buildJsonObject { put("parameter", id); put("key", motionKeyJson(key)) }) } }
		})
		motionEditor.selection = pasted
	}

    private val timelineGestures by lazy {
        TimelineGestureController({ _state.value }, { workspaceBackend }, ::currentWorkspaceState,
            motionEditor, { editingMotionClip() }, ::previewMotionClip, ::motionParameterRanges, ::motionKeyLimits,
            { before -> updateState { state ->
                val committed = shownDocument?.takeIf { it.first == state.projectOpenGeneration }?.second?.rigEdits?.let(MotionCatalog::entries) ?: before
                state.copy(rigEdits = MotionCatalog.replacing(state.rigEdits, committed))
            } }, ::timelineEdits,
            { action -> saveWorkspaceEdit({ failure -> if (failure != null) setStatusText(failure) }, action) },
            { name -> updateState { it.withLog(level = LogLevel.WARNING, tag = "Workspace", message = tr("log.editorDraftConflict", name)) } },
            compositorActive = { compositorActiveCheck() },
            requestRedraw = { io.github.psd2live.render.SkiaGpu.requestAllRedraws() })
    }
    fun beginMotionKeyDrag() = timelineGestures.beginMotionKeyDrag()
    fun dragMotionKeys(dt: Float, dv: Float = 0f, normalized: Boolean = false) = timelineGestures.dragMotionKeys(dt, dv, normalized)
    internal fun dragMotionHandle(ref: MotionKeyRef, outgoing: Boolean, handle: MotionHandle) = timelineGestures.dragMotionHandle(ref, outgoing, handle)
    fun endMotionKeyDrag() = timelineGestures.endMotionKeyDrag()
    internal fun cancelMotionKeyDrag() = timelineGestures.cancel()

	/** Starts a timeline ruler scrub: pauses playback once and routes samples through live channels. */
	fun beginMotionPlayheadScrub() {
		editingMotionClip() ?: return
		if (motionEditor.scrubbing) return
		if (motionEditor.playing) {
			configurePlayback("pause")
		}
		motionEditor.scrubbing = true
	}

	/** Scrubs the playhead at pointer rate without mutating Compose snapshots when GPU compositing is active. */
	fun scrubMotionPlayhead(time: Float) {
		val clip = editingMotionClip() ?: return
		val t = time.coerceIn(0f, clip.duration)
		if (!motionEditor.scrubbing) beginMotionPlayheadScrub()
		if (compositorActiveCheck()) {
			motionEditor.setLivePlayheadOnly(t)
			val current = _state.value
			val aids = openMotionAids(current)
			val sampled = LinkedHashMap<ParameterId, Float>(clip.curves.size)
			for (curve in clip.curves) {
				val value = aids.frozen[curve.parameterId] ?: MotionClips.sample(curve, t)
				sampled[ParameterId(curve.parameterId)] = value
			}
			val unlocked = if (current.lockedParameters.isEmpty()) sampled else sampled.filterKeys { it !in current.lockedParameters }
			val base = current.parameterValues
			processFrameValues = if (unlocked.isEmpty()) base else base + unlocked
			motionFramePose = sampled
			val frame = liveFramePose
			val nextLive = if (sampled.isEmpty()) frame else if (frame.isEmpty()) sampled else sampled + frame
			_livePose.value = nextLive
			livePoseChannel.publishLivePose(nextLive)
			io.github.psd2live.render.SkiaGpu.requestAllRedraws()
			return
		}
		setMotionPlayhead(t)
	}

	/** Ends a timeline ruler scrub, syncing the playhead snapshot and committing the seek pose once. */
	fun endMotionPlayheadScrub() {
		if (!motionEditor.scrubbing) return
		motionEditor.scrubbing = false
		motionEditor.syncPlayheadSnapshot()
		val clip = editingMotionClip() ?: return
		val t = motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		motionEditor.playhead = t
		configurePlayback("seek", kotlinx.serialization.json.buildJsonObject { put("clip_id", clip.id); put("time", t) })
	}

	/** Moves the playhead and poses the preview there; the preview pauses so the editor owns the pose. */
	fun setMotionPlayhead(time: Float) {
		val clip = editingMotionClip()
		val t = if (clip != null) time.coerceIn(0f, clip.duration) else time.coerceAtLeast(0f)
		motionEditor.playhead = t
		if (clip != null) configurePlayback("seek", kotlinx.serialization.json.buildJsonObject { put("clip_id", clip.id); put("time", t) })
	}

	/** False when no workspace session took the command; the caller then only has the GUI projection. */
	private fun configurePlayback(mode: String, fields: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
	                              expectedState: String? = currentWorkspaceState()): Boolean {
		val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return false
		val state = expectedState ?: return false
		return try {
			port.controlPlayback(kotlinx.serialization.json.JsonObject(fields + mapOf("state" to kotlinx.serialization.json.JsonPrimitive(state), "mode" to kotlinx.serialization.json.JsonPrimitive(mode))))
			true
		} catch (failure: Exception) {
			updateState { it.copy(statusText = failure.message ?: "Could not change playback") }
			false
		}
	}

	private val playbackFrameLock = Any()
	/** Counts applied playback commands, so a clock frame read before one cannot switch its result back. */
	@Volatile private var playbackCommands = 0L
	/** The newest session sequence applied: a result computed before it - a restart that lost a race - is dropped. */
	private var playbackSequence = 0L
	/** The session the GUI's play and tracking switches were last handed to: load generation and workspace. */
	@Volatile private var playbackSyncKey: String? = null

	/**
	 * The process session owns the play and tracking switches; the canvases and panels only project them.
	 * A clock frame is discarded when a command landed since it was read, including its pose and playhead.
	 * Natural motion completion still reaches the buttons when the frame belongs to the current session.
	 */
	internal fun applyPlaybackFrame(frame: kotlinx.serialization.json.JsonObject, commandsSeen: Long? = null) {
		val values = frame.getValue("values").jsonObject.map { (id, value) -> ParameterId(id) to value.jsonPrimitive.float }.toMap()
		val data = io.github.psd2live.application.PlaybackFrameData(
			projectId = frame.getValue("project_id").jsonPrimitive.content,
			state = frame.getValue("state").jsonPrimitive.content,
			workspaceId = frame.getValue("workspace_id").jsonPrimitive.content,
			clipId = frame["clip_id"]?.jsonPrimitive?.content,
			time = frame["time"]?.jsonPrimitive?.float ?: 0f,
			playing = frame.getValue("playing").jsonPrimitive.boolean,
			tracking = frame.getValue("tracking").jsonPrimitive.boolean,
			animation = frame.getValue("animation").jsonPrimitive.boolean,
			elapsed = frame["elapsed"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
			smoothTracking = frame["smooth_tracking"]?.jsonPrimitive?.boolean ?: false,
			sequence = frame["sequence"]?.jsonPrimitive?.long ?: 0L,
			activeMotion = frame["active_motion"]?.jsonPrimitive?.content,
			pointerActive = frame["pointer_active"]?.jsonPrimitive?.boolean ?: false,
			values = values,
		)
		applyPlaybackFrameData(data, commandsSeen)
	}

	internal fun applyPlaybackFrameData(frame: io.github.psd2live.application.PlaybackFrameData, commandsSeen: Long? = null) = synchronized(playbackFrameLock) {
		val current = _state.value
		if (frame.workspaceId != current.activeWorkspace.id) return@synchronized
		val state = frame.state
		if (frame.projectId != current.projectId || state != currentWorkspaceState()) return@synchronized
		val syncKey = "${current.projectOpenGeneration}/${current.activeWorkspace.id}/${state.substringBeforeLast(':')}"
		// A tick that waited while another project opened can receive a frame from the new, unsynchronized session.
		if (commandsSeen != null && (commandsSeen != playbackCommands || syncKey != playbackSyncKey)) return@synchronized
		// Commands and restarts reach the GUI from several threads; the session numbers its changes, so one applied
		// after a newer one (an authored commit's restart, computed before a tracking switch) cannot undo it.
		val sequence = frame.sequence
		if (sequence < playbackSequence) return@synchronized
		playbackSequence = sequence
		if (commandsSeen == null) playbackCommands++
		playbackSyncKey = syncKey
		frame.clipId?.let { clipId ->
			val resolvedClipId = current.rigEdits.motionClips.firstOrNull { clip -> clip.id == clipId }?.builtin
				?.let(MotionEditorState::presetClipId) ?: clipId
			if (motionEditor.clipId != resolvedClipId) motionEditor.clipId = resolvedClipId
			val t = frame.time
			val playingNow = frame.playing
			if ((playingNow || motionEditor.scrubbing) && compositedTimelinePanels.get() > 0 && compositorActiveCheck()) {
				motionEditor.setLivePlayheadOnly(t)
				io.github.psd2live.render.SkiaGpu.requestAllRedraws()
			} else {
				motionEditor.playhead = t
			}
		}
		val playing = frame.playing
		val animation = frame.animation
		val tracking = frame.tracking
		if (motionEditor.playing != playing) motionEditor.playing = playing
		if (!playing && !motionEditor.scrubbing) motionEditor.syncPlayheadSnapshot()
		processActiveMotion = frame.activeMotion
		processPlaybackActive = animation || playing || tracking || frame.clipId != null
		processPointerActive = frame.pointerActive
		val values = frame.values
		processFrameValues = values
		val composePhysics = current.previewLive && current.previewPhysicsActive &&
			current.activeWorkspace.pose?.authoringPose != true
		val preservePhysicsFrame = commandsSeen == null && composePhysics && !animation && !playing && liveFramePose.isNotEmpty()
		// A control command restarts clocks from the newly authored pose; when physics is active and paused,
		// preserve only physics-driven (and active pointer-tracked) outputs from liveFramePose so
		// non-physics authored parameters never pollute drivenValues or override authored sliders.
		if (preservePhysicsFrame) {
			val physicsControlled = physicsGroups(current).flatMapTo(HashSet()) { group ->
				group.setting.outputParameters.map(::ParameterId)
			}
			val keepPointer = tracking && (pointerActive || frame.pointerActive)
			liveFramePose = liveFramePose.filterKeys { id ->
				id in physicsControlled || (keepPointer && id in POINTER_POSE_PARAMETERS)
			}
		} else if (commandsSeen == null) {
			liveFramePose = emptyMap()
		}
		val curves = frame.clipId?.let { editingMotionClip(current)?.curves?.mapTo(HashSet()) { ParameterId(it.parameterId) } }
		setMotionFramePose(if (curves.isNullOrEmpty()) emptyMap() else values.filterKeys { it in curves })
		if (commandsSeen == null) emitLivePose()
		val livePlaybackOrTracking = animation || playing || motionEditor.scrubbing || (tracking && commandsSeen != null)
		val deferPreviewValuesToChannel = compositorActiveCheck() && livePlaybackOrTracking
		if (deferPreviewValuesToChannel && !composePhysics) {
			livePoseChannel.publishLivePose(parameterScrubPose(current, values))
			io.github.psd2live.render.SkiaGpu.requestAllRedraws()
		}
		updateCanvasPresentation(current.activeWorkspace.id, current.previewControlCanvas().id, CanvasMode.PREVIEW) {
			if (it.projectOpenGeneration != current.projectOpenGeneration) return@updateCanvasPresentation it
			// One play switch: the canvas shows playing whether the idle clock or the open motion runs.
			// Clock poses publish after physics composition or directly through LivePoseChannel when composited,
			// avoiding per-frame _uiState recompositions while playing/tracking/scrubbing.
			val keepPreviewValues = (commandsSeen != null && composePhysics) || deferPreviewValuesToChannel || preservePhysicsFrame
			it.copy(animationEnabled = animation || playing,
				previewParameterValues = if (keepPreviewValues) it.previewParameterValues else parameterScrubPose(it, values),
				mouseTrackingEnabled = tracking, smoothMouseTracking = frame.smoothTracking)
		}
	}

	/**
	 * Posing by hand stops the one play switch on the session before the pose shows; a local switch alone would
	 * be turned back on by the next clock frame. A playing motion pauses at its playhead, the idle stops.
	 */
	private fun stopPlaybackForAuthoring() {
		if (!_state.value.previewPanelState().animationEnabled && !motionEditor.playing) return
		if (editingMotionClip() != null && motionEditor.playing) configurePlayback("pause")
		else configurePlayback("animation", kotlinx.serialization.json.buildJsonObject { put("enabled", false) })
	}

	/** The canvas and animation panel play the open motion, or the generated idle when no motion is open. */
	fun togglePreviewPlayback() {
		val playing = _state.value.previewPanelState().animationEnabled
		if (editingMotionClip() != null) setMotionEditorPlaying(!playing)
		else setAnimationEnabled(!playing)
	}

	/**
	 * Hands the GUI's play and tracking switches to a session that has not seen them: a newly loaded project or
	 * a switched workspace starts a fresh session, while the switches saved with the workspace still show.
	 */
	private fun syncPlaybackSession() {
		val state = currentWorkspaceState() ?: return
		val current = _state.value
		if (current.previewModel == null) return
		val key = "${current.projectOpenGeneration}/${current.activeWorkspace.id}/${state.substringBeforeLast(':')}"
		if (key == playbackSyncKey) return
		val panel = current.previewPanelState()
		if (!configurePlayback("tracking", buildJsonObject { put("enabled", panel.mouseTrackingEnabled); put("smooth", panel.smoothMouseTracking) }, state)) return
		if (panel.animationEnabled && editingMotionClip(current) == null)
			configurePlayback("animation", buildJsonObject { put("enabled", true) }, state)
	}

	fun setMotionEditorPlaying(playing: Boolean) {
		val clip = editingMotionClip()
		if (playing && clip == null) return
		motionEditor.syncPlayheadSnapshot()
		if (playing && clip != null) {
			val time = motionEditor.livePlayhead.takeIf { it < clip.duration - 1e-4f } ?: 0f
			configurePlayback("start", kotlinx.serialization.json.buildJsonObject { put("clip_id", motionEditor.clipId ?: clip.id); put("time", time) })
		} else configurePlayback("pause")
	}
	fun stopMotionEditorPlayback() {
		motionEditor.syncPlayheadSnapshot()
		configurePlayback("stop")
	}

	// Timeline aids: saved project data on the auxiliary CAS (the timeline_* operations), never rig history.
	/** Bookmarks aside, the aids of the motion open in the editor. */
	fun openMotionAids(state: PSD2LiveState = _state.value): io.github.psd2live.project.MotionTimelineAids =
		state.timelineAids.clip(motionEditor.clipId)

	private fun editTimelineAids(edit: io.github.psd2live.project.TimelineAidsEdit) {
		try {
			editSavedProjectData(io.github.psd2live.application.WorkspaceAuxiliaryEdit.EditTimeline(edit))
		} catch (failure: Exception) {
			if (failure is kotlinx.coroutines.CancellationException) throw failure
			updateState { it.copy(statusText = failure.message ?: "Could not change the timeline") }
		}
	}

	fun toggleMotionBookmark(parameterId: String) {
		val marked = parameterId in _state.value.timelineAids.bookmarks
		editTimelineAids(io.github.psd2live.project.TimelineAidsEdit.Bookmark(parameterId, !marked))
	}

	fun toggleMotionShy(parameterId: String) {
		val clipId = motionEditor.clipId ?: return
		editTimelineAids(io.github.psd2live.project.TimelineAidsEdit.Shy(clipId, parameterId, parameterId !in openMotionAids().shy))
	}

	/** Freezes the track at its value at the playhead, or thaws it. A frozen track's keys cannot be selected or keyed. */
	fun toggleMotionFreeze(parameterId: String) {
		val clipId = motionEditor.clipId ?: return
		val clip = editingMotionClip() ?: return
		val frozen = parameterId in openMotionAids().frozen
		val value = if (frozen) null
			else clip.curve(parameterId)?.let { MotionClips.sample(it, motionEditor.livePlayhead.coerceIn(0f, clip.duration)) } ?: return
		// An easing curve may overshoot the range between keys; the held value is one the parameter takes.
		val limits = motionKeyLimits()[parameterId]
		editTimelineAids(io.github.psd2live.project.TimelineAidsEdit.Freeze(clipId, parameterId, value?.let { v -> limits?.let(v::coerceIn) ?: v }))
		if (!frozen) motionEditor.selection = motionEditor.selection.filterTo(HashSet()) { it.parameterId != parameterId }
		// The paused session poses again with the track held (or released).
		if (!motionEditor.playing) setMotionPlayhead(motionEditor.livePlayhead)
	}

	/** A marker at [time] (the playhead), on the frame grid while snapping; none where one already is. */
	fun addMotionMarker(time: Float = motionEditor.livePlayhead) {
		val clipId = motionEditor.clipId ?: return
		val clip = editingMotionClip() ?: return
		val aids = openMotionAids()
		val at = io.github.psd2live.ui.MotionTimelineGeometry.snap(time.coerceIn(0f, clip.duration), clip.fps, motionEditor.snapToFrames)
		if (aids.markers.any { kotlin.math.abs(it.time - at) < MotionClips.TIME_EPSILON }) return
		editTimelineAids(io.github.psd2live.project.TimelineAidsEdit.PutMarker(clipId, io.github.psd2live.project.TimelineMarker(
			io.github.psd2live.project.TimelineAidsEdits.nextMarkerId(aids), at, color = aids.markers.size % io.github.psd2live.project.TimelineAidsEdits.COLORS)))
	}

	fun updateMotionMarker(marker: io.github.psd2live.project.TimelineMarker) {
		val clipId = motionEditor.clipId ?: return
		if (openMotionAids().markers.none { it == marker }) editTimelineAids(io.github.psd2live.project.TimelineAidsEdit.PutMarker(clipId, marker))
	}

	fun deleteMotionMarker(id: String) {
		val clipId = motionEditor.clipId ?: return
		editTimelineAids(io.github.psd2live.project.TimelineAidsEdit.DeleteMarker(clipId, id))
	}

	/** The playhead to the next marker after it, or the last one before it. */
	fun jumpToMotionMarker(forward: Boolean) {
		val now = motionEditor.livePlayhead
		val times = openMotionAids().markers.map { it.time }
		val target = if (forward) times.filter { it > now + MotionClips.TIME_EPSILON }.minOrNull()
			else times.filter { it < now - MotionClips.TIME_EPSILON }.maxOrNull()
		target?.let(::setMotionPlayhead)
	}

	/** Every curve of the open motion but the frozen ones ends where it starts, so its loop has no seam (one history edit). */
	fun closeMotionLoop() {
		val clip = editingMotionClip() ?: return
		val frozen = openMotionAids().frozen
		val curves = clip.curves.map { it.parameterId }.filter { it !in frozen }.ifEmpty { return }
		editTimeline("close_loop", kotlinx.serialization.json.buildJsonObject {
			putJsonArray("parameters") { curves.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
		})
	}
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

	/** The application session the Skeleton Edit tool drafts in; public operations reach the same sessions. */
	internal val skeletonDraftPort: io.github.psd2live.application.WorkspaceSkeletonDraftPort? get() = workspaceBackend

	/** Opens the draft on the current state; the rest-pose reset is the session's own commit, not a separate edit. */
	internal fun openSkeletonDraft(onComplete: (io.github.psd2live.application.WorkspaceSkeletonDraft?, String?) -> Unit) {
		val port = workspaceBackend
		val expected = currentWorkspaceState()
		if (port == null || expected == null) { onComplete(null, "Project workspace unavailable"); return }
		var opened: io.github.psd2live.application.WorkspaceSkeletonDraft? = null
		saveWorkspaceEdit({ failure -> onComplete(opened.takeIf { failure == null }, failure) }) {
			opened = port.openSkeletonDraft(expected)
		}
	}

	/** Commits on the draft's own lineage; anything that moved the workspace since it opened is reported as a conflict. */
	internal fun commitSkeletonDraft(draft: io.github.psd2live.application.WorkspaceSkeletonDraft) {
		val port = workspaceBackend ?: return
		val started = _state.value
		saveWorkspaceEdit({ failure ->
			if (failure != null) updateState {
				if (it.projectId == started.projectId && it.projectOpenGeneration == started.projectOpenGeneration) it.copy(statusText = failure) else it
			}
		}) {
			port.commitSkeletonDraft(draft.id, draft.state, draft.sessionState, MutationAuthor.USER)
		}
	}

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
        editPresetSettings(io.github.psd2live.application.WorkspaceSettingsDraft.presetDefaults())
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

	// ---- Texture workspace ----

	private var textureSnapshotCache: TextureSnapshot? = null

	/**
	 * The committed textures and atlas, captured from the workspace runtime. Views key it on the preview model,
	 * the history head and [TextureWorkspaceState.revision], so commits and undo show at once. Null without a
	 * loaded project.
	 */
	fun textureSnapshot(): TextureSnapshot? {
		val backend = workspaceBackend ?: return null
		val view = try { backend.captureTextures() } catch (_: Exception) { return null }
		textureSnapshotCache?.takeIf { it.projectId == view.projectId && it.state == view.state }?.let { return it }
		return try { TextureSnapshot(view).also { textureSnapshotCache = it } } catch (_: Exception) { null }
	}

	private inline fun updateTextureWorkspace(crossinline transform: (TextureWorkspaceState) -> TextureWorkspaceState) {
		updateState { it.copy(textureWorkspace = transform(it.textureWorkspace)) }
	}

	fun setTexturePage(page: Int) = updateTextureWorkspace { it.copy(selectedPage = page.coerceAtLeast(0)) }
	fun setTextureHeatmap(on: Boolean) = updateTextureWorkspace { it.copy(heatmap = on) }
	fun setTextureOutlines(on: Boolean) = updateTextureWorkspace { it.copy(showOutlines = on) }
	fun setTextureShowPage(on: Boolean) = updateTextureWorkspace { it.copy(showPage = on) }
	fun setTextureShowMeshes(on: Boolean) = updateTextureWorkspace { it.copy(showMeshes = on) }
	fun setTextureArrangeOptions(byMesh: Boolean, selectionOnly: Boolean) =
		updateTextureWorkspace { it.copy(arrangeByMesh = byMesh, arrangeSelectionOnly = selectionOnly) }
	fun setTextureReplaceOptions(fit: io.github.psd2live.application.WorkspaceImageFit, rebuildMesh: Boolean) =
		updateTextureWorkspace { it.copy(replaceFit = fit, replaceRebuildMesh = rebuildMesh) }
	fun clearTextureError() = updateTextureWorkspace { it.copy(error = null) }

	// ---- Atlas edit session ----
	//
	// Moving, scaling and turning tiles edits a session, as painting edits a paint session: every gesture changes
	// only the tiles the atlas shows (TextureWorkspaceState.session), nothing rebuilds, and Apply commits all of it
	// as one batch - one rebuild, one history node. Discard drops it.

	/**
	 * Where [layerId]'s tile lands when dragged to ([x], [y]) on its page, among the tiles as the atlas shows them;
	 * the atlas view keeps it while the pointer moves, so a drag touches no application state until [moveTextureTile].
	 */
	fun draggedTextureTile(snapshot: TextureSnapshot, layerId: String, x: Float, y: Float): TileDragDraft? {
		val shown = _state.value.textureWorkspace.shown
		val tile = snapshot.tilesByLayer[layerId]?.shownAs(shown) ?: return null
		val page = snapshot.atlas.pages.getOrNull(tile.page) ?: return null
		val others = snapshot.shownTiles(tile.page, shown)
		return placeDraggedTile(tile, x, y, page.width, page.height) { ix, iy -> snapshot.collides(tile.copy(x = ix, y = iy), ix, iy, others) }
	}

	/**
	 * Whether [placed] - tiles by layer at the spots, sizes and turns a gesture would give them - would meet any other
	 * tile by their meshes' cells, or leave the page; the others as the atlas shows them. Such a placement is refused:
	 * applied, it would push a tile into free space, somewhere the session never showed it.
	 */
	fun texturePlacementCollides(snapshot: TextureSnapshot, placed: Map<String, io.github.psd2live.application.WorkspaceAtlasTile>): Boolean {
		val overlay = _state.value.textureWorkspace.shown
		val pages = placed.values.mapTo(HashSet()) { it.page }
		val shown = pages.flatMap { page -> snapshot.shownTiles(page, overlay) }.map { placed[it.layerId] ?: it }
		return placed.values.any { tile ->
			val page = snapshot.atlas.pages.getOrNull(tile.page)
			val box = io.github.psd2live.core.TileTurn.bounds(tile.x.toFloat(), tile.y.toFloat(), tile.width.toFloat(), tile.height.toFloat(), tile.rotation)
			page == null || box[0] < -1e-3f || box[1] < -1e-3f || box[2] > page.width + 1e-3f || box[3] > page.height + 1e-3f ||
				snapshot.collides(tile, tile.x, tile.y, shown)
		}
	}

	/**
	 * Puts [placed] into the session - tiles by layer as a gesture leaves them, their density included - unless one
	 * would then meet another tile's meshes ([texturePlacementCollides]); [refusal] says why then. One undo step.
	 */
	fun placeTextureTiles(snapshot: TextureSnapshot, placed: Map<String, io.github.psd2live.application.WorkspaceAtlasTile>,
	                      refusal: String = "texture.scale.collides"): Boolean {
		if (placed.isEmpty()) return false
		val overlay = _state.value.textureWorkspace.shown
		// A tile only newly meets another where it grows, moves or turns; a shrink in place never does.
		val changed = placed.filter { (id, tile) ->
			val shown = snapshot.tilesByLayer[id]?.shownAs(overlay)
			shown == null || tile.x != shown.x || tile.y != shown.y || tile.page != shown.page || tile.rotation != shown.rotation ||
				tile.width > shown.width || tile.height > shown.height
		}
		if (changed.isNotEmpty() && texturePlacementCollides(snapshot, changed)) {
			updateTextureWorkspace { it.copy(error = tr(refusal)) }
			return false
		}
		updateTextureWorkspace { texture ->
			texture.copy(error = null, sessionUndo = (texture.sessionUndo + listOf(texture.session)).takeLast(200), sessionRedo = emptyList(),
				session = texture.session + placed.mapValues { (_, tile) ->
					PendingTile(tile.page, tile.x, tile.y, tile.width, tile.height, tile.density, 0L, io.github.psd2live.document.normalizedRotation(tile.rotation))
				})
		}
		return true
	}

	/** Ends a tile drag: the tile stands where it was dropped, unless its meshes would meet another's there. */
	fun moveTextureTile(snapshot: TextureSnapshot, draft: TileDragDraft): Boolean {
		val tile = snapshot.tilesByLayer[draft.layerId]?.shownAs(_state.value.textureWorkspace.shown)
		if (tile == null || (tile.x == draft.x && tile.y == draft.y && tile.page == draft.page)) return false
		if (draft.collides) {
			updateTextureWorkspace { it.copy(error = tr("texture.drag.collides")) }
			return false
		}
		return placeTextureTiles(snapshot, mapOf(draft.layerId to tile.copy(page = draft.page, x = draft.x, y = draft.y)), "texture.drag.collides")
	}

	/** Turns [layerId]'s tile to [degrees] about its centre, unless its meshes would then meet another's. */
	fun rotateTextureTile(snapshot: TextureSnapshot, layerId: String, degrees: Float): Boolean =
		turnTextureTiles(snapshot, listOf(layerId)) { degrees }

	/**
	 * Turns each of [layerIds]' tiles to [turn] of the turn the atlas shows for it, about its centre, as one session
	 * step; refused when one would then meet another's meshes or leave the page.
	 */
	fun turnTextureTiles(snapshot: TextureSnapshot, layerIds: List<String>, turn: (Float) -> Float): Boolean {
		val overlay = _state.value.textureWorkspace.shown
		val placed = layerIds.mapNotNull { id ->
			val tile = snapshot.tilesByLayer[id]?.shownAs(overlay) ?: return@mapNotNull null
			val turned = io.github.psd2live.document.normalizedRotation(turn(tile.rotation))
			if (turned == tile.rotation) null else id to tile.copy(rotation = turned)
		}.toMap()
		return placeTextureTiles(snapshot, placed, "texture.rotate.collides")
	}

	/**
	 * Moves [layerIds]' tiles to [page], each at the first free spot from the top left that keeps it off the other
	 * tiles' meshes and inside the page, at its size and turn, as one session step. Tiles already on [page] stay.
	 * Refused, with nothing moved, when one finds no spot.
	 */
	fun moveTextureTilesToPage(snapshot: TextureSnapshot, layerIds: List<String>, page: Int): Boolean {
		if (page !in snapshot.atlas.pages.indices) return false
		val overlay = _state.value.textureWorkspace.shown
		val moving = layerIds.mapNotNull { snapshot.tilesByLayer[it]?.shownAs(overlay) }.filter { it.page != page }
		if (moving.isEmpty()) return false
		val size = snapshot.atlas.pages[page]
		val padding = snapshot.atlas.budget.padding
		val standing = snapshot.shownTiles(page, overlay).filter { tile -> moving.none { it.layerId == tile.layerId } }.toMutableList()
		fun box(tile: io.github.psd2live.application.WorkspaceAtlasTile) =
			io.github.psd2live.core.TileTurn.bounds(tile.x.toFloat(), tile.y.toFloat(), tile.width.toFloat(), tile.height.toFloat(), tile.rotation)
		val placed = LinkedHashMap<String, io.github.psd2live.application.WorkspaceAtlasTile>()
		// The largest first, as a packer would; the others fill around them.
		for (tile in moving.sortedByDescending { it.width.toLong() * it.height }) {
			// Where the tile's turned box starts relative to its upright corner.
			val own = box(tile.copy(x = 0, y = 0))
			// Spots against the page's top left edges and right of or below each standing tile's turned box.
			val edges = standing.map(::box)
			val xs = (listOf(0f) + edges.map { it[2] + padding }).map { kotlin.math.ceil(it - own[0]).toInt() }.distinct().sorted()
			val ys = (listOf(0f) + edges.map { it[3] + padding }).map { kotlin.math.ceil(it - own[1]).toInt() }.distinct().sorted()
			val spot = ys.asSequence().flatMap { y -> xs.asSequence().map { x -> x to y } }
				.filter { (x, y) -> x + own[2] <= size.width && y + own[3] <= size.height }
				.firstOrNull { (x, y) -> !snapshot.collides(tile.copy(page = page, x = x, y = y), x, y, standing) }
			if (spot == null) {
				updateTextureWorkspace { it.copy(error = tr("texture.page.full", page + 1)) }
				return false
			}
			val moved = tile.copy(page = page, x = spot.first, y = spot.second)
			placed[tile.layerId] = moved
			standing += moved
		}
		return placeTextureTiles(snapshot, placed, "texture.drag.collides")
	}

	/**
	 * Shows the atlas as if [factors] (layer id to density ratio) were applied, while the density slider is dragged;
	 * empty clears it.
	 */
	fun previewTextureDensity(factors: Map<String, Float>) {
		if (_state.value.textureWorkspace.densityPreview != factors) updateTextureWorkspace { it.copy(densityPreview = factors) }
	}

	/** [layerId]'s density as the atlas shows it: the session's, a queued one's, else the committed one; 1 by default. */
	fun shownTextureDensity(snapshot: TextureSnapshot, layerId: String): Float =
		_state.value.textureWorkspace.shown[layerId]?.density ?: snapshot.layer(layerId)?.override?.density ?: 1f

	/**
	 * [densities] by layer (null resets to 1) into the session, each tile growing or shrinking about its top left, or
	 * from [origins] where given (a corner drag keeps its opposite corner, so its tile moves too).
	 */
	private fun placeDensities(snapshot: TextureSnapshot, densities: Map<String, Float?>, origins: Map<String, Pair<Int, Int>> = emptyMap()): Boolean {
		val overlay = _state.value.textureWorkspace.shown
		val placed = densities.mapNotNull { (id, density) ->
			val committed = snapshot.tilesByLayer[id] ?: return@mapNotNull null
			val shown = committed.shownAs(overlay)
			val ratio = (density ?: 1f) / (snapshot.layer(id)?.override?.density ?: 1f)
			val (x, y) = origins[id] ?: (shown.x to shown.y)
			id to shown.copy(x = x, y = y, width = Math.round(committed.width * ratio).coerceAtLeast(1),
				height = Math.round(committed.height * ratio).coerceAtLeast(1), density = density ?: 1f)
		}.toMap()
		return placeTextureTiles(snapshot, placed)
	}

	/** Sets the texture density of [layerIds] in the session (null resets to 1). */
	fun setTextureDensity(snapshot: TextureSnapshot, layerIds: List<String>, density: Float?) {
		if (layerIds.isEmpty()) return
		placeDensities(snapshot, layerIds.associateWith { density })
		previewTextureDensity(emptyMap())
	}

	/**
	 * Scales the density of [layerIds] by [factor] in the session, as a corner handle drag or a "×2" button does: each
	 * keeps its own ratio to the others, from the density the atlas shows for it, with no steps. [origins] moves a
	 * tile to keep a corner drag's opposite corner where it was.
	 */
	fun scaleTextureDensity(snapshot: TextureSnapshot, layerIds: List<String>, factor: Float, origins: Map<String, Pair<Int, Int>> = emptyMap()) {
		if (layerIds.isEmpty() || !(factor > 0f) || factor == 1f) return
		val densities = layerIds.associateWith { id ->
			val shown = shownTextureDensity(snapshot, id)
			TextureDensity.clamp(shown * factor).takeIf { it != shown }
		}.filterValues { it != null }.mapValues { (_, density) -> density!!.takeUnless { it == 1f } }
		placeDensities(snapshot, densities, origins)
	}

	fun undoTextureSession() = updateTextureWorkspace { t ->
		if (t.sessionUndo.isEmpty()) t else t.copy(session = t.sessionUndo.last(), sessionUndo = t.sessionUndo.dropLast(1), sessionRedo = t.sessionRedo + listOf(t.session))
	}

	fun redoTextureSession() = updateTextureWorkspace { t ->
		if (t.sessionRedo.isEmpty()) t else t.copy(session = t.sessionRedo.last(), sessionRedo = t.sessionRedo.dropLast(1), sessionUndo = t.sessionUndo + listOf(t.session))
	}

	/** Drops the session: every tile shows as committed again. */
	fun discardTextureSession() = updateTextureWorkspace { it.copy(session = emptyMap(), sessionUndo = emptyList(), sessionRedo = emptyList(), error = null) }

	/** Drops atlas edits that belong to the document being left: the session, queued tiles, and the density drag. */
	internal fun discardUncommittedTextureEdits() = updateTextureWorkspace {
		it.copy(session = emptyMap(), sessionUndo = emptyList(), sessionRedo = emptyList(),
			pending = emptyMap(), densityPreview = emptyMap(), error = null)
	}

	/**
	 * Applies the session: every density, spot and turn it changed, as one batch - one rebuild and one history node.
	 * The tiles keep showing where the session put them until that version lands.
	 */
	fun applyTextureSession() {
		val texture = _state.value.textureWorkspace
		val session = texture.session
		if (session.isEmpty()) return
		val snapshot = textureSnapshot() ?: return
		val densities = session.filter { (id, tile) -> (tile.density ?: 1f) != (snapshot.layer(id)?.override?.density ?: 1f) }
			.entries.groupBy({ it.value.density?.takeUnless { d -> d == 1f } }, { it.key })
		val pins = session.filter { (id, tile) ->
			val committed = snapshot.tilesByLayer[id] ?: return@filter false
			tile.page != committed.page || tile.x != committed.x || tile.y != committed.y || tile.rotation != committed.rotation
		}
		val operations = densities.map { (density, ids) ->
			io.github.psd2live.application.WorkspaceDocumentOperation("layer_set_pixel_density", kotlinx.serialization.json.buildJsonObject {
				put("layer_ids", kotlinx.serialization.json.JsonArray(ids.sorted().map { kotlinx.serialization.json.JsonPrimitive(it) }))
				put("density", density?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
			})
		} + pins.map { (id, tile) ->
			io.github.psd2live.application.WorkspaceDocumentOperation("atlas_set_tile", kotlinx.serialization.json.buildJsonObject {
				put("layer_id", kotlinx.serialization.json.JsonPrimitive(id))
				put("pin", kotlinx.serialization.json.buildJsonObject {
					put("page", kotlinx.serialization.json.JsonPrimitive(tile.page)); put("x", kotlinx.serialization.json.JsonPrimitive(tile.x)); put("y", kotlinx.serialization.json.JsonPrimitive(tile.y))
					if (tile.rotation != 0f) put("rotation", kotlinx.serialization.json.JsonPrimitive(tile.rotation))
				})
			})
		}
		updateTextureWorkspace { it.copy(session = emptyMap(), sessionUndo = emptyList(), sessionRedo = emptyList()) }
		if (operations.isEmpty()) return
		queueTextureJob(TextureJob.Batch(tr("texture.session.summary", session.size), operations)) { token -> session.mapValues { it.value.copy(token = token) } }
	}

	fun setTextureLock(snapshot: TextureSnapshot, layerIds: List<String>, lock: Boolean) {
		if (layerIds.isEmpty()) return
		val groups = layerIds.groupBy { snapshot.layer(it)?.override?.density }
		queueTextureEdits(groups.map { (density, ids) -> io.github.psd2live.application.WorkspaceTextureEdit.SetPixelDensity(ids, density, lock) })
	}

	fun setLayerCanvasRect(snapshot: TextureSnapshot, layerId: String, rect: io.github.psd2live.document.LayerCanvasRect) =
		queueTextureEdits(listOf(io.github.psd2live.application.WorkspaceTextureEdit.SetCanvasRect(layerId, rect)))

	/** Replaces [layerId]'s pixels from [file] with the workspace's fit and rebuild choices; the file is read by the command. */
	fun replaceLayerImage(snapshot: TextureSnapshot, layerId: String, file: java.io.File) {
		val options = _state.value.textureWorkspace
		queueTextureEdits(listOf(io.github.psd2live.application.WorkspaceTextureEdit.ReplaceImage(layerId,
			io.github.psd2live.application.WorkspaceTextureImage.File(file.toPath().toAbsolutePath()), options.replaceFit, options.replaceRebuildMesh)))
	}

	fun setAtlasBudget(snapshot: TextureSnapshot, pageSize: Int? = null, maxPages: Int? = null, padding: Int? = null) {
		val current = snapshot.atlas.budget
		if ((pageSize ?: current.pageSize) == current.pageSize && (maxPages ?: current.maxPages) == current.maxPages &&
			(padding ?: current.padding) == current.padding) return
		queueTextureEdits(listOf(io.github.psd2live.application.WorkspaceTextureEdit.SetBudget(pageSize, maxPages, padding)))
	}

	/**
	 * Arranges the atlas once with the workspace's options - by the meshes' footprints or the tile rectangles, all
	 * tiles or only [selection] - and keeps the result.
	 */
	fun arrangeAtlas(snapshot: TextureSnapshot, selection: List<String> = emptyList(),
	                 onlySelection: Boolean = _state.value.textureWorkspace.arrangeSelectionOnly) {
		val options = _state.value.textureWorkspace
		val only = selection.filter { it in snapshot.tilesByLayer }.takeIf { onlySelection && it.isNotEmpty() }
		queueTextureEdits(listOf(io.github.psd2live.application.WorkspaceTextureEdit.Pack(options.arrangeByMesh, only)))
	}

	/** Turns the automatic arrangement on (the atlas packs itself on every build) or off (it keeps its layout). */
	fun setAtlasAuto(snapshot: TextureSnapshot, auto: Boolean) {
		if (snapshot.atlas.auto == auto) return
		queueTextureEdits(listOf(io.github.psd2live.application.WorkspaceTextureEdit.SetBudget(auto = auto)))
	}

	/** The atlas budget back to its defaults; nothing is sent when it already is. */
	fun resetAtlasBudget(snapshot: TextureSnapshot) {
		val defaults = io.github.psd2live.document.AtlasBudget()
		setAtlasBudget(snapshot, defaults.pageSize, defaults.maxPages, defaults.padding)
	}

	/** Texture work waiting to commit: single texture commands, or an applied session as one document batch. */
	private sealed interface TextureJob {
		class Edits(val edits: List<io.github.psd2live.application.WorkspaceTextureEdit>) : TextureJob
		class Batch(val summary: String, val operations: List<io.github.psd2live.application.WorkspaceDocumentOperation>) : TextureJob
	}

	private class QueuedTextureJob(val token: Long, val job: TextureJob, val tiles: Set<String>)

	private val textureJobs = kotlinx.coroutines.channels.Channel<QueuedTextureJob>(kotlinx.coroutines.channels.Channel.UNLIMITED)
	private val textureTokens = java.util.concurrent.atomic.AtomicLong()
	private val texturesQueued = java.util.concurrent.atomic.AtomicInteger()
	private var textureWorker: kotlinx.coroutines.Job? = null

	private fun queueTextureEdits(edits: List<io.github.psd2live.application.WorkspaceTextureEdit>) {
		if (edits.isNotEmpty()) queueTextureJob(TextureJob.Edits(edits)) { emptyMap() }
	}

	/**
	 * Queues [job] to commit after every job queued before it; [shows] gives the tiles to show, from the job's token,
	 * until its version arrives. Nothing is refused for being busy: each runs on the version the previous one left,
	 * once no other edit holds the workspace.
	 */
	private fun queueTextureJob(job: TextureJob, shows: (Long) -> Map<String, PendingTile>) {
		val token = textureTokens.incrementAndGet()
		val tiles = shows(token)
		texturesQueued.incrementAndGet()
		updateTextureWorkspace { it.copy(busy = true, error = null, pending = if (tiles.isEmpty()) it.pending else it.pending + tiles) }
		textureJobs.trySend(QueuedTextureJob(token, job, tiles.keys))
		synchronized(textureJobs) {
			if (textureWorker?.isActive != true) textureWorker = scope.launch { for (queued in textureJobs) runTextureJob(queued) }
		}
	}

	private suspend fun runTextureJob(queued: QueuedTextureJob) {
		val packing = queued.job is TextureJob.Edits && queued.job.edits.any { it is io.github.psd2live.application.WorkspaceTextureEdit.Pack }
		try {
			// Another kind of edit (a canvas gesture, a document command) finishes first; texture edits never interleave with it.
			_state.first { !it.workspaceEditBusy && !it.editorDraftBusy && !it.canvasEditBusy }
			updateState { it.copy(canvasEditBusy = true, statusText = if (packing) tr("texture.atlas.arranging") else it.statusText) }
			val backend = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
			when (val job = queued.job) {
				is TextureJob.Edits -> for (edit in job.edits) commitTextureEditNow(backend.captureTextures().state, edit)
				is TextureJob.Batch -> {
					val state = backend.captureTextures().state
					val port: io.github.psd2live.application.WorkspaceDocumentPort = backend
					val projectId = backend.captureTextures().projectId
					withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(projectId, state, MutationAuthor.USER)) {
						port.applyDocumentEdits(state, job.summary, job.operations, MutationAuthor.USER)
					}
					updateTextureWorkspace { it.copy(revision = it.revision + 1) }
				}
			}
			val afterAtlas = backend.captureTextures().atlas()
			val maxPage = (afterAtlas.pages.size - 1).coerceAtLeast(0)
			updateState { s ->
				s.copy(
					statusText = if (packing) tr("texture.atlas.arranged", afterAtlas.pages.size, afterAtlas.tiles.size) else s.statusText,
					textureWorkspace = s.textureWorkspace.copy(selectedPage = s.textureWorkspace.selectedPage.coerceIn(0, maxPage)),
				)
			}
		} catch (failure: Exception) {
			if (failure is kotlinx.coroutines.CancellationException) throw failure
			val message = if (failure is io.github.psd2live.application.WorkspaceTileCollision) tr("texture.apply.collides", failure.layerIds.size)
				else failure.message ?: tr("texture.failed")
			updateState { state ->
				state.copy(
					statusText = if (packing) message else state.statusText,
					textureWorkspace = state.textureWorkspace.copy(error = message),
				)
			}
		} finally {
			val left = texturesQueued.decrementAndGet()
			// A later job's tiles keep showing their own result; this job's show what landed (or fall back).
			updateState { s ->
				s.copy(canvasEditBusy = false, textureWorkspace = s.textureWorkspace.copy(busy = left > 0,
					pending = s.textureWorkspace.pending.filterNot { (id, tile) -> id in queued.tiles && tile.token == queued.token }))
			}
		}
	}

	/** Waits for every queued texture edit to commit; for tools and tests. */
	internal suspend fun awaitTextureEdits() {
		_state.first { !it.textureWorkspace.busy }
	}

	/** One texture command on [state] as the user, through the trusted execution context. */
	internal suspend fun commitTextureEditNow(state: String, edit: io.github.psd2live.application.WorkspaceTextureEdit):
		io.github.psd2live.application.WorkspaceTextureResult {
		val backend = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
		val port: io.github.psd2live.application.WorkspaceTexturePort = backend
		val projectId = backend.captureTextures().projectId
		val result = withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(projectId, state, MutationAuthor.USER)) {
			port.editTexture(state, edit, MutationAuthor.USER)
		}
		updateTextureWorkspace { it.copy(revision = it.revision + 1) }
		return result
	}

	/** Writes [page] of the committed atlas to [file] as the export writes it; the status bar tells how it went. */
	fun saveAtlasPage(snapshot: TextureSnapshot, page: Int, file: java.io.File) {
		scope.launch {
			try {
				withContext(Dispatchers.IO) { file.writeBytes(snapshot.pagePng(page)) }
				updateState { it.copy(statusText = tr("texture.menu.savePage.done", file.name)) }
			} catch (failure: Exception) {
				if (failure is kotlinx.coroutines.CancellationException) throw failure
				updateTextureWorkspace { it.copy(error = tr("texture.menu.savePage.failed", failure.message ?: file.name)) }
			}
		}
	}

	// -------------------------------------------------------------------------------------
	// Keyboard shortcuts
	//
	// None of these mark the project dirty — the keymap is an application preference, not project
	// content. Persistence is write-through so the state always mirrors what is on disk.
	// -------------------------------------------------------------------------------------

	/** Starts recording a replacement for the binding at [index] (use size to append). */
	fun beginKeyCapture(action: ShortcutAction, index: Int) {
		updateState { it.copy(keyCapture = KeyCapture(action, index)) }
	}

	fun cancelKeyCapture() {
		updateState { it.copy(keyCapture = null) }
	}

	/**
	 * Feeds one key event to the active capture. `Esc` abandons it; a refused chord is reported back
	 * through [KeyCapture.feedback] and recording continues.
	 */
	fun captureKeyEvent(event: KeyEvent) {
		if (_state.value.keyCapture == null) return
		if (event.key == Key.Escape) {
			cancelKeyCapture()
			return
		}
		if (isModifierKey(event.key)) return
		captureBinding(keyBindingOf(event))
	}

	/**
	 * Feeds one wheel notch or mouse button press to the active capture, as [captureKeyEvent] does a
	 * key. The settings panel forwards them from the cell being recorded.
	 */
	fun captureBinding(binding: KeyBinding) {
		val capture = _state.value.keyCapture ?: return
		val check = _state.value.keymap.validateCapture(capture.action, capture.index, binding)
		if (check != CaptureCheck.Ok) {
			updateState { it.copy(keyCapture = capture.copy(feedback = check)) }
			return
		}
		val updated = _state.value.keymap.bindingsFor(capture.action).toMutableList()
		if (capture.index < updated.size) updated[capture.index] = binding else updated.add(binding)
		applyBindings(capture.action, updated)
		cancelKeyCapture()
	}

	fun removeKeyBinding(action: ShortcutAction, index: Int) {
		val updated = _state.value.keymap.bindingsFor(action).toMutableList()
		if (index !in updated.indices) return
		updated.removeAt(index)
		applyBindings(action, updated)
		if (_state.value.keyCapture?.action == action) cancelKeyCapture()
	}

	/** Drops the override so the action falls back to whatever the active preset defines. */
	fun resetKeyBinding(action: ShortcutAction) {
		AppSettings.removeKeymapOverride(action)
		updateState { it.copy(keymap = loadPersistedKeymap()) }
	}

	fun applyKeymapPreset(preset: KeymapPreset) {
		if (_state.value.keymapPreset == preset) return
		// An override is expressed relative to a base preset, so carrying it across a switch has no
		// defined meaning. Switching is therefore a full reset of the customisations.
		AppSettings.clearKeymap()
		AppSettings.keymapPreset = preset
		updateState {
			it.copy(keymapPreset = preset, keymap = Keymap.of(preset), keyCapture = null)
		}
	}

	/** Part of "Reset Defaults": back to the shipped Photoshop table with no customisations. */
	fun resetKeymap() {
		AppSettings.clearKeymap()
		updateState {
			it.copy(keymapPreset = KeymapPreset.PHOTOSHOP, keymap = Keymap.DEFAULT, keyCapture = null)
		}
	}

	/**
	 * Writes [bindings] and refreshes the keymap. A set that matches the preset default drops the
	 * override entirely, so the row's reset button goes back to being disabled.
	 */
	private fun applyBindings(action: ShortcutAction, bindings: List<KeyBinding>) {
		val preset = _state.value.keymapPreset
		if (bindings == Keymap.of(preset).bindingsFor(action)) AppSettings.removeKeymapOverride(action)
		else AppSettings.putKeymapOverride(action, bindings)
		updateState { it.copy(keymap = loadPersistedKeymap()) }
	}


	/** Shows workspace [id]; asking for any workspace leaves the start page, the one already active included. */
	fun setActiveWorkspace(id: String) {
		leaveStartPage()
        if (_state.value.workspaceEditBusy) return
		val before = _state.value
		if (before.activeWorkspaceId == id || before.workspaces.none { it.id == id }) return
		// The workspace being left keeps the camera its canvases show, even one not written yet.
		val cameras = takePendingCameras(before, before.activeWorkspace.id)
		var changed = false
		updateState { current ->
			val target = current.workspaces.firstOrNull { it.id == id } ?: return@updateState current
			if (current.activeWorkspaceId == id) current
			else {
				changed = true
				if (target.canvases.none { it.mode == CanvasMode.PREVIEW && it.id !in target.hiddenModules }) {
					pointerActive = false
					stopProcessMotion()
				}
                current.withPendingCameras(current.activeWorkspace.id, cameras).copy(activeWorkspaceId = id)
			}
		}
		if (changed && _state.value.previewLive) ensureSdkSessionLoaded()
	}

	/**
	 * A new workspace starts from [preset]'s canvases and arrangement. The name stays blank (it
	 * follows the preset's localized title) unless another workspace already shows that title.
	 */
	fun addWorkspace(preset: WorkspacePreset = WorkspacePreset.EDIT): String {
		val current = _state.value
		val title = preset.title()
		val taken = current.workspaces.map { it.displayName() }.toSet()
		val name = if (title !in taken) "" else
			generateSequence(2) { it + 1 }.map { "$title $it" }.first { it !in taken }
		val workspace = presetEditorWorkspace(java.util.UUID.randomUUID().toString(), preset, name)
		updateState { it.copy(workspaces = it.workspaces + workspace) }
		// Switching syncs the panel toggles and the preview session, and marks the change itself.
		setActiveWorkspace(workspace.id)
		return workspace.id
	}

	/** Shows a workspace of [preset]: the first one the user already has, else a new one. */
	fun openWorkspacePreset(preset: WorkspacePreset) {
		val existing = _state.value.workspaces.firstOrNull { it.preset == preset }
		if (existing != null) setActiveWorkspace(existing.id) else addWorkspace(preset)
	}

	/** Copies layout, panel visibility and canvases into a new workspace. */
	fun duplicateWorkspace(id: String = _state.value.activeWorkspace.id): String {
		leaveStartPage()
		val source = _state.value.workspaces.firstOrNull { it.id == id } ?: return addWorkspace()
		val workspace = source.copy(
			id = java.util.UUID.randomUUID().toString(),
			name = tr("workspace.copy", source.displayName()),
			placeModules = emptyList(),
		)
		updateState { it.copy(workspaces = it.workspaces + workspace, activeWorkspaceId = workspace.id) }
        persistAuthoredPose()
		return workspace.id
	}

	fun closeWorkspace(id: String) = closeWorkspaces(listOf(id))

	/** Closes every workspace but [id]. */
	fun closeOtherWorkspaces(id: String) =
		closeWorkspaces(_state.value.workspaces.map { it.id }.filter { it != id })

	/** Closes the workspaces after [id] in strip order. */
	fun closeWorkspacesToRight(id: String) {
		val ids = _state.value.workspaces.map { it.id }
		val index = ids.indexOf(id)
		if (index >= 0) closeWorkspaces(ids.drop(index + 1))
	}

	/** Closes [ids], always keeping at least one workspace open. */
	fun closeWorkspaces(ids: Collection<String>) {
		val current = _state.value
		val closing = current.workspaces.filter { it.id in ids }
		if (closing.isEmpty()) return
		if (closing.size >= current.workspaces.size) {
			updateState { it.copy(statusText = tr("status.workspaceLast")) }
			return
		}
		// The skeleton belongs to the project, not the canvas: an edit open on a closing canvas is kept.
		val closingIds = closing.map { it.id }.toSet()
		synchronized(canvasEditors) { canvasEditors.filterKeys { it.first in closingIds } }.forEach { (key, editor) ->
			editor.commitSkeletonDraft()
			synchronized(canvasEditors) { canvasEditors.remove(key) }?.resetPaintSession()
		}
		val remaining = current.workspaces.filterNot { it.id in closingIds }
		val next = if (current.activeWorkspaceId !in closingIds) remaining.first { it.id == current.activeWorkspaceId } else {
			// The nearest open workspace before the active one, else the first after it.
			val index = current.workspaces.indexOfFirst { it.id == current.activeWorkspaceId }
			current.workspaces.take(index).lastOrNull { it.id !in closingIds }
				?: current.workspaces.drop(index + 1).firstOrNull { it.id !in closingIds }
				?: remaining.first()
		}
		updateState {
			it.copy(
				workspaces = remaining,
				activeWorkspaceId = next.id,
				statusText = if (closing.size == 1) tr("status.workspaceClosed", closing.single().displayName())
				else tr("status.workspacesClosed", closing.size),
			)
		}
		if (_state.value.previewLive) ensureSdkSessionLoaded()
		else {
			pointerActive = false
			stopProcessMotion()
		}
	}

	/** Moves workspace [id] to [toIndex] in the strip; the active workspace stays active. */
	fun moveWorkspace(id: String, toIndex: Int) {
		var changed = false
		updateState { current ->
			val from = current.workspaces.indexOfFirst { it.id == id }
			val to = toIndex.coerceIn(0, current.workspaces.lastIndex)
			if (from < 0 || from == to) current
			else {
				changed = true
				val reordered = current.workspaces.toMutableList()
				reordered.add(to, reordered.removeAt(from))
				current.copy(workspaces = reordered)
			}
		}
	}

	fun renameWorkspace(id: String, name: String) {
		val trimmed = name.trim()
		var changed = false
		updateState { current ->
			val target = current.workspaces.firstOrNull { it.id == id } ?: return@updateState current
			if (target.name == trimmed) current
			else {
				changed = true
				current.updateWorkspace(id) { it.copy(name = trimmed) }
			}
		}
	}

	fun cycleWorkspace(delta: Int) {
		val workspaces = _state.value.workspaces
		if (workspaces.size < 2) return
		val index = workspaces.indexOfFirst { it.id == _state.value.activeWorkspaceId }.coerceAtLeast(0)
		val next = ((index + delta) % workspaces.size + workspaces.size) % workspaces.size
		setActiveWorkspace(workspaces[next].id)
	}

	fun activateWorkspaceByIndex(index: Int) {
		_state.value.workspaces.getOrNull(index)?.let { setActiveWorkspace(it.id) }
	}

	fun focusCanvas(canvasId: String) {
		updateState { current ->
			val workspace = current.activeWorkspace
			if (workspace.activeCanvasId == canvasId || workspace.canvases.none { it.id == canvasId }) current
			else current.updateActiveWorkspace { it.copy(activeCanvasId = canvasId) }
		}
	}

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

	private fun PSD2LiveState.withLog(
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

	/** Last plain click. Shift-range stays anchored here until the next replace or toggle. */
	private var selectionAnchorId: String? = null

	internal fun noteSelectionAnchor(layerId: String?) {
		selectionAnchorId = layerId
	}

	/** Plain click replaces, Shift extends, Alt removes the focused canvas's layer set. */
	fun selectLayer(layerId: String?, additive: Boolean = false, subtractive: Boolean = false) {
		if (layerId != null && tryApplyClipMaskPick(layerId)) return
		updateState { current ->
			val previous = LinkedHashSet(current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) })
			val selected = when {
				layerId == null -> LinkedHashSet()
				subtractive -> LinkedHashSet(previous.filter { it != layerId })
				additive -> LinkedHashSet(previous).apply { add(layerId) }
				else -> LinkedHashSet<String>().apply { add(layerId) }
			}
			current.copy(
				selectedReferenceId = null,
				selectedLayerId = if (subtractive) current.selectedLayerId?.takeIf { it in selected }
					?: selected.lastOrNull() else layerId,
				selectedLayerIds = selected,
				selectedDeformerId = if (selected.isNotEmpty()) null else current.selectedDeformerId,
			)
		}
		when {
			layerId == null && !additive && !subtractive -> selectionAnchorId = null
			!additive && !subtractive -> selectionAnchorId = layerId
			additive && layerId != null -> selectionAnchorId = layerId
			subtractive && selectionAnchorId == layerId -> selectionAnchorId = _state.value.selectedLayerId
		}
	}

	/** Selects [layerIds] at once, as a marquee does: they replace the selection unless [additive]. */
	fun selectLayers(layerIds: Collection<String>, additive: Boolean = false) {
		if (layerIds.isEmpty()) {
			if (!additive) selectLayer(null)
			return
		}
		updateState { current ->
			val selected = LinkedHashSet<String>()
			if (additive) selected += current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }
			selected += layerIds
			current.copy(selectedLayerId = layerIds.last(), selectedLayerIds = selected, selectedDeformerId = null)
		}
		selectionAnchorId = layerIds.last()
	}

	/** Takes [layerIds] out of the selection, as an Alt box does. */
	fun deselectLayers(layerIds: Collection<String>) {
		val removed = layerIds.toSet()
		if (removed.isEmpty()) return
		updateState { current ->
			val selected = LinkedHashSet(current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }.filter { it !in removed })
			current.copy(selectedLayerId = current.selectedLayerId?.takeIf { it in selected } ?: selected.lastOrNull(), selectedLayerIds = selected)
		}
		if (selectionAnchorId in removed) selectionAnchorId = _state.value.selectedLayerId
	}

	fun beginClipMaskPick(sourceDrawableId: String) {
		val current = _state.value
		val valid = current.previewModel?.rig?.puppet?.drawables?.any { it.id.raw == sourceDrawableId } == true
		if (!valid) return
		updateState {
			it.copy(
				clipMaskPickSourceId = if (it.clipMaskPickSourceId == sourceDrawableId) null else sourceDrawableId,
				statusText = if (it.clipMaskPickSourceId == sourceDrawableId) tr("inspector.clipPickCancelled") else tr("inspector.clipPickPrompt"),
			)
		}
	}

	/** Consumes a layer selection while the Inspector is waiting for a clipping-mask target. */
	internal fun tryApplyClipMaskPick(layerId: String): Boolean {
		val current = _state.value
		val sourceId = current.clipMaskPickSourceId ?: return false
		val preview = current.previewModel ?: return false
		val pickedId = preview.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == layerId }?.key ?: layerId
		val source = preview.rig.puppet.drawables.firstOrNull { it.id.raw == sourceId }
		val picked = preview.rig.puppet.drawables.firstOrNull { it.id.raw == pickedId }
		if (source == null) {
			updateState { it.copy(clipMaskPickSourceId = null) }
			return false
		}
		if (picked == null || picked.id == source.id) {
			updateState { it.copy(statusText = tr("inspector.clipPickInvalid")) }
			return true
		}
		val masks = (preview.rig.authoredMasksOf(source).maskedBy + picked.id).distinct()
		updateState { it.copy(clipMaskPickSourceId = null, statusText = tr("inspector.clipPickApplied", picked.name)) }
		applyRigStaticNow("mesh", sourceId, "masked_by" to kotlinx.serialization.json.JsonArray(masks.map { kotlinx.serialization.json.JsonPrimitive(it.raw) }))
		return true
	}

	/**
	 * Selects every layer from the anchor through [clickedId] in [orderedLayerIds].
	 * The anchor stays put, and [clickedId] becomes the primary item.
	 */
	fun selectLayerRange(orderedLayerIds: List<String>, clickedId: String) {
		val anchor = selectionAnchorId ?: _state.value.selectedLayerId
		val range = layerSelectionRange(orderedLayerIds, anchor, clickedId)
		updateState { current ->
			current.copy(
				selectedLayerId = clickedId,
				selectedLayerIds = range.toCollection(LinkedHashSet()),
				selectedDeformerId = null,
			)
		}
	}

	/** Ctrl-click: add the layer, or drop it when it is already selected. */
	fun toggleLayerSelection(layerId: String) {
		val selected = _state.value.selectedLayerIds.ifEmpty { setOfNotNull(_state.value.selectedLayerId) }
		if (layerId in selected) selectLayer(layerId, subtractive = true)
		else selectLayer(layerId, additive = true)
	}

	private fun selectOnCanvas(workspaceId: String, canvasId: String, mode: CanvasMode, layerId: String?) {
		updateCanvasPresentation(workspaceId, canvasId, mode) {
			it.copy(
				selectedLayerId = layerId,
				selectedLayerIds = setOfNotNull(layerId),
				selectedDeformerId = if (layerId != null) null else it.selectedDeformerId,
			)
		}
	}

	fun selectDeformer(deformerId: String?) {
		updateState {
			it.copy(
				selectedDeformerId = deformerId,
				selectedLayerId = if (deformerId != null) null else it.selectedLayerId,
				selectedLayerIds = if (deformerId != null) emptySet() else it.selectedLayerIds,
			)
		}
	}

	fun setAutoDetectMeshSplitsOnImport(enabled: Boolean) = setPromptEnabled(AppPrompt.MESH_SPLITS_ON_IMPORT, enabled)

	fun setHoveredItem(layerId: String?, deformerId: String?) {
		val changed = liveHoverChannel.update(layerId, deformerId)
		if (compositorActiveCheck()) {
			if (changed) io.github.psd2live.render.SkiaGpu.requestAllRedraws()
			val current = _state.value
			if (current.hoveredLayerId != null || current.hoveredDeformerId != null) {
				updateState {
					if (it.hoveredLayerId == null && it.hoveredDeformerId == null) it
					else it.copy(hoveredLayerId = null, hoveredDeformerId = null)
				}
			}
			return
		}
		updateState {
			if (it.hoveredLayerId == layerId && it.hoveredDeformerId == deformerId) it
			else it.copy(hoveredLayerId = layerId, hoveredDeformerId = deformerId)
		}
	}

	fun setDeformerVisibility(deformerId: String, visible: Boolean) =
		editCanvasVisibility(io.github.psd2live.application.CanvasVisibilityIntent.Deformers(mapOf(deformerId to visible)))

	fun toggleLayerVisibility(layerId: String) {
		val current = _state.value.isLayerVisible(layerId)
		setLayerVisibility(layerId, !current)
	}

	fun setLayerVisibility(layerId: String, visible: Boolean) =
		editCanvasVisibility(io.github.psd2live.application.CanvasVisibilityIntent.Layers(mapOf(layerId to visible)))

	fun setAllLayersVisibility(visible: Boolean) {
		if (_state.value.analysis == null) return
		editCanvasVisibility(io.github.psd2live.application.CanvasVisibilityIntent.AllLayers(visible))
	}

	fun invertLayerVisibility() {
		if (_state.value.analysis == null) return
		editCanvasVisibility(io.github.psd2live.application.CanvasVisibilityIntent.InvertLayers)
	}

	fun isolateLayer(layerId: String) {
		if (_state.value.analysis == null) return
		editCanvasVisibility(io.github.psd2live.application.CanvasVisibilityIntent.ToggleSolo(layerId))
	}

	/** The focused canvas session's visibility goes through the same processor and CAS as canvas_visibility. */
	private fun editCanvasVisibility(intent: io.github.psd2live.application.CanvasVisibilityIntent) {
		val current = _state.value
		val address = io.github.psd2live.application.CanvasAddress(current.activeWorkspace.id, current.activeCanvas.id,
			current.activeCanvas.mode.canvasViewMode())
		val port: io.github.psd2live.application.WorkspaceCanvasVisibilityPort? = workspaceBackend
		val state = currentWorkspaceState()
		if (port != null && state != null) {
			try { port.editCanvasVisibility(state, address, intent) }
			catch (failure: Exception) { setErrorMessage(failure.message) }
			return
		}
		// Without a loaded workspace there is no CAS; the same processor edits this session directly.
		val scope = current.previewModel?.let { io.github.psd2live.application.CanvasVisibilityScope.of(it) }
		val next = try {
			io.github.psd2live.application.CanvasVisibilityProcessor.apply(CanvasPresentation.capture(current).canvasVisibility(), intent, scope)
		} catch (failure: IllegalArgumentException) { setErrorMessage(failure.message); return }
		updateState {
			it.copy(layerVisibility = next.layers, deformerVisibility = next.deformers, isolatedLayerId = next.isolatedLayerId,
				isolationSnapshot = next.isolationSnapshot, statusText = tr("status.visibilityChanged"))
		}
	}

	/**
	 * Layers a command just created become visible on the edit canvas that asked for them, through the same
	 * auxiliary CAS as the eye, on the state that command committed. A newer edit or a closed canvas skips it.
	 * Returns the state to continue from, since a reveal publishes a new one.
	 */
	private fun revealCanvasLayers(state: String?, workspaceId: String, canvasId: String, layerIds: Collection<String>): String? {
		val port: io.github.psd2live.application.WorkspaceCanvasVisibilityPort = workspaceBackend ?: return state
		if (state == null || layerIds.isEmpty()) return state
		val address = io.github.psd2live.application.CanvasAddress(workspaceId, canvasId, CanvasMode.EDIT.canvasViewMode())
		return try { port.editCanvasVisibility(state, address, io.github.psd2live.application.CanvasVisibilityIntent.Layers(layerIds.associateWith { true })).state }
		catch (_: IllegalStateException) { state } catch (_: IllegalArgumentException) { state }
	}

	/** Projects a committed canvas record into its own session; other canvases and the document stay as they are. */
	internal fun applyCanvasVisibility(expected: PSD2LiveState, address: io.github.psd2live.application.CanvasAddress,
	                                   value: io.github.psd2live.application.CanvasVisibility, changed: Boolean) = synchronized(stateLock) {
		val current = _state.value
		check(current.projectId == expected.projectId && current.projectOpenGeneration == expected.projectOpenGeneration) {
			"Workspace changed while canvas visibility was being prepared"
		}
		val mode = if (address.mode == io.github.psd2live.application.CanvasViewMode.EDIT) CanvasMode.EDIT else CanvasMode.PREVIEW
		updateCanvasPresentation(address.workspaceId, address.canvasId, mode) {
			it.copy(layerVisibility = value.layers, deformerVisibility = value.deformers,
				isolatedLayerId = value.isolatedLayerId, isolationSnapshot = value.isolationSnapshot)
		}
		if (changed) updateState {
			it.copy(statusText = tr("status.visibilityChanged"), projectDirty = it.projectDirty || it.analysis != null,
				projectEditVersion = it.projectEditVersion + 1, projectAuxiliaryVersion = it.projectAuxiliaryVersion + 1)
		}
	}

	fun deleteLayer(layerId: String) {
		if (workspaceBackend != null) {
            val port: io.github.psd2live.application.WorkspaceSourcePort = requireNotNull(workspaceBackend)
            runWorkspaceCommand { state -> port.deleteLayer(layerId, state) }
            return
        }
		val analysis = _state.value.analysis
		val layerName = analysis?.layers?.firstOrNull { it.source.id.raw == layerId }?.source?.name ?: layerId
		updateState { current ->
			current.copy(
				deletedLayerIds = current.deletedLayerIds + layerId,
				selectedLayerId = if (current.selectedLayerId == layerId) null else current.selectedLayerId,
				statusText = tr("status.layerDeleted", layerName),
			)
		}
		schedulePreviewRebuild()
	    editorChanged()
	}

	fun restoreAllDeletedLayers() {
		if (workspaceBackend != null) {
            val port: io.github.psd2live.application.WorkspaceSourcePort = requireNotNull(workspaceBackend)
            runWorkspaceCommand { state -> port.restoreDeletedLayers(null, state) }
            return
        }
		updateState { current ->
			current.copy(
				deletedLayerIds = emptySet(),
				statusText = tr("status.allLayersRestored"),
			)
		}
		schedulePreviewRebuild()
	    editorChanged()
	}

    private fun meshSettingFields(settings: MeshSettings) = kotlinx.serialization.json.buildJsonObject {
        put("outerMargin", settings.outerMargin); put("edgeMode", settings.edgeMode.name); put("edgeWidth", settings.edgeWidth)
        put("maxEdgeDistance", settings.maxEdgeDistance); put("interiorDensity", settings.interiorDensity)
        put("fillAlgorithm", settings.fillAlgorithm.name); put("suppressBoundaryDiagonals", settings.suppressBoundaryDiagonals)
        put("fillParameters", io.github.psd2live.document.WorkspaceSettingsCodec.encodeFillParameters(settings.fillParameters))
        put("wrap", settings.wrap)
        settings.alphaCoverage?.let { put("alphaCoverage", it) }
        settings.alphaThreshold?.let { put("alphaThreshold", it) }
    }

    private fun runWorkspaceCommand(after: suspend () -> Unit = {}, onFinished: () -> Unit = {}, action: suspend (String) -> WorkspaceMutationResult) {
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
    internal var pendingSkeletonReparent by mutableStateOf<SkeletonReparent?>(null)
        private set

    internal fun resolveSkeletonReparent(apply: Boolean) {
        val change = pendingSkeletonReparent ?: return
        pendingSkeletonReparent = null
        if (apply && change.state == currentWorkspaceState()) commitReparent(change.child, change.parent)
    }

    fun reparentItem(childId: String, newParentId: String?) {
        val rig = _state.value.previewModel?.rig ?: return
        if (rig.skeletonBinding?.meshes?.containsKey(childId) == true ||
            rig.skeletonBinding?.bones?.any { it.deformer?.raw == childId } == true) {
            pendingSkeletonReparent = SkeletonReparent(childId, newParentId, currentWorkspaceState() ?: return)
        } else commitReparent(childId, newParentId)
    }

	private fun commitReparent(childId: String, newParentId: String?) {
		val puppet = _state.value.previewModel?.rig?.puppet ?: return
		val edit = try { io.github.psd2live.application.WorkspaceHierarchyEdits.reparent(puppet, childId, newParentId) }
			catch (failure: IllegalArgumentException) { setErrorMessage(failure.message); return }
		if (edit == null) return
		val port: io.github.psd2live.application.WorkspaceRigPort = workspaceBackend ?: return
		runWorkspaceCommand(after = { updateState { it.copy(statusText = tr("status.hierarchyUpdated")) } }) { state ->
			port.authorRig(state, io.github.psd2live.application.WorkspaceHierarchyEdits.journal(edit), MutationAuthor.USER)
		}
	}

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
				queueTextureEdits(listOf(io.github.psd2live.application.WorkspaceTextureEdit.ReplaceImage(intent.layerId,
					io.github.psd2live.application.WorkspaceTextureImage.File(file.toPath().toAbsolutePath()), options.replaceFit, options.replaceRebuildMesh)))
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
				importCmo3(action.file.toPath(), io.github.psd2live.core.Cmo3ImportMode.NEW)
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

    private val materials by lazy {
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
		selectionAnchorId = null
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

	fun deleteMaterials(ids: Collection<String>) = materials.deleteMaterials(ids)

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

	/** Opens the unified Texture Upscaling / Asset Bridge workspace tab prefilled with [enhanceScope]. */
	fun openTextureEnhance(
		enhanceScope: io.github.psd2live.application.assetbridge.EnhanceScope =
			io.github.psd2live.application.assetbridge.EnhanceScope.AllBitmapLayers,
	) {
		val current = _state.value
		val (layoutState, extraTags) = TextureEnhanceController.layoutStateFromUi(current) ?: return
		val curUi = textureEnhance.uiState.value
		if (!curUi.runtimeInstalling && curUi.stage != TextureEnhanceStage.RUNNING) {
			textureEnhance.openSession(layoutState, extraTags, enhanceScope)
		}
		showPage(AppPage.TEXTURE_ENHANCE, TEXTURE_ENHANCE_CONTENT)
	}

	/** Cancels any running enhancement/install and closes the Texture Upscaling tab. */
	fun dismissTextureEnhance() {
		textureEnhance.cancelRun()
		textureEnhance.cancelInstall()
		closePage(AppPage.TEXTURE_ENHANCE)
		updateState { it.copy(focusCanvasRequest = it.focusCanvasRequest + 1) }
	}

	/** Commits approved enhanced textures in one atomic undoable workspace batch. */
	fun applyTextureEnhance(onDone: (Result<Unit>) -> Unit = {}) {
		scope.launch {
			val backend = workspaceBackend
			if (backend == null) {
				onDone(Result.failure(IllegalStateException("Project workspace unavailable")))
				return@launch
			}
			_state.first { !it.workspaceEditBusy && !it.editorDraftBusy && !it.canvasEditBusy }
			updateState { it.copy(canvasEditBusy = true) }
			try {
				val view = backend.captureTextures()
				val port: io.github.psd2live.application.WorkspaceDocumentPort = backend
				val count = textureEnhance.uiState.value.approvedResults.size
				val summary = tr("enhance.commit.summary", count)
				val result = withContext(
					Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
						view.projectId,
						view.state,
						MutationAuthor.USER,
					),
				) {
					textureEnhance.commitApproved(
						documentPort = port,
						documentState = view.state,
						summary = summary,
						fit = _state.value.textureWorkspace.replaceFit,
						author = MutationAuthor.USER,
					)
				}
				result.fold(
					onSuccess = {
						updateTextureWorkspace { it.copy(revision = it.revision + 1) }
						closePage(AppPage.TEXTURE_ENHANCE)
						updateState {
							it.copy(
								statusText = summary,
								focusCanvasRequest = it.focusCanvasRequest + 1,
							)
						}
						onDone(Result.success(Unit))
					},
					onFailure = { err ->
						onDone(Result.failure(err))
					},
				)
			} catch (cancel: kotlinx.coroutines.CancellationException) {
				throw cancel
			} catch (e: Exception) {
				onDone(Result.failure(e))
			} finally {
				updateState { it.copy(canvasEditBusy = false) }
			}
		}
	}

	fun placeMaterial(id: String, x: Float? = null, y: Float? = null, reference: Boolean? = null) = materials.placeMaterial(id, x, y, reference)

	fun markMaterialsReference(ids: Collection<String>, reference: Boolean) = materials.markMaterialsReference(ids, reference)

	fun replaceLayerWithMaterial(layerId: String, materialId: String) = materials.replaceLayerWithMaterial(layerId, materialId)

	fun openMaterialEditor(id: String) = materials.openMaterialEditor(id)

	fun closeMaterialEditor() = materials.closeMaterialEditor()

	fun showInMaterialEditor(id: String) = materials.showInMaterialEditor(id)

	fun paintMaterial(id: String, request: kotlinx.serialization.json.JsonObject) = materials.paintMaterial(id, request)

	internal fun adjustMaterial(id: String, adjustment: io.github.psd2live.application.WorkspaceMaterialPixels.Adjustment) = materials.adjustMaterial(id, adjustment)

	fun unlinkMaterials(layerIds: Collection<String>) = materials.unlinkMaterials(layerIds)

	fun adoptLayerMaterials() = materials.adoptLayerMaterials()

	fun generateLayout(refresh: Boolean = true) = materials.generateLayout(refresh)

	private fun strings(values: Collection<String>) = kotlinx.serialization.json.JsonArray(values.map { kotlinx.serialization.json.JsonPrimitive(it) })

	/** A new empty project to place materials on before generating; the Layout workspace shows it. */
	fun createLayoutProject(width: Int, height: Int) {
		val workspace = workspaceBackend ?: return
		withSavedChanges {
			scope.launch {
				try {
					workspace.createLayoutProject(width, height, discardUnsaved = true)
					leaveStartPage()
					openWorkspacePreset(WorkspacePreset.LAYOUT)
				} catch (failure: Exception) {
					if (failure is kotlinx.coroutines.CancellationException) throw failure
					setErrorMessage(failure.message)
				}
			}
		}
	}

	/** Writes material folder [folderId] to [path] as a PSD. */
	fun exportMaterialFolder(folderId: String, path: java.nio.file.Path) {
		val queries = (workspaceBackend as? io.github.psd2live.application.WorkspaceReadPort)?.captureQueries() ?: return
		val layout = queries.layoutState() ?: return
		scope.launch {
			try {
				val (bytes, count) = kotlinx.coroutines.withContext(Dispatchers.Default) { io.github.psd2live.application.WorkspaceMaterialQueries.psd(layout, folderId) }
				kotlinx.coroutines.withContext(Dispatchers.IO) { java.nio.file.Files.write(path, bytes) }
				setStatusText(tr("materials.exported", count, path.fileName.toString()))
			} catch (failure: Exception) {
				if (failure is kotlinx.coroutines.CancellationException) throw failure
				setErrorMessage(failure.message)
			}
		}
	}

	/** Sets, adds or removes semantic tags on [layerIds]: the same `layer_tag` edit MCP makes. */
	fun tagLayers(layerIds: List<String>, set: Set<String>? = null, add: Set<String> = emptySet(), remove: Set<String> = emptySet()) {
		if (layerIds.isEmpty() || (set == null && add.isEmpty() && remove.isEmpty())) return
		val workspace = workspaceBackend?.takeUnless { editorSessions.anyOpen } ?: return
		val port: io.github.psd2live.application.WorkspaceDocumentPort = workspace
		fun strings(values: Collection<String>) = kotlinx.serialization.json.JsonArray(values.map { kotlinx.serialization.json.JsonPrimitive(it) })
		runWorkspaceCommand { state -> port.applyDocumentEdits(state, tr("layers.tags.summary", layerIds.size), listOf(
			io.github.psd2live.application.WorkspaceDocumentOperation(io.github.psd2live.application.WorkspaceLayoutEdits.TAG,
				kotlinx.serialization.json.buildJsonObject {
					put("layer_ids", strings(layerIds))
					if (set != null) put("set", strings(set))
					if (add.isNotEmpty()) put("add", strings(add))
					if (remove.isNotEmpty()) put("remove", strings(remove))
				})), MutationAuthor.USER) }
	}

	/**
	 * The selected layers the stack can move and that can be kept as reference: every layer before the first
	 * generation, the layers placed since, the reference layers.
	 */
	fun reorderableSelection(state: PSD2LiveState = _state.value): List<String> {
		val generation = state.layout.generation
		return (listOfNotNull(state.selectedLayerId) + state.selectedLayerIds).distinct()
			.filter { !generation.generated || it in generation.pendingLayerIds || it in state.layout.referenceLayerIds }
	}

	/**
	 * The complete selection when every member can change reference type, otherwise none.
     * A generated source layer must not silently disappear from a mixed conversion.
	 */
	fun referenceSelection(state: PSD2LiveState = _state.value): List<String> {
		val conversion = state.referenceSelectionConversion()
		return if (conversion.enabled) conversion.layerIds else emptyList()
	}

	/** Keeps [layerIds] as reference layers or gives them back to the model (`layer_mark_reference`). */
	fun markLayersReference(layerIds: Collection<String>, reference: Boolean) {
		if (layerIds.isEmpty()) return
		layoutEdit(tr(if (reference) "layers.reference.marked" else "layers.reference.unmarked", layerIds.size),
			io.github.psd2live.application.WorkspaceLayoutEdits.MARK_REFERENCE,
			kotlinx.serialization.json.buildJsonObject { put("layer_ids", strings(layerIds)); put("reference", reference) })
	}

	/**
	 * Toggles the selected layers between reference and model: all of them back to the model when every one is a
	 * reference, else all of them to reference. False when any member cannot change.
	 */
	fun toggleSelectedLayersReference(): Boolean {
		val conversion = _state.value.referenceSelectionConversion()
		if (!conversion.enabled) return false
		markLayersReference(conversion.layerIds, conversion.toReference)
		return true
	}

	/** Moves the selected layers in the stack ([to]: front, forward, backward, back) with `layer_reorder`; false when none can move. */
	fun reorderSelectedLayers(to: String): Boolean {
		val ids = reorderableSelection()
		if (ids.isEmpty()) return false
		layoutEdit(tr("layers.reorder.summary", ids.size), io.github.psd2live.application.WorkspaceLayoutEdits.REORDER,
			kotlinx.serialization.json.buildJsonObject { put("layer_ids", strings(ids)); put("to", to) })
		return true
	}

	/** A layer's variant (none, toggle, switch): the same `layer_set_variant` edit MCP makes. */
	fun setLayerVariant(layerId: String, variant: io.github.psd2live.core.LayerVariant) {
		val workspace = workspaceBackend?.takeUnless { editorSessions.anyOpen } ?: return
		val port: io.github.psd2live.application.WorkspaceDocumentPort = workspace
		runWorkspaceCommand { state -> port.applyDocumentEdits(state, tr("layers.variant.summary"), listOf(
			io.github.psd2live.application.WorkspaceDocumentOperation(io.github.psd2live.application.WorkspaceLayoutEdits.VARIANT,
				kotlinx.serialization.json.buildJsonObject {
					put("layer_id", layerId)
					put("variant", when (variant.type) { LayerType.PRESET -> "none"; LayerType.TOGGLE -> "toggle"; LayerType.SWITCH -> "switch" })
					if (variant.type != LayerType.PRESET) { put("parameter", variant.parameter); put("switch_id", variant.switchId) }
				})), MutationAuthor.USER) }
	}

	/** Rebuilds [layerId]'s meshes from its current pixels, migrating their bindings (`layer_mesh_rebuild`). */
	fun rebuildLayerMesh(layerId: String) {
		val workspace = workspaceBackend?.takeUnless { editorSessions.anyOpen } ?: return
		val port: io.github.psd2live.application.WorkspaceDocumentPort = workspace
		val name = _state.value.analysis?.source?.layers?.firstOrNull { it.id.raw == layerId }?.name ?: layerId
		runWorkspaceCommand { state -> port.applyDocumentEdits(state, tr("mesh.rebuild.summary", name), listOf(
			io.github.psd2live.application.WorkspaceDocumentOperation(io.github.psd2live.application.WorkspaceRasterEdits.REBUILD_MESH,
				kotlinx.serialization.json.buildJsonObject { put("layer_id", layerId) })), MutationAuthor.USER) }
	}

	/** Commits an ArtMesh Bezier split session into multiple ArtMeshes in one atomic history step. */
	fun commitArtMeshSplit(
		layerId: String,
		curves: List<io.github.psd2live.core.SplitCutCurve>,
		names: List<String>,
		rebuildMode: io.github.psd2live.core.SplitMeshRebuildMode,
		onCommitted: () -> Unit = {},
	) {
		val workspace = workspaceBackend?.takeUnless { editorSessions.anyOpen } ?: return
		val port: io.github.psd2live.application.WorkspaceDocumentPort = workspace
		val layerName = _state.value.analysis?.source?.layers?.firstOrNull { it.id.raw == layerId }?.name ?: layerId
		val req = kotlinx.serialization.json.buildJsonObject {
			put("layer_id", kotlinx.serialization.json.JsonPrimitive(layerId))
			put("curves", kotlinx.serialization.json.JsonArray(curves.map { it.toJson() }))
			put("names", kotlinx.serialization.json.JsonArray(names.map { kotlinx.serialization.json.JsonPrimitive(it) }))
			put("rebuild_mode", kotlinx.serialization.json.JsonPrimitive(rebuildMode.jsonName))
		}
		runWorkspaceCommand(after = { onCommitted() }) { state ->
			port.applyDocumentEdits(
				state,
				tr("editor.split.commitSummary", layerName, names.size),
				listOf(io.github.psd2live.application.WorkspaceDocumentOperation("source_split_curves", req)),
				MutationAuthor.USER,
			)
		}
	}

	fun setLayerDrawOrder(targetId: String, order: Float) {
		changeLayerDrawOrder(targetId, order)
	}

	fun resetLayerDrawOrder(targetId: String) {
		changeLayerDrawOrder(targetId, null)
	}

    private fun changeLayerDrawOrder(targetId: String, order: Float?) {
        val request = io.github.psd2live.application.WorkspaceDrawOrderEdits.request(targetId, order)
        workspaceBackend?.takeUnless { editorSessions.anyOpen }?.let { workspace ->
            val port: io.github.psd2live.application.WorkspaceDocumentPort = workspace
            runWorkspaceCommand { state -> port.applyDocumentEdits(state, "Updated drawing order", listOf(
                io.github.psd2live.application.WorkspaceDocumentOperation(io.github.psd2live.application.WorkspaceDrawOrderEdits.OP, request)), MutationAuthor.USER) }
            return
        }
        val current = _state.value
        val model = current.previewModel ?: return
        val candidate = try { io.github.psd2live.application.WorkspaceDrawOrderEdits.apply(WorkspaceStateCodec.document(current), model, request) }
            catch (failure: Exception) { setErrorMessage(failure.message ?: "Invalid drawing order"); return }
        val orders = candidate.settings.getValue("drawOrderOverrides").jsonObject.mapValues { it.value.jsonPrimitive.float }
        if (orders == current.drawOrderOverrides) return
        updateState { it.copy(drawOrderOverrides = orders, projectDirty = true) }
        editorChanged("Updated drawing order")
    }

    /** Hit area edits from the inspector and the hierarchy menu: the document operations MCP's hit_area_* run. */
    private fun editHitAreas(operations: List<io.github.psd2live.application.WorkspaceDocumentOperation>) {
        if (operations.isEmpty()) return
        workspaceBackend?.takeUnless { editorSessions.anyOpen }?.let { workspace ->
            val port: io.github.psd2live.application.WorkspaceDocumentPort = workspace
            runWorkspaceCommand { state -> port.applyDocumentEdits(state, "Updated hit areas", operations, MutationAuthor.USER) }
            return
        }
        val current = _state.value
        val model = current.previewModel ?: return
        val candidate = try {
            operations.fold(WorkspaceStateCodec.document(current)) { document, operation ->
                io.github.psd2live.application.WorkspaceHitAreaEdits.apply(operation, document, model)
            }
        } catch (failure: Exception) { setErrorMessage(failure.message ?: "Invalid hit area"); return }
        if (candidate.rigEdits.hitAreas == current.rigEdits.hitAreas) return
        updateState { it.copy(rigEdits = it.rigEdits.copy(hitAreas = candidate.rigEdits.hitAreas), projectDirty = true) }
        editorChanged("Updated hit areas")
    }

    private fun hitAreaOperation(operation: String, request: kotlinx.serialization.json.JsonObject) =
        io.github.psd2live.application.WorkspaceDocumentOperation(operation, request)

    /** [meshId] in hit area [areaId] alone, or in none: the inspector's choice. */
    fun assignMeshHitArea(meshId: String, areaId: String?) {
        val edits = io.github.psd2live.application.WorkspaceHitAreaEdits
        editHitAreas(_state.value.rigEdits.hitAreas.mapNotNull { area ->
            val member = meshId in area.meshes
            when {
                area.id == areaId && !member -> hitAreaOperation(edits.PUT, edits.put(area.id, meshes = area.meshes + meshId))
                area.id != areaId && member && area.meshes.size == 1 -> hitAreaOperation(edits.DELETE, edits.delete(area.id))
                area.id != areaId && member -> hitAreaOperation(edits.PUT, edits.put(area.id, meshes = area.meshes - meshId))
                else -> null
            }
        })
    }

    /** Adds [meshId] to hit area [areaId], or takes it out: a hierarchy menu row. An area left without meshes is deleted. */
    fun toggleMeshHitArea(meshId: String, areaId: String) {
        val edits = io.github.psd2live.application.WorkspaceHitAreaEdits
        val area = _state.value.rigEdits.hitAreas.firstOrNull { it.id == areaId } ?: return
        editHitAreas(listOf(when {
            meshId !in area.meshes -> hitAreaOperation(edits.PUT, edits.put(area.id, meshes = area.meshes + meshId))
            area.meshes.size == 1 -> hitAreaOperation(edits.DELETE, edits.delete(area.id))
            else -> hitAreaOperation(edits.PUT, edits.put(area.id, meshes = area.meshes - meshId))
        }))
    }

    /** A new hit area of [meshIds], after the existing ones, under the next free `HitArea<n>` ID. */
    fun createHitArea(meshIds: List<String>) {
        if (meshIds.isEmpty()) return
        val edits = io.github.psd2live.application.WorkspaceHitAreaEdits
        editHitAreas(listOf(hitAreaOperation(edits.PUT, edits.put(io.github.psd2live.core.RigHitAreas.nextId(_state.value.rigEdits.hitAreas), meshes = meshIds))))
    }

    fun renameHitArea(id: String, name: String) {
        val trimmed = name.trim()
        val area = _state.value.rigEdits.hitAreas.firstOrNull { it.id == id } ?: return
        if (trimmed.isEmpty() || trimmed == area.name) return
        val edits = io.github.psd2live.application.WorkspaceHitAreaEdits
        editHitAreas(listOf(hitAreaOperation(edits.PUT, edits.put(id, name = trimmed))))
    }

    fun changeHitAreaId(id: String, newId: String) {
        val trimmed = newId.trim()
        if (trimmed == id || _state.value.rigEdits.hitAreas.none { it.id == id }) return
        if (!io.github.psd2live.core.RigHitAreas.ID.matches(trimmed)) { setErrorMessage(tr("hitArea.invalidId")); return }
        val edits = io.github.psd2live.application.WorkspaceHitAreaEdits
        editHitAreas(listOf(hitAreaOperation(edits.PUT, edits.put(id, newId = trimmed))))
    }

    fun deleteHitArea(id: String) {
        val edits = io.github.psd2live.application.WorkspaceHitAreaEdits
        editHitAreas(listOf(hitAreaOperation(edits.DELETE, edits.delete(id))))
    }

    /** Head and Body as the generated rig suggests them. */
    fun presetHitAreas() {
        val edits = io.github.psd2live.application.WorkspaceHitAreaEdits
        editHitAreas(listOf(hitAreaOperation(edits.PRESET, kotlinx.serialization.json.JsonObject(emptyMap()))))
    }

    /** Sets or clears [meshId]'s touch policy override (`0=PASSTHROUGH`, `1=INTERACTIVE`, `2=OCCLUDER`, null=auto). */
    fun setMeshTouchPolicy(meshId: String, policy: Int?) {
        val current = _state.value.rigEdits.touchPolicies
        val next = if (policy == null) current - meshId else current + (meshId to policy)
        if (next == current) return
        updateState { it.copy(rigEdits = it.rigEdits.copy(touchPolicies = next), projectDirty = true) }
        editorChanged("Updated touch policy")
    }

    /** Selected ArtMesh collider meshId in the unified Simulation Obstacles section. */
    var selectedMeshColliderId by mutableStateOf<String?>(null)

    /** Enables or disables [meshId] as a zero-tunneling 2D CCD ArtMesh collider for live XPBD cloth. */
    fun toggleMeshCollider(meshId: String, enabled: Boolean, friction: Float = 0.2f, margin: Float = 1.0f) {
        val current = _state.value.rigEdits.meshColliders
        val next = if (enabled) {
            if (current.any { it.meshId == meshId }) current
            else current + io.github.psd2live.document.RigMeshCollider(meshId, friction, margin)
        } else {
            current.filterNot { it.meshId == meshId }
        }
        if (next == current) return
        if (enabled) selectedMeshColliderId = meshId
        else if (selectedMeshColliderId == meshId) selectedMeshColliderId = next.firstOrNull()?.meshId
        updateState { it.copy(rigEdits = it.rigEdits.copy(meshColliders = next), projectDirty = true) }
        editorChanged("Updated mesh collider")
    }

    /** Inserts or updates one [RigMeshCollider] configuration (mode, extensions, stiffness, bounce, target sims). */
    fun updateMeshCollider(collider: io.github.psd2live.document.RigMeshCollider) {
        val current = _state.value.rigEdits.meshColliders
        val idx = current.indexOfFirst { it.meshId == collider.meshId }
        val next = if (idx >= 0) current.mapIndexed { i, c -> if (i == idx) collider else c } else current + collider
        if (next == current) return
        selectedMeshColliderId = collider.meshId
        updateState { it.copy(rigEdits = it.rigEdits.copy(meshColliders = next), projectDirty = true) }
        editorChanged("Updated mesh collider")
    }

    /** Removes the ArtMesh collider bound to [meshId]. */
    fun removeMeshCollider(meshId: String) = toggleMeshCollider(meshId, enabled = false)

    /** Focuses the Simulation dock module and selects [meshId]'s ArtMesh collider for unified editing. */
    fun openSimulationCollider(meshId: String) {
        selectedMeshColliderId = meshId
        setModuleVisible("simulation", true)
        requestSelectDockModule("simulation")
    }

    /** Marks or unmarks [meshId] as an embedded dynamic surface (live video/screen/UI texture). */
    fun toggleDynamicSurface(meshId: String, enabled: Boolean) {
        val current = _state.value.rigEdits.dynamicSurfaces
        val next = if (enabled) {
            if (current.any { it.meshId == meshId }) current
            else current + io.github.psd2live.document.RigDynamicSurface(id = "surface_${current.size + 1}", meshId = meshId)
        } else {
            current.filterNot { it.meshId == meshId }
        }
        if (next == current) return
        updateState { it.copy(rigEdits = it.rigEdits.copy(dynamicSurfaces = next), projectDirty = true) }
        editorChanged("Updated dynamic surface")
    }

    /** Updates an authored [RigDynamicSurface]'s ID or 4-corner UV calibration. */
    fun updateDynamicSurface(surface: io.github.psd2live.document.RigDynamicSurface) {
        val current = _state.value.rigEdits.dynamicSurfaces
        val idx = current.indexOfFirst { it.meshId == surface.meshId }
        if (idx < 0 || current[idx] == surface) return
        val next = current.mapIndexed { i, s -> if (i == idx) surface else s }
        updateState { it.copy(rigEdits = it.rigEdits.copy(dynamicSurfaces = next), projectDirty = true) }
        editorChanged("Updated dynamic surface")
    }

    /** Reveals and focuses the dockable Logic Graph module in the active workspace. */
    fun openLogicGraph() {
        setModuleVisible("logicGraph", true)
        requestSelectDockModule("logicGraph")
    }

    /** Commits the authored dual-mode C/GLSL expression script & state machine graph. */
    fun updateLogicGraph(edit: io.github.psd2live.document.RigLogicGraphEdit?) {
        val normalized = edit?.takeIf { !it.isEmpty }
        if (normalized == _state.value.rigEdits.logicGraph) return
        updateState { it.copy(rigEdits = it.rigEdits.copy(logicGraph = normalized), projectDirty = true) }
        editorChanged("Updated logic graph")
    }

    /**
     * A click on the preview at world point ([worldX], [worldY]) of [geometry]: the hit area there, as the runtime tests
     * it, also written to the log so a setup can be checked.
     */
    internal fun previewHitTest(model: RigPreviewModel, geometry: io.github.psd2live.rig.model.RigDeformedGeometry, worldX: Float, worldY: Float): io.github.psd2live.document.RigHitArea? {
        val areas = _state.value.rigEdits.hitAreas
        if (areas.isEmpty()) return null
        val hit = io.github.psd2live.core.RigHitAreas.areaAt(areas, model.rig.puppet, geometry, worldX, worldY)
        if (hit != null) addLog(tr("log.hitArea.hit", hit.name, hit.id), tag = "HitArea")
        else addLog(tr("log.hitArea.miss"), tag = "HitArea")
        return hit
    }

	fun setLayerClassification(layerId: String, override: LayerClassificationOverride) {
        workspaceBackend?.takeUnless { editorSessions.anyOpen }?.let { workspace ->
            val port: io.github.psd2live.application.WorkspaceSourcePort = workspace
            runWorkspaceCommand { state -> port.classifyLayer(layerId, kotlinx.serialization.json.buildJsonObject {
                put("type", override.type.name); put("role", override.tag.name); put("side", override.side.name)
                put("parameter", override.parameter); put("switch_id", override.switchId)
            }, state) }
            return
        }
		updateState {
			it.copy(
				layerOverrides = it.layerOverrides + (layerId to override),
				statusText = tr("status.classificationChanged"),
			)
		}
		schedulePreviewRebuild()
	    editorChanged()
	}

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

	private fun setParameterValues(values: Map<ParameterId, Float>, autoKey: kotlinx.serialization.json.JsonObject?) {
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
			if (_simulationBaking.value != null || simBaking?.isActive == true) {
				_simulationBaking.first { it == null }; simBaking?.join(); continue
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
                    importPresetContinuation.start(_state.value.projectOpenGeneration, choices)
                if (checkImportedMeshSplits) {
                    offerImportMeshSplit(_state.value.previewModel?.analysis?.source?.layers.orEmpty().map { it.id.raw })
                }
                resumeMeshSplits()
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
    fun importCmo3(path: Path, mode: io.github.psd2live.core.Cmo3ImportMode) {
        if (_state.value.isBusy || _state.value.projectSaving) return
        if (mode == io.github.psd2live.core.Cmo3ImportMode.NEW && _state.value.analysis != null) {
            withSavedChanges { startCmo3Import(path, mode, discardUnsaved = true) }
        } else startCmo3Import(path, mode, discardUnsaved = false)
    }

    private fun startCmo3Import(path: Path, mode: io.github.psd2live.core.Cmo3ImportMode, discardUnsaved: Boolean) =
        startWorkspaceImport(discardUnsaved, tr("cmo3.importing"), afterImport = {
            if (mode == io.github.psd2live.core.Cmo3ImportMode.NEW) leaveStartPage()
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
	 * Shows one already-built authoritative commit atomically in Compose and the preview. The editor's field drafts
	 * are carried over it: fields still equal to [base] follow [next], the others stay drafts unless the commit
	 * changed them too ([io.github.psd2live.application.WorkspaceDraftRebase]); a null [base] replaces them. A state
	 * already showing another project load is left alone.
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
			val rebased = if (base == null || draft == null) io.github.psd2live.application.WorkspaceDraftRebase.Result(next, emptyList())
				else io.github.psd2live.application.WorkspaceDraftRebase.rebase(base, draft, next)
			// Replacing the document (a history checkout) discards whatever the editor still drafted over it.
			val mirrored = shownDocument?.takeIf { it.first == current.projectOpenGeneration }?.second
			discarded = base == null && draft != null && draft != (mirrored ?: next)
			// The switches of an open session must not replay onto the version a checkout installs, even before
			// the host discards its queues.
			if (base == null) discardEditorSessionDrafts()
			val shown = rebased.document
			shownDocument = current.projectOpenGeneration to next
			if (base != null && editorSettingsIntents.isNotEmpty())
				(base.settings.keys + next.settings.keys).filterTo(editorTouchedSettings) { base.settings[it] != next.settings[it] }
			applied = true
			// A draft preview already past its last suspension point ignores the cancel below; under the state lock
			// the new token keeps it from publishing the draft over this commit.
			previewRebuildToken++
			drafted = shown != next
			dropSettingsIntents(rebased.conflicts.mapNotNullTo(HashSet()) { it.removePrefix("settings.").takeIf { key -> key != it } })
			val settings = shown.settings
			val layerVisibility = shown.layerVisibility
			val deletedLayerIds = shown.deletedLayerIds
			val layerOverrides = shown.layerOverrides
			val parentOverrides = shown.parentOverrides
			val rigEdits = shown.rigEdits
			val generationSource = shown.generationSource
			val meshSource = shown.meshSource
			val textureOverrides = shown.textureOverrides
			val layout = shown.layout
			val meshOverrides = shown.meshOverrides
			io.github.psd2live.ui.state.WorkspaceStateCodec.decode(settings, current).copy(
				analysis = preview.analysis,
				previewModel = preview,
				previewModelDirty = false,
				documentLayerVisibility = layerVisibility,
				deletedLayerIds = deletedLayerIds,
				layerOverrides = layerOverrides,
				parentOverrides = parentOverrides,
				rigEdits = rigEdits,
				generationSource = generationSource,
				meshSource = meshSource,
                textureOverrides = textureOverrides,
                layout = layout,
				meshOverrides = meshOverrides,
				selectedLayerId = current.selectedLayerId?.takeIf { selected ->
					preview.analysis.layers.any { it.source.id.raw == selected } && selected !in deletedLayerIds
				},
				selectedLayerIds = current.selectedLayerIds.filterTo(LinkedHashSet()) { selected ->
					preview.analysis.layers.any { it.source.id.raw == selected } && selected !in deletedLayerIds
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
				when {
					discarded -> shownState.withLog(level = LogLevel.WARNING, tag = "Workspace", message = tr("log.editorDraftDiscarded"))
					rebased.clean -> shownState
					else -> shownState.withLog(level = LogLevel.WARNING, tag = "Workspace",
						message = tr("log.editorDraftConflict", rebased.conflicts.joinToString(", ")))
				}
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
		pendingRigEdits.clear()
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
						atlasSize = maxOf(current.atlasSize, packedAtlasSize),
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

	@Volatile private var latestLiveParameters: Map<ParameterId, Float> = emptyMap()

	internal var compositorActiveCheck: () -> Boolean = { io.github.psd2live.render.SkiaGpu.hasActiveCompositor() }

	private val livePoseChannel = LivePoseChannel()
	private val liveHoverChannel = LiveHoverChannel()
	private val compositedParameterPanels = java.util.concurrent.atomic.AtomicInteger(0)
	private val compositedTimelinePanels = java.util.concurrent.atomic.AtomicInteger(0)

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

	fun liveParameterValueAtSlot(slot: Int, id: ParameterId, authoredFallback: Float): Float =
		livePoseChannel.readValueAtSlot(slot, id, authoredFallback)

	fun liveParameterValueNonSnapshot(id: ParameterId, authoredFallback: Float): Float =
		livePoseChannel.readValue(id, authoredFallback)

	private val _livePose = MutableStateFlow<Map<ParameterId, Float>>(emptyMap())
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
	@Volatile private var liveFramePose: Map<ParameterId, Float> = emptyMap()
	/**
	 * The timeline's part of [livePose]: while a motion is selected the preview poses its curves at the playhead,
	 * playing or not, so the sliders of those parameters follow the playhead like the canvases do.
	 */
	@Volatile private var motionFramePose: Map<ParameterId, Float> = emptyMap()

	private fun setLivePose(next: Map<ParameterId, Float>) {
		liveFramePose = next
		emitLivePose()
	}

	private fun setMotionFramePose(next: Map<ParameterId, Float>) {
		if (next == motionFramePose) return
		motionFramePose = next
		emitLivePose()
	}

	/** Publish the frame and timeline poses to the StateFlow readers, and in time to what the panels show. */
	private fun emitLivePose() {
		val frame = liveFramePose; val motion = motionFramePose
		val next = if (motion.isEmpty()) frame else if (frame.isEmpty()) motion else motion + frame
		if (next == _livePose.value) return
		_livePose.value = next
		livePoseChannel.publishLivePose(next)
		if (compositedParameterPanels.get() > 0 && compositorActiveCheck()) {
			io.github.psd2live.render.SkiaGpu.requestAllRedraws()
		}
		showLivePose()
	}

	/** Shows [livePose] now, or once [LIVE_POSE_SHOWN_INTERVAL_NANOS] has passed since it was last shown. */
	private fun showLivePose() {
		val next = _livePose.value
		val activeNow = next.isNotEmpty()
		if (_livePoseActiveState.value != activeNow) {
			_livePoseActiveState.value = activeNow
		}
		val currentDriven = _livePoseDrivenIdsState.value
		if (next.size != currentDriven.size || !currentDriven.containsAll(next.keys)) {
			_livePoseDrivenIdsState.value = if (next.isEmpty()) emptySet() else next.keys.toSet()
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

	private fun stopProcessMotion(name: String? = null) {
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
        val context = "${current.projectOpenGeneration}/${current.activeWorkspace.id}/${currentWorkspaceState()}/$playbackCommands"
        if (!previewFrameRecovery.shouldAttempt(current.previewModel, context, System.nanoTime())) return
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

	private fun advanceMotionFrame() {
		val now = System.nanoTime()
		val dt = ((now - lastTick) / 1_000_000_000.0).coerceIn(0.001, 0.08).toFloat()
		lastTick = now

		syncPlaybackSession()
		var current = _state.value
		// The timeline plays and poses the edit canvases too, with no preview on screen.
		val commandsSeen = playbackCommands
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
		if (commandsSeen != playbackCommands) return
		current = _state.value
		val inPreview = current.previewLive
		val isMeshOnly = current.meshOnly
		val anim = inPreview && current.animationEnabled && !isMeshOnly
		val tracking = inPreview && current.mouseTrackingEnabled && !isMeshOnly && current.activeWorkspace.pose?.authoringPose != true

		val model = current.previewModel
		val pausedPhysicsOn = inPreview && !anim && current.previewPhysicsActive &&
			current.activeWorkspace.pose?.authoringPose != true
		if (model != null && inPreview && (anim || tracking)) {
			val liveParams = if (isMeshOnly) {
				model.rig.puppet.parameters.associate { it.id to it.default }
			} else processFrameValues.let { inputs ->
				// 4. Physics reads the posed inputs and writes its outputs over them, as Cubism evaluates it.
				val boundedInputs = io.github.psd2live.core.boundedPreviewPose(inputs, model.rig.puppet.parameters)
				if (anim && current.previewPhysicsActive) boundedInputs + stepSoftwarePhysics(true, current, model, boundedInputs, dt) else boundedInputs
			}
			val boundedLiveParams = io.github.psd2live.core.boundedPreviewPose(liveParams, model.rig.puppet.parameters)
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
	private fun resetPreviewPhysics() {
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
	private var pausedPhysics: Map<ParameterId, Float> = emptyMap()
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
		val keyPrefix = "${snapshot.projectOpenGeneration}/${snapshot.activeWorkspace.id}/"
		var canvas = if (viewId.startsWith(keyPrefix)) {
			snapshot.activeWorkspace.canvases.firstOrNull {
				it.mode == CanvasMode.PREVIEW && "${it.id}/PREVIEW" == viewId.removePrefix(keyPrefix)
			}
		} else null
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
		val presentation = if (canvas == null || canvas.id == snapshot.activeCanvas.id)
			CanvasPresentation.capture(snapshot) else canvas.presentation
		val inPreview = snapshot.previewLive
		if (inPreview) {
			ensureSdkSessionLoaded()
		}
		val isAnim = inPreview && presentation.animationEnabled && !snapshot.meshOnly
		val tracking = inPreview && presentation.mouseTrackingEnabled && !snapshot.meshOnly && snapshot.activeWorkspace.pose?.authoringPose != true
		val liveParams = latestLiveParameters
		val previewValues = parameterValuesForPreview(
			snapshot, presentation.animationEnabled, parameterScrubPose(snapshot, presentation.parameterValues),
			presentation.lockedParameters, liveParams,
		).let { pose ->
			// Playing, the pose already carries the session frame and its physics; paused, the frame adds open motion curves and active tracking.
			val framed = if (isAnim) {
				pose
			} else {
				var out = pose
				if (motionEditor.clipId != null && motionFramePose.isNotEmpty()) {
					out = out + motionFramePose.filterKeys { it !in presentation.lockedParameters }
				}
				if (tracking && (pointerActive || processPointerActive) && processFrameValues.isNotEmpty()) {
					out = out + processFrameValues.filterKeys { it in POINTER_POSE_PARAMETERS && it !in presentation.lockedParameters }
				}
				out
			}
			parameterScrubPose(snapshot, if (!isAnim && snapshot.activeWorkspace.pose?.authoringPose != true && pausedPhysics.isNotEmpty()) framed + pausedPhysics else framed)
		}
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
			presentation.parameterValues.filterKeys { it in presentation.lockedParameters }
		} else {
			previewValues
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
				lockedParameters = presentation.lockedParameters,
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
		// Regenerations an earlier build merged differently: looked for whenever the checkpoints change, off the UI thread.
		scope.launch {
			_state.map { state -> state.previewModel?.let { CheckpointsKey(it.config.rigEdits.authoringJournal.filter(io.github.psd2live.core.RigCheckpoint::isRecord)) } }
				.distinctUntilChanged().collectLatest { key ->
					val found = if (key == null || key.records.size < 2) emptyList() else withContext(Dispatchers.Default) {
						runCatching { workspaceBackend?.captureQueries()?.staleRegenerations() }.getOrNull().orEmpty()
					}
					// updateState always publishes a new state, so leave it alone when nothing was found and nothing was shown.
					val current = _state.value
					if (current.staleRegenerations != found.size || current.staleRegenerationsDismissed)
						updateState { it.copy(staleRegenerations = found.size, staleRegenerationsDismissed = false) }
					if (found.isNotEmpty()) addLog(tr("status.generationUpdate.staleFound", found.size), level = LogLevel.WARNING, tag = "Generation")
				}
		}
	}

	/** A journal's checkpoint records compared by identity: content equality would walk them on every state change. */
	private class CheckpointsKey(val records: List<kotlinx.serialization.json.JsonObject>) {
		override fun equals(other: Any?) = other is CheckpointsKey && other.records.size == records.size &&
			records.indices.all { records[it] === other.records[it] }
		override fun hashCode() = records.size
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
        liveHoverChannel.clear()
        motionEditor.scrubbing = false
        timelineGestures.clear()
        canvasGestures.clear()
        interior.close()
        structureMesh.close()
        meshSplitCheck.cancel()
		motionJob?.cancel()
		motionBakeJob?.cancel()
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
private val POINTER_POSE_PARAMETERS = setOf(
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
