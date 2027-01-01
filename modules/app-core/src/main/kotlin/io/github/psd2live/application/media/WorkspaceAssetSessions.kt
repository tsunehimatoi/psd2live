/** Asset reference preparation, PNG import, registration, and reprocessing session runner. */
package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.project.WorkspacePixelRect
import io.github.psd2live.project.WorkspacePngImportRequest
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.WorkspaceWorkflowResult
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Asset preparation, PNG import, registration, and reprocessing backed directly by [WorkspaceStore]
 * and [WorkspaceDocument.assets] (`AssetPool`) with zero legacy sidecar catalog or duplicate PNG pool.
 */
class WorkspaceAssetSessions(private val runtime: WorkspaceRuntime<RigPreviewModel>) {
    companion object {
        val supported = setOf("asset_prepare_reference", "asset_import_png", "asset_register", "asset_reprocess")
    }

    fun workflow(capture: WorkspaceCapture<RigPreviewModel>, store: WorkspaceStore, document: WorkspaceDocument = capture.document): WorkspaceAssetWorkflow =
        WorkspaceAssetWorkflow(capture.projectId, capture.revision, document, store)

    fun captureWorkflow(store: WorkspaceStore): WorkspaceAssetWorkflow = runtime.withCapture { workflow(it, store) }

    suspend fun execute(
        projectId: String,
        state: String,
        store: WorkspaceStore,
        operation: String,
        arguments: JsonObject,
        beforeCommit: (WorkspaceCapture<RigPreviewModel>) -> Unit = {},
    ): WorkspaceWorkflowResult {
        val context = currentCoroutineContext()
        val before = runtime.capture()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        require(projectId == before.projectId) { "Operation targets another project" }
        require(operation in supported) { "Unknown asset operation: $operation" }
        context.ensureActive()
        context[WorkspaceJobContext]?.progress(0.1f, "Preparing asset operation")
        val api = WorkspaceAssetWorkflow(projectId, before.revision, before.document, store) { context.ensureActive() }
        val prepared = withContext(Dispatchers.Default) {
            when (operation) {
                "asset_prepare_reference" -> {
                    val id = arguments.text("layer_id")
                    val rig = before.model.rig
                    val parent = rig.puppet.drawables.firstOrNull { rig.ownLayerIdByDrawableId[it.id.raw] == id }?.parentDeformerId?.raw
                    api.prepare(if (parent == null) arguments else JsonObject(arguments + ("source_parent_id" to JsonPrimitive(parent))))
                }
                "asset_register" -> api.register(arguments)
                "asset_reprocess" -> api.reprocess(arguments)
                else -> import(before, arguments, store) { context.ensureActive() }
            }
        }
        context.ensureActive()
        beforeCommit(before)
        val result = prepared.copy(
            metadata = JsonObject(
                prepared.metadata + mapOf(
                    "state" to JsonPrimitive(before.state),
                    "project_id" to JsonPrimitive(before.projectId),
                    "history_node_id" to JsonPrimitive(before.historyHead),
                ),
            ),
        )
        context[WorkspaceAssetJobExecution]?.committed(operation, result)
        return result
    }

    private suspend fun import(
        before: WorkspaceCapture<RigPreviewModel>,
        a: JsonObject,
        store: WorkspaceStore,
        checkCancelled: () -> Unit,
    ): WorkspaceWorkflowResult {
        val png = withContext(Dispatchers.IO) {
            a["png_path"]?.jsonPrimitive?.content?.let { name ->
                require(a["png_base64"] == null) { "Provide png_path or png_base64, not both" }
                val file = Path.of(name)
                require(file.isAbsolute && Files.isRegularFile(file)) { "png_path must be an existing absolute file path" }
                require(Files.size(file) in 8..(64L * 1024 * 1024)) { "PNG file exceeds the import budget" }
                Files.readAllBytes(file)
            } ?: decodePngBase64(a.text("png_base64")).also {
                require(it.size in 8..(64 * 1024 * 1024)) { "PNG exceeds the import budget" }
            }
        }
        val reference = a.text("reference_id")
        val record = store.loadWorkflow(before.projectId, reference)
        require(record.text("kind") == "reference") { "Expected reference record" }
        require(
            record.number("canvas_width").toInt() == before.document.source.widthPx &&
                record.number("canvas_height").toInt() == before.document.source.heightPx,
        ) { "Reference canvas size changed; prepare a new reference" }
        val spatial = requireNotNull(store.loadSpatial(before.projectId, reference)) { "Spatial reference not found: $reference" }
        val rect = a["source_pixel_rect"]?.jsonObject?.let { value ->
            WorkspacePixelRect(
                value.getValue("left").jsonPrimitive.int,
                value.getValue("top").jsonPrimitive.int,
                value.getValue("width").jsonPrimitive.int,
                value.getValue("height").jsonPrimitive.int,
            )
        }
        val imported = decodeAndProcessPngAsset(
            WorkspacePngImportRequest(
                png = png,
                spatialReferenceId = reference,
                sourcePixelRect = rect,
                solidBackground = a["solid_background"]?.jsonPrimitive?.content,
                backgroundTolerance = a["background_tolerance"]?.jsonPrimitive?.int ?: 16,
                requireTransparency = a["require_transparency"]?.jsonPrimitive?.boolean ?: false,
                referenceId = reference,
                processing = a["processing"]?.jsonObject ?: JsonObject(emptyMap()),
            ),
            spatial = spatial,
            checkCancelled = checkCancelled,
        )
        store.persistAsset(before.projectId, imported)
        return WorkspaceWorkflowResult(imported.public.toJson())
    }
}

class WorkspaceAssetJobExecution(private val operation: String, private val completion: WorkspaceJobCompletion) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkspaceAssetJobExecution>
    fun committed(id: String, result: WorkspaceWorkflowResult) {
        if (id == operation) completion.committed(WorkspaceOperationOutput(result.metadata, result.images))
    }
}
