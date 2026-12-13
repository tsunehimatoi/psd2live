package io.github.psd2live.application

import io.github.psd2live.document.WorkspaceSettingsCodec
import kotlinx.serialization.json.*

/** Nested patches preserve omitted generation inputs; invalid changes never produce a draft. */
internal fun mergeProjectSettings(current: JsonObject, changes: JsonObject): JsonObject {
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
    val historyCompactionTopKeys = setOf(
        "historyCompactionEnabled",
        "historyStepThreshold",
        "historySizeThresholdMb",
        "historyHotKeepSteps",
        "historyReflogRetentionDays",
    )
    val shadowedHistoryKeys = mutableSetOf<String>()
    changes[WorkspaceSettingsCodec.HISTORY_COMPACTION]?.let { update ->
        val obj = runCatching { update.jsonObject }.getOrNull() ?: error("historyCompaction must be an object")
        nested[WorkspaceSettingsCodec.HISTORY_COMPACTION] = WorkspaceSettingsCodec.encodeHistoryCompaction(
            WorkspaceSettingsCodec.mergeHistoryCompaction(WorkspaceSettingsCodec.decodeHistoryCompaction(current), obj),
        )
        // Drop stale top-level keys that were updated via the nested object so they cannot shadow it on decode.
        shadowedHistoryKeys.addAll(obj.keys.filter { it in historyCompactionTopKeys && it !in changes })
    }
    val merged = JsonObject(current + changes + nested + switched.mapValues { JsonPrimitive(it.value) } -
        (if (changes[WorkspaceSettingsCodec.RIG] == JsonNull) setOf(WorkspaceSettingsCodec.RIG) else emptySet()) -
        shadowedHistoryKeys)
    validateProjectSettings(merged, changes)
    // A settings value has a domain type. Integer spelling of a float (2 vs 2.0) must not
    // create another edit when a desktop projection or save serializes that same value.
    val canonical = WorkspaceSettingsCodec.encode(WorkspaceSettingsCodec.decode(merged))
    // No wrap and the legacy recipe are stored as absent keys, so returning to them restores the settings text of before.
    val absent = listOf("meshWrap", WorkspaceSettingsCodec.RIG).filter { it in changes && it !in canonical }.toSet()
    return JsonObject(merged + canonical.filterKeys { it in changes || it in switched } - absent)
}

private val ranges = mapOf(
    "atlasSize" to (256.0..16384.0), "meshSpacing" to (16.0..128.0),
    "meshOuterMargin" to (0.0..32.0), "meshEdgeWidth" to (0.5..32.0),
    "meshMaxEdgeDistance" to (6.0..128.0), "meshInteriorDensity" to (6.0..128.0),
    "texturePadding" to (0.0..32.0), "alphaThreshold" to (0.0..255.0),
    "headStrength" to (0.0..4.0), "bodyStrength" to (0.0..4.0),
    "mouthThickness" to (0.5..8.0), "exportPixelsPerUnit" to (1.0..1000000.0), "seeThroughOpacity" to (0.0..1.0),
    "meshWrap" to (0.0..io.github.psd2live.core.MeshWrap.range.endInclusive.toDouble()),
    "historyStepThreshold" to (0.0..100000.0),
    "historySizeThresholdMb" to (0.0..100000.0),
    "historyHotKeepSteps" to (1.0..100000.0),
    "historyReflogRetentionDays" to (0.0..3650.0),
)
private val integers = setOf(
    "atlasSize", "meshSpacing", "texturePadding", "alphaThreshold",
    "historyStepThreshold", "historySizeThresholdMb", "historyHotKeepSteps", "historyReflogRetentionDays",
)
private val booleans = setOf(
    "meshSuppressBoundaryDiagonals", "meshAlphaCoverage", "meshOnly", "generateDeformers", "featureDisplacementEnabled", "mouthOutlineEnabled",
    "seeThroughBrows", "seeThroughEyes", "generatePhysics", "physicsFrontHair", "physicsBackHair", "physicsEyeJelly",
    "exportMotions", "motionBasic", "motionIdle", "motionBlink", "motionNod", "motionShake", "motionSkeleton",
    "exportCmo3", "exportMoc3", "exportJson", "exportCan3", "exportHiddenParts", "exportHiddenDrawables",
    "exportGuideImageParts", "exportIncludePhysics", "exportIncludeUserData", "exportIncludeDisplayInfo",
    "historyCompactionEnabled",
)
internal val workspaceProjectSettingKeys = ranges.keys + booleans +
    setOf("mouthShape", "runtimeTarget", "meshEdgeMode", "meshUnits", "meshTrace", "meshFillParameters", "rigTuning", "meshFillAlgorithm", "mouthCurve", "mouthColor",
        WorkspaceSettingsCodec.RIG, WorkspaceSettingsCodec.HISTORY_COMPACTION)

internal fun validateProjectSettings(merged: JsonObject, changes: JsonObject) {
    require(changes.keys.all { it in workspaceProjectSettingKeys }) {
        "Unknown project setting"
    }
    changes.forEach { (key, value) ->
        when {
            key == "exportPixelsPerUnit" && value == JsonNull -> Unit
            key in ranges -> {
                val numeric = value.jsonPrimitive.doubleOrNull
                require(numeric != null && numeric.isFinite() && numeric in ranges.getValue(key)) { "$key is outside its UI range" }
                require(key !in integers || numeric % 1.0 == 0.0) { "$key must be an integer" }
            }
            key in booleans -> require(value.jsonPrimitive.booleanOrNull != null) { "$key must be boolean" }
            key == "mouthColor" -> require(value == JsonNull || value.jsonPrimitive.intOrNull?.let { it in 0..0xFFFFFF } == true) { "mouthColor must be RGB or null" }
            key == "mouthCurve" -> require(WorkspaceSettingsCodec.decodeMouthCurve(value) != null) { "Invalid mouth curve" }
            key == "meshFillAlgorithm" -> require(io.github.psd2live.document.MeshFillAlgorithm.entries.any { it.name == value.jsonPrimitive.content }) { "Unknown mesh fill algorithm" }
            key == "mouthShape" -> require(value.jsonPrimitive.content in setOf("flat", "smile", "w", "custom")) { "Unknown mouth shape" }
            key == "meshEdgeMode" -> require(io.github.psd2live.document.MeshEdgeMode.entries.any { it.name == value.jsonPrimitive.content }) { "Unknown mesh edge mode" }
            key == "meshUnits" -> require(io.github.psd2live.document.MeshUnits.entries.any { it.name == value.jsonPrimitive.content }) { "Unknown mesh units" }
            key == "meshTrace" -> require(io.github.psd2live.document.MeshTrace.entries.any { it.name == value.jsonPrimitive.content }) { "Unknown mesh trace" }
            key == "runtimeTarget" -> require(io.github.psd2live.document.RuntimeTarget.entries.any { it.name == value.jsonPrimitive.content }) { "Unknown runtime target" }
        }
    }
}
