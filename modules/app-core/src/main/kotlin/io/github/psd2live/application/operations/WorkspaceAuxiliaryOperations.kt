/** Registers parameter snapshot and history annotation auxiliary workspace operations. */
package io.github.psd2live.application

import io.github.psd2live.project.HistoryAnnotation
import io.github.psd2live.project.ParameterSnapshot
import io.github.psd2live.project.WorkspaceAuxiliaryCodec
import io.github.psd2live.project.WorkspaceAuxiliaryData
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import io.github.psd2live.rig.model.ParameterId
import java.util.UUID

fun registerAuxiliaryOperations(registry: WorkspaceOperationRegistry, workspace: WorkspaceStatePort, port: WorkspaceAuxiliaryPort) {
    fun register(id: String, description: String, fields: Map<String, JsonObject>, required: List<String> = emptyList(),
                 kind: WorkspaceOperationKind = WorkspaceOperationKind.SESSION, action: suspend (JsonObject) -> JsonObject) {
        val schema = schemaObject(fields, required)
        registry.register(WorkspaceOperationDefinition(id, description, schema, kind,
            resultSchema = WorkspaceAuxiliaryResultSchemas.forOperation(id))) { request, _ -> WorkspaceOperationOutput(action(request)) }
    }
    fun JsonObject.pose(key: String) = reqObject(key).map { (id, value) -> ParameterId(id) to value.jsonPrimitive.float }.toMap()
    fun WorkspaceAuxiliarySnapshot.result() = buildJsonObject {
        put("project_id", projectId); put("state", state); put("history_node_id", historyNodeId)
    }
    fun ParameterSnapshot.json() = WorkspaceAuxiliaryCodec.encode(WorkspaceAuxiliaryData(parameterSnapshots = listOf(this)))
        .getValue("parameterSnapshots").jsonArray.single().jsonObject
    fun snapshot(captured: WorkspaceAuxiliarySnapshot, id: String) = captured.data.parameterSnapshots.firstOrNull { it.id == id }
        ?: throw IllegalArgumentException("Snapshot not found: $id")

    register("snapshot_create", "Save a named parameter pose in the project. Omit values to capture the current authored pose; pass explicit values to save sampled live values. Returns an ID; this auxiliary edit adds no rig history node.",
        mapOf("state" to schemaNonEmptyString(), "name" to schemaString(), "values" to schemaMap(schemaNumber())), listOf("state")) { request ->
        val id = UUID.randomUUID().toString()
        val pose = if ("values" in request) request.pose("values") else workspace.snapshot().parameters.associate { ParameterId(it.id) to it.current }
        val next = port.editSavedProjectData(request.reqString("state"), WorkspaceAuxiliaryEdit.CreateSnapshot(id, request.optString("name").orEmpty(), pose))
        JsonObject(next.result() + ("snapshot" to snapshot(next, id).json()))
    }
    register("snapshot_update", "Rename a saved parameter snapshot, replace its values, or both. Blank name displays its assigned number. Omitted values retain the saved pose; no-op edits preserve state.",
        mapOf("state" to schemaNonEmptyString(), "id" to schemaNonEmptyString(), "name" to schemaString(), "values" to schemaMap(schemaNumber())), listOf("state", "id")) { request ->
        val id = request.reqString("id")
        val next = port.editSavedProjectData(request.reqString("state"), WorkspaceAuxiliaryEdit.UpdateSnapshot(id,
            request.optString("name"), if ("values" in request) request.pose("values") else null))
        JsonObject(next.result() + ("snapshot" to snapshot(next, id).json()))
    }
    register("snapshot_apply", "Apply a saved pose to surviving parameters, clamping changed ranges and preserving locks. It changes only the preview session; it never records timeline keys or rig forms.",
        mapOf("state" to schemaNonEmptyString(), "id" to schemaNonEmptyString()), listOf("state", "id")) { request ->
        port.applySavedSnapshotPose(request.reqString("state"), request.reqString("id"))
    }
    register("snapshot_delete", "Delete a saved parameter snapshot without renumbering remaining snapshots or modifying rig history.",
        mapOf("state" to schemaNonEmptyString(), "id" to schemaNonEmptyString()), listOf("state", "id")) { request ->
        port.editSavedProjectData(request.reqString("state"), WorkspaceAuxiliaryEdit.DeleteSnapshot(request.reqString("id"))).result()
    }
    register("snapshot_get", "Read one saved parameter pose and its current project state.", mapOf("id" to schemaNonEmptyString()), listOf("id"), WorkspaceOperationKind.QUERY) { request ->
        val captured = port.savedProjectData()
        JsonObject(captured.result() + ("snapshot" to snapshot(captured, request.reqString("id")).json()))
    }
    register("snapshot_list", "List saved parameter snapshots in assigned order. offset and limit page one captured project state; summaries omit values, which snapshot_get returns.",
        mapOf("offset" to schemaInt(0, Int.MAX_VALUE), "limit" to schemaInt(1, Int.MAX_VALUE)), kind = WorkspaceOperationKind.QUERY) { request ->
        val captured = port.savedProjectData()
        val offset = request.optInt("offset") ?: 0
        val limit = request.optInt("limit") ?: 24
        JsonObject(captured.result() + buildJsonObject {
            put("items", JsonArray(captured.data.parameterSnapshots.drop(offset).take(limit).map { JsonObject(it.json() - "values") }))
            put("total", captured.data.parameterSnapshots.size)
            if (offset.toLong() + limit < captured.data.parameterSnapshots.size) put("next", offset + limit)
        })
    }
    register("history_annotation_put", "Set a history node's display title, note and hidden flag. This project metadata preserves the immutable node, branch and rig revision.",
        mapOf("state" to schemaNonEmptyString(), "node_id" to schemaNonEmptyString(), "title" to schemaString(),
            "note" to schemaString(), "hidden" to schemaBool()),
        listOf("state", "node_id", "title", "note", "hidden")) { request ->
        port.editSavedProjectData(request.reqString("state"), WorkspaceAuxiliaryEdit.PutAnnotation(request.reqString("node_id"),
            HistoryAnnotation(request.reqString("title"), request.reqString("note"), request.reqBool("hidden")))).result()
    }
    register("history_annotation_delete", "Remove a node's display annotation. Deleting an absent annotation is a no-op; the history node remains immutable.",
        mapOf("state" to schemaNonEmptyString(), "node_id" to schemaNonEmptyString()), listOf("state", "node_id")) { request ->
        port.editSavedProjectData(request.reqString("state"), WorkspaceAuxiliaryEdit.DeleteAnnotation(request.reqString("node_id"))).result()
    }
    register("history_annotation_get", "Read a node's optional display annotation. An unannotated existing node returns null.",
        mapOf("node_id" to schemaNonEmptyString()), listOf("node_id"), WorkspaceOperationKind.QUERY) { request ->
        val captured = port.savedProjectData()
        val id = request.reqString("node_id")
        require(id in captured.historyNodeIds) { "History node not found: $id" }
        val encoded = WorkspaceAuxiliaryCodec.encode(captured.data).getValue("historyAnnotations").jsonObject[id] ?: JsonNull
        JsonObject(captured.result() + mapOf("node_id" to JsonPrimitive(id), "annotation" to encoded))
    }
}
