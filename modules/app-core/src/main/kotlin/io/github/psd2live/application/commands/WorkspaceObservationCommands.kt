/** Read-only observation command registration and synthetic Cubism motion builder for visual checks. */
package io.github.psd2live.application

import io.github.psd2live.core.CubismJson
import io.github.psd2live.core.CubismRuntimeAsset
import io.github.psd2live.core.CubismRuntimeBundle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

fun registerObservationCommands(catalog: WorkspaceCommands, workspace: WorkspaceRenderPort) {
    val number = schemaNumber()
    val time = schemaNumber(0.0, 10.0)
    val pose = schemaMap(number)
    catalog.register("view_compare_hd", "Render original and measured candidate in the same rig, pose and 128x128 canvas region at exact 1x, 2x or 4x. Optional origin [left, top] defaults to the posed layer centre. Returns two PNGs in that order and keeps the document unchanged.",
        WorkspaceCommandSchema(properties = buildJsonObject {
            put("layer_id", WorkspaceResultSchema.handle()); put("parameters", pose)
            put("origin", schemaArray(schemaInt(), minItems = 2, maxItems = 2))
            putJsonObject("scale") { put("type", "integer"); putJsonArray("enum") { add(1); add(2); add(4) } }
        }, required = listOf("layer_id", "scale")), hints = WorkspaceCommandHints(readOnlyHint = true, destructiveHint = false, openWorldHint = false)) { request ->
        val result = workspace.captureObservation().observeAuthoring(JsonObject(request.arguments + ("kind" to JsonPrimitive("hd"))))
        WorkspaceOperationOutput(result.metadata, result.images)
    }
    for (kind in listOf("history", "motion")) {
        val schema = WorkspaceCommandSchema(properties = buildJsonObject {
            put("rect", schemaArray(number, minItems = 4, maxItems = 4))
            put("target_long_edge", schemaInt(128, 4096))
            if (kind == "history") {
                put("states", schemaArray(schemaString(), minItems = 1, maxItems = 2))
                put("poses", schemaArray(pose, minItems = 1, maxItems = 4))
            } else {
                put("frames", schemaArray(schemaObject(required = listOf("time", "parameters")) {
                    put("time", time); put("parameters", pose)
                }, minItems = 2, maxItems = 32))
                put("samples", schemaArray(time, minItems = 1, maxItems = 9))
                put("fps", schemaInt(15, 120))
            }
        }, required = listOf("rect") + if (kind == "history") listOf("states", "poses") else listOf("frames", "samples"))
        val description = if (kind == "history") "Compare captured history nodes with common poses and a fixed canvas rectangle. Returns one labeled PNG and per-tile revision IDs."
            else "Evaluate the exported Cubism motion and physics, then render sampled poses with a fixed canvas rectangle. Frames must increase from 0 up to 10 seconds; omitted parameter values carry forward. Sample times must lie inside the motion duration and are quantized to fps. Returns a labeled PNG and parameter ranges; requires the optional native Cubism runtime."
        catalog.register(if (kind == "history") "view_compare_history" else "view_sample_motion", description, schema,
            hints = WorkspaceCommandHints(readOnlyHint = true, destructiveHint = false, openWorldHint = false)) { request ->
            val result = workspace.captureObservation().observeAuthoring(JsonObject(request.arguments + ("kind" to JsonPrimitive(kind))))
            WorkspaceOperationOutput(result.metadata, result.images)
        }
    }
}

/** Drive the exported native model with a motion, so inputs arrive before physics evaluation. */
fun observationMotion(bundle: CubismRuntimeBundle, frames: JsonArray, defaults: Map<String, Float>): CubismRuntimeBundle {
    require(frames.size in 2..32)
    val times = frames.map { it.jsonObject.reqFloat("time") }
    require(times.first() == 0f && times.all { it.isFinite() && it in 0f..10f } && times.zipWithNext().all { it.first < it.second }) { "Motion times must increase from 0, up to 10 seconds" }
    val poses = frames.map { it.jsonObject.reqObject("parameters").mapValues { it.value.jsonPrimitive.float } }
    val ids = poses.flatMap { it.keys }.distinct()
    require(ids.isNotEmpty() && ids.all { it in defaults }) { "Unknown or empty motion parameter set" }
    val values = mutableMapOf<String, Float>()
    val expanded = poses.map { pose -> values.putAll(pose); defaults + values }
    require(expanded.all { it.values.all(Float::isFinite) })
    val motion = buildJsonObject {
        put("Version", 3)
        putJsonObject("Meta") {
            put("Duration", times.last()); put("Fps", 60); put("Loop", false); put("AreBeziersRestricted", true)
            put("CurveCount", ids.size); put("TotalSegmentCount", ids.size * (times.size - 1))
            put("TotalPointCount", ids.size * times.size); put("UserDataCount", 0); put("TotalUserDataSize", 0)
        }
        putJsonArray("Curves") {
            ids.forEach { id -> add(buildJsonObject {
                put("Target", "Parameter"); put("Id", id); put("FadeInTime", 0); put("FadeOutTime", 0)
                putJsonArray("Segments") {
                    add(JsonPrimitive(0)); add(JsonPrimitive(expanded.first().getValue(id)))
                    for (index in 1..times.lastIndex) { add(JsonPrimitive(0)); add(JsonPrimitive(times[index])); add(JsonPrimitive(expanded[index].getValue(id))) }
                }
            }) }
        }
    }
    val path = "agent-observation.motion3.json"
    val manifestAsset = bundle.assets.single { it.path == bundle.manifestPath }
    val manifest = Json.parseToJsonElement(manifestAsset.bytes.decodeToString()).jsonObject
    val refs = manifest.reqObject("FileReferences")
    val updated = JsonObject(manifest + ("FileReferences" to JsonObject(refs + ("Motions" to buildJsonObject {
        putJsonArray("AgentObservation") { add(buildJsonObject { put("File", path); put("FadeInTime", 0); put("FadeOutTime", 0) }) }
    }))))
    val directory = bundle.manifestPath.substringBeforeLast('/', "")
    val motionPath = if (directory.isEmpty()) path else "$directory/$path"
    return bundle.copy(assets = bundle.assets.filterNot { it.path in setOf(bundle.manifestPath, motionPath) } +
        CubismRuntimeAsset(bundle.manifestPath, CubismJson.normalize(updated.toString()).encodeToByteArray()) +
        CubismRuntimeAsset(motionPath, CubismJson.normalize(motion.toString()).encodeToByteArray()))
}
