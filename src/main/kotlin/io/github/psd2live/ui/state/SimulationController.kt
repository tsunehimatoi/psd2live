package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimBake
import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.algorithms.simulation.SimMotionCheck
import io.github.psd2live.algorithms.simulation.SimOutput
import io.github.psd2live.algorithms.simulation.SimWallCollider
import io.github.psd2live.application.WorkspaceConflict
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceExecution
import io.github.psd2live.application.WorkspaceProjectConflict
import io.github.psd2live.application.WorkspaceSimulationPort
import io.github.psd2live.application.WorkspaceSimulationPreview
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.sim.ModelPresets
import io.github.psd2live.core.sim.SimAuthoring
import io.github.psd2live.core.sim.SimCollisionPaint
import io.github.psd2live.core.sim.SimMeshCollisionPaint
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.core.sim.SimulatedFrame
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.WorkspaceProjectSnapshot
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.ui.CanvasTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.ceil

/** Cloth & hair simulation authoring, baking, and live preview controller extracted from [PSD2LiveViewModel]. */
internal class SimulationController(private val vm: PSD2LiveViewModel) {

	@Volatile var simulationSessionId: String? = null
		private set
	private var simStepping: Job? = null
	@Volatile private var simulationEpoch = 0L
	private var pendingSimulationDelta = 0f

	private val _simulationFrames = MutableStateFlow<SimulatedFrame?>(null)
	val simulationFrames: StateFlow<SimulatedFrame?> = _simulationFrames.asStateFlow()

	private val _simulationStatus = MutableStateFlow<PSD2LiveViewModel.SimulationStatus>(PSD2LiveViewModel.SimulationStatus.Idle)
	val simulationStatus: StateFlow<PSD2LiveViewModel.SimulationStatus> = _simulationStatus.asStateFlow()
	private var simPreparing: Job? = null

	private val _simulationBaking = MutableStateFlow<PSD2LiveViewModel.SimulationBaking?>(null)
	val simulationBaking: StateFlow<PSD2LiveViewModel.SimulationBaking?> = _simulationBaking.asStateFlow()

	private val _simulationChecks = MutableStateFlow<Map<String, SimulationCheck>>(emptyMap())
	val simulationChecks: StateFlow<Map<String, SimulationCheck>> = _simulationChecks.asStateFlow()
	private var simChecking: Job? = null
	private var simBaking: Job? = null

	private val simBakeQueue = LinkedHashMap<String, Boolean>()
	private var simBakeRound: Set<String> = emptySet()
	@Volatile private var simBakeRestart = false
	@Volatile private var simBakeCancelled = false

	private val _simulationAutoBake = MutableStateFlow(AppSettings.simulationAutoBake)
	val simulationAutoBake: StateFlow<Boolean> = _simulationAutoBake.asStateFlow()

	var selectedSimulationId by mutableStateOf<String?>(null)

	private val _modelPresetReport = MutableStateFlow<JsonObject?>(null)
	val modelPresetReport: StateFlow<JsonObject?> = _modelPresetReport.asStateFlow()

	fun resetLiveSession() {
		simulationEpoch++
		simPreparing?.cancel()
		simStepping?.cancel()
		simulationSessionId = null
		pendingSimulationDelta = 0f
		_simulationFrames.value = null
		_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Idle
	}

	fun clearPresetReport() {
		_modelPresetReport.value = null
	}

	fun resetStatus() {
		_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Idle
	}

	fun clearPresetReportAndStatus() {
		_modelPresetReport.value = null
		_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Idle
	}

	fun isBakingActive(): Boolean = _simulationBaking.value != null || simBaking?.isActive == true

	suspend fun awaitActiveBakeOnce() {
		_simulationBaking.first { it == null }
		simBaking?.join()
	}

	fun bakeSimulation(id: String) {
		if (SimulationCatalog.owner(vm._state.value.rigEdits, id) != null) {
			vm.editModifier("simulation_bake", buildJsonObject { put("id", id) })
			return
		}
		if (vm._state.value.rigEdits.simEdits.none { it.id == id }) return
		queueSimulationBakes(listOf(id), fresh = true)
	}

	private fun queueSimulationBakes(ids: Collection<String>, fresh: Boolean) {
		if (ids.isEmpty() || vm._state.value.previewModel == null) return
		ids.forEach { simBakeQueue[it] = fresh || simBakeQueue[it] == true }
		if (ids.any { it in simBakeRound }) simBakeRestart = true
		if (simBaking?.isActive == true) return
		simBaking = vm.scope.launch {
			val self = coroutineContext[Job]
			try {
				while (simBakeQueue.isNotEmpty()) {
					val round = LinkedHashMap(simBakeQueue)
					simBakeQueue.clear()
					simBakeRound = round.keys
					simBakeRestart = false
					try {
						bakeRound(round)
					} catch (restart: CancellationException) {
						if (!simBakeRestart || self?.isActive != true) throw restart
						round.forEach { (id, isFresh) -> simBakeQueue[id] = isFresh || simBakeQueue[id] == true }
					} catch (failure: Exception) {
						_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Failed(failure.message ?: failure.toString())
					}
				}
			} finally {
				if (simBaking === self) {
					simBakeRound = emptySet()
					simBakeQueue.clear()
					_simulationBaking.value = null
				}
			}
		}
	}

	suspend fun awaitSimulationBakes() {
		while (true) withContext(Dispatchers.Main) { simBaking?.takeIf { it.isActive } }?.join() ?: return
	}

	private suspend fun bakeRound(round: Map<String, Boolean>) {
		val start = vm._state.value
		val model = start.previewModel ?: return
		val snapshot = vm.workspaceBackend?.snapshot() ?: return
		val ids = withContext(Dispatchers.Default) {
			round.keys.filter { id ->
				val edit = start.rigEdits.simEdits.firstOrNull { it.id == id && it.enabled } ?: return@filter false
				round.getValue(id) || edit.bake == null || SimBake.stale(RigIrMapper.toIr(model.rig.puppet), edit)
			}
		}
		if (ids.isEmpty()) return
		_simulationBaking.value = PSD2LiveViewModel.SimulationBaking(ids.first(), 0f, 0, ids.size)
		val (bakes, failures) = withContext(Dispatchers.Default) {
			val job = coroutineContext[Job]
			val cancelled = { job?.isCancelled == true || simBakeRestart }
			var overlay = start.rigEdits
			val bakes = LinkedHashMap<String, SimBakeResult>()
			val failures = ArrayList<String>()
			ids.forEachIndexed { index, id ->
				val progress = { value: Float -> _simulationBaking.value = PSD2LiveViewModel.SimulationBaking(id, value, index, ids.size) }
				try {
					if (round.getValue(id)) {
						val bake = SimAuthoring.bake(overlay, SimAuthoring.AuthoredRigs(model::authoredPuppet), id, progress, cancelled)
						overlay = SimAuthoring.withBake(overlay, id, bake)
						bakes[id] = bake
					} else {
						val (next, failure) = SimAuthoring.rebaked(
							overlay,
							SimAuthoring.AuthoredRigs(model::authoredPuppet),
							id,
							progress,
							cancelled,
							autoBake = true,
						)
						if (cancelled()) throw CancellationException("Bake cancelled")
						if (failure != null) failures += "$id: $failure"
						else next.simEdits.single { it.id == id }.bake?.takeIf { next !== overlay }?.let { bakes[id] = it }
						overlay = next
					}
				} catch (failure: IllegalArgumentException) {
					failures += "$id: ${failure.message ?: failure}"
				}
				if (cancelled()) throw CancellationException("Bake cancelled")
			}
			bakes to failures
		}
		if (failures.isNotEmpty()) _simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Failed(failures.joinToString("\n"))
		if (bakes.isNotEmpty()) commitBakes(bakes, round, snapshot.projectId, model.rig.puppet)
	}

	private suspend fun commitBakes(
		bakes: Map<String, SimBakeResult>,
		round: Map<String, Boolean>,
		projectId: String?,
		baked: PuppetModel,
	) {
		while (true) {
			vm._state.first { !it.workspaceEditBusy }
			val workspace = vm.workspaceBackend ?: return
			val expected = workspace.snapshot()
			val head = vm._state.value
			val puppet = head.previewModel?.rig?.puppet
			if (expected.projectId != projectId || puppet == null) return
			val present = bakes.filterKeys { id -> head.rigEdits.simEdits.any { it.id == id } }
			val changed = if (puppet === baked) emptySet() else withContext(Dispatchers.Default) {
				present.filter { (id, bake) ->
					bake.fingerprint != SimBake.fingerprint(RigIrMapper.toIr(puppet), head.rigEdits.simEdits.first { it.id == id })
				}.keys
			}
			changed.forEach { id -> simBakeQueue[id] = round.getValue(id) || simBakeQueue[id] == true }
			val current = present - changed
			if (current.isEmpty()) return
			if (vm._state.value.workspaceEditBusy) continue
			vm.mutateState { it.copy(canvasEditBusy = true) }
			try {
				withContext(Dispatchers.Default + WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) {
					workspace.putSimulationBakes(current, expected.state)
				}
				return
			} catch (_: WorkspaceConflict) {
				continue
			} catch (_: WorkspaceProjectConflict) {
				return
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Failed(failure.message ?: failure.toString())
				return
			} finally {
				vm.mutateState { it.copy(canvasEditBusy = false) }
			}
		}
	}

	fun simulationsToBake(current: PSD2LiveState = vm._state.value): List<String> {
		val puppet = current.previewModel?.rig?.puppet ?: return emptyList()
		val enabled = SimulationCatalog.entries(current.rigEdits).filter { it.enabled }
		val outdated = enabled.filter { it.bake == null || SimulationCatalog.stale(current.rigEdits, puppet, it) }
		return (outdated.ifEmpty { enabled }).map { it.id }
	}

	fun bakeAllSimulations() {
		val ids = simulationsToBake()
		val (generated, ordinary) = ids.partition { SimulationCatalog.owner(vm._state.value.rigEdits, it) != null }
		if (generated.isNotEmpty()) {
			val expected = vm.modifierEditState() ?: return
			vm.saveDocumentEdits(
				expected,
				"Bake simulations",
				generated.map { id -> WorkspaceDocumentOperation("simulation_bake", buildJsonObject { put("id", id) }) },
			) { failure ->
				if (failure != null) vm.setErrorMessage(failure) else queueSimulationBakes(ordinary, fresh = true)
			}
		} else {
			queueSimulationBakes(ordinary, fresh = true)
		}
	}

	fun clearAllSimulationBakes() {
		val ids = SimulationCatalog.entries(vm._state.value.rigEdits).filter { it.bake != null }.map { it.id }
		if (ids.isEmpty()) return
		runSimulationMutation("Cleared simulation bakes") { workspace, state ->
			workspace.putSimulationBakes(ids.associateWith { null }, state)
		}
	}

	fun cancelSimulationBake() {
		simBakeCancelled = true
		simBakeQueue.clear()
		simBakeRound = emptySet()
		simBaking?.cancel()
		simBaking = null
		_simulationBaking.value = null
	}

	fun <T> trackSimulationBake(id: String, bake: (progress: (Float) -> Unit, cancelled: () -> Boolean) -> T): T {
		simBakeCancelled = false
		_simulationBaking.value = PSD2LiveViewModel.SimulationBaking(id, 0f)
		try {
			return bake({ _simulationBaking.value = PSD2LiveViewModel.SimulationBaking(id, it) }, { simBakeCancelled })
		} finally {
			_simulationBaking.value = null
		}
	}

	fun clearSimulationBake(id: String) =
		runSimulationMutation("Cleared simulation bake $id") { workspace, state -> workspace.putSimulationBake(id, null, state) }

	fun setSimulationPreview(id: String?) {
		if (vm._state.value.simulationPreviewId == id) return
		simPreparing?.cancel()
		simStepping?.cancel()
		simStepping = null
		val previous = simulationSessionId
		simulationSessionId = null
		simulationEpoch++
		pendingSimulationDelta = 0f
		_simulationFrames.value = null
		_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Idle
		vm.mutateState { it.copy(simulationPreviewId = id) }
		if (previous != null) {
			vm.scope.launch(Dispatchers.Default) {
				val state = vm.currentWorkspaceState() ?: return@launch
				try {
					vm.workspaceBackend?.controlSimulationPreview(
						buildJsonObject { put("state", state); put("mode", "stop"); put("session_id", previous) },
					)
				} catch (cancelled: CancellationException) {
					throw cancelled
				} catch (_: Exception) {
				}
			}
		}
		if (id != null) startSimulationPreview(id)
	}

	private fun previewCanvases(): List<CanvasWindowState> {
		val workspace = vm._state.value.activeWorkspace
		return workspace.canvases.filter { it.mode == CanvasMode.PREVIEW && it.id !in workspace.hiddenModules }
	}

	fun simulationView(): SimulationView =
		previewCanvases().firstOrNull()?.session(CanvasMode.PREVIEW)?.view?.simulationView ?: SimulationView.REFERENCE

	fun setSimulationView(view: SimulationView) {
		val canvas = previewCanvases().firstOrNull() ?: return
		vm.setCanvasViewOptions(canvas.id, canvas.session(CanvasMode.PREVIEW).view.copy(simulationView = view), CanvasMode.PREVIEW)
	}

	fun showSimulationSideBySide(id: String) {
		if (vm._state.value.simulationPreviewId != id) setSimulationPreview(id)
		vm.ensurePreviewCanvas()
		repeat((2 - previewCanvases().size).coerceAtLeast(0)) { vm.addCanvas(CanvasMode.PREVIEW, focus = false) }
		val canvases = previewCanvases().takeIf { it.size >= 2 } ?: return
		val (export, reference) = canvases
		vm.setCanvasViewOptions(export.id, export.session(CanvasMode.PREVIEW).view.copy(simulationView = SimulationView.EXPORT), CanvasMode.PREVIEW)
		vm.setCanvasViewOptions(reference.id, reference.session(CanvasMode.PREVIEW).view.copy(simulationView = SimulationView.REFERENCE), CanvasMode.PREVIEW)
		vm.ensureSdkSessionLoaded()
	}

	fun playSimulationMotion(name: String) {
		restartSimulationPreview()
		vm.resetPreviewPhysics()
		vm.triggerMotion(name)
	}

	fun checkSimulation(id: String, motions: List<String>) {
		val current = vm._state.value
		val model = current.previewModel ?: return
		val overlay = current.rigEdits
		simChecking?.cancel()
		_simulationChecks.update { it + (id to SimulationCheck(motions, emptyList(), running = true)) }
		simChecking = vm.scope.launch(Dispatchers.Default) {
			val job = coroutineContext[Job]
			val result = try {
				val results = SimulationCatalog.compare(model, overlay, id, motions, cancelled = { job?.isCancelled == true })
				SimulationCheck(motions, results.map { SimMotionCheck(it.motion, it.check) })
			} catch (cancelled: CancellationException) {
				throw cancelled
			} catch (failure: Exception) {
				SimulationCheck(motions, emptyList(), error = failure.message ?: failure.toString())
			}
			_simulationChecks.update { it + (id to result) }
		}
	}

	fun restartSimulationPreview() {
		val id = simulationSessionId ?: run {
			vm._state.value.simulationPreviewId?.let(::startSimulationPreview)
			return
		}
		val current = vm._state.value
		val model = current.previewModel ?: return
		val state = vm.currentWorkspaceState() ?: return
		simStepping?.cancel()
		pendingSimulationDelta = 0f
		simPreparing?.cancel()
		val epoch = simulationEpoch
		simPreparing = vm.scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
			try {
				vm.workspaceBackend?.controlSimulationPreview(
					buildJsonObject {
						put("state", state)
						put("mode", "restart")
						put("session_id", id)
						putJsonObject("values") { simulationPose(current, model).forEach { (parameter, value) -> put(parameter.raw, value) } }
					},
				)
			} catch (cancelled: CancellationException) {
				throw cancelled
			} catch (failure: Exception) {
				if (simulationEpoch == epoch) {
					_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Failed(failure.message ?: "Could not restart simulation")
				}
			}
		}.also { it.start() }
	}

	private fun startSimulationPreview(id: String) {
		if (simPreparing?.isActive == true) return
		val current = vm._state.value
		val model = current.previewModel ?: return
		val state = vm.currentWorkspaceState() ?: return
		val epoch = simulationEpoch
		_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Preparing
		simPreparing = vm.scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
			try {
				vm.workspaceBackend?.controlSimulationPreview(
					buildJsonObject {
						put("state", state)
						put("mode", "start")
						put("simulation_id", id)
						putJsonObject("values") { simulationPose(current, model).forEach { (parameter, value) -> put(parameter.raw, value) } }
					},
				)
			} catch (cancelled: CancellationException) {
				throw cancelled
			} catch (failure: Exception) {
				if (simulationEpoch == epoch) {
					_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Failed(failure.message ?: "Could not prepare simulation")
				}
			}
		}.also { it.start() }
	}

	fun applySimulationPreview(preview: WorkspaceSimulationPreview) {
		val current = vm._state.value
		if (
			preview.report.getValue("project_id").jsonPrimitive.content != current.projectId ||
			preview.report.getValue("workspace_id").jsonPrimitive.content != current.activeWorkspace.id ||
			preview.model.rig.puppet !== current.previewModel?.rig?.puppet ||
			preview.report.getValue("state").jsonPrimitive.content != vm.currentWorkspaceState()
		) return
		val id = preview.report.getValue("session_id").jsonPrimitive.content
		if (preview.report.getValue("stale").jsonPrimitive.boolean || preview.report.getValue("status").jsonPrimitive.content == "stopped") {
			if (simulationSessionId != id) return
			simulationSessionId = null
			_simulationFrames.value = null
			_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Idle
			vm.mutateState { it.copy(simulationPreviewId = null) }
			return
		}
		simulationSessionId = id
		_simulationFrames.value = preview.frame
		_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Running(preview.notes)
		if (current.simulationPreviewId != preview.frame.simulationId) {
			vm.mutateState { it.copy(simulationPreviewId = preview.frame.simulationId) }
		}
	}

	fun setSimulationAutoBake(on: Boolean) {
		AppSettings.simulationAutoBake = on
		_simulationAutoBake.value = on
	}

	fun putSimulation(edit: RigSimEdit) {
		val payload = edit.copy(textureDirections = emptyList()).toJson()
		if (vm._state.value.rigEdits.modifierStack != null) {
			vm.editModifier("simulation_put", payload)
			return
		}
		val autoBake = _simulationAutoBake.value
		runSimulationMutation("Set simulation ${edit.id}", then = { if (autoBake) queueSimulationBakes(listOf(edit.id), fresh = false) }) { workspace, state ->
			workspace.putSimulation(payload, state, null, autoBake = false).first
		}
	}

	fun putSimulationObstacles(simId: String, colliders: List<SimCollider>) {
		val current = vm._state.value
		val sim = SimulationCatalog.entries(current.rigEdits).firstOrNull { it.id == simId } ?: return
		if (sim.colliders == colliders) return
		val payload = buildJsonObject {
			put("id", JsonPrimitive(simId))
			put("obstacles", JsonArray(colliders.map { it.toJson() }))
		}
		if (current.rigEdits.modifierStack != null) {
			vm.editModifier("simulation_put", payload)
			return
		}
		val autoBake = _simulationAutoBake.value
		runSimulationMutation("Update simulation obstacles $simId", then = { if (autoBake) queueSimulationBakes(listOf(simId), fresh = false) }) { workspace, state ->
			workspace.putSimulation(payload, state, null, autoBake = false).first
		}
	}

	fun beginSimulationObstacleEdit(simId: String) {
		val current = vm._state.value
		if (current.previewModel == null) return
		selectedSimulationId = simId
		vm.setCanvasMode(current.activeCanvas.id, CanvasMode.EDIT)
		vm.canvasEditorFor(current.activeCanvas.id).activateTool(CanvasTool.SIM_OBSTACLE)
	}

	fun putSimulationTextureDirections(simId: String, patch: JsonArray) {
		val current = vm._state.value
		val sim = SimulationCatalog.entries(current.rigEdits).firstOrNull { it.id == simId } ?: return
		val payload = buildJsonObject {
			put("id", JsonPrimitive(sim.id))
			put(SimTextureDirections.FIELD, patch)
		}
		if (current.rigEdits.modifierStack != null) {
			vm.editModifier("simulation_put", payload)
			return
		}
		val autoBake = _simulationAutoBake.value
		runSimulationMutation("Update simulation texture directions $simId", then = { if (autoBake) queueSimulationBakes(listOf(simId), fresh = false) }) { workspace, state ->
			workspace.putSimulation(payload, state, null, autoBake = false).first
		}
	}

	fun putSimulationCollisionPaint(simId: String, entries: List<SimMeshCollisionPaint>) {
		val current = vm._state.value
		val sim = SimulationCatalog.entries(current.rigEdits).firstOrNull { it.id == simId } ?: return
		if (sim.collisionPaint == entries) return
		val payload = buildJsonObject {
			put("id", JsonPrimitive(sim.id))
			put(SimCollisionPaint.FIELD, SimCollisionPaint.encode(entries))
		}
		if (current.rigEdits.modifierStack != null) {
			vm.editModifier("simulation_put", payload)
			return
		}
		val autoBake = _simulationAutoBake.value
		runSimulationMutation("Update simulation collision paint $simId", then = { if (autoBake) queueSimulationBakes(listOf(simId), fresh = false) }) { workspace, state ->
			workspace.putSimulation(payload, state, null, autoBake = false).first
		}
	}

	fun putSimulationWalls(simId: String, walls: List<SimWallCollider>) {
		val current = vm._state.value
		val sim = SimulationCatalog.entries(current.rigEdits).firstOrNull { it.id == simId } ?: return
		if (sim.walls == walls) return
		val payload = buildJsonObject {
			put("id", JsonPrimitive(sim.id))
			put("walls", JsonArray(walls.map { it.toJson() }))
		}
		if (current.rigEdits.modifierStack != null) {
			vm.editModifier("simulation_put", payload)
			return
		}
		val autoBake = _simulationAutoBake.value
		runSimulationMutation("Update simulation walls $simId", then = { if (autoBake) queueSimulationBakes(listOf(simId), fresh = false) }) { workspace, state ->
			workspace.putSimulation(payload, state, null, autoBake = false).first
		}
	}

	fun beginSimulationCollisionPaint(simId: String) {
		val current = vm._state.value
		if (current.previewModel == null) return
		selectedSimulationId = simId
		vm.setCanvasMode(current.activeCanvas.id, CanvasMode.EDIT)
		vm.canvasEditorFor(current.activeCanvas.id).activateTool(CanvasTool.SIM_COLLISION_PAINT)
	}

	fun beginSimulationTextureDirectionEdit(simId: String) {
		val current = vm._state.value
		if (current.previewModel == null) return
		selectedSimulationId = simId
		vm.setCanvasMode(current.activeCanvas.id, CanvasMode.EDIT)
		vm.canvasEditorFor(current.activeCanvas.id).activateTool(CanvasTool.SIM_TEXTURE_DIRECTION)
	}

	fun renameSimulationOutput(simId: String, outputId: String, name: String, defaultName: String) {
		val sim = SimulationCatalog.entries(vm._state.value.rigEdits).firstOrNull { it.id == simId } ?: return
		val owner = SimulationCatalog.owner(vm._state.value.rigEdits, simId)
		val index = owner?.localOutputName(outputId)?.removePrefix("physics:")?.toIntOrNull()
		val key = index?.let { sim.bake?.pendulums?.getOrNull(it)?.id } ?: outputId
		val trimmed = name.trim()
		val names = if (trimmed.isEmpty() || trimmed == defaultName) sim.outputNames - key else sim.outputNames + (key to trimmed)
		if (names != sim.outputNames) putSimulation(sim.copy(outputNames = names))
	}

	fun setSimulationOutput(simId: String, baked: String, output: SimOutput) {
		val sim = SimulationCatalog.entries(vm._state.value.rigEdits).firstOrNull { it.id == simId } ?: return
		val outputs = if (output.isDefault) sim.outputs - baked else sim.outputs + (baked to output)
		if (outputs != sim.outputs) putSimulation(sim.copy(outputs = outputs))
	}

	fun deleteSimulation(id: String) {
		if (vm._state.value.simulationPreviewId == id) setSimulationPreview(null)
		runSimulationMutation("Deleted simulation $id") { workspace, state -> workspace.deleteSimulation(id, state) }
	}

	fun applyModelPreset(preset: ModelPresets.Preset, selectedOnly: Boolean) {
		val current = vm._state.value
		val layers = if (selectedOnly) current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) } else emptySet()
		if (selectedOnly && layers.isEmpty()) return
		_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Idle
		runSimulationMutation("Applied model preset ${preset.jsonName}", mutation = modelPresetMutation(preset, layers))
	}

	internal fun modelPresetMutation(
		preset: ModelPresets.Preset,
		layers: Set<String>,
	): suspend (WorkspaceSimulationPort, String) -> WorkspaceMutationResult = { workspace, state ->
		val (result, report) = workspace.applyModelPreset(preset, layers, state, MutationAuthor.USER, autoBake = false)
		_modelPresetReport.value = report
		val made = (report["simulations"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
		withContext(Dispatchers.Main) {
			queueSimulationBakes(vm._state.value.rigEdits.simEdits.filter { it.id in made && it.autoBake }.map { it.id }, fresh = false)
		}
		result
	}

	fun restoreClassicHair(front: Boolean, sway: Boolean = true) {
		if (vm._state.value.simulationPreviewId in ModelPresets.PRESET_SIMS) setSimulationPreview(null)
		runSimulationMutation("Restored classic hair sway") { workspace, state ->
			workspace.restoreClassicHair(front, state, MutationAuthor.USER, sway)
		}
	}

	fun removeClothingPresets() {
		if (vm._state.value.simulationPreviewId in ModelPresets.CLOTHING_SIMS.values) setSimulationPreview(null)
		_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Idle
		_modelPresetReport.value = null
		runSimulationMutation("Removed clothing simulation presets") { workspace, state ->
			workspace.removeClothingPresets(state, MutationAuthor.USER)
		}
	}

	fun createSimulationFromSelection(kind: SimKind): String? {
		val current = vm._state.value
		val model = current.previewModel ?: return null
		val layers = current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }
		val meshes = model.rig.puppet.drawables
			.filter { d -> d.mesh != null && (model.rig.ownLayerIdByDrawableId[d.id.raw] ?: d.id.raw) in layers }
			.map { it.id.raw }
			.sorted()
		if (meshes.isEmpty()) return null
		val id = SimAuthoring.nextId(current.rigEdits, meshes)
		val available = model.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }
		putSimulation(RigSimEdit(id, id, kind, meshes, inputs = RigSimEdit.defaultInputs(available, kind)))
		return id
	}

	fun beginVertexGroupPaint(drawableId: String, kind: VertexGroupKind) {
		val current = vm._state.value
		val model = current.previewModel ?: return
		val layer = model.rig.layerIdByDrawableId[drawableId] ?: return
		vm.selectLayer(layer)
		vm.setCanvasMode(current.activeCanvas.id, CanvasMode.EDIT)
		vm.canvasEditor.weightGroupKind = kind
		vm.canvasEditor.activateTool(CanvasTool.WEIGHT_PAINT)
	}

	private fun runSimulationMutation(
		summary: String,
		expected: WorkspaceProjectSnapshot? = vm.workspaceBackend?.snapshot(),
		then: () -> Unit = {},
		mutation: suspend (WorkspaceSimulationPort, String) -> WorkspaceMutationResult,
	) {
		if (vm._state.value.workspaceEditBusy) return
		vm.mutateState { it.copy(canvasEditBusy = true) }
		vm.scope.launch { if (performSimulationMutation(summary, mutation, expected)) then() }
	}

	internal suspend fun performSimulationMutation(
		summary: String,
		mutation: suspend (WorkspaceSimulationPort, String) -> WorkspaceMutationResult,
		expected: WorkspaceProjectSnapshot? = vm.workspaceBackend?.snapshot(),
	): Boolean {
		try {
			val workspace = requireNotNull(vm.workspaceBackend) { "Project workspace unavailable" }
			val captured = requireNotNull(expected) { "Project workspace unavailable" }
			withContext(Dispatchers.Default + WorkspaceExecution(captured.projectId, captured.state, MutationAuthor.USER)) {
				mutation(workspace, captured.state)
			}
			return true
		} catch (failure: Exception) {
			if (failure is CancellationException) throw failure
			_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Failed(failure.message ?: summary)
			return false
		} finally {
			vm.mutateState { it.copy(canvasEditBusy = false) }
		}
	}

	private fun simulationPose(current: PSD2LiveState, model: RigPreviewModel): Map<ParameterId, Float> =
		if (current.previewLive && current.animationEnabled && !current.meshOnly && vm.latestLiveParameters.isNotEmpty()) vm.latestLiveParameters
		else vm.parameterScrubPose(current, current.previewPanelState().parameterValues) + vm.pausedPhysics

	fun stepSimulationPreview(current: PSD2LiveState, model: RigPreviewModel?, dt: Float) {
		if (_simulationStatus.value is PSD2LiveViewModel.SimulationStatus.Failed) return
		val id = current.simulationPreviewId ?: return
		if (model == null || SimulationCatalog.entries(current.rigEdits).none { it.id == id }) {
			_simulationFrames.value = null
			return
		}
		val session = simulationSessionId
		if (session == null) {
			if (_simulationStatus.value !is PSD2LiveViewModel.SimulationStatus.Failed) startSimulationPreview(id)
			return
		}
		pendingSimulationDelta = (pendingSimulationDelta + dt).coerceAtMost(0.2f)
		if (simStepping?.isActive == true || simPreparing?.isActive == true) return
		val state = vm.currentWorkspaceState() ?: return
		val elapsed = pendingSimulationDelta
		pendingSimulationDelta = 0f
		val steps = ceil(elapsed / 0.05f).toInt().coerceAtLeast(1)
		simStepping = vm.scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
			try {
				vm.workspaceBackend?.stepSimulationPreview(
					buildJsonObject {
						put("state", state)
						put("session_id", session)
						put("dt", elapsed / steps)
						put("steps", steps)
						putJsonObject("values") { simulationPose(current, model).forEach { (parameter, value) -> put(parameter.raw, value) } }
					},
				)
			} catch (cancelled: CancellationException) {
				throw cancelled
			} catch (_: WorkspaceConflict) {
				if (simulationSessionId == session) {
					simulationSessionId = null
					_simulationFrames.value = null
					_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Idle
				}
			} catch (failure: Exception) {
				if (simulationSessionId == session) {
					_simulationStatus.value = PSD2LiveViewModel.SimulationStatus.Failed(failure.message ?: "Could not step simulation")
				}
			}
		}.also { it.start() }
	}
}
