/** Registers global physics preset library CRUD operations using an independent CAS token. */
package io.github.psd2live.application

import io.github.psd2live.core.PhysicsPresets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Global reusable presets use their own CAS token; they do not alter a model or its history. */
fun registerPhysicsPresetLibraryOperations(registry: WorkspaceOperationRegistry, library: WorkspacePhysicsPresetLibrary) {
    fun obj(fields: Map<String, JsonObject>, required: List<String> = fields.keys.toList()) = buildJsonObject {
        put("type", "object"); put("properties", JsonObject(fields)); put("additionalProperties", false)
        put("required", JsonArray(required.map(::JsonPrimitive)))
    }
    val preset = WorkspacePhysicsPresetSchemas.preset
    val entry = obj(mapOf("id" to schemaNonEmptyString(), "builtin" to schemaBool(), "preset" to preset))
    val changed = obj(mapOf("library_state" to schemaNonEmptyString(), "applied" to schemaBool(), "entry" to entry))
    fun encode(record: WorkspacePhysicsPresetEntry) = buildJsonObject {
        put("id", record.id); put("builtin", record.preset.builtin); put("preset", record.preset.toJson())
    }
    fun register(id: String, description: String, schema: JsonObject, output: JsonObject, query: Boolean = false,
                 execute: (JsonObject) -> JsonObject) {
        registry.register(WorkspaceOperationDefinition(id, description, schema, if (query) WorkspaceOperationKind.QUERY else WorkspaceOperationKind.SESSION,
            workspaceBound = false, resultSchema = output)) { request, _ -> WorkspaceOperationOutput(execute(request)) }
    }
    register("physics_preset_list", "List built-in and user input/pendulum presets shared by all projects. library_state is an opaque token for saving, renaming or deleting reusable presets; model state and history do not change. Apply the returned preset with physics_apply_preset to a target group.",
        obj(mapOf("kind" to schemaEnum(listOf("input", "pendulum")), "offset" to schemaInt(0, Int.MAX_VALUE), "limit" to schemaInt(1, Int.MAX_VALUE)), emptyList()),
        obj(mapOf("library_state" to schemaNonEmptyString(), "items" to schemaArray(entry, 0, Int.MAX_VALUE), "total" to schemaInt(0, Int.MAX_VALUE), "next" to schemaInt(0, Int.MAX_VALUE)), listOf("library_state", "items", "total")), query = true) { request ->
        val capture = library.snapshot()
        val filter = request.optString("kind")
        val builtins = PhysicsPresets.Kind.entries.flatMap { kind -> PhysicsPresets.builtins(kind).mapIndexed { index, value ->
            WorkspacePhysicsPresetEntry("builtin:${kind.name.lowercase()}:$index", value)
        } }
        val matching = (builtins + capture.entries).filter { filter == null || it.preset.kind.name.lowercase() == filter }
        val offset = request.optInt("offset") ?: 0
        val limit = request.optInt("limit") ?: 24
        buildJsonObject {
            put("library_state", capture.state); put("items", JsonArray(matching.drop(offset).take(limit).map(::encode))); put("total", matching.size)
            if (offset.toLong() + limit < matching.size) put("next", offset + limit)
        }
    }
    register("physics_preset_put", "Save a reusable input or pendulum preset. Same kind/name overwrites the existing user entry and retains its ID. Built-in entries are unchanged. Requires the library_state returned by physics_preset_list; retry an unchanged request_id to recover the original result.",
        obj(mapOf("library_state" to schemaNonEmptyString(), "preset" to preset)), changed) { request ->
        val expected = request.reqString("library_state")
        val (saved, after) = library.captureCommit { library.save(expected, PhysicsPresets.Preset.fromJson(request.reqObject("preset"))) }
        buildJsonObject { put("library_state", after.state); put("applied", after.state != expected); put("entry", encode(saved)) }
    }
    register("physics_preset_rename", "Rename a user preset while retaining its ID. A user preset of the same kind with the destination name is replaced, matching the editor. Built-in IDs are read-only.",
        obj(mapOf("library_state" to schemaNonEmptyString(), "id" to schemaNonEmptyString(), "name" to schemaNonEmptyString())), changed) { request ->
        val expected = request.reqString("library_state")
        val (renamed, after) = library.captureCommit { library.rename(expected, request.reqString("id"), request.reqString("name")) }
        buildJsonObject { put("library_state", after.state); put("applied", after.state != expected); put("entry", encode(renamed)) }
    }
    register("physics_preset_delete", "Delete one user preset by ID. Missing user IDs are a no-op; built-in IDs cannot be deleted. Uses the global library token and leaves project state and model history unchanged.",
        obj(mapOf("library_state" to schemaNonEmptyString(), "id" to schemaNonEmptyString())), obj(mapOf("library_state" to schemaNonEmptyString(), "applied" to schemaBool()))) { request ->
        val id = request.reqString("id")
        require(!id.startsWith("builtin:")) { "Built-in presets cannot be deleted" }
        val (deleted, after) = library.captureCommit { library.delete(request.reqString("library_state"), id) }
        buildJsonObject { put("library_state", after.state); put("applied", deleted) }
    }
}
