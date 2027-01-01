/** Result and snapshot JSON schemas for background workspace jobs. */
package io.github.psd2live.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import io.github.psd2live.application.atlas.WorkspaceTextureSchemas

/** Background operations publish and execute the same terminal business contract. */
object WorkspaceJobResultSchemas {
    private val s = WorkspaceResultSchema
    private val lifecycleFields = s.identity + mapOf("revision" to s.handle(), "applied" to s.boolean())
    private val lifecycle = s.obj(lifecycleFields)
    private val source = s.obj(lifecycleFields + ("layers" to s.array(s.handle())))
    /** A split: a source result. */
    val split = s.obj(lifecycleFields + ("layers" to s.array(s.handle())), lifecycleFields.keys + "layers")
    /** A regeneration with this build's generators: whether anything changed and what the merge could not carry over. */
    val generationUpdate = s.obj(lifecycleFields + mapOf("updated" to s.boolean(), "issues" to s.array(s.obj(mapOf(
        "kind" to s.choices(*io.github.psd2live.core.RigRegeneration.IssueKind.entries.map { it.code }.toTypedArray()),
        "target" to s.string(), "detail" to s.string()), setOf("kind", "target")))))
    /** A dry run of document edits: the checkpoints a commit would add and the objects it would add and remove. */
    val regenerationPreview: JsonObject get() {
        val fields = s.identity + mapOf("revision" to s.handle(), "candidate_revision" to s.handle(),
            "dry_run" to s.constant(true), "would_change" to s.boolean(),
            "checkpoints" to s.array(s.obj(mapOf("index" to s.integer(0), "kind" to s.choices("regeneration", "materialized"),
                "issues" to generationUpdate.getValue("properties").jsonObject.getValue("issues").jsonObject))),
            "added" to s.array(s.handle()), "removed" to s.array(s.handle()), "modifiers" to WorkspaceModifierSchemas.reportEntries)
        return s.obj(fields, fields.keys - "modifiers")
    }
    private val batchStepResult = s.obj(
        linkedMapOf(
            "index" to s.integer(0),
            "as" to s.handle(),
            "operation" to s.handle(),
            "applied" to s.boolean(),
            "created" to s.array(s.handle()),
            "changed" to s.array(s.handle()),
            "notices" to s.array(s.string()),
        ),
        setOf("index", "operation", "applied", "created", "changed", "notices"),
    )
    private val batch = s.obj(
        lifecycleFields + mapOf(
            "previous_state" to s.handle(),
            "dry_run" to s.boolean(),
            "candidate_revision" to s.handle(),
            "would_change" to s.boolean(),
            "edit_count" to s.integer(1, 128),
            "created" to s.array(s.handle()),
            "changed" to s.array(s.handle()),
            "step_results" to s.array(batchStepResult),
            "geometry_diagnostics" to WorkspaceGeometrySafetySchemas.report,
            "atlas_fit" to s.number(0, 1),
            "notices" to s.array(s.string()),
        ),
        lifecycleFields.keys + setOf("edit_count", "changed"),
    )
    private val modelExport = s.obj(mapOf("state" to s.handle(), "revision" to s.handle(),
        "files" to s.array(s.obj(mapOf("path" to s.handle(), "bytes" to s.integer(0)))), "warnings" to s.array(s.string())))
    private val targetExport = s.obj(mapOf("state" to s.handle(), "revision" to s.handle(), "target" to s.handle(), "compiler" to s.string(),
        "directory" to s.handle(), "files" to s.array(s.string()), "losses" to s.array(s.obj(mapOf("object" to s.string(), "feature" to s.string(),
            "handling" to s.string(), "note" to s.string(), "error" to s.string()), required = setOf("object", "feature", "handling", "note")))))
    private val psdExport = s.obj(mapOf("state" to s.handle(), "path" to s.handle(), "bytes" to s.integer(0), "layers" to s.integer(0)))

    private val results = linkedMapOf(
        "project_import_psd" to source, "project_create_artwork" to source, "project_import_cmo3" to lifecycle, "project_import_layout" to lifecycle,
        "project_reload_psd" to lifecycle,
        "project_open" to lifecycle, "project_open_copy" to lifecycle, "project_save" to lifecycle, "project_save_as" to lifecycle,
        "project_export_model" to modelExport, "project_export_target" to targetExport, "project_export_psd" to psdExport, "workspace_apply_edits" to batch,
        "workspace_preview_edits" to WorkspaceGeometrySafetySchemas.preview,
        "workspace_preview_regeneration" to regenerationPreview,
    ).apply {
        for (id in WorkspacePluginSchemas.jobs) put(id, WorkspacePluginSchemas.result)
        for (id in WorkspacePluginDevSchemas.jobs) put(id, WorkspacePluginDevSchemas.result(id))
        for (id in WorkspaceModifierEdits.supported) put(id, batch)
        for (id in WorkspaceIntentOperations.batches + WorkspaceLayoutOperations.batches) put(id, batch)
        put(WorkspaceLayoutOperations.EXPORT_PSD, psdExport)
        put(WorkspaceLayoutOperations.EXPORT_PNG, WorkspaceLayoutOperations.pngSchema)
        put(WorkspaceLayoutOperations.EXPORT_LAYER_PNG, WorkspaceLayoutOperations.pngSchema)
        put("project_create", lifecycle)
        put("history_gc", WorkspaceHistoryGitSchemas.historyGcJobResult)
        put(PHYSICS_MOTION_BAKE, WorkspaceMotionBakeOperations.result)
        put("interior_put", requireNotNull(WorkspaceAuthoringResultSchemas.forOperation("interior_put")))
        put("interior_delete", requireNotNull(WorkspaceAuthoringResultSchemas.forOperation("interior_delete")))
        for (id in WorkspaceShadowEdits.supported) put(id, requireNotNull(WorkspaceAuthoringResultSchemas.forOperation(id)))
        put(WorkspaceMeshFillStrokeEdits.OP, requireNotNull(WorkspaceAuthoringResultSchemas.forOperation(WorkspaceMeshFillStrokeEdits.OP)))
        put("source_split_curves", split)
        put(WorkspaceStructureMeshEdits.OP, requireNotNull(WorkspaceAuthoringResultSchemas.forOperation(WorkspaceStructureMeshEdits.OP)))
        put("preview_pose", requireNotNull(WorkspaceAuthoringResultSchemas.forOperation("preview_pose")))
        put(AUDIO_LIP_SYNC_BAKE, WorkspaceMotionBakeOperations.result)
        put("swing_preview", WorkspaceSwingSessionSchemas.result)
        put("swing_preview_commit", WorkspaceSwingSessionSchemas.result)
        put("simulation_preview", WorkspaceSimulationPreviewSchemas.result)
        put("simulation_preview_step", WorkspaceSimulationPreviewSchemas.result)
        for (id in WorkspaceWarpControlEdits.supported) put(id, WorkspaceWarpControlSchemas.result(id))
        for (id in WorkspaceTextureSchemas.jobs) put(id, WorkspaceTextureSchemas.result(id))
        for (id in WorkspaceSimulationEdits.supported + WorkspacePhysicsEdits.supported + WorkspaceRasterCommands.supported + WorkspaceLayerEdits.supported + WorkspaceAssetLayerEdits.supported + WorkspaceImageLayerCommands.OP + WorkspaceGenerationCommands.supported + WorkspaceWarpEdits.supported)
            put(id, requireNotNull(WorkspaceAuthoringResultSchemas.forOperation(id)))
        for (id in WorkspacePartitionCommands.supported) put(id, split)
        for (id in WorkspaceGenerationUpdate.supported) put(id, generationUpdate)
        for (id in WorkspaceAssetSessions.supported) put(id, requireNotNull(WorkspaceAssetResultSchemas.forOperation(id)))
        for (id in WorkspaceSamplingJobs.supported + WorkspaceObservationJobs.motion) {
            val schema = requireNotNull(WorkspaceAuthoringResultSchemas.forOperation(id) ?: WorkspaceObservationResultSchemas.forOperation(id))
            val identity = mapOf("project_id" to s.handle(), "state" to s.handle(), "revision" to s.handle())
            put(id, JsonObject(schema + mapOf("properties" to JsonObject(schema.getValue("properties").jsonObject + identity),
                "required" to JsonArray(schema.getValue("required").jsonArray + identity.keys.map(::JsonPrimitive)))))
        }
    }

    fun result(operation: String): JsonObject = results[operation] ?: error("Background operation has no result contract: $operation")

    private val jobStep = s.obj(
        linkedMapOf(
            "index" to s.integer(0),
            "total" to s.integer(1),
            "operation" to s.handle(),
            "stage" to s.handle(),
        ),
    )

    private val base = linkedMapOf(
        "id" to s.handle(), "operation" to s.choices(*results.keys.toTypedArray()), "project_id" to s.handle(),
        "input_state" to s.handle(), "progress" to s.number(0, 1), "message" to s.string(),
        "created_at" to s.handle(), "updated_at" to s.handle(), "elapsed_ms" to s.integer(0),
    )

    fun snapshot(operation: String? = null, includeResult: Boolean = true): JsonObject {
        val operations = if (operation == null) results else mapOf(operation to result(operation))
        val fields = base + ("operation" to s.choices(*operations.keys.toTypedArray()))
        fun branch(status: JsonObject, terminal: Boolean, extra: Map<String, JsonObject> = emptyMap(), optional: Set<String> = emptySet()): JsonObject {
            val all = fields + mapOf("status" to status, "terminal" to s.constant(terminal)) + extra
            return s.obj(all, all.keys - "project_id" - "elapsed_ms" - optional)
        }
        val completed = if (includeResult) operations.map { (id, schema) ->
            branch(s.constant("completed"), true, mapOf("operation" to s.constant(id), "result" to schema))
        } else listOf(branch(s.constant("completed"), true))
        return s.union(listOf(
            branch(s.choices("queued", "running", "cancelling"), false, mapOf("current_step" to jobStep), optional = setOf("current_step")),
            branch(s.constant("cancelled"), true),
            branch(s.constant("failed"), true, mapOf("error" to s.failure)),
        ) + completed)
    }

    private val allSnapshots by lazy { snapshot() }
    private val summarySnapshots by lazy { snapshot(includeResult = false) }

    fun operationOutput(id: String): JsonObject? = when (id) {
        in results -> snapshot(id)
        "job_get", "job_wait", "job_cancel" -> allSnapshots
        "job_list" -> s.obj(mapOf("items" to s.array(summarySnapshots), "total" to s.integer(0), "next" to s.integer(1)), setOf("items", "total"))
        "source_sample_color" -> s.obj(mapOf("layer_id" to s.handle(), "rgba" to schemaArray(s.integer(0, 255), minItems = 4, maxItems = 4)))
        else -> null
    }
}
