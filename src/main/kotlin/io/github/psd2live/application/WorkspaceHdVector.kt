package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.LayerSizeBudget
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.core.StableIds
import io.github.psd2live.document.canvasRect
import io.github.psd2live.project.*
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.LayerRaster
import java.io.IOException
import java.util.Locale

internal object WorkspaceHdVector {
    const val UPGRADE = "material_vectorize_hd"
    const val REVERT = "material_revert_hd"
    const val REPORT = "material_hd_report"
    const val PREVIEW = "material_preview_hd"
    const val ADOPT = "material_adopt_hd"
    const val RECOMMEND = "material_apply_recommended_hd"
    const val RECORDING = "material_measure_hd_response"
    val edits = setOf(UPGRADE, REVERT, PREVIEW, ADOPT, RECOMMEND, RECORDING)

    data class Candidate(val svg: String?, val raster: LayerRaster?, val report: JsonObject, val track: String = HdFusion.PURE)
    private fun report(status: String, route: String, attempts: List<JsonObject> = emptyList()) = buildJsonObject {
        put("status", status)
        put("route", route)
        put("attempts", JsonArray(attempts))
    }

    private fun canVerify(src: LayerRaster) = src.width <= WorkspaceMaterialFiles.MAX_VECTOR_SIDE / 4 &&
        src.height <= WorkspaceMaterialFiles.MAX_VECTOR_SIDE / 4 && src.width.toLong()*src.height*16 <= LayerSizeBudget.MAX_PIXELS

    fun candidate(src: LayerRaster, place: LayerCanvasRect, density: Float, kit: DrawingKit?,
                  client: HdInference, tag: SemanticTag? = null, checkpoint: () -> Unit = {}): Candidate {
        require(density.isFinite() && density in WorkspaceDrawingEdits.MIN_DENSITY..WorkspaceDrawingEdits.MAX_DENSITY)
        fun retained(reason: String) = Candidate(null, null, report("retained", reason))
        if (!canVerify(src))
            return retained("verification_size_budget")
        val inspection = HdCraftGate.inspect(src)
        if (inspection.route != "vector_candidate") return retained(inspection.route)
        val frame = HdLayerFrame.frame(src) ?: return retained("empty")
        return redraw(frame, place, density, kit, client, tag, checkpoint = checkpoint)
    }

    /** Run an inspected crop, with the exact matte in its frame (including recorded offline captures). */
    internal fun redraw(frame: HdLayerFrame, place: LayerCanvasRect, density: Float, kit: DrawingKit?,
                        client: HdInference, tag: SemanticTag? = null, recording: String? = null,
                        modelRect: LayerCanvasRect? = null, refinement: String? = null, refinementKind: String? = null, checkpoint: () -> Unit = {}): Candidate {
        require(density.isFinite() && density in WorkspaceDrawingEdits.MIN_DENSITY..WorkspaceDrawingEdits.MAX_DENSITY)
        val src = frame.source
        val attempts = mutableListOf<JsonObject>()
        var matte = frame.matte
        for (attempt in 0..(if (recording == null) 1 else 0)) {
            checkpoint()
            val reasons = mutableListOf<String>()
            var metrics = emptyMap<String, Double>()
            var svg: String? = null
            var accepted: LayerRaster? = null
            var track: String? = null
            try {
                val raw = recording ?: client.vectorize(frame.upload(matte), if (attempt == 0) 1.0 else 1.05, checkpoint)
                checkpoint()
                val drawing = frame.align(raw, matte, place, modelRect, checkpoint)
                require((refinement == null) == (refinementKind == null))
                val aligned = if (refinement != null) frame.registerRefinement(refinement,place).svg
                    else HdInk.calibrate(drawing.svg, src, place, kit, tag)
                val native = WorkspaceVectorDrawing.render(aligned, kit, src.width, src.height)
                val high = WorkspaceVectorDrawing.render(aligned, kit, src.width * 4, src.height * 4)
                checkpoint()
                val comparison = drawing.compare(src, native, high, matte)
                val selection = HdFusion.select(src, comparison, tag, raw.contains("<filter", ignoreCase = true), refinementKind)
                track = selection.track
                metrics = if (refinement == null) comparison.metrics else {
                    val guide = WorkspaceVectorDrawing.render(drawing.svg,kit,src.width,src.height)
                    var intersection = 0L
                    var union = 0L
                    for (i in 0 until src.width*src.height) {
                        intersection += minOf(src.channel(i,3),guide.channel(i,3))
                        union += maxOf(src.channel(i,3),guide.channel(i,3))
                    }
                    comparison.metrics + ("unrefined_svg_soft_iou" to intersection.toDouble()/maxOf(1L,union))
                }
                reasons += selection.reasons
                if (reasons.isEmpty()) {
                    val (w, h) = WorkspaceVectorDrawing.clampRasterSize(place.width * density, place.height * density)
                    accepted = when {
                        w == native.width && h == native.height -> native
                        w == high.width && h == high.height -> high
                        else -> WorkspaceVectorDrawing.render(aligned, kit, w, h)
                    }
                    accepted = HdFusion.render(requireNotNull(track), src, requireNotNull(accepted))
                    svg = aligned
                }
            } catch (error: HdHttpError) {
                reasons += "http_"+error.status
            } catch (_: IOException) {
                checkpoint()
                reasons += "inference_io"
            } catch (_: IllegalArgumentException) {
                reasons += "invalid_candidate"
            } catch (_: javax.xml.transform.TransformerException) {
                reasons += "invalid_candidate"
            }
            attempts += buildJsonObject {
                put("matte", String.format(Locale.ROOT, "#%06x", matte))
                put("penalty", if (attempt == 0) 1.0 else 1.05)
                put("reasons", JsonArray(reasons.map(::JsonPrimitive)))
                put("metrics", JsonObject(metrics.mapValues { JsonPrimitive(it.value) }))
            }
            if (accepted != null) return Candidate(svg, accepted, report("accepted", requireNotNull(track), attempts), track)
            if (reasons.none { it in setOf("http_422", "white_pigment_lost", "matte_pull") }) break
            matte = frame.contrastMatte
        }
        return Candidate(null, null, report("retained", "vector_candidate", attempts))
    }

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel,
              work: WorkspaceRasterWork, client: HdInference = UnlimitedSvgClient()): WorkspaceDocument {
        val ids = operation.request.getValue("layer_ids").jsonArray.map { it.jsonPrimitive.content }
        require(ids.size in 1..128 && ids.distinct().size == ids.size) { "Give 1..128 distinct source layers" }
        val layers = document.source.layers.associateBy { it.id.raw }
        require(ids.all { it in layers && it !in document.deletedLayerIds }) { "Unknown or deleted HD layer" }
        val requestedDensity = operation.request["density"]?.jsonPrimitive?.float
        val tags = model.analysis.layers.associate { it.source.id.raw to it.semantic.tag }
        var next = document
        val reports = document.layout.hdReports.toMutableMap()
        val candidates = document.layout.hdCandidates.toMutableMap()
        for (id in ids) {
            work.checkpoint()
            val layer = layers.getValue(id)
            val linked = next.layout.layerMaterials[id]?.let(next.layout.materials::item)
            if (operation.operation == REVERT) {
                if (linked?.hdOriginal != null) {
                    next = restore(next, model, id, linked)
                    reports[id] = withStatus(reports[id], "restored")
                }
                continue
            }
            if (operation.operation in setOf(ADOPT, RECOMMEND) && linked?.hdOriginal != null && reports[id]?.get("status")?.jsonPrimitive?.content == "preview") {
                reports[id] = withStatus(reports[id], "adopted")
                continue
            }
            if (linked?.hdOriginal != null || linked?.kind == MaterialKind.VECTOR) continue
            val place = layer.canvasRect()
            fun sourceKey() = "${layer.raster.width}x${layer.raster.height}:" + WorkspaceRevisions.sha256(layer.raster.rgba)
            val staged = candidates[id]
            val reuse = operation.operation == RECOMMEND && staged != null &&
                reports[id]?.get("route")?.jsonPrimitive?.content == staged.track && staged.source == sourceKey() &&
                (requestedDensity == null || requestedDensity == staged.density) && WorkspaceVectorDrawing.viewBox(staged.svg) == place
            if (!reuse && operation.operation in setOf(UPGRADE, RECOMMEND, RECORDING)) {
                val density = requestedDensity ?: HdFusion.density(place)
                val result = if (operation.operation == RECORDING) {
                    val req = operation.request
                    require(ids.size == 1 && req.getValue("source_key").jsonPrimitive.content == sourceKey()) { "Recording source does not match this layer" }
                    val rgb = req.getValue("matte").jsonPrimitive.content
                    require(rgb.matches(Regex("#[0-9a-fA-F]{6}")))
                    val frame = HdLayerFrame.frame(layer.raster)
                    val rect = req["model_rect"]?.jsonObject?.let { box ->
                        LayerCanvasRect(box.getValue("left").jsonPrimitive.float, box.getValue("top").jsonPrimitive.float,
                            box.getValue("width").jsonPrimitive.float, box.getValue("height").jsonPrimitive.float).also {
                            require(it.left.isFinite() && it.top.isFinite() && it.width.isFinite() && it.height.isFinite() && it.width > 0 && it.height > 0)
                        }
                    }
                    if (frame == null || !canVerify(layer.raster)) Candidate(null,null,report("retained",if (frame == null) "empty" else "verification_size_budget"))
                    else redraw(frame.copy(matte = rgb.drop(1).toInt(16)), place, density, next.layout.drawingKit,
                        client, tags[id], req.getValue("svg").jsonPrimitive.content, rect, req["refinement_svg"]?.jsonPrimitive?.content,
                        req["refinement_kind"]?.jsonPrimitive?.content, work::checkpoint)
                } else candidate(layer.raster, place, density, next.layout.drawingKit, client, tags[id], work::checkpoint)
                candidates.remove(id)
                if (result.svg == null) reports[id] = result.report else {
                    val drawing = if (result.track in setOf(HdFusion.EYE,HdFusion.AUTHORED_EYE)) HdIris.fit(result.svg, layer.raster, place, next.layout.drawingKit, model, id) else result.svg
                    if (drawing == null) {
                        reports[id] = report("retained", "iris_outside_mesh", result.report.getValue("attempts").jsonArray.map { it.jsonObject })
                        continue
                    }
                    candidates[id] = HdLayerCandidate(drawing, sourceKey(), density, result.track)
                    reports[id] = withStatus(result.report, "candidate")
                }
                if (operation.operation != RECOMMEND || result.svg == null) continue
            }
            require(operation.operation in setOf(PREVIEW, ADOPT, RECOMMEND))
            val item = requireNotNull(candidates[id]) { "No measured HD candidate for $id" }
            require(item.source == sourceKey() && WorkspaceVectorDrawing.viewBox(item.svg) == place) {
                "The source image or its placement changed. Measure a new HD candidate."
            }
            val (w, h) = WorkspaceVectorDrawing.clampRasterSize(place.width * item.density, place.height * item.density)
            val pixels = HdFusion.render(item.track, layer.raster, WorkspaceVectorDrawing.render(item.svg, next.layout.drawingKit, w, h))
            reports[id] = withStatus(reports[id], if (operation.operation == PREVIEW) "preview" else "adopted")
            val lib = next.layout.materials
            val vectorId = StableIds.fresh(StableIds.stem("hd_", id)) { lib.item(it) != null || lib.folder(it) != null }
            val vector = MaterialItem(vectorId, linked?.name ?: layer.name, linked?.folderId, if (HdFusion.isVector(item.track)) MaterialKind.VECTOR else MaterialKind.BITMAP, pixels, place, item.svg.takeIf { HdFusion.isVector(item.track) },
                linked?.tags ?: next.layout.layerTags[id].orEmpty(), linked?.origin.orEmpty(), linked?.opacity ?: layer.opacity,
                linked?.visible ?: layer.visible, next.source.widthPx, next.source.heightPx, linked?.reference ?: false, layer.raster, linked?.id)
            val updated = WorkspaceDocumentEdits.replaceImage(next, model, id, pixels)
            next = updated.copy(layout = updated.layout.copy(materials = lib.copy(items = lib.items + vector),
                layerMaterials = updated.layout.layerMaterials + (id to vectorId)))
        }
        return if (reports == next.layout.hdReports && candidates == next.layout.hdCandidates) next
            else next.copy(layout = next.layout.copy(hdReports = reports, hdCandidates = candidates))
    }

    private fun withStatus(previous: JsonObject?, status: String) =
        JsonObject(previous.orEmpty() + ("status" to JsonPrimitive(status)))

    private fun restore(doc: WorkspaceDocument, model: RigPreviewModel, id: String, vector: MaterialItem): WorkspaceDocument {
        val original = requireNotNull(vector.hdOriginal)
        val replaced = WorkspaceDocumentEdits.replaceImage(doc, model, id, original)
        val layout = replaced.layout
        val lib = layout.materials
        var items = lib.items
        var links = layout.layerMaterials - id
        val previous = vector.hdOriginalMaterial?.let(lib::item)
        if (previous != null && previous.kind == MaterialKind.BITMAP && WorkspaceMaterialLinks.shows(original, previous.raster)) {
            links = links + (id to previous.id)
        } else if (vector.hdOriginalMaterial != null) {
            // A shared source material may since have been painted or removed. Keep its newer users untouched.
            val recovered = StableIds.fresh(StableIds.stem("raster_", id)) { lib.item(it) != null || lib.folder(it) != null }
            items = items + vector.copy(id = recovered, kind = MaterialKind.BITMAP, raster = original, svg = null, hdOriginal = null, hdOriginalMaterial = null)
            links = links + (id to recovered)
        }
        if (vector.id !in links.values && layout.references.none { it.materialId == vector.id }) items = items.filterNot { it.id == vector.id }
        return replaced.copy(layout = layout.copy(materials = lib.copy(items = items), layerMaterials = links))
    }
}
