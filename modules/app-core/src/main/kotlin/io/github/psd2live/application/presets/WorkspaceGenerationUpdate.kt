/** No-op compatibility boundary for legacy generation updates superseded by modifier stacks. */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.core.*
import io.github.psd2live.project.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Legacy generation update command retained as a no-op compatibility boundary; modern documents update
 * generated content directly through their modifier stack.
 */
object WorkspaceGenerationUpdate {
    const val OP = "rig_update_generation"
    val supported = setOf(OP)

    class Result(val document: WorkspaceDocument, val updated: Boolean, val issues: List<RigRegeneration.Issue>)

    /** Modern documents use explicit modifiers rather than stored generation checkpoints. */
    fun updatable(overlay: RigEditOverlay): Boolean = false

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel,
              work: WorkspaceRasterWork = WorkspaceRasterWork.Direct): WorkspaceDocument {
        require(operation.operation in supported)
        return update(document, model, work).document
    }

    /** Returns [document] unchanged; generated content is managed by modifiers. */
    fun update(document: WorkspaceDocument, model: RigPreviewModel, work: WorkspaceRasterWork = WorkspaceRasterWork.Direct): Result {
        require(document.rigEdits.modifierStack == null) { "Update generated content through its modifier instead of legacy regeneration" }
        require(document.atlas.mode != AtlasMode.EXTERNAL) { "An imported model has no generated rig to update" }
        return Result(document, false, emptyList())
    }

    fun issues(issues: List<RigRegeneration.Issue>) = JsonArray(issues.map { issue -> buildJsonObject {
        put("kind", issue.kind.code); put("target", issue.target); if (issue.detail.isNotEmpty()) put("detail", issue.detail)
    } })
}

data class WorkspaceGenerationUpdateCommit(val commit: WorkspaceCommit<RigPreviewModel>, val result: JsonObject)

/** The single update command: one candidate, one history node when the generators changed anything, none otherwise. */
class WorkspaceGenerationUpdateCommands(private val runtime: WorkspaceRuntime<RigPreviewModel>,
                                                 private val observer: WorkspaceRasterWork = WorkspaceRasterWork.Direct) {
    private val commands = WorkspaceDocumentCommands(runtime)

    suspend fun execute(projectId: String, state: String, summary: String, author: MutationAuthor,
                        beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> }): WorkspaceGenerationUpdateCommit {
        val context = currentCoroutineContext()
        val job = context[WorkspaceGenerationUpdateJobExecution]
        val before = runtime.capture()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        require(projectId == before.projectId) { "Operation targets another project" }
        context.ensureActive()
        var outcome: WorkspaceGenerationUpdate.Result? = null
        val result = commands.executeCandidate(projectId, state, summary, author, mutation = { document, model ->
            WorkspaceGenerationUpdate.update(document, model, observer.cancellable(context) { fraction, message ->
                context[WorkspaceJobContext]?.progress(0.05f + 0.5f * fraction, message)
            }).also { outcome = it }.document
        }, beforeCommit = { capture, document, model ->
            context.ensureActive(); context[WorkspaceJobContext]?.progress(0.95f, "Committing the regenerated rig")
            beforeCommit(capture, document, model)
        })
        val output = buildJsonObject {
            put("state", result.capture.state); put("project_id", result.capture.projectId)
            put("history_node_id", result.capture.historyHead); put("revision", result.capture.revision)
            put("applied", result.applied)
            put("updated", outcome?.updated == true)
            put("issues", WorkspaceGenerationUpdate.issues(outcome?.issues.orEmpty()))
        }
        // Retain the CAS result before host projection refresh or late cancellation can intervene.
        job?.committed(output)
        return WorkspaceGenerationUpdateCommit(result, output)
    }
}

class WorkspaceGenerationUpdateJobExecution(private val completion: WorkspaceJobCompletion) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkspaceGenerationUpdateJobExecution>
    fun committed(result: JsonObject) { completion.committed(WorkspaceOperationOutput(result)) }
}
