/** Registers the motion_bake_physics operation to bake active model physics into a motion clip. */
package io.github.psd2live.application

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.PhysicsMotionBake
import kotlinx.serialization.json.*

const val PHYSICS_MOTION_BAKE = "motion_bake_physics"

fun registerPhysicsMotionBakeOperation(registry: WorkspaceOperationRegistry, workspace: WorkspaceBackend, jobs: WorkspaceJobs) {
    val schema = WorkspaceResultSchema
    WorkspaceMotionBakeOperations.register(registry, workspace, jobs, PHYSICS_MOTION_BAKE,
        "Bake one pass of an authored source clip through all currently active model physics, including compatible baked mesh simulations. " +
            "The new non-looping clip keeps source curves and events and keys the driven outputs. Any tail holds the last source pose. " +
            "The workspace's physics settings and the source clip are unchanged. Play or export with live physics disabled to use the baked output alone.",
        fields = mapOf("source_clip_id" to schema.handle(), "tail_seconds" to schema.number(0, 30)),
        required = setOf("source_clip_id"),
        defaultFps = 60,
        sourceClipField = "source_clip_id",
    ) { queries, request, fps, checkpoint ->
        val sourceId = request.getValue("source_clip_id").jsonPrimitive.content
        val source = requireNotNull(queries.motionClips().find { it.id == sourceId }) { "Authored source motion not found: $sourceId" }
        val duration = source.duration + (request["tail_seconds"]?.jsonPrimitive?.float ?: 0f)
        val parameters = requireNotNull(queries.currentPuppet()) { "Generate the rig before baking a motion" }.parameters
        val groups = queries.activePhysics()
        val curves = PhysicsMotionBake.curves(source, groups, parameters, queries.physicsFps(), fps,
            WorkspaceMotionBakeOperations.sampleTimes(duration, fps), checkpoint)
        val driven = groups.flatMapTo(HashSet()) { it.outputParameters }
        MotionClip(source.id, source.name + " Physics", duration = duration, fps = fps.toFloat(),
            fadeIn = source.fadeIn, fadeOut = source.fadeOut, curves = curves, events = source.events,
            runtimeDefaultFades = source.runtimeDefaultFades, capturedRanges = source.capturedRanges.filterKeys { it !in driven })
    }
}
