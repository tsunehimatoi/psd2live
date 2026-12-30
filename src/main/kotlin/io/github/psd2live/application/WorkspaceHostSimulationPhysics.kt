package io.github.psd2live.application

import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.core.sim.ModelPresets
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceModelViewRequest
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.WorkspaceRenderedView
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Path

/** Simulation, swing, independent warp, and physics operations for [WorkspaceHost]. */

internal suspend fun <V> WorkspaceHost<V>.doSimulationCommand(
    operation: WorkspaceDocumentOperation,
    expectedState: String,
    summary: String,
    author: MutationAuthor = MutationAuthor.AGENT,
    taskId: String? = null,
    autoBake: Boolean? = null,
): Pair<WorkspaceMutationResult, JsonObject> = editMutex.withLock {
    val before = captureForMutation()
    requireExpected(expectedState, before)
    require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
    val current = presentation.current()
    if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
    val result = simulationCommands.execute(before.projectId, before.state, operation, summary, mutationAuthor(author), taskId, autoBake) { _, document, model ->
        showCommit(model, document, summary, current)
    }
    if (result.commit.applied) {
        scheduleHistoryPersistence(before.projectId)
        presentation.historyChanged(history())
        presentation.modelPublished(result.commit.capture.model)
    }
    result.mutation to result.report
}

internal suspend fun <V> WorkspaceHost<V>.doPutSimulation(
    arguments: JsonObject,
    expectedState: String,
    taskId: String?,
    autoBake: Boolean?,
): Pair<WorkspaceMutationResult, JsonObject> = doSimulationCommand(
    WorkspaceDocumentOperation("simulation_put", arguments),
    expectedState,
    "Set simulation ${arguments.getValue("id").jsonPrimitive.content}",
    taskId = taskId,
    autoBake = autoBake,
)

internal suspend fun <V> WorkspaceHost<V>.doApplyModelPreset(
    preset: ModelPresets.Preset,
    layers: Set<String>,
    expectedState: String,
    author: MutationAuthor,
    autoBake: Boolean?,
): Pair<WorkspaceMutationResult, JsonObject> = doSimulationCommand(
    WorkspaceDocumentOperation(
        "model_apply_preset",
        buildJsonObject {
            put("preset", preset.jsonName)
            put("layers", JsonArray(layers.map { JsonPrimitive(it) }))
        },
    ),
    expectedState,
    "Applied model preset ${preset.jsonName}",
    author,
    autoBake = autoBake,
)

internal suspend fun <V> WorkspaceHost<V>.doRestoreClassicHair(
    front: Boolean,
    expectedState: String,
    author: MutationAuthor,
    sway: Boolean,
): WorkspaceMutationResult = doSimulationCommand(
    WorkspaceDocumentOperation(
        "model_apply_preset",
        buildJsonObject {
            put("preset", if (front) "classic_front_hair" else "classic_back_hair")
            put("sway", sway)
        },
    ),
    expectedState,
    if (front) "Restored classic front hair sway" else "Restored classic back hair sway",
    author,
).first

internal suspend fun <V> WorkspaceHost<V>.doRemoveClothingPresets(
    expectedState: String,
    author: MutationAuthor,
): WorkspaceMutationResult = doSimulationCommand(
    WorkspaceDocumentOperation("model_apply_preset", buildJsonObject { put("preset", "remove_clothing") }),
    expectedState,
    "Removed clothing simulation presets",
    author,
).first

internal suspend fun <V> WorkspaceHost<V>.doDeleteSimulation(
    id: String,
    expectedState: String,
): WorkspaceMutationResult = doSimulationCommand(
    WorkspaceDocumentOperation("simulation_delete", buildJsonObject { put("id", id) }),
    expectedState,
    "Deleted simulation $id",
).first

internal suspend fun <V> WorkspaceHost<V>.doBakeSimulation(
    id: String,
    expectedState: String,
): Pair<WorkspaceMutationResult, JsonObject> = doSimulationCommand(
    WorkspaceDocumentOperation("simulation_bake", buildJsonObject { put("id", id) }),
    expectedState,
    "Baked simulation $id",
)

internal suspend fun <V> WorkspaceHost<V>.doPutSimulationBake(
    id: String,
    bake: SimBakeResult?,
    expectedState: String,
): WorkspaceMutationResult =
    if (bake == null) {
        doSimulationCommand(
            WorkspaceDocumentOperation("simulation_clear_bake", buildJsonObject { put("id", id) }),
            expectedState,
            "Cleared simulation bake $id",
        ).first
    } else {
        doPutSimulationBakes(mapOf(id to bake), expectedState, "Baked simulation $id", id)
    }

internal suspend fun <V> WorkspaceHost<V>.doPutSimulationBakes(
    bakes: Map<String, SimBakeResult?>,
    expectedState: String,
): WorkspaceMutationResult = doPutSimulationBakes(
    bakes,
    expectedState,
    if (bakes.values.any { it != null }) "Baked simulations ${bakes.keys.joinToString()}" else "Cleared simulation bakes ${bakes.keys.joinToString()}",
    bakes.keys.firstOrNull() ?: "simulation",
)

private suspend fun <V> WorkspaceHost<V>.doPutSimulationBakes(
    bakes: Map<String, SimBakeResult?>,
    expectedState: String,
    summary: String,
    affected: String,
): WorkspaceMutationResult = mutateRigKeyform(expectedState, null, summary, affected) { document, _ ->
    WorkspaceSimulationEdits.withBakes(document, bakes)
}

internal suspend fun <V> WorkspaceHost<V>.doControlSwingPreview(
    arguments: JsonObject,
    author: MutationAuthor,
): WorkspaceSwingPreview = editMutex.withLock {
    val capture = captureForMutation()
    requireExpected(arguments.getValue("state").jsonPrimitive.content, capture)
    val current = presentation.current()
    val result = swingSessions.execute(capture.projectId, capture.state, current.facts().activeWorkspaceId, arguments, mutationAuthor(author)) { _, document, model ->
        showCommit(model, document, "Set swing preview", current)
    }
    presentation.swingPreview(result)
    if (arguments.getValue("mode").jsonPrimitive.content == "commit") {
        scheduleHistoryPersistence(capture.projectId)
        presentation.historyChanged(history())
        presentation.modelPublished(runtime.capture().model)
    }
    result
}

internal suspend fun <V> WorkspaceHost<V>.doControlSimulationPreview(arguments: JsonObject): WorkspaceSimulationPreview {
    val (capture, workspace) = synchronized(historyLock) { runtime.capture() to presentation.current().facts().activeWorkspaceId }
    requireExpected(arguments.getValue("state").jsonPrimitive.content, capture)
    val result = simulationPreviewSessions.control(capture.projectId, capture.state, workspace, arguments)
    currentCoroutineContext().ensureActive()
    presentation.simulationPreview(result)
    return result
}

internal suspend fun <V> WorkspaceHost<V>.doStepSimulationPreview(arguments: JsonObject): WorkspaceSimulationPreview {
    val (capture, workspace) = synchronized(historyLock) { runtime.capture() to presentation.current().facts().activeWorkspaceId }
    requireExpected(arguments.getValue("state").jsonPrimitive.content, capture)
    val result = simulationPreviewSessions.step(capture.projectId, capture.state, workspace, arguments)
    currentCoroutineContext().ensureActive()
    presentation.simulationPreview(result)
    return result
}

internal fun <V> WorkspaceHost<V>.doControlPhysicsAudition(arguments: JsonObject): JsonObject {
    val (capture, workspace) = synchronized(historyLock) { runtime.capture() to presentation.current().facts().activeWorkspaceId }
    requireExpected(arguments.getValue("state").jsonPrimitive.content, capture)
    return physicsAuditionSessions.control(capture.projectId, capture.state, workspace, arguments)
}

internal fun <V> WorkspaceHost<V>.doStepPhysicsAudition(arguments: JsonObject): JsonObject {
    val (capture, workspace) = synchronized(historyLock) { runtime.capture() to presentation.current().facts().activeWorkspaceId }
    requireExpected(arguments.getValue("state").jsonPrimitive.content, capture)
    return physicsAuditionSessions.step(capture.projectId, capture.state, workspace, arguments)
}

internal suspend fun <V> WorkspaceHost<V>.doRenderSimulationPreview(
    sessionId: String,
    request: WorkspaceModelViewRequest,
): WorkspaceRenderedView {
    val (read, preview, store) = synchronized(historyLock) {
        val read = runtime.read()
        val capture = requireNotNull(read.runtime.capture)
        val preview = simulationPreviewSessions.get(capture.projectId, presentation.current().facts().activeWorkspaceId, sessionId)
        if (preview.report.getValue("stale").jsonPrimitive.boolean) {
            throw WorkspaceConflict(preview.report.getValue("state").jsonPrimitive.content, capture.state)
        }
        Triple(read, preview, workspaceStore)
    }
    require(request.parameters.isEmpty()) { "A simulation observation uses its evaluated frame pose" }
    val capture = requireNotNull(read.runtime.capture)
    return WorkspaceRenderSession(read, { view -> remember(capture.projectId, store, view) }).renderModel(
        preview.model,
        capture.revision,
        request.copy(
            parameters = preview.values.mapKeys { it.key.raw },
            includeLayerIds = request.includeLayerIds ?: capture.document.renderVisibleLayers(preview.model),
        ),
        preview.frame.positions,
    )
}

internal suspend fun <V> WorkspaceHost<V>.doRenderSwingPreview(
    sessionId: String,
    request: WorkspaceModelViewRequest,
): WorkspaceRenderedView {
    val (read, preview, store) = synchronized(historyLock) {
        val read = runtime.read()
        val capture = requireNotNull(read.runtime.capture)
        val preview = swingSessions.get(presentation.current().facts().activeWorkspaceId, sessionId)
        if (preview.report.getValue("state").jsonPrimitive.content != capture.state) {
            throw WorkspaceConflict(preview.report.getValue("state").jsonPrimitive.content, capture.state)
        }
        Triple(read, preview, workspaceStore)
    }
    val capture = requireNotNull(read.runtime.capture)
    return WorkspaceRenderSession(read, { view -> remember(capture.projectId, store, view) }).renderModel(
        preview.model,
        capture.revision,
        request.copy(
            parameters = preview.values.mapKeys { it.key.raw } + request.parameters,
            includeLayerIds = request.includeLayerIds ?: capture.document.renderVisibleLayers(preview.model),
        ),
    )
}

internal suspend fun <V> WorkspaceHost<V>.doPutSwing(
    edit: RigSwingEdit,
    estimatePhysics: Boolean,
    expectedState: String,
    taskId: String?,
    author: MutationAuthor,
): WorkspaceMutationResult = mutateRigKeyform(expectedState, taskId, "Set swing ${edit.id}", edit.id, author) { document, puppet ->
    WorkspaceDocumentEdits.swing(document, puppet, edit, estimatePhysics)
}

internal suspend fun <V> WorkspaceHost<V>.doDeleteSwing(
    id: String,
    bake: Boolean,
    expectedState: String,
    author: MutationAuthor,
): WorkspaceMutationResult = mutateModel(expectedState, null, if (bake) "Baked swing $id" else "Deleted swing $id", id, author) { document, model ->
    WorkspaceDocumentEdits.removeSwing(document, model, id, bake)
}

internal suspend fun <V> WorkspaceHost<V>.doEditWarpControls(
    operation: String,
    expectedState: String,
    request: JsonObject,
    author: MutationAuthor,
): JsonObject = editMutex.withLock {
    val before = captureForMutation()
    requireExpected(expectedState, before)
    require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
    val current = presentation.current()
    if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
    val result = warpControlCommands.execute(before.projectId, before.state, WorkspaceDocumentOperation(operation, request), mutationAuthor(author)) { _, document, model ->
        showCommit(model, document, "Edit Warp controls", current)
    }
    if (result.commit.applied) {
        scheduleHistoryPersistence(before.projectId)
        presentation.historyChanged(history())
        presentation.modelPublished(result.commit.capture.model)
    }
    result.output
}

internal suspend fun <V> WorkspaceHost<V>.doIndependentWarp(
    request: JsonObject,
    expectedState: String,
): WorkspaceMutationResult = editMutex.withLock {
    val before = captureForMutation()
    requireExpected(expectedState, before)
    require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
    val current = presentation.current()
    if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
    val result = warpCommands.execute(before.projectId, before.state, request, mutationAuthor(MutationAuthor.AGENT)) { _, document, model ->
        showCommit(model, document, "Created independent Warp", current)
    }
    if (result.commit.applied) {
        scheduleHistoryPersistence(before.projectId)
        presentation.historyChanged(history())
        presentation.modelPublished(result.commit.capture.model)
    }
    result.mutation
}

internal suspend fun <V> WorkspaceHost<V>.doPutPhysics(
    arguments: JsonObject,
    expectedState: String,
    taskId: String?,
): WorkspaceMutationResult {
    val id = arguments["id"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("id is required")
    return doPhysicsCommand(WorkspaceDocumentOperation("physics_put", arguments), expectedState, "Set physics $id", taskId).first
}

internal suspend fun <V> WorkspaceHost<V>.doConfigurePhysics(
    order: List<String>?,
    fps: Int?,
    expectedState: String,
): WorkspaceMutationResult = doPhysicsCommand(
    WorkspaceDocumentOperation(
        "physics_config",
        buildJsonObject {
            order?.let { put("order", JsonArray(it.map { id -> JsonPrimitive(id) })) }
            fps?.let { put("fps", it) }
        },
    ),
    expectedState,
    "Configured physics",
).first

internal suspend fun <V> WorkspaceHost<V>.doImportPhysics(
    path: String,
    expectedState: String,
): Pair<WorkspaceMutationResult, JsonObject> = doPhysicsCommand(
    WorkspaceDocumentOperation("physics_import", buildJsonObject { put("path", path) }),
    expectedState,
    "Imported physics ${Path.of(path).fileName}",
)

internal suspend fun <V> WorkspaceHost<V>.doFitPhysics(
    id: String,
    target: Float,
    expectedState: String,
    observedPeaks: Map<Int, Float>?,
): WorkspaceMutationResult = doPhysicsCommand(
    WorkspaceDocumentOperation(
        "physics_fit",
        buildJsonObject {
            put("id", id)
            put("target", target * 100f)
            observedPeaks?.let { peaks ->
                put(
                    "observed_peaks",
                    buildJsonObject { peaks.toSortedMap().forEach { (index, reach) -> put(index.toString(), reach) } },
                )
            }
        },
    ),
    expectedState,
    "Fitted physics scales $id",
).first

internal suspend fun <V> WorkspaceHost<V>.doPhysicsCommand(
    operation: WorkspaceDocumentOperation,
    expectedState: String,
    summary: String,
    taskId: String? = null,
): Pair<WorkspaceMutationResult, JsonObject> = editMutex.withLock {
    val before = captureForMutation()
    requireExpected(expectedState, before)
    require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
    val current = presentation.current()
    if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
    val result = physicsCommands.execute(before.projectId, before.state, operation, summary, mutationAuthor(MutationAuthor.AGENT), taskId) { _, document, model ->
        showCommit(model, document, summary, current)
    }
    if (result.commit.applied) {
        scheduleHistoryPersistence(before.projectId)
        presentation.historyChanged(history())
        presentation.modelPublished(result.commit.capture.model)
    }
    result.mutation to result.report
}

internal suspend fun <V> WorkspaceHost<V>.doEditPhysics(
    intent: WorkspacePhysicsIntent,
    expectedState: String,
): Pair<WorkspaceMutationResult, JsonObject> = editMutex.withLock {
    val before = captureForMutation()
    requireExpected(expectedState, before)
    require(recoveringProjectId != before.projectId) { "Workspace is still being restored; retry shortly" }
    val current = presentation.current()
    if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
    val summary = "Edit physics group"
    val result = physicsCommands.executeIntent(before.projectId, before.state, intent, summary, mutationAuthor(MutationAuthor.USER)) { _, document, model ->
        showCommit(model, document, summary, current)
    }
    if (result.commit.applied) {
        scheduleHistoryPersistence(before.projectId)
        presentation.historyChanged(history())
        presentation.modelPublished(result.commit.capture.model)
    }
    result.mutation to result.report
}
