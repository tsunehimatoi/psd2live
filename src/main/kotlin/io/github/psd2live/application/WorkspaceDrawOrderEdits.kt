package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.Drawable
import kotlin.math.round

/** The ruler, inspector and public requests resolve the same explicit layer-order override. */
internal object WorkspaceDrawOrderEdits {
    const val OP = "layer_draw_order"

    fun request(target: String, order: Float?) = buildJsonObject {
        put("target", target); put("order", order?.let(::JsonPrimitive) ?: JsonNull)
    }

    fun apply(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject): WorkspaceDocument {
        validateOperationSchema(request, WorkspaceDrawOrderSchemas.request)
        val raw = request.getValue("target").jsonPrimitive.content.removePrefix("mesh:").removePrefix("layer:")
        val drawable = model.rig.puppet.drawables.singleOrNull { it.id.raw == raw }
            ?: model.rig.puppet.drawables.singleOrNull { model.rig.ownLayerIdByDrawableId[it.id.raw] == raw }
            ?: throw IllegalArgumentException("Draw-order target not found: $raw")
        // A copy over the bangs draws where its bangs are: an override would not last.
        model.rig.seeThroughCopies[drawable.id.raw]?.let { throw WorkspaceGeneratedCopyEdit(drawable.id.raw, it) }
        // A pasted copy is ordered by its own ID: its original's layer key would move both.
        val layer = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: drawable.id.raw
        val before = document.overrides(model)
        val value = request.getValue("order")
        val after = if (value == JsonNull) before - layer - drawable.id.raw else {
            val order = value.jsonPrimitive.float
            require(order.isFinite() && order in 0f..1000f) { "Draw order must be within 0..1000" }
            require(order % 1f == 0f) { WorkspaceDrawOrderSchemas.WHOLE }
            before - drawable.id.raw + (layer to order)
        }
        if (before == after) return document
        val next = document.withOverrides(after)
        if (next.scene.meshes.isEmpty()) return next
        val newOrder = if (value == JsonNull) null else value.jsonPrimitive.float
        val updatedMeshes = next.scene.meshes.map { mesh ->
            val matches = mesh.id == drawable.id.raw || (layer == mesh.layerId && mesh.id == drawable.id.raw)
            if (matches && newOrder != null) mesh.copy(drawOrder = newOrder) else mesh
        }
        return if (updatedMeshes == next.scene.meshes) next else next.withScene(next.scene.copy(meshes = updatedMeshes))
    }

    private fun WorkspaceDocument.withOverrides(overrides: Map<String, Float>) = copy(settings = JsonObject(settings +
        ("drawOrderOverrides" to JsonObject(overrides.toSortedMap().mapValues { JsonPrimitive(it.value) }))))

    private fun WorkspaceDocument.overrides(model: RigPreviewModel) =
        settings["drawOrderOverrides"]?.jsonObject?.mapValues { it.value.jsonPrimitive.float } ?: model.config.drawOrderOverrides

    fun findAnchor(model: RigPreviewModel, id: String): Drawable? {
        val drawables = model.rig.puppet.drawables
        return drawables.firstOrNull { model.rig.ownLayerIdByDrawableId[it.id.raw] == id } ?: drawables.firstOrNull { it.id.raw == id }
    }

    /**
     * [document] with [layerIds] drawn just in front of layer or mesh [anchor] ([inFront]) or just behind it, as [model] draws:
     * whole orders spread through the gap to the next mesh. [separateSlots] requires an unoccupied slot for each
     * inserted layer, shifts neighbouring meshes when necessary, and uses the top of the stack for a null anchor.
     * File imports keep the existing fallback of sharing slots when space runs out.
     */
    fun beside(document: WorkspaceDocument, model: RigPreviewModel, anchor: String?, layerIds: List<String>, inFront: Boolean,
               separateSlots: Boolean = false): WorkspaceDocument {
        if (layerIds.isEmpty()) return document
        val drawables = model.rig.puppet.drawables
        val target = anchor?.let { findAnchor(model, it) }
        if (separateSlots) {
            require(anchor == null || target != null) { "Anchor layer not found: $anchor" }
            if (target != null) model.rig.seeThroughCopies[target.id.raw]?.let { throw WorkspaceGeneratedCopyEdit(target.id.raw, it) }
            return withSeparateSlots(document, model, target, layerIds, inFront || anchor == null)
        }
        if (target == null) return document
        val at = target.drawOrder
        val others = drawables.filter { it !== target && model.rig.ownLayerIdByDrawableId[it.id.raw] !in layerIds }.map { it.drawOrder }
        val bound = if (inFront) others.filter { it > at }.minOrNull() ?: 1001f else others.filter { it < at }.maxOrNull() ?: -1f
        val step = (bound - at) / (layerIds.size + 1)
        // The first image of the batch draws in front of the rest.
        val placed = layerIds.withIndex().associate { (index, id) ->
            val slot = if (inFront) layerIds.size - index else index + 1
            id to round(at + step * slot).coerceIn(0f, 1000f)
        }
        return document.withOverrides(document.overrides(model) + placed)
    }

    /** Move a contiguous run up to the nearest free slot when the requested interval is too narrow. */
    private fun withSeparateSlots(document: WorkspaceDocument, model: RigPreviewModel, anchor: Drawable?,
                                  layerIds: List<String>, inFront: Boolean): WorkspaceDocument {
        require(layerIds.size <= 1001) { "More than 1001 layers cannot have distinct draw orders" }
        val drawables = model.rig.puppet.drawables
        val newIds = layerIds.toHashSet()
        require(drawables.none { it.id.raw in newIds }) { "A new layer ID matches an existing mesh ID" }
        fun key(drawable: Drawable) = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: drawable.id.raw
        fun slot(drawable: Drawable) = round(drawable.drawOrder).toInt().coerceIn(0, 1000)
        val occupied = drawables.groupBy(::slot).toMutableMap()
        val at = anchor?.let(::slot) ?: occupied.keys.maxOrNull() ?: -1
        var lower = if (inFront) at else occupied.keys.filter { it < at }.maxOrNull() ?: -1
        var upper = if (inFront) occupied.keys.filter { it > at }.minOrNull() ?: 1001 else at
        val sharedKeys = drawables.groupBy(::key).filterValues { group -> group.map(::slot).distinct().size > 1 }.keys
        val generated = model.rig.seeThroughCopies
        // A generated overlay follows the drawing order of its source and the meshes that mask it.
        val fixed = generated.keys + generated.values + drawables.filter { it.id.raw in generated }.flatMap { copy -> copy.maskedBy.map { it.raw } }

        fun openSpace(edge: Int, direction: Int): Boolean {
            val candidates = if (direction > 0) edge..1000 else edge downTo 0
            val free = candidates.firstOrNull { it !in occupied } ?: return false
            val run = if (direction > 0) free - 1 downTo edge else free + 1..edge
            if (run.any { index -> occupied.getValue(index).any { it.id.raw in fixed || key(it) in sharedKeys } }) return false
            for (index in run) {
                occupied[index + direction] = occupied.getValue(index)
                occupied.remove(index)
            }
            if (direction > 0) upper++ else lower--
            return true
        }

        while (upper - lower - 1 < layerIds.size) {
            val opened = if (inFront) openSpace(upper, 1) || openSpace(lower, -1)
                else openSpace(lower, -1) || openSpace(upper, 1)
            require(opened) { "No free integer draw order slots ${if (inFront) "in front of" else "behind"} ${anchor?.id?.raw ?: "existing layers"}" }
        }
        val overrides = document.overrides(model).toMutableMap()
        for ((order, occupants) in occupied) {
            for (drawable in occupants) {
                if (order == slot(drawable)) continue
                overrides.remove(drawable.id.raw)
                overrides[key(drawable)] = order.toFloat()
            }
        }
        val step = (upper - lower).toFloat() / (layerIds.size + 1)
        for ((index, id) in layerIds.withIndex()) overrides[id] = round(lower + step * (layerIds.size - index))
        return document.withOverrides(overrides)
    }
}

internal object WorkspaceDrawOrderSchemas {
    /** Why a fractional order is refused, and what to do instead; the tools' descriptions say the same. */
    const val WHOLE = "Draw order must be a whole number: Cubism stores integers. Pick a free number between the two " +
        "neighbours (generated layers are 10 apart), or move a neighbour to open a gap."

    /** The draw-order paragraph every tool that writes one carries. */
    const val GUIDE = "Draw orders are whole numbers 0..1000 (Cubism stores integers; fractions are refused); a higher " +
        "number draws in front. Generated layers are 10 apart (closer only when there are more than 100), so a mesh " +
        "goes between two neighbours at a free number in the gap, e.g. 385 between 380 and 390. When the neighbours " +
        "are consecutive, move one of them to open a gap rather than renumbering the rest; read the current orders " +
        "with workspace_inspect first."

    val request = WorkspaceResultSchema.obj(mapOf(
        "target" to WorkspaceResultSchema.handle(),
        "order" to buildJsonObject { put("type", JsonArray(listOf(JsonPrimitive("integer"), JsonPrimitive("null")))); put("minimum", 0); put("maximum", 1000) },
    ))
    val result = WorkspaceResultSchema.obj(WorkspaceResultSchema.identity + mapOf(
        "applied" to WorkspaceResultSchema.constant(false), "changed" to WorkspaceResultSchema.array(WorkspaceResultSchema.handle(), 1, Int.MAX_VALUE)),
        WorkspaceResultSchema.identity.keys)
}

internal fun registerDrawOrderOperations(registry: WorkspaceOperationRegistry, port: WorkspaceDocumentPort) {
    val business = WorkspaceDrawOrderSchemas.request
    val schema = JsonObject(business + mapOf(
        "properties" to JsonObject(business.getValue("properties").jsonObject + ("state" to WorkspaceResultSchema.handle())),
        "required" to JsonArray(business.getValue("required").jsonArray + JsonPrimitive("state"))))
    registry.register(WorkspaceOperationDefinition(WorkspaceDrawOrderEdits.OP,
        "Set the ruler's explicit drawing order for a current layer or mesh target. This order wins over animated order until reset. Use order=null to remove the layer and mesh overrides and restore the underlying generated or authored order, including its animation. Ordinary, imported and partitioned artwork use the same rule; the underlying ordered edits remain intact. " + WorkspaceDrawOrderSchemas.GUIDE,
        schema, WorkspaceOperationKind.DOCUMENT, batchable = true, resultSchema = WorkspaceDrawOrderSchemas.result)) { request, context ->
        val edit = WorkspaceDocumentOperation(WorkspaceDrawOrderEdits.OP, JsonObject(request - "state"))
        WorkspaceOperationOutput(port.applyDocumentEdits(request.getValue("state").jsonPrimitive.content,
            "Updated drawing order", listOf(edit), context.author).compact())
    }
}
