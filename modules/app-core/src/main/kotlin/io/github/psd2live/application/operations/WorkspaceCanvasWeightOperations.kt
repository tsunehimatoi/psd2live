/** Defines schemas and registers workspace operations for canvas glue seam editing and vertex weight painting. */
package io.github.psd2live.application

import io.github.psd2live.core.CanvasWeightStroke
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

object WorkspaceCanvasWeightSchemas {
    private val nonEmpty = schemaNonEmptyString()
    private val point = schemaArray(schemaNumber(), 2, 2)
    private val pose = schemaMap(schemaNumber())
    val glue = schemaObject(mapOf(
        "action" to schemaEnum(listOf("brush", "weights", "unglue", "remerge")), "id" to nonEmpty, "mesh_a" to nonEmpty, "mesh_b" to nonEmpty,
        "hits_a" to schemaArray(schemaInt(minimum = 0), 0, 65536),
        "hits_b" to schemaArray(schemaInt(minimum = 0), 0, 65536),
        "distance" to schemaNumber(exclusiveMinimum = 0.0),
        "weight_mode" to schemaEnum(listOf("a", "b", "balance")), "delta" to schemaNumber(-1.0, 1.0),
    ), listOf("action", "mesh_a", "mesh_b"))
    private val common = mapOf(
        "targets" to schemaArray(nonEmpty, 1, 64),
        "kind" to schemaEnum(listOf("pin", "stiffness", "mass", "damping", "wind", "goal", "bone")),
        "name" to nonEmpty, "pose" to pose,
        "mode" to schemaEnum(listOf("add", "subtract", "set", "smooth")), "strength" to schemaNumber(0.0, 1.0),
    )
    private fun variant(action: String, fields: Map<String, JsonObject>, required: List<String>) =
        schemaObject(common + fields + ("action" to schemaConst(action)), listOf("action", "targets", "kind") + required)
    val weights: JsonObject = run {
        val brushFields = mapOf(
            "points" to schemaArray(point, 1, CanvasWeightStroke.POINTS_PER_BATCH),
            "point_batches" to schemaArray(schemaArray(point, 1, CanvasWeightStroke.POINTS_PER_BATCH), 1, CanvasWeightStroke.MAX_BATCHES),
            "radius" to schemaNumber(0.5, 4096.0), "hardness" to schemaNumber(0.0, 0.95),
            "shape" to schemaEnum(listOf("circle", "line", "rectangle")), "angle" to schemaNumber(), "aspect" to schemaNumber(0.1, 10.0),
            "falloff" to schemaEnum(listOf("smooth", "sphere", "root", "inverse_square", "sharp", "linear", "constant", "random")),
            "connected_only" to schemaBool(),
        )
        // Outer inventory permits fields; branches still strictly delimit each action's fields.
        JsonObject(
            schemaObject(
                common + brushFields + mapOf("from" to point, "to" to point, "action" to schemaEnum(listOf("brush", "gradient", "invert"))),
                listOf("action", "targets", "kind"),
            ) + ("oneOf" to JsonArray(listOf(
                variant("brush", brushFields - "point_batches", listOf("points", "radius")),
                variant("brush", brushFields - "points", listOf("point_batches", "radius")),
                variant("gradient", mapOf("from" to point, "to" to point), listOf("from", "to")),
                variant("invert", emptyMap(), emptyList()),
            ))),
        )
    }
    fun request(id: String): JsonObject = when (id) {
        "canvas_glue_edit" -> glue
        "vertex_group_paint" -> schemaObject(mapOf("edit" to weights, "auto_bake" to schemaBool()), listOf("edit"))
        else -> error("Unknown canvas weight operation: $id")
    }
}

/** Public callers and completed GUI gestures enter the same candidate document operations. */
fun registerCanvasWeightOperations(registry: WorkspaceOperationRegistry, port: WorkspaceDocumentPort) {
    val s = WorkspaceResultSchema
    val output = s.obj(s.identity + mapOf("applied" to s.constant(false), "changed" to s.array(s.handle(), 1, Int.MAX_VALUE)), s.identity.keys)
    val descriptions = mapOf(
        "canvas_glue_edit" to "Edit the canvas Glue seam using selected current vertex indices: brush extends its welds, remerge rebuilds selected welds (empty selections rebuild both outlines), unglue removes selected welds, and weights paints directional A/B or balanced pull by delta. Every continuous Glue record on the unordered mesh pair retains its own animation channels and order when weights or selected welds are removed. Welds are made where both meshes rest (the default pose, as Cubism's glue), so a weld does nothing at rest; index validation is against the captured candidate. Later atomic batch members see the edited topology.",
        "vertex_group_paint" to "Paint or invert vertex weights using the canvas algorithms. For kind bone, name is the bone ID in the target limb; painting updates its normalized influence at the selected pose. Targets are current mesh IDs. Brush points and radius use canvas pixels (X right, Y down) at pose; shape, falloff, angle and aspect match the UI tip. connected_only confines the reach to the mesh component under each segment. A stroke uses maximum coverage before add/subtract/set or four smoothing passes. Long gestures use point_batches (up to 256 arrays of 4096 points); adjacent batches remain one continuous stroke and one undo operation. Coordinates may lie outside the canvas. auto_bake defaults to false; the previous bake stays active until Bake updates it using the painted weights. Gradient reaches 1 at from and 0 at to. Omit name to edit the first group of kind or allocate its unique default name. invert skips meshes without that group. Bone groups feed skeleton skinning. Simulation groups feed the corresponding bake.")
    for (id in WorkspaceCanvasWeightEdits.supported) {
        val business = WorkspaceCanvasWeightSchemas.request(id)
        val properties = business.getValue("properties").jsonObject + ("state" to s.handle())
        // Keep discriminated branches under edit, so batch context removal preserves them exactly.
        val schema = JsonObject(business + mapOf("properties" to JsonObject(properties),
            "required" to JsonArray(listOf(JsonPrimitive("state")) + business.getValue("required").jsonArray)))
        registry.register(WorkspaceOperationDefinition(id, descriptions.getValue(id), schema, WorkspaceOperationKind.DOCUMENT,
            batchable = true, resultSchema = output)) { request, context ->
            val operation = WorkspaceDocumentOperation(id, JsonObject(request - "state"))
            validateOperationSchema(operation.request, business)
            WorkspaceOperationOutput(port.applyDocumentEdits(request.reqString("state"),
                "Edited canvas weights", listOf(operation), context.author).compact())
        }
    }
}
