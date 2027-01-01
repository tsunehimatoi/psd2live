/** Immediate-mode layer deletion edit and command runner returning committed layer diffs. */
package io.github.psd2live.application

import io.github.psd2live.application.scene.SceneDeleteMutation
import io.github.psd2live.application.scene.SceneDeleteTarget
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceMutationResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Immediate-Mode true layer deletion via [SceneDeleteMutation.delete]:
 * removes the layer and its directly owned ArtMeshes cleanly with zero soft-delete ghosts
 * (copied ArtMeshes sharing the same `AssetId` remain untouched; undo restores via Merkle history).
 */
object WorkspaceLayerEdits {
    const val DELETE = "layer_delete"
    val supported = setOf(DELETE)

    fun apply(document: WorkspaceDocument, model: RigPreviewModel, operation: WorkspaceDocumentOperation): WorkspaceDocument {
        require(operation.operation == DELETE) { "Not a layer membership operation: ${operation.operation}" }
        val id = operation.request.getValue("layer_id").jsonPrimitive.content
        val known = document.source.layers.mapTo(HashSet()) { it.id.raw } +
            model.analysis.layers.map { it.source.id.raw } +
            document.scene.meshes.map { it.id } +
            document.scene.meshes.mapNotNull { it.layerId }
        require(id in known) { "Layer not found: $id" }
        return delete(document, model, id)
    }

    fun delete(document: WorkspaceDocument, model: RigPreviewModel, id: String): WorkspaceDocument {
        val targets = ArrayList<SceneDeleteTarget>(2)
        if (document.source.layers.any { it.id.raw == id } || document.scene.meshes.any { it.layerId == id }) {
            targets += SceneDeleteTarget.CanvasLayer(id)
        }
        if (document.scene.mesh(id) != null) {
            targets += SceneDeleteTarget.Mesh(id)
        }
        if (targets.isEmpty()) targets += SceneDeleteTarget.CanvasLayer(id)
        val res = SceneDeleteMutation.delete(document, document.scene, targets)
        return res.document.withScene(res.scene)
    }
}

data class WorkspaceLayerCommit(val commit: WorkspaceCommit<RigPreviewModel>, val mutation: WorkspaceMutationResult)

class WorkspaceLayerCommands(private val runtime: WorkspaceRuntime<RigPreviewModel>) {
    private val commands = WorkspaceDocumentCommands(runtime)

    suspend fun execute(
        projectId: String,
        state: String,
        operation: WorkspaceDocumentOperation,
        summary: String,
        author: MutationAuthor,
        taskId: String? = null,
        beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> },
    ): WorkspaceLayerCommit {
        require(operation.operation in WorkspaceLayerEdits.supported)
        val context = currentCoroutineContext()
        val job = context[WorkspaceLayerJobExecution]
        job?.check(operation.operation)
        val before = runtime.capture()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        require(projectId == before.projectId) { "Operation targets another project" }
        context.ensureActive()
        context[WorkspaceJobContext]?.progress(0.1f, "Preparing layer membership")
        val result = commands.executeCandidate(
            projectId,
            state,
            summary,
            author,
            taskId,
            mutation = { document, model ->
                WorkspaceDocumentEdits.apply(operation, document, model).also {
                    context.ensureActive()
                    context[WorkspaceJobContext]?.progress(0.3f, "Rebuilding layer membership")
                }
            },
            beforeCommit = { captured, document, model ->
                context.ensureActive()
                context[WorkspaceJobContext]?.progress(0.95f, "Committing layer membership")
                beforeCommit(captured, document, model)
            },
        )
        val beforeSourceIds = before.document.source.layers.mapTo(LinkedHashSet()) { it.id.raw }
        val afterSourceIds = result.capture.document.source.layers.mapTo(LinkedHashSet()) { it.id.raw }
        val beforeMeshIds = before.document.scene.meshes.mapTo(LinkedHashSet()) { it.id }
        val afterMeshIds = result.capture.document.scene.meshes.mapTo(LinkedHashSet()) { it.id }
        val changed = ((beforeSourceIds - afterSourceIds) + (afterSourceIds - beforeSourceIds) +
            (beforeMeshIds - afterMeshIds) + (afterMeshIds - beforeMeshIds)).distinct()
        val mutation = WorkspaceMutationResult(
            result.capture.historyHead,
            result.capture.revision,
            changed,
            summary,
            applied = result.applied,
            state = result.capture.state,
            projectId = result.capture.projectId,
        )
        job?.committed(operation.operation, mutation.layerResult())
        return WorkspaceLayerCommit(result, mutation)
    }
}

fun WorkspaceMutationResult.layerResult() = buildJsonObject {
    put("state", requireNotNull(state))
    put("project_id", requireNotNull(projectId))
    put("history_node_id", historyNodeId)
    put("revision", revisionId)
    put("applied", applied)
    if (affectedLayerIds.isNotEmpty()) put("affectedLayerIds", JsonArray(affectedLayerIds.map(::JsonPrimitive)))
    if (affectedObjectIds.isNotEmpty()) put("affectedObjectIds", JsonArray(affectedObjectIds.map(::JsonPrimitive)))
}

class WorkspaceLayerJobExecution(private val operation: String, private val completion: WorkspaceJobCompletion) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkspaceLayerJobExecution>
    fun check(actual: String) { require(actual == operation) { "A nested command cannot replace the active layer operation" } }
    fun committed(actual: String, result: JsonObject) { check(actual); completion.committed(WorkspaceOperationOutput(result)) }
}
