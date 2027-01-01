/** Merges and validates nested workspace project setting patches while preserving omitted inputs. */
package io.github.psd2live.application

import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.document.settings.WorkspaceSettingsSchema
import kotlinx.serialization.json.*

/** Nested patches preserve omitted generation inputs; invalid changes never produce a draft. */
fun mergeProjectSettings(current: JsonObject, changes: JsonObject): JsonObject {
    require(changes.isNotEmpty()) { "Provide at least one setting" }
    val nested = mutableMapOf<String, JsonElement>()
    changes["meshFillParameters"]?.let { update ->
        nested["meshFillParameters"] = WorkspaceSettingsCodec.encodeFillParameters(
            WorkspaceSettingsCodec.mergeFillParameters(WorkspaceSettingsCodec.decodeFillParameters(current["meshFillParameters"]), update.jsonObject))
    }
    changes["rigTuning"]?.let { update ->
        nested["rigTuning"] = WorkspaceSettingsCodec.encodeRigTuning(
            WorkspaceSettingsCodec.mergeRigTuning(WorkspaceSettingsCodec.decodeRigTuning(current["rigTuning"] ?: current["bodyTuning"]), update.jsonObject))
    }
    // A module standing for an older setting switches that setting; the recipe holds the rest.
    var switched = emptyMap<String, Boolean>()
    changes[WorkspaceSettingsCodec.RIG]?.let { update ->
        val (recipe, settings) = WorkspaceSettingsCodec.mergeRecipe(WorkspaceSettingsCodec.decode(current).recipe, update)
        switched = settings
        if (recipe.modern) nested[WorkspaceSettingsCodec.RIG] = WorkspaceSettingsCodec.encodeRecipe(recipe)
    }
    changes[WorkspaceSettingsCodec.ATLAS]?.let { update ->
        if (update != JsonNull) {
            val obj = runCatching { update.jsonObject }.getOrNull() ?: error("atlas must be an object or null")
            nested[WorkspaceSettingsCodec.ATLAS] = WorkspaceSettingsCodec.encodeAtlasConfig(
                WorkspaceSettingsCodec.mergeAtlasConfig(WorkspaceSettingsCodec.atlasPackConfig(current), obj),
            )
        }
    }
    if (WorkspaceSettingsCodec.ATLAS !in changes && WorkspaceSettingsCodec.ATLAS in current &&
        ("atlasSize" in changes || "texturePadding" in changes)
    ) {
        val currentAtlas = WorkspaceSettingsCodec.atlasPackConfig(current)
        val nextSize = (changes["atlasSize"] as? JsonPrimitive)?.intOrNull
        val nextPad = (changes["texturePadding"] as? JsonPrimitive)?.intOrNull
        val derived = io.github.psd2live.document.atlas.AtlasPackConfig.fromLegacyScalars(
            rawPageSize = nextSize ?: currentAtlas.pageSize,
            rawSafetyMarginPx = nextPad ?: currentAtlas.safetyMarginPx,
        )
        nested[WorkspaceSettingsCodec.ATLAS] = WorkspaceSettingsCodec.encodeAtlasConfig(
            currentAtlas.copy(
                pageSize = if (nextSize != null) derived.pageSize else currentAtlas.pageSize,
                safetyMarginPx = if (nextPad != null) derived.safetyMarginPx else currentAtlas.safetyMarginPx,
            ),
        )
    }
    val shadowedHistoryKeys = mutableSetOf<String>()
    changes[WorkspaceSettingsCodec.HISTORY_COMPACTION]?.let { update ->
        val obj = runCatching { update.jsonObject }.getOrNull() ?: error("historyCompaction must be an object")
        nested[WorkspaceSettingsCodec.HISTORY_COMPACTION] = WorkspaceSettingsCodec.encodeHistoryCompaction(
            WorkspaceSettingsCodec.mergeHistoryCompaction(WorkspaceSettingsCodec.decodeHistoryCompaction(current), obj),
        )
        // Drop stale top-level keys that were updated via the nested object so they cannot shadow it on decode.
        shadowedHistoryKeys.addAll(obj.keys.filter { it in WorkspaceSettingsSchema.historyCompactionTopKeys && it !in changes })
    }
    val merged = JsonObject(current + changes + nested + switched.mapValues { JsonPrimitive(it.value) } -
        (if (changes[WorkspaceSettingsCodec.RIG] == JsonNull) setOf(WorkspaceSettingsCodec.RIG) else emptySet()) -
        (if (changes[WorkspaceSettingsCodec.ATLAS] == JsonNull) setOf(WorkspaceSettingsCodec.ATLAS) else emptySet()) -
        shadowedHistoryKeys)
    validateProjectSettings(merged, changes)
    // A settings value has a domain type. Integer spelling of a float (2 vs 2.0) must not
    // create another edit when a desktop projection or save serializes that same value.
    val canonical = WorkspaceSettingsCodec.encode(WorkspaceSettingsCodec.decode(merged))
    // No wrap, legacy recipe, and null atlas are stored as absent keys, so returning to them restores the settings text of before.
    val absent = listOf("meshWrap", WorkspaceSettingsCodec.RIG, WorkspaceSettingsCodec.ATLAS).filter { it in changes && it !in canonical }.toSet()
    return JsonObject(merged + canonical.filterKeys { it in changes || it in switched } - absent)
}

val workspaceProjectSettingKeys: Set<String>
    get() = WorkspaceSettingsSchema.editableProjectSettingKeys

fun validateProjectSettings(@Suppress("UNUSED_PARAMETER") merged: JsonObject, changes: JsonObject) {
    WorkspaceSettingsSchema.validateChanges(changes)
}
