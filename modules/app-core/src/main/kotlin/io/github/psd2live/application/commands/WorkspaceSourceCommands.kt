/**
 * Command schemas and registration for PSD import, artwork creation, and source layer splitting.
 */
package io.github.psd2live.application

import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.project.WorkspaceMutationResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

fun registerSourceCommands(catalog: WorkspaceCommands, workspace: WorkspaceSourcePort) {
    val text = schemaString()
    val number = schemaNumber()
    val point = schemaArray(number, minItems = 2, maxItems = 2)
    val source = schemaObject(required = listOf("path", "name")) {
        listOf("path", "name").forEach { put(it, text) }
        put("role", schemaEnum(SemanticTag.entries.map { it.name.lowercase() }))
        put("side", schemaEnum(Side.entries.map { it.name.lowercase() }))
        for (coordinate in listOf("x", "y")) {
            put(coordinate, schemaInt(Int.MIN_VALUE, Int.MAX_VALUE, "Layer origin in canvas pixels"))
        }
    }
    val specs = mapOf(
        "asset_import_psd" to WorkspaceCommandSchema(properties = buildJsonObject {
            put("path", text)
            put("discard_unsaved", schemaBool())
            put("modifiers", WorkspaceResultSchema.choices(*WorkspaceInitialModifiers.entries.map { it.name.lowercase() }.toTypedArray()))
            put("preset", schemaObject {
                for (name in listOf("headStrength", "bodyStrength")) put(name, schemaNumber(0.0, 4.0))
                for (name in listOf("featureDisplacement", "mouthOutline", "motionBasic", "motionSkeleton", "clothing", "eyeJelly")) {
                    put(name, schemaBool())
                }
                for (name in listOf("frontHair", "backHair")) {
                    put(name, WorkspaceResultSchema.choices("CLASSIC", "SIMULATION", "OFF"))
                }
            })
        }, required = listOf("path")),
        "asset_create_artwork" to WorkspaceCommandSchema(properties = buildJsonObject {
            put("discard_unsaved", schemaBool())
            put("width", schemaInt(1, 8192))
            put("height", schemaInt(1, 8192))
            put("layers", schemaArray(source, minItems = 1, maxItems = 32))
        }, required = listOf("width", "height", "layers")),
        "asset_split_artwork" to WorkspaceCommandSchema(properties = buildJsonObject {
            put("state", text); put("layer_id", text)
            put("polygon", schemaArray(point, minItems = 3, maxItems = 32))
            put("names", schemaArray(text, minItems = 2, maxItems = 2))
            put("piece_ids", schemaArray(text, minItems = 2, maxItems = 2, uniqueItems = true))
        }, required = listOf("state", "layer_id", "polygon", "names")),
        "asset_split_components" to WorkspaceCommandSchema(properties = buildJsonObject {
            put("state", text); put("layer_id", text)
            put("names", schemaArray(text, minItems = 2, uniqueItems = true))
            put("piece_ids", schemaArray(text, minItems = 2, uniqueItems = true))
            put("sides", schemaArray(schemaEnum(Side.entries.map { it.name.lowercase() }), minItems = 2))
        }, required = listOf("state", "layer_id", "names")),
        "asset_split_depth" to WorkspaceCommandSchema(properties = buildJsonObject {
            put("state", text)
            put("source_id", schemaNonEmptyString("Raw drawable ID of the mesh to slice; inspect objects first"))
            put("middle_ids", schemaArray(text, minItems = 1, uniqueItems = true,
                description = "Raw IDs of meshes to place between the rear and new front slices"))
            for (field in listOf("front_layer_id", "front_mesh_id", "back_layer_id", "back_mesh_id", "glue_id")) {
                put(field, schemaNonEmptyString("Optional unique new ID; omit to allocate one"))
            }
            put("names", schemaArray(text, minItems = 2, maxItems = 2, uniqueItems = true,
                description = "Optional names in rear, front order; otherwise use the source name with back/front suffixes"))
        }, required = listOf("state", "source_id", "middle_ids"))
    )
    for ((name, schema) in specs) catalog.register(name, if (name == "asset_split_depth")
        "Split one authored mesh into independently paintable back and front slices joined by directional Glue, with middle meshes between them. The source mesh and its layer are replaced by the two new slices (new layer and mesh IDs; back_* fields name the back), which carry its channels, keyforms, blend shapes, paths and weights; the back takes its Glues, masks and simulation targets, and the front follows the back. Draw-order animation is replaced by fixed slice order. Only undo returns to the source; later references to its IDs fail naming the slices. Imported CMO3 models are unsupported. IDs are raw, without mesh: prefixes."
        else if (name == "asset_split_artwork" || name == "asset_split_components")
            "Split a source layer into parts (by a canvas polygon, or by its current mesh islands as source_get_components lists them). The parts replace the layer: each becomes its own source layer and mesh carrying the original's keyforms, channels, blend shapes, paths, weights, Glue and simulation targets at this point, and the original leaves the source art. Only undo returns to it, and later references to its IDs fail naming the parts."
        else "Generic source artwork editing", schema,
        hints = WorkspaceCommandHints(readOnlyHint = false, destructiveHint = false, openWorldHint = false)) { request ->
        val arguments = request.arguments
        val result = when (name) {
            "asset_import_psd" -> workspace.importPsd(
                arguments.text("path"),
                arguments.optBool("discard_unsaved"),
                arguments.optString("modifiers")?.let { WorkspaceInitialModifiers.valueOf(it.uppercase()) }
                    ?: WorkspaceInitialModifiers.RECOMMENDED,
                arguments["preset"]?.let { Json.decodeFromJsonElement(WorkspaceInitialPreset.serializer(), it) },
            )
            "asset_create_artwork" -> workspace.createArtwork(arguments)
            "asset_split_components" -> workspace.splitMeshComponents(arguments.text("state"), listOf(JsonObject(arguments - "state")))
            "asset_split_depth" -> workspace.splitDepth(arguments.text("state"), JsonObject(arguments - "state"))
            else -> workspace.splitArtwork(arguments)
        }
        WorkspaceOperationOutput(result.sourceResult())
    }
}

fun WorkspaceMutationResult.sourceResult(): JsonObject = JsonObject(lifecycleResult() +
    ("layers" to JsonArray(affectedLayerIds.map(::JsonPrimitive))))
