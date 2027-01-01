/**
 * Shared registration and frame-sampling helpers for background motion-baking operations.
 */
package io.github.psd2live.application

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.MotionClips
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.ceil

object WorkspaceMotionBakeOperations {
    private val schema = WorkspaceResultSchema
    val result = schema.obj(WorkspaceAuthoringResultSchemas.compactFields + mapOf(
        "clip_id" to schema.handle(), "name" to schema.handle(), "duration" to schema.number(0), "fps" to schema.integer(1, 120),
    ), schema.identity.keys + setOf("clip_id", "name", "duration", "fps"))

    fun register(
        registry: WorkspaceOperationRegistry,
        workspace: WorkspaceBackend,
        jobs: WorkspaceJobs,
        id: String,
        description: String,
        fields: Map<String, JsonObject>,
        required: Set<String>,
        defaultFps: Int,
        sourceClipField: String? = null,
        bake: (WorkspaceQueries, JsonObject, Int, () -> Unit) -> MotionClip,
    ) {
        val requestSchema = schema.obj(fields + mapOf(
            "name" to schema.handle(), "fps" to schema.integer(1, 120),
        ), required)
        registry.register(WorkspaceOperationDefinition(id, description, requestSchema, WorkspaceOperationKind.DOCUMENT,
            jobBacked = true, resultSchema = requireNotNull(WorkspaceJobResultSchemas.operationOutput(id)), jobResultSchema = result)) { request, _ ->
            val queries = workspace.captureQueries()
            startWorkspaceOperationJob(queries, jobs, id) {
                val captured = queries.snapshot()
                val auxiliary = workspace.savedProjectData()
                if (auxiliary.projectId != captured.projectId) throw WorkspaceProjectConflict(captured.projectId, auxiliary.projectId)
                if (auxiliary.state != captured.state) throw WorkspaceConflict(captured.state, auxiliary.state)
                val context = currentCoroutineContext()
                val fps = request.optInt("fps") ?: defaultFps
                val generated = bake(queries, request, fps) { context.ensureActive() }
                val clips = queries.motionClips()
                val requestedName = request.optString("name")?.trim() ?: generated.name
                val clip = generated.copy(id = MotionClips.newId(clips, auxiliary.data.timelineAids.clips.keys),
                    name = MotionClips.uniqueName(clips, requestedName))
                context.ensureActive()
                val mutation = workspace.editMotion(captured.state, buildJsonObject {
                    put("mode", "put")
                    put("id", clip.id)
                    put("clip", MotionClips.toJson(clip))
                }, bakeSourceClipId = sourceClipField?.let { request.reqString(it) })
                WorkspaceOperationOutput(JsonObject(mutation.compact() + mapOf(
                    "clip_id" to JsonPrimitive(clip.id), "name" to JsonPrimitive(clip.name),
                    "duration" to JsonPrimitive(clip.duration), "fps" to JsonPrimitive(fps),
                )))
            }
        }
    }

    /** The last sample is the clip endpoint even when the duration contains a partial frame. */
    fun sampleTimes(duration: Float, fps: Int): FloatArray {
        val completeFrames = ceil(duration.toDouble() * fps).toInt() - 1
        val lastGridTime = completeFrames.toFloat() / fps
        val interiorFrames = if (duration - lastGridTime < MotionClips.TIME_EPSILON) completeFrames - 1 else completeFrames
        require(duration >= 0.001f && interiorFrames in 0..4094) {
            "Bake duration must be at least 0.001 seconds and fit within 4096 keys per curve; lower fps for a longer clip"
        }
        return FloatArray(interiorFrames + 2) { frame ->
            if (frame <= interiorFrames) frame.toFloat() / fps else duration
        }
    }
}
