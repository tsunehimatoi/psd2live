/** Orchestrates HD vectorization, candidate measurement, preview, adoption, and revert for source layers. */
package io.github.psd2live.application

import io.github.psd2live.core.import.LayerSizeBudget
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StableIds
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.canvasRect
import io.github.psd2live.project.DrawingKit
import io.github.psd2live.project.HdLayerCandidate
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import kotlinx.serialization.json.*
import java.io.IOException
import java.util.Locale

object WorkspaceHdVector {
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
    fun redraw(frame: HdLayerFrame, place: LayerCanvasRect, density: Float, kit: DrawingKit?,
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
        require(ids.all { it in layers }) { "Unknown or deleted HD layer" }
        val requestedDensity = operation.request["density"]?.jsonPrimitive?.float
        val tags = model.analysis.layers.associate { it.source.id.raw to it.semantic.tag }
        var next = document
        val reports = document.layout.hdReports.toMutableMap()
        val candidates = document.layout.hdCandidates.toMutableMap()
        for (id in ids) {
            work.checkpoint()
            val layer = layers.getValue(id)
            val linked = next.assetOfLayer(id)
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
            if (linked?.hdOriginal != null || linked?.kind == AssetKind.VECTOR) continue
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
            val pool = next.assets
            val vectorId = AssetId(StableIds.fresh(StableIds.stem("hd_", id)) { pool.asset(it) != null || pool.folder(it) != null })
            val isVec = HdFusion.isVector(item.track)
            val vector = ImageAsset(
                id = vectorId,
                name = linked?.name ?: layer.name,
                folderId = linked?.folderId,
                kind = if (isVec) AssetKind.VECTOR else AssetKind.BITMAP,
                origin = AssetOrigin.HD_VECTOR,
                pixels = DirectRasterPixelData(pixels),
                svg = item.svg.takeIf { isVec },
                hdOriginal = DirectRasterPixelData(layer.raster),
                hdOriginalAssetId = linked?.id,
                defaultPlacement = place,
                placementWidth = next.source.widthPx,
                placementHeight = next.source.heightPx,
                tags = linked?.tags ?: next.layout.layerTags[id].orEmpty(),
                sourceUri = linked?.sourceUri.orEmpty(),
                opacity = linked?.opacity ?: layer.opacity,
                visible = linked?.visible ?: layer.visible,
                defaultReference = linked?.defaultReference ?: false,
            )
            val pinned = WorkspaceMaterialEdits.pinGenerationForLayers(next, listOf(id))
            next = WorkspaceGenerationEdits.replacedGenerated(
                pinned.withAssets(pool.putAsset(vector)).rebindLayerAsset(id, vectorId),
                id,
            )
        }
        return if (reports == next.layout.hdReports && candidates == next.layout.hdCandidates) next
            else next.copy(layout = next.layout.copy(hdReports = reports, hdCandidates = candidates))
    }

    private fun withStatus(previous: JsonObject?, status: String) =
        JsonObject(previous.orEmpty() + ("status" to JsonPrimitive(status)))

    private fun restore(doc: WorkspaceDocument, model: RigPreviewModel, id: String, vector: ImageAsset): WorkspaceDocument {
        val originalData = requireNotNull(vector.hdOriginal)
        val original = originalData.decodeRaster()
        val pinned = WorkspaceMaterialEdits.pinGenerationForLayers(doc, listOf(id))
        var pool = pinned.assets
        val previous = vector.hdOriginalAssetId?.let(pool::asset)
        val targetAssetId = if (previous != null && previous.kind == AssetKind.BITMAP && previous.pixels.samePixelsAs(originalData)) {
            previous.id
        } else {
            val recovered = AssetId(StableIds.fresh(StableIds.stem("raster_", id)) { pool.asset(it) != null || pool.folder(it) != null })
            pool = pool.putAsset(vector.copy(
                id = recovered,
                kind = AssetKind.BITMAP,
                origin = AssetOrigin.USER_IMPORT,
                pixels = originalData,
                svg = null,
                hdOriginal = null,
                hdOriginalAssetId = null,
            ))
            recovered
        }
        var next = pinned.withAssets(pool).rebindLayerAsset(id, targetAssetId)
        val graph = io.github.psd2live.application.asset.AssetReferenceGraph.build(next)
        if (!graph.isUsed(vector.id)) {
            next = next.withAssets(next.assets.removeAssets(setOf(vector.id)))
        }
        return WorkspaceGenerationEdits.replacedGenerated(next, id)
    }
}
