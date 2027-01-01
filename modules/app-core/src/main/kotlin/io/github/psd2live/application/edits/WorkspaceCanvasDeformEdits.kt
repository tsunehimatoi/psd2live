/**
 * Encodes and applies canvas deformation brush strokes against candidate models.
 */
package io.github.psd2live.application

import io.github.psd2live.core.CanvasBrushFalloff
import io.github.psd2live.core.CanvasBrushPoint
import io.github.psd2live.core.CanvasBrushShape
import io.github.psd2live.core.CanvasBrushTip
import io.github.psd2live.core.CanvasDeformStroke
import io.github.psd2live.core.GeometryEditIntent
import io.github.psd2live.core.GeometryEditStages
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Both public strokes and completed GUI sessions materialize against the isolated document candidate. */
object WorkspaceCanvasDeformEdits {
    val supported = setOf("canvas_deform_stroke")
    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
        val stage = operation.request.optString(GeometryEditStages.FIELD) ?: "auto"
        val source = GeometryEditStages.resolve(model, stage).puppet
        val edits = JsonArray(commands(source, operation).map { GeometryEditStages.withStage(it.jsonObject, stage) })
        return if (edits.isEmpty()) document else WorkspaceDocumentEdits.journal(document, model, edits)
    }

    fun commands(model: PuppetModel, operation: WorkspaceDocumentOperation): JsonArray {
        require(operation.operation in supported)
        validateOperationSchema(operation.request, WorkspaceCanvasDeformSchemas.request)
        val (request, samples) = decode(operation.request.reqObject("stroke"))
        val session = CanvasDeformStroke.begin(model, request, samples.first())
        for (sample in samples.drop(1)) session.step(sample)
        return JsonArray(session.commands.map { GeometryEditIntent.withMode(it.jsonObject, GeometryEditIntent.mode(operation.request)) })
    }

    private fun decode(value: JsonObject): Pair<CanvasDeformStroke.Request, List<CanvasDeformStroke.Sample>> {
        fun coordinates(field: String, objectValue: JsonObject = value) = objectValue.optObject(field).orEmpty().mapValues { it.value.jsonPrimitive.float }
        val targets = value.reqArray("targets").map { raw ->
            val target = raw.jsonObject
            val handle = target.reqString("target")
            CanvasDeformStroke.Target(handle.substringBefore(':'), handle.substringAfter(':'), coordinates("key", target),
                target.optArray("vertices")?.map { it.jsonPrimitive.int }?.toSet())
        }
        val tip = CanvasBrushTip(value.reqFloat("radius"), value.optFloat("hardness") ?: 0.5f,
            value.optString("shape")?.uppercase()?.let(CanvasBrushShape::valueOf) ?: CanvasBrushShape.CIRCLE,
            value.optFloat("angle") ?: 0f, value.optFloat("aspect") ?: 1f,
            value.optString("falloff")?.uppercase()?.let(CanvasBrushFalloff::valueOf) ?: CanvasBrushFalloff.SMOOTH)
        val request = CanvasDeformStroke.Request(CanvasDeformStroke.Action.valueOf(value.reqString("action").uppercase()),
            CanvasDeformStroke.Mode.valueOf(value.reqString("mode").uppercase()), targets, coordinates("pose"), tip,
            value.optFloat("strength") ?: 1f, value.optBool("connected_only"),
            value.optBool("shrink"))
        val samples = value.reqArray("samples").map { raw ->
            val sample = raw.jsonObject; val point = sample.reqArray("point")
            CanvasDeformStroke.Sample(CanvasBrushPoint(point[0].jsonPrimitive.float, point[1].jsonPrimitive.float),
                sample.optBool("smooth"), sample.optBool("preserve_children"))
        }
        return request to samples
    }

    /** Encode the captured gesture, never its transient geometry or a caller-provided journal record. */
    fun operation(session: CanvasDeformStroke.Session, correctionMode: String = "delta", editStage: String = "auto"): WorkspaceDocumentOperation =
        operation(session.request, session.capturedSamples()).let { it.copy(request = JsonObject(it.request + (GeometryEditIntent.FIELD to JsonPrimitive(correctionMode)) + (GeometryEditStages.FIELD to JsonPrimitive(editStage)))) }
    fun operation(request: CanvasDeformStroke.Request, samples: List<CanvasDeformStroke.Sample>) =
        WorkspaceDocumentOperation("canvas_deform_stroke", buildJsonObject { put("stroke", buildJsonObject {
            put("action", request.action.name.lowercase()); put("mode", request.mode.name.lowercase())
            putJsonArray("targets") { request.targets.forEach { target -> add(buildJsonObject {
                put("target", target.handle); put("key", JsonObject(target.key.mapValues { JsonPrimitive(it.value) }))
                target.vertices?.let { put("vertices", JsonArray(it.sorted().map(::JsonPrimitive))) }
            }) } }
            put("pose", JsonObject(request.pose.mapValues { JsonPrimitive(it.value) }))
            put("radius", request.tip.radius); put("hardness", request.tip.hardness); put("strength", request.strength)
            put("shape", request.tip.shape.name.lowercase()); put("angle", request.tip.angleDeg); put("aspect", request.tip.aspect)
            put("falloff", request.tip.falloff.name.lowercase()); put("connected_only", request.connected)
            if (request.action == CanvasDeformStroke.Action.INFLATE) put("shrink", request.shrink)
            putJsonArray("samples") { samples.forEach { sample -> add(buildJsonObject {
                putJsonArray("point") { add(sample.point.x); add(sample.point.y) }; put("preserve_children", sample.preserveChildren)
                if (request.action == CanvasDeformStroke.Action.BRUSH) put("smooth", sample.smooth)
            }) } }
        }) })
}
