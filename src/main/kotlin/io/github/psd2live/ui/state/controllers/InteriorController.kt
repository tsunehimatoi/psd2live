/** Controller for interior surface authoring drafts, solo view toggles, and live physics audition. */
package io.github.psd2live.ui.state

import io.github.psd2live.document.interior.*
import androidx.compose.runtime.*
import io.github.psd2live.application.*
import io.github.psd2live.core.*
import io.github.psd2live.core.interior.*
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.rig.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Project/canvas-scoped authoring drafts and temporary audition. No document solver lives here. */
internal class InteriorController(
	private val state: () -> PSD2LiveState,
	private val backend: () -> WorkspaceBackend?,
	private val scope: CoroutineScope,
	private val editorFor: (String) -> CanvasEditor,
	private val editVisibility: (CanvasVisibilityIntent) -> Unit,
	private val setView: (Float, Float, Float, String, CanvasMode) -> Unit,
	/** The status bar's task indicator: on while an edit runs, off when the latest one ends. */
	private val progress: (Boolean) -> Unit = {},
	/** Where a failed edit or draft preview is reported, beside the indicator. */
	private val failed: (String) -> Unit = {},
) : AutoCloseable {
	fun put(request: JsonObject) = edit("interior_put", request)

	fun delete(id: String) {
		stopTrial()
		edit("interior_delete", buildJsonObject { put("target", id) })
	}

	fun poseFor(current: PSD2LiveState): Map<ParameterId, Float> =
		if (current.activeCanvas.mode == CanvasMode.EDIT && trialAddress == addressOf(current)) {
			if (useFallbackSnapshot) fallbackTrialTick
			liveTrialValues
		} else emptyMap()

	internal fun acceptsMouse(owner: PSD2LiveState): Boolean {
		if (!mouse || owner.activeCanvas.mode != CanvasMode.EDIT) return false
		val current = state()
		return current.activeCanvas.mode == CanvasMode.EDIT &&
			addressOf(owner) == addressOf(current)
	}

	internal fun pointer(owner: PSD2LiveState, effect: NativeInteriorEffect, x: Float, y: Float) {
		if (!acceptsMouse(owner) || !effect.enabled) return
		poseTarget = effect.motion.pointer(x, y)
		startTrial(effect)
	}

	fun modelFor(current: PSD2LiveState): PuppetModel? =
		if (poseFor(current).isEmpty()) null else trialPuppet

	override fun close() {
		editJob?.cancel()
		previewJob?.cancel()
		stopTrial()
		drafts.clear()
		soloViews.clear()
	}

	private data class Address(val generation: Long, val workspace: String, val canvas: String)

	private fun addressOf(s: PSD2LiveState) =
		Address(s.projectOpenGeneration, s.activeWorkspace.id, s.activeCanvas.id)

	private var trialAddress: Address? = null

	private data class Projection(
		val original: PuppetModel,
		val effect: NativeInteriorEffect,
		val puppet: PuppetModel,
		val address: Address,
	)

	private var draftProjection: Projection? = null

	internal suspend fun previewDraft(
		request: JsonObject,
		draft: InteriorDraft,
		version: Long,
	) {
		val captured = state()
		val preview = captured.previewModel ?: return
		val address = addressOf(captured)
		if (poseTarget == null || captured.activeCanvas.mode != CanvasMode.EDIT) return
		val overlay =
			withContext(Dispatchers.Default) {
				runInterruptible {
					NativeInteriorAuthoring.put(
						preview,
						preview.config.rigEdits,
						request,
					)
				}
			}
		val target = request.getValue("target").jsonPrimitive.content
		val effect = overlay.interiorEffects.single { it.target == target }
		val puppet =
			withContext(Dispatchers.Default) {
				preview.baseRig
					.withRigEdits(
						overlay,
						preview.config.layerVisibility,
						preview.config.drawOrderOverrides,
						io.github.psd2live.core.SeeThroughLayers.Settings.of(preview.config),
					)
					.puppet
			}
		val current = state()
		if (
			draft.version != version ||
				poseTarget == null ||
				current.previewModel !== preview ||
				addressOf(current) != address
		)
			return
		draftProjection = Projection(preview.rig.puppet, effect, puppet, address)
		startTrial(effect)
	}

	private var previewJob: Job? = null

	/**
	 * Shows [draft] on the audition while the panel or a canvas handle edits it, before it is committed: the same
	 * `interior_put` on a candidate ([previewDraft]). Nothing to show at rest, where the effect moves no vertex.
	 */
	internal fun previewLater(target: String, enabled: Boolean, draft: InteriorDraft) {
		if (!enabled || !draft.dirty || poseTarget == null) return
		val version = draft.version
		previewJob?.cancel()
		previewJob = scope.launch {
			delay(90)
			try {
				previewDraft(draft.request(target, enabled), draft, version)
			} catch (e: kotlinx.coroutines.CancellationException) {
				throw e
			} catch (e: Exception) {
				fail(e.message ?: e.toString())
			}
		}
	}

	/**
	 * Withdraws a draft preview that was never committed - a canvas drag cancelled with Esc - so the audition shows
	 * [effect] as saved again rather than the abandoned values.
	 */
	internal fun dropDraftPreview(effect: NativeInteriorEffect?) {
		previewJob?.cancel()
		previewJob = null
		if (draftProjection == null) return
		draftProjection = null
		if (effect != null && effect.enabled && poseTarget != null) startTrial(effect)
	}

	private val drafts = mutableMapOf<String, InteriorDraft>()

	private fun draftKey(target: String) =
		"${state().projectOpenGeneration}:${state().activeWorkspace.id}:$target"

	internal fun draft(
		target: String,
		effect: NativeInteriorEffect?,
	): InteriorDraft {
		val draft = drafts.getOrPut(draftKey(target)) { InteriorDraft(effect) }
		draft.sync(effect)
		return draft
	}

	internal var statusTarget: String? by mutableStateOf(null)
	internal var statusGeneration = -1L
	internal var busy by mutableStateOf(false)
	internal var error by mutableStateOf<String?>(null)
		private set

	internal fun fail(message: String) {
		error = message
		failed(message)
	}
	internal var frameRequest by mutableStateOf(0)
	internal var mouse by mutableStateOf(false)
	internal var neutralBounds: FloatArray? = null
	private var _poseTarget by mutableStateOf<Pair<Float, Float>?>(null)
	@Volatile private var livePoseTarget: Pair<Float, Float>? = null
	internal var trialActive by mutableStateOf(false)
		private set
	internal var poseTarget: Pair<Float, Float>?
		get() = _poseTarget
		set(value) {
			livePoseTarget = value
			if (_poseTarget != value) _poseTarget = value
			val active = value != null
			if (trialActive != active) trialActive = active
		}
	@Volatile private var liveTrialValues: Map<ParameterId, Float> = emptyMap()
	internal val trialValues: Map<ParameterId, Float> get() = liveTrialValues
	@Volatile internal var trialVersion: Long = 0L
		private set
	@Volatile private var useFallbackSnapshot: Boolean = false
	private var fallbackTrialTick by mutableLongStateOf(0L)
	private val trialInputScratch = HashMap<String, Float>(4)
	private val trialParamIds = HashMap<String, ParameterId>(12)
	private val trialLastOut = HashMap<String, Float>(8)
	private val trialOutputBufferA = HashMap<ParameterId, Float>(12)
	private val trialOutputBufferB = HashMap<ParameterId, Float>(12)
	private var useBufferA = true

	internal fun setCompositedTrial(composited: Boolean) {
		useFallbackSnapshot = !composited
	}

	private fun internTrialParamId(raw: String): ParameterId =
		trialParamIds[raw] ?: ParameterId(raw).also { trialParamIds[raw] = it }

	private var editJob: Job? = null
	private var editRevision = 0L
	private var trialPuppet: PuppetModel? = null
	private var trialBase: PuppetModel? = null
	private var trialEditor: CanvasEditor? = null
	private var trialPhysics: PhysicsEngine? = null
	private var trialAliases = emptyList<Parameter>()
	private var trialEffect: NativeInteriorEffect? = null

	private data class SoloView(
		val generation: Long,
		val workspace: String,
		val canvas: String,
		val mode: CanvasMode,
		val camera: TabCamera,
		val visibility: CanvasVisibility,
	)

	private val soloViews = mutableStateMapOf<Address, SoloView>()

	internal fun soloActiveFor(state: PSD2LiveState) = addressOf(state) in soloViews

	private fun edit(operation: String, request: JsonObject) {
		val revision = ++editRevision
		val target = request.getValue("target").jsonPrimitive.content
		val workspace = backend() ?: return
		val expected = workspace.snapshot()
		statusTarget = target
		statusGeneration = state().projectOpenGeneration
		val originDraftKey = draftKey(target)
		val draft = drafts[originDraftKey]
		val version = draft?.version
		editJob?.cancel()
		error = null
		busy = true
		progress(true)
		editJob = scope.launch {
			try {
				delay(180)
				withContext(
					Dispatchers.Default +
						WorkspaceExecution(
							expected.projectId,
							expected.state,
							MutationAuthor.USER,
						)
				) {
					workspace.applyDocumentEdits(
						expected.state,
						"Interior surface",
						listOf(
							WorkspaceDocumentOperation(
								operation,
								request,
							)
						),
						MutationAuthor.USER,
					)
				}
				if (operation == "interior_delete") {
					if (drafts[originDraftKey] === draft && draft?.version == version)
						drafts.remove(originDraftKey)
				} else if (draft?.version == version) draft?.dirty = false
			} catch (e: kotlinx.coroutines.CancellationException) {
				throw e
			} catch (e: Exception) {
				if (revision == editRevision) fail(e.message ?: e.toString())
			} finally {
				if (revision == editRevision) {
					busy = false
					progress(false)
				}
			}
		}
	}

	internal fun startTrial(requested: NativeInteriorEffect) {
		val current = state()
		val original = current.previewModel?.rig?.puppet ?: return
		if (current.activeCanvas.mode != CanvasMode.EDIT) return
		val address = addressOf(current)
		val proposed = draftProjection?.takeIf {
			it.original === original &&
				it.address == address &&
				it.effect.target == requested.target
		}
		val effect = proposed?.effect ?: requested
		val puppet = proposed?.puppet ?: original
		val editor = editorFor(current.activeCanvas.id)
		if (trialAddress == address && trialBase === puppet && trialEffect === effect) return
		if (effect.issue(puppet) != null) return
		val previous = trialPhysics
		val previousAliases = trialAliases
		val previousLastOut = if (trialLastOut.isEmpty()) emptyMap() else HashMap(trialLastOut)
		val previousEffect = trialEffect
		val previousAddress = trialAddress
		stopTrial(clearTarget = false)
		val aliases =
			effect.rigSources.mapIndexed { i, p -> p.copy(id = ParameterId("${effect.id}Trial$i")) }
		val names = effect.rigSources.mapIndexed { i, p -> p.id to aliases[i].id }.toMap()
		for (alias in aliases) trialParamIds[alias.id.raw] = alias.id
		for (group in effect.groups) {
			for (output in group.outputs) {
				internTrialParamId(output.parameter)
			}
		}
		val projected =
			puppet.copy(
				parameters = puppet.parameters + aliases,
				drawables =
					puppet.drawables.map { d ->
						if (d.id.raw != effect.target) d
						else
							d.copy(
								blendShapes =
									d.blendShapes.mapIndexed { index, b ->
										if (index < d.blendShapes.size - effect.bindings.size) b
										else
											b.copy(
												parameterId = names[b.parameterId] ?: b.parameterId,
												limits =
													b.limits.map {
														it.copy(
															parameterId =
																names[it.parameterId]
																	?: it.parameterId
														)
													},
											)
									}
							)
					},
			)
		val groups =
			effect.groups.map { g ->
				g.copy(
					inputs =
						g.inputs.map {
							it.copy(
								parameter = names[ParameterId(it.parameter)]?.raw ?: it.parameter
							)
						}
				)
			}
		trialAddress = address
		trialAliases = aliases
		trialEffect = effect
		trialBase = puppet
		trialPuppet = projected
		trialEditor = editor
		val nextPhysics =
			PhysicsEngine(
				groups,
				PhysicsEngine.ranges(io.github.psd2live.rig.model.RigIrMapper.parametersToIr(projected.parameters)),
				current.rigEdits.physicsFps.toFloat(),
			)
		trialPhysics = nextPhysics
		val world =
			RigDeformationEvaluator()
				.evaluate(puppet, emptyMap())
				.worldPositions[DrawableId(effect.target)]
		neutralBounds = world?.let { q ->
			floatArrayOf(
				(q.indices step 2).minOf { q[it] },
				(1 until q.size step 2).minOf { q[it] },
				(q.indices step 2).maxOf { q[it] },
				(1 until q.size step 2).maxOf { q[it] },
			)
		}
		editor.preview = projected
		val carry =
			previousAddress == address &&
				previous != null &&
				previousEffect?.id == effect.id &&
				aliases == previousAliases
		if (carry) {
			nextPhysics.carryOver(previous)
			trialLastOut.putAll(previousLastOut)
		}
		stepTrial(0f, reset = !carry)
	}

	internal fun stepTrial(dt: Float, reset: Boolean = false): Boolean {
		val target = livePoseTarget ?: return false
		val effect = trialEffect ?: return false
		val engine = trialPhysics ?: return false
		val inputs = trialInputScratch
		inputs.clear()
		val aliases = trialAliases
		for (i in aliases.indices) {
			val p = aliases[i]
			val v = if (i == 0) target.first else target.second
			inputs[p.id.raw] = p.default + v * (if (v < 0f) p.default - p.min else p.max - p.default)
		}
		val out =
			if (reset)
				engine.settle(
					inputs,
					maxOf(
						1f,
						(effect.motion.responseSeconds + effect.motion.transmissionSeconds) * 12f,
					),
				)
			else engine.step(inputs, dt.coerceIn(0f, .1f))
		if (out.isNotEmpty()) {
			trialLastOut.clear()
			trialLastOut.putAll(out)
		}
		val nextBuf = if (useBufferA) trialOutputBufferA else trialOutputBufferB
		nextBuf.clear()
		for ((k, v) in inputs) {
			nextBuf[internTrialParamId(k)] = v
		}
		for ((k, v) in trialLastOut) {
			nextBuf[internTrialParamId(k)] = v
		}
		val current = liveTrialValues
		var changed = reset || nextBuf.size != current.size
		if (!changed) {
			for ((id, v) in nextBuf) {
				val prev = current[id]
				if (prev == null || prev != v) {
					changed = true
					break
				}
			}
		}
		if (!changed) return false
		useBufferA = !useBufferA
		liveTrialValues = nextBuf
		trialVersion++
		if (useFallbackSnapshot) fallbackTrialTick++
		return true
	}

	internal fun stopTrial(clearTarget: Boolean = true) {
		trialEditor?.let { if (it.preview === trialPuppet) it.preview = null }
		val hadValues = liveTrialValues.isNotEmpty()
		trialAddress = null
		trialEditor = null
		trialPuppet = null
		trialBase = null
		trialEffect = null
		trialPhysics = null
		liveTrialValues = emptyMap()
		trialInputScratch.clear()
		trialLastOut.clear()
		trialParamIds.clear()
		trialOutputBufferA.clear()
		trialOutputBufferB.clear()
		if (hadValues) {
			trialVersion++
			if (useFallbackSnapshot) fallbackTrialTick++
		}
		if (clearTarget) {
			poseTarget = null
			mouse = false
			draftProjection = null
		}
	}

	internal fun toggleSolo() {
		val current = state()
		val layer = current.selectedLayerId ?: return
		val address = addressOf(current)
		val saved = soloViews[address]
		if (
			saved != null &&
				saved.generation == current.projectOpenGeneration &&
				saved.workspace == current.activeWorkspace.id &&
				saved.canvas == current.activeCanvas.id &&
				saved.mode == current.activeCanvas.mode
		) {
			editVisibility(CanvasVisibilityIntent.Restore(saved.visibility))
			setView(
				saved.camera.zoom,
				saved.camera.panX,
				saved.camera.panY,
				saved.canvas,
				saved.mode,
			)
			soloViews.remove(address)
			frameRequest = 0
		} else {
			soloViews[address] =
				SoloView(
					current.projectOpenGeneration,
					current.activeWorkspace.id,
					current.activeCanvas.id,
					current.activeCanvas.mode,
					TabCamera(current.canvasZoom, current.canvasPanX, current.canvasPanY),
					CanvasVisibility(
						current.layerVisibility,
						current.deformerVisibility,
						current.isolatedLayerId,
						current.isolationSnapshot,
					),
				)
			editVisibility(CanvasVisibilityIntent.Solo(layer))
			frameRequest++
		}
	}
}
