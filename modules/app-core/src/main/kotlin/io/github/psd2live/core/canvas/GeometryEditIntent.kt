/** Helpers for reading and tagging geometry correction mode (delta or absolute) on commands. */
package io.github.psd2live.core

import kotlinx.serialization.json.*

/** Semantic choice carried by geometry operations, independent of the tool producing them. */
object GeometryEditIntent {
    const val FIELD = "correction_mode"
    fun mode(command: JsonObject, default: String = "delta"): String =
        (command[FIELD]?.jsonPrimitive?.content ?: default).also { require(it in setOf("delta", "absolute")) { "Unknown geometry correction mode: $it" } }
    fun withMode(command: JsonObject, mode: String): JsonObject {
        require(mode in setOf("delta", "absolute"))
        return when (command["op"]?.jsonPrimitive?.content) {
            "canvas_geometry", "set" -> JsonObject(command + (FIELD to JsonPrimitive(mode)))
            io.github.psd2live.core.scene.SceneBezierEdits.OP -> (command["geometry"] as? JsonObject)?.let {
                JsonObject(command + ("geometry" to withMode(it, mode)))
            } ?: command
            else -> command
        }
    }
}
