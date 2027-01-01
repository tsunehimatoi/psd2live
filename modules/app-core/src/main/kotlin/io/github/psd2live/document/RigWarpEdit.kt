/** Data model and JSON codec for identity child warp deformer edits. */
package io.github.psd2live.document

import kotlinx.serialization.json.*

/** An identity child warp preserves every existing mesh keyform and the inherited deformation. */
data class RigWarpEdit(val id: String, val name: String, val parentId: String,
    val meshIds: List<String>, val rows: Int = 4, val columns: Int = 4, val fitLocal: Boolean = false) {
    init {
        require(listOf(id, name, parentId).all { it.isNotBlank() && it.none(Char::isISOControl) })
        require(id != parentId && rows in 1..32 && columns in 1..32)
        require(meshIds.isNotEmpty() && meshIds.distinct().size == meshIds.size)
    }


    fun toJson() = buildJsonObject {
        put("id", id); put("name", name); put("parent_id", parentId)
        put("rows", rows); put("columns", columns)
        if (fitLocal) put("fit_local", true)
        putJsonArray("mesh_ids") { meshIds.forEach { add(JsonPrimitive(it)) } }
    }
    companion object {
        fun fromJson(o: JsonObject) = RigWarpEdit(o.text("id"), o.text("name"), o.text("parent_id"),
            requireNotNull(o["mesh_ids"]) { "mesh_ids is required" }.jsonArray.map { it.jsonPrimitive.content },
            o["rows"]?.jsonPrimitive?.int ?: 4, o["columns"]?.jsonPrimitive?.int ?: 4,
            o["fit_local"]?.jsonPrimitive?.boolean ?: false)
    }
}

private fun JsonObject.text(key: String) = requireNotNull(get(key)?.jsonPrimitive?.contentOrNull) { "$key is required" }
