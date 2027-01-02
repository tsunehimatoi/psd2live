/** Registers workspace operations for reading and editing per-canvas local layer/deformer visibility and solo state. */
package io.github.psd2live.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

fun registerCanvasVisibilityOperations(registry: WorkspaceOperationRegistry, port: WorkspaceCanvasVisibilityPort) {
    val nonEmpty = schemaNonEmptyString()
    val flags = schemaMap(schemaBool(), minProperties = 1)
    val modes = schemaEnum(CanvasViewMode.entries.map { it.key })
    fun address(request: JsonObject) = CanvasAddress(request.reqString("workspace_id"), request.reqString("canvas_id"),
        CanvasViewMode.entries.single { it.key == request.reqString("mode") })
    fun item(snapshot: WorkspaceCanvasVisibilitySnapshot, address: CanvasAddress): JsonObject {
        val value = snapshot.canvases.getValue(address)
        return buildJsonObject {
            put("workspace_id", address.workspaceId); put("canvas_id", address.canvasId); put("mode", address.mode.key)
            putJsonObject("layers") { value.layers.toSortedMap().forEach { (id, visible) -> put(id, visible) } }
            putJsonObject("deformers") { value.deformers.toSortedMap().forEach { (id, visible) -> put(id, visible) } }
            put("isolated_layer_id", value.isolatedLayerId)
            put("isolation_snapshot", value.isolationSnapshot?.let { snapshot ->
                buildJsonObject { snapshot.toSortedMap().forEach { (id, visible) -> put(id, visible) } } } ?: JsonNull)
            putJsonArray("hidden_layer_ids") { CanvasVisibilityProcessor.hiddenLayerIds(value, snapshot.scope).forEach { add(it) } }
        }
    }
    fun WorkspaceCanvasVisibilitySnapshot.identity() = buildJsonObject {
        put("project_id", projectId); put("state", state); put("history_node_id", historyNodeId)
    }

    val common = linkedMapOf("state" to nonEmpty, "workspace_id" to nonEmpty, "canvas_id" to nonEmpty, "mode" to modes)
    val actions = linkedMapOf<String, Map<String, JsonObject>>(
        "layers" to mapOf("layers" to flags), "deformers" to mapOf("deformers" to flags),
        "all_layers" to mapOf("visible" to schemaBool()), "invert_layers" to emptyMap(),
        "solo" to mapOf("layer_id" to nonEmpty), "unsolo" to emptyMap())
    val schema = JsonObject(
        schemaObject(
            common + ("action" to schemaEnum(actions.keys)) + actions.values.fold(emptyMap()) { all, fields -> all + fields },
            common.keys.toList() + "action",
        ) + ("oneOf" to JsonArray(actions.map { (action, fields) ->
            schemaObject(common + fields + ("action" to schemaConst(action)), common.keys.toList() + "action" + fields.keys)
        })),
    )
    registry.register(WorkspaceOperationDefinition("canvas_visibility",
        "Show, hide or solo layers and hide deformers in one canvas session, addressed by workspace_id, canvas_id and mode (edit or preview). This is local presentation: other canvases, the document, history and export are unchanged. layers/deformers merge explicit flags; all_layers and invert_layers rewrite every layer; solo hides all other layers and remembers the earlier visibility, which unsolo restores. Any layers, all_layers or invert_layers action ends a solo without restoring it. No-op edits keep the state.",
        schema, WorkspaceOperationKind.SESSION,
        resultSchema = WorkspaceCanvasVisibilityResultSchemas.forOperation("canvas_visibility"))) { request, _ ->
        val address = address(request)
        val intent = when (request.reqString("action")) {
            "layers" -> CanvasVisibilityIntent.Layers(request.reqBoolMap("layers"))
            "deformers" -> CanvasVisibilityIntent.Deformers(request.reqBoolMap("deformers"))
            "all_layers" -> CanvasVisibilityIntent.AllLayers(request.reqBool("visible"))
            "invert_layers" -> CanvasVisibilityIntent.InvertLayers
            "solo" -> CanvasVisibilityIntent.Solo(request.reqString("layer_id"))
            else -> CanvasVisibilityIntent.Unsolo
        }
        val state = request.reqString("state")
        val next = port.editCanvasVisibility(state, address, intent)
        WorkspaceOperationOutput(JsonObject(next.identity() + mapOf("applied" to JsonPrimitive(next.state != state),
            "canvas" to item(next, address))))
    }
    registry.register(WorkspaceOperationDefinition("canvas_visibility_get",
        "Read the local layer/deformer visibility and solo of every live canvas session, optionally filtered by workspace_id, canvas_id or mode. hidden_layer_ids lists the layers that session hides one by one: by its own flag, else by the document's visibility, else by the one in the imported file. Layers under a deformer hidden in deformers are not drawn either, but are not listed. layers and deformers hold only what was edited in that session, so both are empty for a canvas never edited.",
        schemaObject(mapOf("workspace_id" to nonEmpty, "canvas_id" to nonEmpty, "mode" to modes)), WorkspaceOperationKind.QUERY,
        resultSchema = WorkspaceCanvasVisibilityResultSchemas.forOperation("canvas_visibility_get"))) { request, _ ->
        val captured = port.canvasVisibility()
        val matching = captured.canvases.keys.filter { address ->
            request.optString("workspace_id").let { it == null || it == address.workspaceId } &&
                request.optString("canvas_id").let { it == null || it == address.canvasId } &&
                request.optString("mode").let { it == null || it == address.mode.key }
        }
        WorkspaceOperationOutput(JsonObject(captured.identity() + ("items" to JsonArray(matching.map { item(captured, it) }))))
    }
}
