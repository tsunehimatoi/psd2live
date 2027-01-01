/** Defines schemas and registers the atomic canvas deform stroke workspace operation. */
package io.github.psd2live.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

object WorkspaceCanvasDeformSchemas {
    private val point = schemaArray(schemaNumber(), 2, 2)
    private val coordinates = schemaMap(schemaNumber())
    private val target = schemaObject(mapOf(
        "target" to schemaString(pattern = "^(mesh|warp):.+$"),
        "key" to coordinates,
        "vertices" to schemaArray(schemaInt(minimum = 0), 0, 65536),
    ), listOf("target"))
    private val common = mapOf(
        "mode" to schemaEnum(listOf("edit", "deform")),
        "targets" to schemaArray(target, 1, 64),
        "pose" to coordinates,
        "radius" to schemaNumber(0.5, 4096.0),
        "hardness" to schemaNumber(0.0, 0.95),
        "strength" to schemaNumber(0.0, 1.0),
        "shape" to schemaEnum(listOf("circle", "line", "rectangle")),
        "angle" to schemaNumber(),
        "aspect" to schemaNumber(0.1, 10.0),
        "falloff" to schemaEnum(listOf("smooth", "sphere", "root", "inverse_square", "sharp", "linear", "constant", "random")),
        "connected_only" to schemaBool(),
    )
    private fun branch(action: String): JsonObject = schemaObject(common + mapOf(
        "action" to schemaConst(action),
        "samples" to schemaArray(schemaObject(mapOf("point" to point, "preserve_children" to schemaBool()) +
            (if (action == "brush") mapOf("smooth" to schemaBool()) else emptyMap()), listOf("point")), 2, 4096)) +
        (if (action == "inflate") mapOf("shrink" to schemaBool()) else emptyMap()), listOf("action", "mode", "targets", "samples", "radius"))
    val stroke = JsonObject(
        schemaObject(
            common + mapOf(
                "action" to schemaEnum(listOf("brush", "smooth", "inflate")),
                "shrink" to schemaBool(),
                "samples" to schemaArray(schemaObject(mapOf("point" to point, "preserve_children" to schemaBool(), "smooth" to schemaBool()), listOf("point")), 2, 4096),
            ),
            listOf("action", "mode", "targets", "samples", "radius"),
        ) + ("oneOf" to JsonArray(listOf("brush", "smooth", "inflate").map(::branch))),
    )
    val request = schemaObject(mapOf("stroke" to stroke, "correction_mode" to schemaEnum(listOf("delta", "absolute")), "edit_stage" to schemaString()), listOf("stroke"))
}

fun registerCanvasDeformOperations(registry: WorkspaceOperationRegistry, port: WorkspaceDocumentPort) {
    val s = WorkspaceResultSchema
    val business = WorkspaceCanvasDeformSchemas.request
    val schema = JsonObject(business + mapOf("properties" to JsonObject(business.getValue("properties").jsonObject + ("state" to s.handle())),
        "required" to JsonArray(listOf(JsonPrimitive("state"), JsonPrimitive("stroke")))))
    val output = s.obj(WorkspaceAuthoringResultSchemas.compactFields, s.identity.keys)
    registry.register(WorkspaceOperationDefinition("canvas_deform_stroke",
        "Brush, smooth or inflate current meshes or one Warp using the same captured canvas gesture as the UI. Samples and radius are canvas pixels (X right, Y down) at pose. The first sample captures geometry and tip coverage; brush displacement is measured from that press, while smooth and inflate accumulate per segment. connected_only starts from the component under the pointer across the full mesh set. Omit vertices to affect all, or supply current vertex indices. Glue partners follow touched welded vertices. edit shifts rest geometry and preserves the image; deform writes the exact key at pose and retains other keyforms and channels. Include all bound axes in key, and at most one active blend shape. Warp preserve_children applies the UI Ctrl behavior. The complete stroke is one atomic document candidate and one history node.",
        schema, WorkspaceOperationKind.DOCUMENT, batchable = true, resultSchema = output)) { request, context ->
        val operation = WorkspaceDocumentOperation("canvas_deform_stroke", JsonObject(request - "state"))
        validateOperationSchema(operation.request, business)
        WorkspaceOperationOutput(port.applyDocumentEdits(request.reqString("state"),
            "Deformed canvas geometry", listOf(operation), context.author).compact())
    }
}
