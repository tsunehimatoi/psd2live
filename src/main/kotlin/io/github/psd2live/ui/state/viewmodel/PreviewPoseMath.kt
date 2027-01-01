/** Pure preview pose merging helpers, layout animation presentation checks, and workspace bake job runner. */
package io.github.psd2live.ui.state

import io.github.psd2live.project.MutationAuthor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.application.WorkspaceBackend
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.boolean
import io.github.psd2live.rig.model.ParameterId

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

internal fun showsLayoutAnimationPreview(state: PSD2LiveState): Boolean =
	state.activeWorkspace.preset == WorkspacePreset.LAYOUT && state.previewLive && state.previewModel != null &&
		state.layout.generation.generated && state.layout.generation.pendingLayerIds.isNotEmpty()

internal fun sameLayoutAnimationInputs(before: PSD2LiveState?, after: PSD2LiveState?): Boolean =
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
