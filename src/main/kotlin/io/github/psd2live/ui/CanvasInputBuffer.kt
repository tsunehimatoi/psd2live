/**
 * UI-local multi-click input buffer that captures a gesture scope and submits compiled canvas edits.
 */
package io.github.psd2live.ui

import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.serialization.json.JsonArray

/** The loaded project, its open generation, and the workspace canvas an input gesture was started on. */
data class CanvasDraftScope(val projectId: String?, val openGeneration: Long, val workspaceId: String, val canvasId: String)

/** What confirming a multi-click canvas gesture asks for. */
sealed interface CanvasDraftSubmit {
    /** Compiled commands ready to commit against the captured workspace state. */
    class Write(val state: String, val preview: PuppetModel, val edits: JsonArray) : CanvasDraftSubmit
    /** The inputs change nothing; no history node is written. */
    data object Unchanged : CanvasDraftSubmit
    /** Nothing was sent; the buffer keeps its inputs and [CanvasInputBuffer.failure] says why. */
    class Rejected(val failure: String) : CanvasDraftSubmit
}

/**
 * UI-local multi-click input collector for placement drags, knife clicks, and path points.
 *
 * Captures the target coordinate mapping at gesture start and submits directly on confirm.
 */
class CanvasInputBuffer<I, F>(
    val state: String,
    val scope: CanvasDraftScope,
    val model: RigPreviewModel,
    val pose: Map<ParameterId, Float>,
    val targetId: String,
    val frame: F,
    inputs: List<I> = emptyList(),
) {
    var inputs: List<I> = inputs
        private set
    var failure: String? = null
        private set
    var submitting = false
        private set
    var closed = false
        private set

    val open get() = !closed && !submitting

    fun append(input: I): Boolean {
        if (!open) return false
        inputs = inputs + input
        failure = null
        return true
    }

    fun dropLast(): Boolean {
        if (!open || inputs.isEmpty()) return false
        inputs = inputs.dropLast(1)
        failure = null
        return true
    }

    fun submit(current: CanvasDraftScope, commands: JsonArray): CanvasDraftSubmit {
        check(open) { "Canvas input buffer is not open" }
        if (current != scope) return reject("The canvas changed since this edit was started")
        val (preview, records) = try {
            SceneCommandApplier.compile(model.rig.puppet, commands)
        } catch (problem: Exception) {
            return reject(problem.message ?: "Invalid canvas edit")
        }
        if (records.isEmpty()) {
            close()
            return CanvasDraftSubmit.Unchanged
        }
        submitting = true
        failure = null
        return CanvasDraftSubmit.Write(state, preview, JsonArray(records))
    }

    fun settle(problem: String?): Boolean {
        check(submitting) { "Canvas input buffer has no write in flight" }
        submitting = false
        if (problem != null) {
            failure = problem
            return false
        }
        close()
        return true
    }

    fun cancel() {
        if (submitting) return
        close()
    }

    private fun reject(problem: String): CanvasDraftSubmit {
        failure = problem
        return CanvasDraftSubmit.Rejected(problem)
    }

    private fun close() {
        closed = true
        inputs = emptyList()
    }
}
