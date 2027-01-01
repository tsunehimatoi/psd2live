/** JSON-level plugin reference readers and validation/sync hooks for modifier stacks. */
package io.github.psd2live.document

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * JSON-level helpers for persisted modifier stacks so `document` and `project` never depend on `core.modifier`.
 */
object RigModifierJson {
    /** Reads lock metadata JSON objects from a serialized `modifierStack` without decoding stack types. */
    fun pluginReferenceObjects(value: JsonObject): List<JsonObject> = sequenceOf("instances", "appliedCapabilities")
        .flatMap { (value[it] as? JsonArray).orEmpty() }
        .mapNotNull { (it as? JsonObject)?.get("plugin") as? JsonObject }
        .toList()

    /**
     * Reads only runtime-required plugin lock metadata from a serialized `modifierStack`:
     * excludes materialized `appliedNodes` and `appliedCapabilities` that already carry `provides`.
     */
    fun runtimePluginReferenceObjects(value: JsonObject): List<JsonObject> {
        val appliedIds = (value["appliedNodes"] as? JsonObject)?.keys.orEmpty()
        val liveInstances = (value["instances"] as? JsonArray).orEmpty().mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@mapNotNull null
            if (id in appliedIds) null else obj["plugin"] as? JsonObject
        }
        val legacyCapabilities = (value["appliedCapabilities"] as? JsonArray).orEmpty().mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            if (obj["provides"] is JsonArray) null else obj["plugin"] as? JsonObject
        }
        return liveInstances + legacyCapabilities
    }
}

/** Optional validation/normalization hooks installed by `core.modifier.RigModifierStack`. */
object RigModifierHooks {
    @Volatile var validator: ((JsonObject) -> Unit)? = null
    @Volatile var skeletonSync: ((JsonObject, SkeletonSpec) -> JsonObject)? = null
}
