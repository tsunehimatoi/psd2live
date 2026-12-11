package io.github.psd2live.document

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * JSON-level helpers for persisted modifier stacks so `document` and `project` never depend on `core.modifier`.
 */
internal object RigModifierJson {
    /** Reads lock metadata JSON objects from a serialized `modifierStack` without decoding stack types. */
    fun pluginReferenceObjects(value: JsonObject): List<JsonObject> = sequenceOf("instances", "appliedCapabilities")
        .flatMap { (value[it] as? JsonArray).orEmpty() }
        .mapNotNull { (it as? JsonObject)?.get("plugin") as? JsonObject }
        .toList()
}

/** Optional validation/normalization hooks installed by `core.modifier.RigModifierStack`. */
internal object RigModifierHooks {
    @Volatile var validator: ((JsonObject) -> Unit)? = null
    @Volatile var skeletonSync: ((JsonObject, SkeletonSpec) -> JsonObject)? = null
}
