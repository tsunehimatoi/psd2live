/**
 * Warp topology and Bezier control edits and command execution against candidate models.
 */
package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigWarpTopology
import io.github.psd2live.core.scene.SceneBezierEdits
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.model.Deformer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Scalar requests are compiled once against the candidate; dense forms remain internal. */
object WorkspaceWarpControlEdits {
    val supported = setOf("warp_set_topology", "warp_bezier_divisions", "warp_bezier_anchor", "warp_bezier_handle", "warp_bezier_reset")

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
        require(operation.operation in supported)
        val request = operation.request
        validateOperationSchema(request, WorkspaceWarpControlSchemas.request(operation.operation, includeState = false), "request")
        val target = request.reqString("target")
        require(target.startsWith("warp:") && target.substringAfter(':').isNotBlank()) { "Use a warp:id handle" }
        val id = target.substringAfter(':')
        val command = if (operation.operation == "warp_set_topology") {
            val warp = model.rig.puppet.deformers.singleOrNull { it.id.raw == id } as? Deformer.Warp ?: error("Warp not found: $id")
            val rows = request.reqInt("rows"); val columns = request.reqInt("columns")
            if (rows == warp.rows && columns == warp.columns) return document
            RigWarpTopology.prepare(model.rig.puppet, id, rows, columns)
        } else {
            SceneBezierEdits.prepare(model.rig.puppet, operation.operation.removePrefix("warp_bezier_"), request)
        }
        return WorkspaceDocumentEdits.journal(document, model, JsonArray(listOf(command)))
    }
}

data class WorkspaceWarpControlCommit(val commit: WorkspaceCommit<RigPreviewModel>, val output: JsonObject)

class WorkspaceWarpControlCommands(private val runtime: WorkspaceRuntime<RigPreviewModel>) {
    private val documents = WorkspaceDocumentCommands(runtime)
    suspend fun execute(projectId: String, state: String, operation: WorkspaceDocumentOperation, author: MutationAuthor,
                        beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> }): WorkspaceWarpControlCommit {
        val context = currentCoroutineContext(); val before = runtime.capture()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        require(projectId == before.projectId)
        context.ensureActive(); context[WorkspaceJobContext]?.progress(0.1f, "Preparing Warp controls")
        val result = documents.execute(projectId, state, "Edit Warp controls", listOf(operation), author, beforeCommit = { capture, document, model ->
            context.ensureActive(); context[WorkspaceJobContext]?.progress(0.95f, "Committing Warp controls")
            beforeCommit(capture, document, model)
        })
        val mutation = WorkspaceDocumentCommands.mutationResult(before, result, "Edit Warp controls", listOf(operation))
        val output = JsonObject(mutation.compact() + buildJsonObject {
            put("target", operation.request.getValue("target"))
            if (operation.operation == "warp_set_topology") {
                val targetId = operation.request.reqString("target").substringAfter(':')
                val rows = operation.request.reqInt("rows")
                val columns = operation.request.reqInt("columns")
                val error = if (result.applied) {
                    runCatching { RigWarpTopology.prepare(before.model.rig.puppet, targetId, rows, columns).getValue("max_surface_error") }
                        .getOrDefault(JsonPrimitive(0f))
                } else JsonPrimitive(0f)
                put("max_surface_error", error)
                put("error_space", "parent_local"); put("probe_divisions", 64)
            }
        })
        context[WorkspaceWarpControlJobExecution]?.committed(WorkspaceOperationOutput(output))
        return WorkspaceWarpControlCommit(result, output)
    }
}

class WorkspaceWarpControlJobExecution(private val completion: WorkspaceJobCompletion) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkspaceWarpControlJobExecution>
    fun committed(output: WorkspaceOperationOutput) = completion.committed(output)
}
