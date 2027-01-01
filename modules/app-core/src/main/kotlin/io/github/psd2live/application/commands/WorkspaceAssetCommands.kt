/** Command registration and JSON schemas for asset preparation, registration, preview, and placement. */
package io.github.psd2live.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

fun registerAssetCommands(catalog: WorkspaceCommands, workspace: WorkspaceAssetPort) {
    val descriptions = mapOf(
        "asset_prepare_reference" to "Prepare a persistent generation reference from a SOURCE layer: clean image and separately annotated context, canvas mapping, target anchors, existing parent Warp and chosen solid matte. The matte is reference context; outputs may retain native alpha or explicitly declare their actual matte. Anchor x/y are source canvas coordinates; source_canvas_rect is optional crop. Images are returned clean first, annotated context second.",
        "asset_register" to "Create an immutable placement instance without changing pixels or model. mode=frame maps declared generated_pixel_rect to source_canvas_rect (defaults to complete PNG/reference); mode=landmarks fits generated_anchors (PNG pixel coordinates) to target_anchors (canvas); mode=absolute sets transform. x/y locate the original PNG origin, not its alpha crop. Reflection requires mirror_x/mirror_y, unequal scales require allow_stretch. Returns actual transformed raster and orientation/fit diagnostics; preview composite next.",
        "asset_preview_composite" to "Preview placed assets in source-canvas context without adding layers or affecting rig analysis. placements are in painter order, each with registration_id, optional insertion=top/bottom/above/below and reference_layer_id. Explicit replace_layer_ids exclude original source to avoid false duplication. Natural overlap is expected. Returns source-raster preview, not a posed inverse transform.",
        "asset_reprocess" to "Reprocess a saved ORIGINAL generated PNG using actual solid_background, tolerance and optional foreground/background seed points plus edge_width in original PNG pixels. Returns a new immutable processed asset; register it again. Never resamples the already placed layer.",
    )
    for ((name, description) in descriptions) catalog.register(
        name = name,
        description = description,
        inputSchema = assetWorkflowSchema(name),
        hints = WorkspaceCommandHints(
            readOnlyHint = name == "asset_preview_composite",
            destructiveHint = false,
            idempotentHint = name == "asset_preview_composite",
            openWorldHint = false,
        ),
    ) { request ->
        val result = workspace.assetWorkflow(name, request.arguments)
        WorkspaceOperationOutput(result.metadata, result.images)
    }
    for (name in listOf("layer_set_placement", "layer_finalize_placement")) catalog.register(
        name = name,
        description = if (name == "layer_set_placement") "Reposition an imported layer from an absolute registration instance, retaining its existing parent Warp and inherited motion. No unbound layer is created. Dedicated Warp/keyforms or finalized placement are protected. Uses original processed pixels, not a previous resampling. Requires the current opaque state."
            else "Mark registered placement complete while retaining the existing parent Warp and inherited animation. Rebuild and verify neutral placement before commit. Then author optional dedicated Warp/physics. Does not unbind or move existing rigged subtrees.",
        inputSchema = WorkspaceCommandSchema(
            properties = buildJsonObject {
                for (key in listOf("layer_id", "registration_id", "state", "task_id")) put(key, schemaString())
            },
            required = listOf("layer_id", "state") + if (name == "layer_set_placement") listOf("registration_id") else emptyList(),
        ),
        hints = WorkspaceCommandHints(readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
    ) { request ->
        val a = request.arguments
        val result = if (name == "layer_set_placement") {
            workspace.setLayerPlacement(a.text("layer_id"), a.text("registration_id"), a.text("state"), a.optString("task_id"))
        } else {
            workspace.finalizeLayerPlacement(a.text("layer_id"), a.text("state"), a.optString("task_id"))
        }
        WorkspaceOperationOutput(result.toJson())
    }
}

private fun plainSchemaObject(required: List<String> = emptyList(), properties: MutableMap<String, JsonObject>.() -> Unit): JsonObject =
    buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(LinkedHashMap<String, JsonObject>().apply(properties)))
        if (required.isNotEmpty()) put("required", JsonArray(required.map(::JsonPrimitive)))
    }

private fun JsonObject.withDefault(value: JsonPrimitive): JsonObject = JsonObject(this + ("default" to value))

fun processingSchema(): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put("edge_width", schemaInt(0, 8).withDefault(JsonPrimitive(3)))
        val hint = "Hints in ORIGINAL generated PNG pixel coordinates, before registration/cropping"
        for (key in listOf("foreground_points", "background_points")) put(key, schemaArray(pointSchema(), description = hint))
    }
}

private fun pointSchema(): JsonObject = plainSchemaObject(listOf("x", "y")) {
    put("x", schemaNumber())
    put("y", schemaNumber())
}

private fun rectSchema(): JsonObject = plainSchemaObject(listOf("left", "top", "width", "height")) {
    for (key in listOf("left", "top", "width", "height")) put(key, schemaNumber())
}

private fun assetWorkflowSchema(name: String): WorkspaceCommandSchema {
    val fields = buildJsonObject {
        val strings = when (name) {
            "asset_prepare_reference" -> listOf("state", "layer_id", "piece_id", "background_color", "occlusion")
            "asset_register" -> listOf("state", "asset_id", "reference_id", "mode")
            "asset_reprocess" -> listOf("state", "asset_id", "solid_background")
            else -> listOf("background_color")
        }
        strings.forEach { put(it, schemaString()) }
        when (name) {
            "asset_prepare_reference", "asset_register" -> {
                put("target_anchors", schemaMap(pointSchema(), description = "Named root/tip/side landmarks in SOURCE CANVAS coordinates"))
                put("source_canvas_rect", rectSchema())
            }
        }
        if (name == "asset_prepare_reference" || name == "asset_preview_composite") put("target_long_edge", schemaInt(64, 4096))
        if (name == "asset_register") {
            put("generated_pixel_rect", rectSchema())
            put("generated_anchors", schemaMap(pointSchema(), description = "Named points in the FULL original generated PNG, before transparent crop; must match target anchor names"))
            for (key in listOf("mirror_x", "mirror_y", "allow_stretch")) put(key, schemaBool().withDefault(JsonPrimitive(false)))
            put("transform", plainSchemaObject(listOf("x", "y", "scale_x")) {
                for (key in listOf("x", "y", "scale_x", "scale_y", "rotation_degrees")) put(key, schemaNumber())
                for (key in listOf("mirror_x", "mirror_y")) put(key, schemaBool())
            })
        }
        if (name == "asset_reprocess") {
            put("processing", processingSchema())
            put("background_tolerance", schemaInt(0, 64))
        }
        if (name == "asset_preview_composite") {
            put("source_canvas_rect", rectSchema())
            put("replace_layer_ids", schemaArray(schemaString()))
            put("placements", schemaArray(plainSchemaObject(listOf("registration_id")) {
                for (key in listOf("registration_id", "insertion", "reference_layer_id")) put(key, schemaString())
            }, minItems = 1))
        }
    }
    return WorkspaceCommandSchema(properties = fields, required = when (name) {
        "asset_prepare_reference" -> listOf("state", "layer_id", "piece_id", "background_color", "target_anchors")
        "asset_register" -> listOf("state", "asset_id", "mode")
        "asset_reprocess" -> listOf("state", "asset_id")
        else -> listOf("placements", "replace_layer_ids")
    })
}
