/** Command schema for batch object rename, visibility, move, and bind edits. */
package io.github.psd2live.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val nullableStringType = buildJsonObject { put("type", JsonArray(listOf("string", "null").map(::JsonPrimitive))) }

fun objectEditSchema() = WorkspaceCommandSchema(properties = buildJsonObject {
    put("state", schemaString()); put("task_id", schemaString())
    put("edits", schemaArray(minItems = 1, maxItems = 128, items = schemaObject(
        required = listOf("action", "kind", "id"),
        description = "rename: name. visibility: visible (mesh/part). move: parent_id (null=root), optional before_id and before_kind for organizational siblings. bind: mesh to deformer parent_id. Deformer move requires space=local, retaining local keys but changing inherited appearance. Mesh bind takes space=local (the same) or space=canvas, which carries the rest mesh, keyforms and blend shapes into the new parent's space so the mesh stays where it shows at the default pose. Organizational moves leave deformation unchanged.",
    ) {
        put("action", schemaEnum(listOf("rename", "visibility", "move", "bind")))
        put("kind", schemaEnum(listOf("mesh", "warp", "rotation", "part")))
        put("before_kind", schemaEnum(listOf("mesh", "part")))
        put("space", schemaEnum(listOf("local", "canvas")))
        put("id", schemaString()); put("name", schemaString())
        put("parent_id", nullableStringType); put("before_id", nullableStringType)
        put("visible", schemaBool())
    }))
}, required = listOf("edits", "state"))
