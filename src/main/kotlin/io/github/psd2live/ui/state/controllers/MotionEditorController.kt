/** Motion clip authoring, keyframe editing, template I/O, physics/lip-sync baking, and playback sync controller. */
package io.github.psd2live.ui.state

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionHandle
import io.github.psd2live.algorithms.motion.MotionInterpolation
import io.github.psd2live.algorithms.motion.MotionKey
import io.github.psd2live.application.AUDIO_LIP_SYNC_BAKE
import io.github.psd2live.application.PHYSICS_MOTION_BAKE
import io.github.psd2live.application.PlaybackFrameData
import io.github.psd2live.application.WorkspaceAuxiliaryEdit
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePreviewPort
import io.github.psd2live.application.WorkspaceProjectConflict
import io.github.psd2live.core.MotionCatalog
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.MotionLoops
import io.github.psd2live.core.MotionTemplate
import io.github.psd2live.core.ParameterController
import io.github.psd2live.core.boundedPreviewPose
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.CrossProjectClipboard
import io.github.psd2live.project.MotionTimelineAids
import io.github.psd2live.project.TimelineAidsEdit
import io.github.psd2live.project.TimelineAidsEdits
import io.github.psd2live.project.TimelineMarker
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.MotionTimelineGeometry
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.util.runBestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs

private val motionPrettyJson = Json { prettyPrint = true }

/**
 * Motion clip authoring, keyframe editing, template I/O, physics/lip-sync motion baking,
 * playback synchronization, and timeline aids controller extracted from [PSD2LiveViewModel].
 */
internal class MotionEditorController(private val vm: PSD2LiveViewModel) {

	private var motionBakeJob: Job? = null

	private data class MotionKeyFieldEdit(
		val generation: Long,
		val expectedState: String,
		val clip: MotionClip,
		val selection: Set<MotionKeyRef>,
		val transform: (String, MotionKey) -> MotionKey,
	)

	private var pendingMotionKeyField: MotionKeyFieldEdit? = null
	private var lastSyncedMotionClipId: String? = null

	private val playbackFrameLock = Any()
	@Volatile var playbackCommands = 0L
		private set
	private var playbackSequence = 0L
	@Volatile private var playbackSyncGen: Long = Long.MIN_VALUE
	@Volatile private var playbackSyncWorkspaceId: String? = null
	@Volatile private var playbackSyncState: String? = null

	private fun sameStateBase(a: String?, b: String): Boolean {
		if (a == null) return false
		if (a === b) return true
		val aCut = a.lastIndexOf(':').let { if (it < 0) a.length else it }
		val bCut = b.lastIndexOf(':').let { if (it < 0) b.length else it }
		return aCut == bCut && a.regionMatches(0, b, 0, aCut)
	}

	private fun matchesPlaybackSync(gen: Long, workspaceId: String, state: String): Boolean =
		playbackSyncGen == gen && playbackSyncWorkspaceId == workspaceId && sameStateBase(playbackSyncState, state)

	private fun recordPlaybackSync(gen: Long, workspaceId: String, state: String) {
		playbackSyncGen = gen
		playbackSyncWorkspaceId = workspaceId
		playbackSyncState = state
	}

	private val timelineGestures by lazy {
		TimelineGestureController(
			{ vm._state.value },
			{ vm.workspaceBackend },
			vm::currentWorkspaceState,
			vm.motionEditor,
			{ vm.editingMotionClip() },
			vm::previewMotionClip,
			vm::motionParameterRanges,
			vm::motionKeyLimits,
			{ before ->
				vm.mutateState { state ->
					val committed = vm.shownDocument?.takeIf { it.first == state.projectOpenGeneration }?.second?.rigEdits?.let(MotionCatalog::entries) ?: before
					state.copy(rigEdits = MotionCatalog.replacing(state.rigEdits, committed))
				}
			},
			::timelineEdits,
			{ action -> vm.saveWorkspaceEdit({ failure -> if (failure != null) vm.setStatusText(failure) }, action) },
			{ name -> vm.mutateState { with(vm) { it.withLog(level = LogLevel.WARNING, tag = "Workspace", message = tr("log.editorDraftConflict", name)) } } },
			compositorActive = { vm.compositorActiveCheck() },
			requestRedraw = { SkiaGpu.requestAllRedraws() },
		)
	}

	fun clearOnProjectSwitch() {
		timelineGestures.clear()
		pendingMotionKeyField = null
	}

	fun clearOnClose() {
		timelineGestures.clear()
		motionBakeJob?.cancel()
	}

	fun openControllerRecorderDialog() {
		if (vm._state.value.previewModel == null) return
		vm.animationAuthoringModal = PSD2LiveViewModel.AnimationAuthoringModal.ControllerRecorder
	}

	fun canBakePhysics(clip: MotionClip): Boolean =
		!clip.id.startsWith("preset:") && vm.motionClips.any { it.id == clip.id }

	fun openBakePhysicsDialog(clip: MotionClip) {
		if (vm._state.value.previewModel == null) return
		if (!canBakePhysics(clip)) {
			vm.setErrorMessage(tr("animation.bakePhysics.authoredOnly"))
			return
		}
		vm.animationAuthoringModal = PSD2LiveViewModel.AnimationAuthoringModal.BakePhysics(clip)
	}

	fun openBakeLipSyncDialog() {
		if (vm._state.value.previewModel == null) return
		vm.animationAuthoringModal = PSD2LiveViewModel.AnimationAuthoringModal.BakeLipSync
	}

	fun nextGeneratedMotionId(): String =
		MotionClips.newId(vm.motionClips, vm._state.value.timelineAids.clips.keys)

	fun uniqueGeneratedMotionName(preferred: String): String =
		MotionClips.uniqueName(vm.motionClips, preferred)

	fun previewControllerPose(controller: ParameterController, x: Float, y: Float) {
		val parameters = vm._state.value.previewModel?.rig?.puppet?.parameters ?: return
		val values = runCatching { controller.pose(x, y, parameters) }.getOrNull() ?: return
		vm.setParameterValues(values, autoKey = null)
	}

	fun commitGeneratedMotionClip(clip: MotionClip, onComplete: (String?) -> Unit = {}) {
		val state = vm.currentWorkspaceState() ?: run {
			onComplete(tr("error.workspaceCommandBusy"))
			return
		}
		vm.saveDocumentEdits(
			state,
			"Create animation: ${clip.name}",
			listOf(WorkspaceDocumentOperation("motion_put", buildJsonObject { put("clip", MotionClips.toJson(clip)) })),
		) { failure ->
			if (failure == null) {
				openMotionInEditor(clip.id)
			} else {
				vm.mutateState { it.copy(statusText = failure) }
			}
			onComplete(failure)
		}
	}

	fun saveClipAsTemplate(clip: MotionClip) {
		val parameters = vm._state.value.previewModel?.rig?.puppet?.parameters ?: return
		val template = try {
			MotionTemplate.capture(clip, parameters)
		} catch (failure: Exception) {
			vm.setErrorMessage(failure.message ?: tr("animation.template.saveFailed"))
			return
		}
		val path = NativeFilePicker.chooseSaveJsonFile(
			title = tr("animation.template.saveTitle"),
			defaultName = "${clip.name}.json",
		) ?: return
		vm.scope.launch {
			try {
				val jsonText = motionPrettyJson.encodeToString(template.toJson()) + "\n"
				withContext(Dispatchers.IO) { Files.writeString(Path.of(path), jsonText) }
				vm.mutateState { it.copy(statusText = tr("animation.template.saved", clip.name)) }
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				vm.setErrorMessage(failure.message ?: tr("animation.template.saveFailed"))
			}
		}
	}

	fun openApplyTemplateDialog() {
		if (vm._state.value.previewModel == null) return
		val path = NativeFilePicker.chooseJsonFile(title = tr("animation.template.chooseFile")) ?: return
		vm.scope.launch {
			try {
				val file = Path.of(path)
				val template = withContext(Dispatchers.IO) {
					val raw = Json.parseToJsonElement(Files.readString(file))
					MotionTemplate.fromJson(raw as? JsonObject ?: error("Template file must contain a JSON object"))
				}
				vm.animationAuthoringModal = PSD2LiveViewModel.AnimationAuthoringModal.ApplyTemplate(template, file.fileName.toString())
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				vm.setErrorMessage(failure.message ?: tr("animation.template.loadFailed"))
			}
		}
	}

	fun applyMotionTemplate(
		template: MotionTemplate,
		clipName: String,
		mappings: Map<String, String>,
		onResult: (String?) -> Unit,
	) {
		val parameters = vm._state.value.previewModel?.rig?.puppet?.parameters ?: run {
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

	fun cancelMotionBake() {
		motionBakeJob?.cancel()
	}

	private fun releaseMotionBake(job: Job) {
		if (motionBakeJob !== job) return
		motionBakeJob = null
		vm.mutateState { it.copy(canvasEditBusy = false) }
	}

	private fun runWorkspaceBakeOperation(
		operation: String,
		fields: JsonObject,
		defaultError: String,
		onResult: (String?) -> Unit,
	) {
		val workspace = vm.workspaceBackend ?: run {
			onResult(tr("animation.editor.noModel"))
			return
		}
		val requestedView = vm._state.value
		val projectId = requestedView.projectId ?: run {
			onResult(tr("animation.editor.noModel"))
			return
		}
		if (requestedView.workspaceEditBusy || requestedView.editorDraftBusy) {
			onResult(tr("error.workspaceCommandBusy"))
			return
		}
		vm.mutateState { it.copy(canvasEditBusy = true, errorMessage = null) }
		val launched = vm.scope.launch(start = CoroutineStart.LAZY) {
			val job = coroutineContext[Job]!!
			try {
				val clipId = withContext(Dispatchers.Default) {
					val expected = workspace.snapshot()
					if (expected.projectId != projectId) throw WorkspaceProjectConflict(projectId, expected.projectId)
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
				vm.mutateState { current ->
					projected = vm.workspaceBackend === workspace && current.projectId == projectId &&
						current.projectOpenGeneration == requestedView.projectOpenGeneration
					if (!projected) return@mutateState current
					shouldSeek = selectMotionInEditor(clipId)
					val edits = if (MotionCatalog.entries(current.rigEdits).any { it.id == clipId }) current.rigEdits
					else MotionCatalog.replacing(current.rigEdits, workspaceClips)
					current.copy(rigEdits = edits, requestedDockModule = "animationEditor")
				}
				if (!projected) return@launch
				if (shouldSeek) {
					runBestEffort("MotionEditorController.seekBakedClip") {
						workspace.controlPlayback(
							buildJsonObject {
								put("state", completedSnapshot.state)
								put("mode", "seek")
								put("clip_id", clipId)
								put("time", 0f)
							},
						)
					}
				}
				onResult(null)
			} catch (cancelled: CancellationException) {
				throw cancelled
			} catch (failure: Exception) {
				releaseMotionBake(job)
				onResult(failure.message ?: defaultError)
			}
		}
		motionBakeJob = launched
		launched.invokeOnCompletion {
			vm.scope.launch {
				releaseMotionBake(launched)
				vm.runQueuedProjectSave()
			}
		}
		launched.start()
	}

	fun bakePhysicsToMotion(source: MotionClip, fps: Int, tailSeconds: Float, onResult: (String?) -> Unit) {
		if (vm._state.value.previewModel == null) {
			onResult(tr("animation.editor.noModel"))
			return
		}
		if (!canBakePhysics(source)) {
			onResult(tr("animation.bakePhysics.authoredOnly"))
			return
		}
		runWorkspaceBakeOperation(
			PHYSICS_MOTION_BAKE,
			buildJsonObject {
				put("source_clip_id", source.id)
				put("fps", fps)
				put("tail_seconds", tailSeconds)
				put("name", "${source.name} Physics")
			},
			tr("animation.bakePhysics.failed"),
			onResult,
		)
	}

	fun bakeLipSyncToMotion(wavPath: Path, parameterId: String, fps: Int, gain: Float, onResult: (String?) -> Unit) {
		val parameters = vm._state.value.previewModel?.rig?.puppet?.parameters ?: run {
			onResult(tr("animation.editor.noModel"))
			return
		}
		val parameter = parameters.firstOrNull { it.id.raw == parameterId } ?: run {
			onResult(tr("animation.lipSync.missingParam", parameterId))
			return
		}
		runWorkspaceBakeOperation(
			AUDIO_LIP_SYNC_BAKE,
			buildJsonObject {
				put("audio_path", wavPath.toAbsolutePath().normalize().toString())
				put("mouth_parameter_id", parameterId)
				put("closed_value", parameter.min)
				put("fps", fps)
				put("gain", gain)
				put("name", tr("animation.lipSync.defaultClipName"))
			},
			tr("animation.lipSync.failed"),
			onResult,
		)
	}

	fun openMotionInEditor(id: String, focus: Boolean = true) {
		if (selectMotionInEditor(id) && vm.editingMotionClip() != null) {
			configurePlayback("seek", buildJsonObject { put("clip_id", id); put("time", 0f) })
		}
		if (focus) vm.requestSelectDockModule("animationEditor")
	}

	private fun selectMotionInEditor(id: String): Boolean {
		val opened = vm.motionEditor.clipId != id
		if (opened) {
			vm.motionEditor.autoKey = false
			vm.motionEditor.playing = false
			vm.motionEditor.selection = emptySet()
			vm.motionEditor.focusedCurve = null
			vm.motionEditor.playhead = 0f
			vm.motionEditor.clipId = id
		}
		return opened
	}

	fun focusMotionCurve(parameterId: String?) {
		vm.motionEditor.focusedCurve = parameterId
	}

	fun closeMotionEditorClip() {
		val open = vm.motionEditor.clipId != null
		vm.motionEditor.autoKey = false
		vm.motionEditor.playing = false
		vm.motionEditor.syncPlayheadSnapshot()
		vm.motionEditor.clipId = null
		vm.motionEditor.selection = emptySet()
		vm.motionEditor.focusedCurve = null
		if (open) configurePlayback("animation", buildJsonObject { put("enabled", vm._state.value.animationEnabled) })
		vm.setMotionFramePose(emptyMap())
	}

	private fun motionKeyJson(key: MotionKey) = buildJsonObject {
		put("time", key.time)
		put("value", key.value)
		put("interpolation", key.interpolation.name)
		put("out", JsonArray(listOf(JsonPrimitive(key.outHandle.x), JsonPrimitive(key.outHandle.y))))
		put("in", JsonArray(listOf(JsonPrimitive(key.inHandle.x), JsonPrimitive(key.inHandle.y))))
	}

	private fun motionSelectionJson(selection: Set<MotionKeyRef>) = buildJsonArray {
		selection.forEach { ref -> add(buildJsonObject { put("parameter", ref.parameterId); put("time", ref.time) }) }
	}

	internal fun editTimeline(
		mode: String,
		fields: JsonObject,
		source: MotionClip? = vm.editingMotionClip(),
		expectedState: String? = vm.currentWorkspaceState(),
	) {
		val clip = source ?: return
		val state = expectedState ?: return
		vm.saveDocumentEdits(state, "Edit timeline", timelineEdits(mode, fields, clip)) { failure ->
			if (failure != null) vm.mutateState { it.copy(statusText = failure) }
		}
	}

	private fun timelineEdits(mode: String, fields: JsonObject, clip: MotionClip): List<WorkspaceDocumentOperation> {
		val untouched = clip.id.startsWith("preset:")
		val materialized = if (untouched) clip.copy(id = MotionClips.newId(vm.motionClips, vm._state.value.timelineAids.clips.keys)) else clip
		return buildList {
			if (untouched) add(WorkspaceDocumentOperation("motion_put", buildJsonObject { put("clip", MotionClips.toJson(materialized)) }))
			add(WorkspaceDocumentOperation("motion_$mode", JsonObject(fields + ("id" to JsonPrimitive(materialized.id)))))
		}
	}

	fun toggleMotionAutoKey() {
		if (vm.editingMotionClip() != null) vm.motionEditor.autoKey = !vm.motionEditor.autoKey
	}

	fun setMotionAutoKey(enabled: Boolean) {
		vm.motionEditor.autoKey = enabled && vm.editingMotionClip() != null
	}

	fun addMotionCurve(parameterId: String) {
		val clip = vm.editingMotionClip() ?: return
		vm.motionEditor.focusedCurve = parameterId
		if (clip.curve(parameterId) != null) return
		val time = vm.motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		editTimeline("set_key", buildJsonObject { put("parameter", parameterId); put("key", motionKeyJson(MotionKey(time, currentMotionParameterValue(parameterId)))) })
		vm.motionEditor.selection = setOf(MotionKeyRef(parameterId, time))
	}

	fun addMotionCurves(parameterIds: List<String>) {
		val clip = vm.editingMotionClip() ?: return
		val missing = parameterIds.filter { clip.curve(it) == null }.ifEmpty { return }
		val time = vm.motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		editTimeline(
			"pose",
			buildJsonObject {
				put("time", time)
				putJsonObject("values") { missing.forEach { put(it, currentMotionParameterValue(it)) } }
			},
		)
		vm.motionEditor.selection = missing.mapTo(HashSet()) { MotionKeyRef(it, time) }
	}

	fun removeMotionCurve(parameterId: String) {
		editTimeline("remove_curve", buildJsonObject { put("parameter", parameterId) })
		vm.motionEditor.selection = vm.motionEditor.selection.filterTo(HashSet()) { it.parameterId != parameterId }
		if (vm.motionEditor.focusedCurve == parameterId) vm.motionEditor.focusedCurve = null
	}

	private fun currentMotionParameterValue(parameterId: String): Float {
		val state = vm._state.value.previewPanelState()
		val id = ParameterId(parameterId)
		return state.parameterValues[id]
			?: state.previewModel?.rig?.puppet?.parameters?.firstOrNull { it.id == id }?.default ?: 0f
	}

	private fun posedKeyValue(curve: MotionCurve, time: Float, parameter: Parameter?): Float {
		val raw = MotionClips.sample(curve, time)
		val shown = currentMotionParameterValue(curve.parameterId)
		val played = parameter?.let { boundedPreviewPose(mapOf(it.id to raw), listOf(it)).getValue(it.id) } ?: raw
		val span = parameter?.let { it.max - it.min }?.takeIf { it > 0f } ?: 1f
		return if (abs(played - shown) <= 1e-5f * span) raw else MotionLoops.unwrapped(shown, raw, parameter)
	}

	fun setMotionKey(parameterId: String, time: Float, value: Float? = null) {
		val clip = vm.editingMotionClip() ?: return
		if (parameterId in openMotionAids().frozen) return
		val at = time.coerceIn(0f, clip.duration)
		val ref = MotionKeyRef(parameterId, at)
		val curve = clip.curve(parameterId)
		val existing = curve?.keys?.firstOrNull(ref::matches)
		val v = value ?: curve?.let { MotionClips.sample(it, at) } ?: currentMotionParameterValue(parameterId)
		editTimeline("set_key", buildJsonObject { put("parameter", parameterId); put("key", motionKeyJson(existing?.copy(value = v) ?: MotionKey(at, v))) })
		vm.motionEditor.selection = setOf(ref)
	}

	fun keyCurrentPose() {
		val clip = vm.editingMotionClip() ?: return
		val time = vm.motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		val frozen = openMotionAids().frozen
		val curves = clip.curves.filter { it.parameterId !in frozen }.ifEmpty { return }
		val parameters = vm._state.value.previewModel?.rig?.puppet?.parameters.orEmpty().associateBy { it.id.raw }
		editTimeline(
			"pose",
			buildJsonObject {
				put("time", time)
				putJsonObject("values") { curves.forEach { curve -> put(curve.parameterId, posedKeyValue(curve, time, parameters[curve.parameterId])) } }
			},
		)
		vm.motionEditor.selection = curves.mapTo(HashSet()) { MotionKeyRef(it.parameterId, time) }
	}

	fun insertSavedSkeletonPose(name: String) {
		val current = vm._state.value
		val saved = current.rigEdits.skeleton?.savedPoses?.get(name) ?: return
		val clip = vm.editingMotionClip() ?: return
		val parameters = current.previewModel?.rig?.puppet?.parameters.orEmpty().associateBy { it.id.raw }
		val values = saved.mapNotNull { (id, value) -> parameters[id]?.let { id to value.coerceIn(it.min, it.max) } }.toMap()
		val time = vm.motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		editTimeline("pose", buildJsonObject { put("time", time); putJsonObject("values") { values.forEach { (id, value) -> put(id, value) } } })
		vm.motionEditor.selection = values.keys.mapTo(linkedSetOf()) { MotionKeyRef(it, time) }
	}

	fun deleteSelectedMotionKeys() {
		val selection = vm.motionEditor.selection.takeIf { it.isNotEmpty() } ?: return
		editTimeline("delete_keys", buildJsonObject { put("selection", motionSelectionJson(selection)) })
		vm.motionEditor.selection = emptySet()
	}

	fun stageMotionKeyField(transform: (String, MotionKey) -> MotionKey) {
		val pending = pendingMotionKeyField
		if (pending != null) {
			pendingMotionKeyField = pending.copy(transform = transform)
			return
		}
		val clip = vm.editingMotionClip() ?: return
		val selection = vm.motionEditor.selection.takeIf { it.isNotEmpty() } ?: return
		val expected = vm.currentWorkspaceState() ?: return
		pendingMotionKeyField = MotionKeyFieldEdit(vm._state.value.projectOpenGeneration, expected, clip, selection, transform)
	}

	fun commitMotionKeyField() {
		val edit = pendingMotionKeyField ?: return
		pendingMotionKeyField = null
		if (vm._state.value.projectOpenGeneration != edit.generation) return
		applyMotionKeyEdit(edit.clip, edit.selection, edit.expectedState, edit.transform)
	}

	fun updateSelectedMotionKeys(transform: (String, MotionKey) -> MotionKey) {
		val clip = vm.editingMotionClip() ?: return
		val selection = vm.motionEditor.selection.takeIf { it.isNotEmpty() } ?: return
		val expected = vm.currentWorkspaceState() ?: return
		applyMotionKeyEdit(clip, selection, expected, transform)
	}

	private fun applyMotionKeyEdit(
		clip: MotionClip,
		selection: Set<MotionKeyRef>,
		expected: String,
		transform: (String, MotionKey) -> MotionKey,
	) {
		val ranges = vm.motionKeyLimits()
		val moved = mutableSetOf<MotionKeyRef>()
		val replacements = mutableListOf<JsonObject>()
		MotionKeyEdits.mapKeys(clip, selection) { id, key ->
			val edited = transform(id, key)
			val range = ranges[id]
			edited.copy(
				time = edited.time.coerceIn(0f, clip.duration),
				value = if (range != null) edited.value.coerceIn(range) else edited.value,
			).also { next ->
				moved += MotionKeyRef(id, next.time)
				if (next != key) {
					replacements += buildJsonObject {
						put("parameter", id)
						put("from_time", key.time)
						put("key", motionKeyJson(next))
					}
				}
			}
		}
		if (replacements.isEmpty()) return
		editTimeline("replace_keys", buildJsonObject { put("keys", JsonArray(replacements)) }, source = clip, expectedState = expected)
		if (vm.editingMotionClip()?.id == clip.id && vm.motionEditor.selection == selection) vm.motionEditor.selection = moved
	}

	fun copySelectedMotionKeys() {
		val clip = vm.editingMotionClip() ?: return
		val copied = MotionKeyEdits.copy(clip, vm.motionEditor.selection)
		vm.motionEditor.clipboard = copied
		if (copied.isNotEmpty()) {
			val payload = buildJsonObject {
				putJsonArray("keys") {
					copied.forEach { (id, key) ->
						add(buildJsonObject { put("parameter", id); put("key", motionKeyJson(key)) })
					}
				}
			}
			runBestEffort("MotionEditorController.copyMotionKeys") {
				val meta = CrossProjectClipboard.shared.writeMotionClip(vm._state.value.projectId, payload)
				lastSyncedMotionClipId = meta.clipId
			}
		}
	}

	private fun syncMotionClipboardFromShared() {
		val envelope = CrossProjectClipboard.shared.readLatestMotionClip() ?: return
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
					?.let { name -> runCatching { MotionInterpolation.valueOf(name) }.getOrNull() }
					?: MotionInterpolation.BEZIER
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
		if (decoded.isNotEmpty()) vm.motionEditor.clipboard = decoded
	}

	fun pasteMotionKeys() {
		syncMotionClipboardFromShared()
		val keys = vm.motionEditor.clipboard.takeIf { it.isNotEmpty() } ?: return
		val clip = vm.editingMotionClip() ?: return
		val at = vm.motionEditor.livePlayhead
		val (_, pasted) = MotionKeyEdits.paste(clip, keys, at)
		editTimeline(
			"paste_keys",
			buildJsonObject {
				put("time", at)
				putJsonArray("keys") { keys.forEach { (id, key) -> add(buildJsonObject { put("parameter", id); put("key", motionKeyJson(key)) }) } }
			},
		)
		vm.motionEditor.selection = pasted
	}

	fun beginMotionKeyDrag() = timelineGestures.beginMotionKeyDrag()
	fun dragMotionKeys(dt: Float, dv: Float = 0f, normalized: Boolean = false) = timelineGestures.dragMotionKeys(dt, dv, normalized)
	fun dragMotionHandle(ref: MotionKeyRef, outgoing: Boolean, handle: MotionHandle) = timelineGestures.dragMotionHandle(ref, outgoing, handle)
	fun endMotionKeyDrag() = timelineGestures.endMotionKeyDrag()
	fun cancelMotionKeyDrag() = timelineGestures.cancel()

	fun beginMotionPlayheadScrub() {
		vm.editingMotionClip() ?: return
		if (vm.motionEditor.scrubbing) return
		if (vm.motionEditor.playing) configurePlayback("pause")
		vm.motionEditor.scrubbing = true
	}

	fun scrubMotionPlayhead(time: Float) {
		val clip = vm.editingMotionClip() ?: return
		val t = time.coerceIn(0f, clip.duration)
		if (!vm.motionEditor.scrubbing) beginMotionPlayheadScrub()
		if (vm.compositorActiveCheck()) {
			vm.motionEditor.setLivePlayheadOnly(t)
			val current = vm._state.value
			val aids = openMotionAids(current)
			val sampled = LinkedHashMap<ParameterId, Float>(clip.curves.size)
			for (curve in clip.curves) {
				val value = aids.frozen[curve.parameterId] ?: MotionClips.sample(curve, t)
				sampled[ParameterId(curve.parameterId)] = value
			}
			val unlocked = if (current.lockedParameters.isEmpty()) sampled else sampled.filterKeys { it !in current.lockedParameters }
			val base = current.parameterValues
			vm.processFrameValues = if (unlocked.isEmpty()) base else base + unlocked
			vm.motionFramePose = sampled
			val frame = vm.liveFramePose
			val nextLive = if (sampled.isEmpty()) frame else if (frame.isEmpty()) sampled else sampled + frame
			vm._livePose.value = nextLive
			vm.livePoseChannel.publishLivePose(nextLive)
			SkiaGpu.requestAllRedraws()
			return
		}
		setMotionPlayhead(t)
	}

	fun endMotionPlayheadScrub() {
		if (!vm.motionEditor.scrubbing) return
		vm.motionEditor.scrubbing = false
		vm.motionEditor.syncPlayheadSnapshot()
		val clip = vm.editingMotionClip() ?: return
		val t = vm.motionEditor.livePlayhead.coerceIn(0f, clip.duration)
		vm.motionEditor.playhead = t
		configurePlayback("seek", buildJsonObject { put("clip_id", clip.id); put("time", t) })
	}

	fun setMotionPlayhead(time: Float) {
		val clip = vm.editingMotionClip()
		val t = if (clip != null) time.coerceIn(0f, clip.duration) else time.coerceAtLeast(0f)
		vm.motionEditor.playhead = t
		if (clip != null) configurePlayback("seek", buildJsonObject { put("clip_id", clip.id); put("time", t) })
	}

	fun configurePlayback(
		mode: String,
		fields: JsonObject = JsonObject(emptyMap()),
		expectedState: String? = vm.currentWorkspaceState(),
	): Boolean {
		val port = vm.workspaceBackend as? WorkspacePreviewPort ?: return false
		val state = expectedState ?: return false
		return try {
			port.controlPlayback(JsonObject(fields + mapOf("state" to JsonPrimitive(state), "mode" to JsonPrimitive(mode))))
			true
		} catch (failure: Exception) {
			vm.mutateState { it.copy(statusText = failure.message ?: "Could not change playback") }
			false
		}
	}

	fun applyPlaybackFrame(frame: JsonObject, commandsSeen: Long? = null) {
		val values = frame.getValue("values").jsonObject.map { (id, value) -> ParameterId(id) to value.jsonPrimitive.float }.toMap()
		val data = PlaybackFrameData(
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

	fun applyPlaybackFrameData(frame: PlaybackFrameData, commandsSeen: Long? = null) = synchronized(playbackFrameLock) {
		val current = vm._state.value
		if (frame.workspaceId != current.activeWorkspace.id) return@synchronized
		val state = frame.state
		if (frame.projectId != current.projectId || state != vm.currentWorkspaceState()) return@synchronized
		if (commandsSeen != null &&
			(commandsSeen != playbackCommands || !matchesPlaybackSync(current.projectOpenGeneration, current.activeWorkspace.id, state))
		) return@synchronized
		val sequence = frame.sequence
		if (sequence < playbackSequence) return@synchronized
		playbackSequence = sequence
		if (commandsSeen == null) playbackCommands++
		recordPlaybackSync(current.projectOpenGeneration, current.activeWorkspace.id, state)
		frame.clipId?.let { clipId ->
			val resolvedClipId = current.rigEdits.motionClips.firstOrNull { clip -> clip.id == clipId }?.builtin
				?.let(MotionEditorState::presetClipId) ?: clipId
			if (vm.motionEditor.clipId != resolvedClipId) vm.motionEditor.clipId = resolvedClipId
			val t = frame.time
			val playingNow = frame.playing
			if ((playingNow || vm.motionEditor.scrubbing) && vm.compositedTimelinePanels.get() > 0 && vm.compositorActiveCheck()) {
				vm.motionEditor.setLivePlayheadOnly(t)
				SkiaGpu.requestAllRedraws()
			} else {
				vm.motionEditor.playhead = t
			}
		}
		val playing = frame.playing
		val animation = frame.animation
		val tracking = frame.tracking
		if (vm.motionEditor.playing != playing) vm.motionEditor.playing = playing
		if (!playing && !vm.motionEditor.scrubbing) vm.motionEditor.syncPlayheadSnapshot()
		vm.processActiveMotion = frame.activeMotion
		vm.processPlaybackActive = animation || playing || tracking || frame.clipId != null
		vm.processPointerActive = frame.pointerActive
		val values = frame.values
		vm.processFrameValues = values
		val composePhysics = current.previewLive && current.previewPhysicsActive &&
			current.activeWorkspace.pose?.authoringPose != true
		val preservePhysicsFrame = commandsSeen == null && composePhysics && !animation && !playing && vm.liveFramePose.isNotEmpty()
		if (preservePhysicsFrame) {
			val physicsControlled = vm.physicsGroups(current).flatMapTo(HashSet()) { group ->
				group.setting.outputParameters.map(::ParameterId)
			}
			val keepPointer = tracking && (vm.pointerActive || frame.pointerActive)
			vm.liveFramePose = vm.liveFramePose.filterKeys { id ->
				id in physicsControlled || (keepPointer && id in POINTER_POSE_PARAMETERS)
			}
		} else if (commandsSeen == null) {
			vm.liveFramePose = emptyMap()
		}
		val curves = frame.clipId?.let { vm.editingMotionClip(current)?.curves?.mapTo(HashSet()) { ParameterId(it.parameterId) } }
		vm.setMotionFramePose(if (curves.isNullOrEmpty()) emptyMap() else values.filterKeys { it in curves })
		if (commandsSeen == null) vm.emitLivePose()
		val livePlaybackOrTracking = animation || playing || vm.motionEditor.scrubbing || (tracking && commandsSeen != null)
		val deferPreviewValuesToChannel = vm.compositorActiveCheck() && livePlaybackOrTracking
		if (deferPreviewValuesToChannel && !composePhysics) {
			vm.livePoseChannel.publishLivePose(vm.parameterScrubPose(current, values))
			SkiaGpu.requestAllRedraws()
		}
		val keepPreviewValues = (commandsSeen != null && composePhysics) || deferPreviewValuesToChannel || preservePhysicsFrame
		val targetAnim = animation || playing
		val controlCanvas = current.previewControlCanvas()
		if (keepPreviewValues) {
			val unchanged = if (controlCanvas.id == current.activeCanvas.id && controlCanvas.mode == CanvasMode.PREVIEW) {
				current.animationEnabled == targetAnim &&
					current.mouseTrackingEnabled == tracking &&
					current.smoothMouseTracking == frame.smoothTracking
			} else {
				val pres = controlCanvas.session(CanvasMode.PREVIEW).presentation
				pres.animationEnabled == targetAnim &&
					pres.mouseTrackingEnabled == tracking &&
					pres.smoothMouseTracking == frame.smoothTracking
			}
			if (unchanged) return@synchronized
		}
		vm.updateCanvasPresentation(current.activeWorkspace.id, controlCanvas.id, CanvasMode.PREVIEW) {
			if (it.projectOpenGeneration != current.projectOpenGeneration) return@updateCanvasPresentation it
			it.copy(
				animationEnabled = targetAnim,
				previewParameterValues = if (keepPreviewValues) it.previewParameterValues else vm.parameterScrubPose(it, values),
				mouseTrackingEnabled = tracking,
				smoothMouseTracking = frame.smoothTracking,
			)
		}
	}

	fun stopPlaybackForAuthoring() {
		if (!vm._state.value.previewPanelState().animationEnabled && !vm.motionEditor.playing) return
		if (vm.editingMotionClip() != null && vm.motionEditor.playing) configurePlayback("pause")
		else configurePlayback("animation", buildJsonObject { put("enabled", false) })
	}

	fun togglePreviewPlayback() {
		val playing = vm._state.value.previewPanelState().animationEnabled
		if (vm.editingMotionClip() != null) setMotionEditorPlaying(!playing)
		else vm.setAnimationEnabled(!playing)
	}

	fun syncPlaybackSession() {
		val state = vm.currentWorkspaceState() ?: return
		val current = vm._state.value
		if (current.previewModel == null) return
		if (matchesPlaybackSync(current.projectOpenGeneration, current.activeWorkspace.id, state)) return
		val panel = current.previewPanelState()
		if (!configurePlayback("tracking", buildJsonObject { put("enabled", panel.mouseTrackingEnabled); put("smooth", panel.smoothMouseTracking) }, state)) return
		if (panel.animationEnabled && vm.editingMotionClip(current) == null) {
			configurePlayback("animation", buildJsonObject { put("enabled", true) }, state)
		}
	}

	fun setMotionEditorPlaying(playing: Boolean) {
		val clip = vm.editingMotionClip()
		if (playing && clip == null) return
		vm.motionEditor.syncPlayheadSnapshot()
		if (playing && clip != null) {
			val time = vm.motionEditor.livePlayhead.takeIf { it < clip.duration - 1e-4f } ?: 0f
			configurePlayback("start", buildJsonObject { put("clip_id", vm.motionEditor.clipId ?: clip.id); put("time", time) })
		} else {
			configurePlayback("pause")
		}
	}

	fun stopMotionEditorPlayback() {
		vm.motionEditor.syncPlayheadSnapshot()
		configurePlayback("stop")
	}

	fun openMotionAids(state: PSD2LiveState = vm._state.value): MotionTimelineAids =
		state.timelineAids.clip(vm.motionEditor.clipId)

	private fun editTimelineAids(edit: TimelineAidsEdit) {
		try {
			vm.editSavedProjectData(WorkspaceAuxiliaryEdit.EditTimeline(edit))
		} catch (failure: Exception) {
			if (failure is CancellationException) throw failure
			vm.mutateState { it.copy(statusText = failure.message ?: "Could not change the timeline") }
		}
	}

	fun toggleMotionBookmark(parameterId: String) {
		val marked = parameterId in vm._state.value.timelineAids.bookmarks
		editTimelineAids(TimelineAidsEdit.Bookmark(parameterId, !marked))
	}

	fun toggleMotionShy(parameterId: String) {
		val clipId = vm.motionEditor.clipId ?: return
		editTimelineAids(TimelineAidsEdit.Shy(clipId, parameterId, parameterId !in openMotionAids().shy))
	}

	fun toggleMotionFreeze(parameterId: String) {
		val clipId = vm.motionEditor.clipId ?: return
		val clip = vm.editingMotionClip() ?: return
		val frozen = parameterId in openMotionAids().frozen
		val value = if (frozen) null
		else clip.curve(parameterId)?.let { MotionClips.sample(it, vm.motionEditor.livePlayhead.coerceIn(0f, clip.duration)) } ?: return
		val limits = vm.motionKeyLimits()[parameterId]
		editTimelineAids(TimelineAidsEdit.Freeze(clipId, parameterId, value?.let { v -> limits?.let(v::coerceIn) ?: v }))
		if (!frozen) vm.motionEditor.selection = vm.motionEditor.selection.filterTo(HashSet()) { it.parameterId != parameterId }
		if (!vm.motionEditor.playing) setMotionPlayhead(vm.motionEditor.livePlayhead)
	}

	fun addMotionMarker(time: Float = vm.motionEditor.livePlayhead) {
		val clipId = vm.motionEditor.clipId ?: return
		val clip = vm.editingMotionClip() ?: return
		val aids = openMotionAids()
		val at = MotionTimelineGeometry.snap(time.coerceIn(0f, clip.duration), clip.fps, vm.motionEditor.snapToFrames)
		if (aids.markers.any { abs(it.time - at) < MotionClips.TIME_EPSILON }) return
		editTimelineAids(
			TimelineAidsEdit.PutMarker(
				clipId,
				TimelineMarker(TimelineAidsEdits.nextMarkerId(aids), at, color = aids.markers.size % TimelineAidsEdits.COLORS),
			),
		)
	}

	fun updateMotionMarker(marker: TimelineMarker) {
		val clipId = vm.motionEditor.clipId ?: return
		if (openMotionAids().markers.none { it == marker }) editTimelineAids(TimelineAidsEdit.PutMarker(clipId, marker))
	}

	fun deleteMotionMarker(id: String) {
		val clipId = vm.motionEditor.clipId ?: return
		editTimelineAids(TimelineAidsEdit.DeleteMarker(clipId, id))
	}

	fun jumpToMotionMarker(forward: Boolean) {
		val now = vm.motionEditor.livePlayhead
		val times = openMotionAids().markers.map { it.time }
		val target = if (forward) times.filter { it > now + MotionClips.TIME_EPSILON }.minOrNull()
		else times.filter { it < now - MotionClips.TIME_EPSILON }.maxOrNull()
		target?.let(::setMotionPlayhead)
	}

	fun closeMotionLoop() {
		val clip = vm.editingMotionClip() ?: return
		val frozen = openMotionAids().frozen
		val curves = clip.curves.map { it.parameterId }.filter { it !in frozen }.ifEmpty { return }
		editTimeline(
			"close_loop",
			buildJsonObject { putJsonArray("parameters") { curves.forEach { add(JsonPrimitive(it)) } } },
		)
	}
}
