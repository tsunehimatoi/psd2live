package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StableIds
import io.github.psd2live.document.canvasRect
import io.github.psd2live.document.transform
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.normalizedRotation
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * One reference, three places to show it: behind the model or in front of it as a reference image
 * ([io.github.psd2live.project.LayoutReference]), or in the layer stack as a reference layer between the ArtMeshes
 * ([io.github.psd2live.project.WorkspaceLayout.referenceLayerIds]). Moving a reference between them keeps its
 * material, placement, rotation, visibility and keyform pin. Lock and draw order belong to their respective modes.
 */
internal object WorkspaceReferenceModes {
    const val OP = "reference_set_mode"

    enum class Mode(val key: String) {
        BACKGROUND("background"), LAYER("layer"), FOREGROUND("foreground");

        companion object {
            fun of(key: String) = entries.firstOrNull { it.key == key } ?: throw IllegalArgumentException("mode is background, layer or foreground")
        }
    }

    fun apply(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject): WorkspaceDocument {
        val mode = Mode.of(request.getValue("mode").jsonPrimitive.content)
        val referenceId = request["reference_id"]?.jsonPrimitive?.content
        val layerId = request["layer_id"]?.jsonPrimitive?.content
        require((referenceId == null) != (layerId == null)) { "Give reference_id (a reference image) or layer_id (a reference layer)" }
        if (referenceId != null) {
            val reference = document.layout.reference(referenceId) ?: throw IllegalArgumentException("Reference image not found: $referenceId")
            if (mode != Mode.LAYER) return WorkspaceMaterialEdits.reference(document, buildJsonObject {
                put("id", referenceId); put("under", mode == Mode.BACKGROUND)
            })
            val taken = document.source.layers.mapTo(HashSet()) { it.id.raw }.apply {
                addAll(document.deletedLayerIds)
                addAll(WorkspaceReferenceMeshes.createdLayerIds(document))
            }
            val id = StableIds.fresh(StableIds.stem("ref_", reference.id, reference.materialId)) { it in taken }
            var next = WorkspaceMaterialEdits.place(document, model, reference.materialId, reference.rect, null, id, reference = true)
            val rotation = normalizedRotation(reference.rotation)
            if (rotation != 0f) {
                val rect = reference.rect
                val turn = WorkspaceLayerTransform.transform(buildJsonObject {
                    put("rotate", rotation)
                    put("pivot", JsonArray(listOf(JsonPrimitive(rect.left + rect.width / 2f), JsonPrimitive(rect.top + rect.height / 2f))))
                })
                // The reference mesh has yet to be created. Its creation will place it in this frame.
                val source = next.source
                next = next.copy(source = WorkspaceSourceArt(source.widthPx, source.heightPx,
                    source.layers.map { if (it.id.raw == id) (it as WorkspaceSourceLayer).copy(layerTransform = turn) else it },
                    source.groups))
            }
            next = WorkspaceReferenceOpacity.apply(next, model, buildJsonObject { put("layer_id", id); put("opacity", reference.opacity) })
            next = next.copy(layout = next.layout.copy(references = next.layout.references.filter { it.id != referenceId },
                referencePins = if (reference.pins.isEmpty()) next.layout.referencePins else next.layout.referencePins + (id to reference.pins)))
            return if (reference.visible) next else next.copy(layerVisibility = next.layerVisibility + (id to false))
        }
        val id = requireNotNull(layerId)
        require(id in document.layout.referenceLayerIds) { "Not a reference layer: $id" }
        if (mode == Mode.LAYER) return document
        val layer = document.source.layers.singleOrNull { it.id.raw == id } ?: throw IllegalArgumentException("Layer not found: $id")
        // The layer's material is the reference image's pixels; a layer without one gets one first.
        val adopted = WorkspaceMaterialLinks.adopt(document, setOf(id))
        val material = requireNotNull(adopted.layout.layerMaterials[id]) { "Reference layer $id shows no material" }
        val rect = layer.canvasRect()
        val transform = layer.transform
        val centerX = rect.left + rect.width / 2f
        val centerY = rect.top + rect.height / 2f
        // A reference image holds a rotated rectangle. Use the directions and lengths of the layer's two axes.
        val width = rect.width * hypot(transform.a, transform.b)
        val height = rect.height * hypot(transform.c, transform.d)
        val shown = if (transform.isIdentity) rect else LayerCanvasRect(
            transform.x(centerX, centerY) - width / 2f, transform.y(centerX, centerY) - height / 2f, width, height)
        val pin = document.layout.referencePins[id].orEmpty()
        val added = WorkspaceMaterialEdits.addReference(adopted, buildJsonObject {
            put("material_id", material)
            putJsonObject("rect") { put("left", shown.left); put("top", shown.top); put("width", shown.width); put("height", shown.height) }
            put("rotation", Math.toDegrees(atan2(transform.b.toDouble(), transform.a.toDouble())))
            put("under", mode == Mode.BACKGROUND)
            put("visible", document.layerVisibility[id] ?: layer.visible)
            put("opacity", model.rig.puppet.drawables.firstOrNull { model.rig.ownLayerIdByDrawableId[it.id.raw] == id }?.opacity ?: layer.opacity)
            if (pin.isNotEmpty()) put("points", JsonArray(pin.map { point -> JsonObject(point.mapValues { JsonPrimitive(it.value) }) }))
        })
        // A reference in the model goes with its mesh; one not in it yet leaves no trace.
        val removed = WorkspaceLayerEdits.apply(added, model,
            WorkspaceDocumentOperation(WorkspaceLayerEdits.DELETE, buildJsonObject { put("layer_id", id) }))
        return removed.copy(layout = removed.layout.copy(referencePins = removed.layout.referencePins - id))
    }
}
