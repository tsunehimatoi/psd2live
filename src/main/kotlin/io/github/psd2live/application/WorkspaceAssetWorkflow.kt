package io.github.psd2live.application

import io.github.psd2live.document.*

import io.github.psd2live.project.preview

import io.github.psd2live.project.WorkspaceCanvasPlacement
import io.github.psd2live.project.WorkspacePngAsset
import io.github.psd2live.project.WorkspacePngImportRequest
import io.github.psd2live.project.WorkspaceViewSpatialMetadata
import io.github.psd2live.project.WorkspaceWorkflowResult
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.document.WorkspaceSourceMetadata
import io.github.psd2live.project.WorkspaceStore

import io.github.psd2live.core.*
import kotlinx.serialization.json.*
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.math.*

/** Immutable auxiliary records scoped to one project. None of these operations commits model history. */
internal class WorkspaceAssetWorkflow(
    private val projectId: String, private val revision: String, private val document: WorkspaceDocument,
    private val store: io.github.psd2live.project.WorkspaceAssetRepository, private val assets: WorkspacePngAssetStore,
    private val checkCancelled: () -> Unit = {},
) {
    fun record(id: String, kind: String): JsonObject = store.loadWorkflow(projectId, id).also { require(it.text("kind") == kind) { "Expected $kind record" } }
    fun asset(id: String): WorkspacePngAsset = assets.find(id) ?: store.loadAsset(projectId, id)?.let(assets::remember)
        ?: throw IllegalArgumentException("Asset not found: $id")
    fun inspect(id: String): io.github.psd2live.project.WorkspaceAssetPreview {
        val asset = asset(id)
        val referenceId = asset.public.details["reference_id"]?.jsonPrimitive?.content ?: return asset.preview()
        val details = JsonObject(asset.public.details + mapOf(
            "reference" to publicRecord(record(referenceId, "reference")),
            "registrations" to JsonArray(store.registrationsForAsset(projectId, id)),
            "orientation_diagnostic" to JsonPrimitive("Compare original and processed images first. Cleanup never reflects. Each registration records explicit reflection and anchor handedness. Source placement and parent/flip channels are checked against texture coordinates before committing; inspect the layer and parent with object_get for inherited motion.")))
        return asset.copy(public = asset.public.copy(details = details)).preview()
    }
    private fun save(kind: String, fields: JsonObject): JsonObject {
        val value = JsonObject(fields + mapOf("id" to JsonPrimitive("$kind-${UUID.randomUUID()}"), "kind" to JsonPrimitive(kind),
            "version" to JsonPrimitive(2), "project_id" to JsonPrimitive(projectId)))
        store.persistWorkflow(projectId, value.text("id"), value)
        return value
    }
    private fun publicRecord(record: JsonObject) = JsonObject(record.filterKeys { !it.startsWith("_") })

    fun prepare(a: JsonObject): WorkspaceWorkflowResult {
        checkCancelled()
        val sourceId = a.text("layer_id")
        val layer = document.source.layers.singleOrNull { it.id.raw == sourceId } ?: error("Source layer not found: $sourceId")
        val matte = a.text("background_color")
        require(Regex("#[0-9a-fA-F]{6}").matches(matte)) { "background_color must be #RRGGBB" }
        val rect = (a["source_canvas_rect"] as? JsonObject)?.rect() ?: Bounds(layer.bounds.left.toFloat(), layer.bounds.top.toFloat(),
            (layer.bounds.left+layer.bounds.width).toFloat(), (layer.bounds.top+layer.bounds.height).toFloat())
        val targetAnchors = a.points("target_anchors")
        require(targetAnchors.size >= 2) { "Specify target_anchors in source canvas coordinates (root and tip, optionally side)" }
        val longEdge = a.number("target_long_edge", 1024.0).toInt()
        require(longEdge in 64..4096)
        val scale = longEdge / max(rect.width, rect.height).toDouble()
        val width = max(1, (rect.width*scale).roundToInt()); val height=max(1,(rect.height*scale).roundToInt())
        fun render(context: Boolean): BufferedImage {
            val image=BufferedImage(width,height,BufferedImage.TYPE_INT_ARGB_PRE)
            val g=image.createGraphics()
            try {
                g.color=Color(matte.drop(1).toInt(16)); g.fillRect(0,0,width,height)
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                g.scale(width/rect.width.toDouble(),height/rect.height.toDouble()); g.translate(-rect.left.toDouble(),-rect.top.toDouble())
                if (context) g.drawImage(PreviewRenderer.composite(document.source),0,0,null)
                else PreviewRenderer.drawLayer(g,layer)
            } finally { g.dispose() }
            return image
        }
        val clean=png(render(false)); checkCancelled(); val context=render(true)
        context.createGraphics().let { g -> try {
            g.color=Color.RED
            targetAnchors.forEach { (name,p) ->
                val x=((p.x-rect.left)*width/rect.width).roundToInt(); val y=((p.y-rect.top)*height/rect.height).roundToInt()
                g.drawOval(x-5,y-5,10,10); g.drawString(name,x+7,y)
            }
        } finally { g.dispose() } }
        val contextPng=png(context)
        checkCancelled()
        val r=save("reference",buildJsonObject {
            put("revision_id",revision); put("source_layer_id",sourceId); put("piece_id",a.text("piece_id"))
            put("coordinate_space","canvas_top_left_y_down"); put("pose_kind","source_raster")
            put("canvas_width",document.source.widthPx); put("canvas_height",document.source.heightPx)
            put("source_canvas_rect",rect.json()); put("pixel_width",width); put("pixel_height",height)
            put("pixel_to_canvas",WorkspacePlacementTransform(rect.left.toDouble(),rect.top.toDouble(),rect.width/width.toDouble(),rect.height/height.toDouble()).json())
            put("background_color",matte); put("target_anchors",a.getValue("target_anchors"))
            a["source_parent_id"]?.let { put("source_parent_id", it) }
            put("occlusion",a["occlusion"] ?: JsonPrimitive(""))
            putJsonArray("calibration_layer_ids") {
                val ids=document.rigEdits.calibrationLayerIds.ifEmpty { document.source.layers.filter { (it as? WorkspaceSourceMetadata)?.derived != true }.map { it.id.raw }.toSet() }
                ids.sorted().forEach { add(JsonPrimitive(it)) }
            }
            put("generation_brief","Paint only ${a.text("piece_id")} as its own complete root-to-tip volume. Preserve reference frame and direction where possible, extend under declared occluders, and retain padding. Use UNIFORM $matte background; no transparency claim, checkerboard, labels or cast shadows. Red labels are context only. If the generator recenters the content, use landmark registration, never assume its position was retained.")
            put("_clean_png",Base64.getEncoder().encodeToString(clean)); put("_context_png",Base64.getEncoder().encodeToString(contextPng))
        })
        // Its affine spatial reference: asset_import_png places the generated PNG through it.
        store.persistSpatial(projectId,r.text("id"), WorkspaceViewSpatialMetadata(pixelWidth=width,pixelHeight=height,
            canvasWidth=document.source.widthPx.toFloat(),canvasHeight=document.source.heightPx.toFloat(),requestedViewRect=rect,viewRect=rect,
            canvasUnitsPerPixelX=rect.width/width,canvasUnitsPerPixelY=rect.height/height))
        return WorkspaceWorkflowResult(publicRecord(r),listOf(clean,contextPng))
    }

    fun register(a: JsonObject): WorkspaceWorkflowResult {
        checkCancelled()
        val asset=asset(a.text("asset_id"))
        val referenceId = asset.public.details["reference_id"]?.jsonPrimitive?.content
            ?: a["reference_id"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("reference_id is required for an asset imported without one")
        val ref=record(referenceId,"reference")
        val mode=a.text("mode")
        var residual=0.0; var conflict=false
        val transform=when(mode) {
            "frame" -> {
                val pixels=(a["generated_pixel_rect"] as? JsonObject)?.rect() ?: Bounds(0f,0f,asset.public.pixelWidth.toFloat(),asset.public.pixelHeight.toFloat())
                require(pixels.left>=0 && pixels.top>=0 && pixels.right<=asset.public.pixelWidth && pixels.bottom<=asset.public.pixelHeight) { "generated_pixel_rect outside PNG" }
                val canvas=(a["source_canvas_rect"] as? JsonObject)?.rect() ?: ref.getValue("source_canvas_rect").jsonObject.rect()
                val frame=registerFrame(pixels,canvas,a.flag("allow_stretch"))
                val mirrorX=a.flag("mirror_x"); val mirrorY=a.flag("mirror_y")
                frame.copy(x=frame.x+if(mirrorX) (pixels.left+pixels.right)*frame.scaleX else 0.0,
                    y=frame.y+if(mirrorY) (pixels.top+pixels.bottom)*frame.scaleY else 0.0,mirrorX=mirrorX,mirrorY=mirrorY)
            }
            "landmarks" -> {
                val source=a.points("generated_anchors"); val targets=if(a.containsKey("target_anchors")) a.points("target_anchors") else ref.points("target_anchors")
                require(source.size>=2 && source.keys.all { it in targets }) { "Every generated anchor must have a target anchor" }
                source.values.forEach { require(it.x in 0.0..asset.public.pixelWidth.toDouble() && it.y in 0.0..asset.public.pixelHeight.toDouble()) { "Generated anchors are PNG pixel coordinates" } }
                val fit=registerLandmarks(source.values.toList(),source.keys.map { targets.getValue(it) },a.flag("mirror_x"),a.flag("mirror_y"))
                residual=fit.rmsError; conflict=fit.orientationConflict; fit.transform
            }
            "absolute" -> WorkspacePlacementTransform.parse(requireNotNull(a["transform"] as? JsonObject) { "absolute mode requires transform" }).also {
                require(a.flag("allow_stretch") || abs(it.scaleX-it.scaleY)/max(it.scaleX,it.scaleY)<.005) { "Nonuniform scaling requires allow_stretch=true" }
            }
            else -> throw IllegalArgumentException("mode must be frame, landmarks or absolute")
        }
        val bounds=transform.bounds(asset.public.pixelWidth,asset.public.pixelHeight)
        require(bounds.width>0 && bounds.height>0 && bounds.width.toDouble()*bounds.height<=16_777_216) { "Placement exceeds raster size budget" }
        val r=save("registration",buildJsonObject {
            put("asset_id",asset.public.id); put("reference_id",referenceId); put("mode",mode); put("transform",transform.json())
            put("canvas_bounds",bounds.json()); put("anchor_rms_canvas_units",residual); put("orientation_conflict",conflict)
            put("orientation",if(transform.mirrorX xor transform.mirrorY) "explicit_reflection" else "preserved")
            put("generated_anchors",a["generated_anchors"] ?: JsonObject(emptyMap()))
            put("target_anchors",a["target_anchors"] ?: ref.getValue("target_anchors"))
            put("source_revision",ref.getValue("revision_id")); put("current_revision",revision)
            put("advice",if(conflict) "Anchor handedness conflicts. Inspect original vs reference; correct anchor labels or explicitly request mirror. No automatic reflection applied." else "Inspect assembled position; residual is diagnostic, not a contour-equality gate.")
        })
        val preview = placedAsset(asset,r).preview().png
        checkCancelled()
        return WorkspaceWorkflowResult(r, listOf(preview))
    }

    fun reprocess(a: JsonObject): WorkspaceWorkflowResult {
        val previous=asset(a.text("asset_id")); val referenceId=previous.public.details.text("reference_id")
        val ref=record(referenceId,"reference"); val spatial=store.loadSpatial(projectId,referenceId) ?: error("Reference spatial metadata missing")
        val imported=assets.import(WorkspacePngImportRequest(requireNotNull(previous.originalPng) { "This asset kept no original PNG to reprocess" },referenceId,
            solidBackground=a["solid_background"]?.jsonPrimitive?.content ?: previous.public.details["solid_background"]?.jsonPrimitive?.contentOrNull,
            backgroundTolerance=a.number("background_tolerance",previous.public.details.number("background_tolerance",16.0)).toInt(),requireTransparency=true,referenceId=referenceId,
            processing=a["processing"] as? JsonObject ?: JsonObject(emptyMap())),spatial)
        val saved=assets.require(imported.id); store.persistAsset(projectId,saved)
        return WorkspaceWorkflowResult(buildJsonObject { put("asset_id",imported.id); put("details",imported.details) },listOf(saved.preview().png))
    }

    fun preview(a: JsonObject): WorkspaceWorkflowResult {
        val entries=requireNotNull(a["placements"] as? JsonArray) { "placements is required" }.map { it.jsonObject }
        require(entries.isNotEmpty())
        val excluded=a.strings("replace_layer_ids").toSet()
        require(excluded.all { id -> document.source.layers.any { it.id.raw==id } }) { "Unknown replace_layer_ids" }
        val canvas=BufferedImage(document.source.widthPx,document.source.heightPx,BufferedImage.TYPE_INT_ARGB_PRE)
        val g=canvas.createGraphics()
        val background=a["background_color"]?.jsonPrimitive?.content
        val remaining=document.source.layers.filter { it.id.raw !in excluded && it.id.raw !in document.deletedLayerIds && document.layerVisibility[it.id.raw] != false }
        // Each placement can be interleaved above/below a source layer, in caller painter order.
        val ordered=remaining.map { it.id.raw to (it as io.github.psd2live.document.art.SourceLayer?) }.toMutableList()
        val placed=linkedMapOf<String,WorkspacePngAsset>()
        entries.forEachIndexed { i,e ->
            val reg=record(e.text("registration_id"),"registration"); val image=placedAsset(asset(reg.text("asset_id")),reg)
            val key="preview-$i"; placed[key]=image
            val anchor=e["reference_layer_id"]?.jsonPrimitive?.content
            val mode=e["insertion"]?.jsonPrimitive?.content ?: "top"
            val index=when(mode) {
                "top" -> ordered.size; "bottom" -> 0
                "above","below" -> ordered.indexOfFirst { it.first==anchor }.also { require(it>=0) { "Preview insertion anchor not present" } } + if(mode=="above") 1 else 0
                else -> throw IllegalArgumentException("insertion must be top, bottom, above or below")
            }
            ordered.add(index,key to null)
        }
        try {
            if(background!=null) { require(Regex("#[0-9a-fA-F]{6}").matches(background));g.color=Color(background.drop(1).toInt(16));g.fillRect(0,0,canvas.width,canvas.height) }
            for((key,layer) in ordered) {
                if(layer!=null) {
                    if(!(document.layerVisibility[layer.id.raw] ?: layer.visible) || layer.opacity<=0) continue
                    g.composite=AlphaComposite.getInstance(AlphaComposite.SRC_OVER,layer.opacity)
                    PreviewRenderer.drawLayer(g,layer)
                } else {
                    val item=placed.getValue(key);g.composite=AlphaComposite.SrcOver
                    // The placed raster keeps its resolution; draw it over its canvas rectangle.
                    val r=item.public.placement.canvasRect
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    g.drawImage(PreviewRenderer.rasterImage(item.public.pixelWidth,item.public.pixelHeight,item.rgba),
                        java.awt.geom.AffineTransform(r.width/item.public.pixelWidth.toDouble(),0.0,0.0,r.height/item.public.pixelHeight.toDouble(),
                            r.left.toDouble(),r.top.toDouble()),null)
                }
            }
        } finally { g.dispose() }
        val viewport=(a["source_canvas_rect"] as? JsonObject)?.rect() ?: Bounds(0f,0f,canvas.width.toFloat(),canvas.height.toFloat())
        val longEdge=a.number("target_long_edge",1024.0).toInt();require(longEdge in 64..4096)
        val s=longEdge/max(viewport.width,viewport.height).toDouble()
        val output=BufferedImage(max(1,(viewport.width*s).roundToInt()),max(1,(viewport.height*s).roundToInt()),BufferedImage.TYPE_INT_ARGB_PRE)
        output.createGraphics().let { q -> try { q.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC);q.scale(s,s);q.translate(-viewport.left.toDouble(),-viewport.top.toDouble());q.drawImage(canvas,0,0,null) } finally { q.dispose() } }
        return WorkspaceWorkflowResult(buildJsonObject { put("revision_id",revision);put("pose_kind","source_raster");put("canvas_rect",viewport.json());put("placements",a.getValue("placements"));put("history_changed",false) },listOf(png(output)))
    }
}

internal fun png(image: BufferedImage): ByteArray = ByteArrayOutputStream().also { ImageIO.write(image,"png",it) }.toByteArray()

/**
 * Absolute placement of the unmodified processed pixels; never from a previous placed raster.
 *
 * The result keeps the asset's resolution: its placement is the registration's canvas rectangle and its
 * canvas units per pixel are the registration scale. A scale and translation (with explicit reflection)
 * moves no pixel through a filter - reflection reverses rows or columns. Only a rotated registration is
 * rasterized, into its canvas bounding box at the asset's own pixel density.
 */
internal fun placedAsset(asset: WorkspacePngAsset, registration: JsonObject): WorkspacePngAsset {
    require(registration.text("asset_id")==asset.public.id)
    val transform=WorkspacePlacementTransform.parse(registration.getValue("transform").jsonObject)
    val sourceWidth=asset.public.pixelWidth; val sourceHeight=asset.public.pixelHeight
    val b=transform.bounds(sourceWidth,sourceHeight)
    // The canvas-resolution view of the layer covers the whole-unit bounds enclosing the placement.
    require(listOf(b.left,b.top,b.right,b.bottom).all { it.isFinite() } && b.width>0 && b.height>0 &&
        (ceil(b.right.toDouble())-floor(b.left.toDouble()))*(ceil(b.bottom.toDouble())-floor(b.top.toDouble()))<=LayerSizeBudget.MAX_PIXELS) { "Invalid/oversized placement" }
    val turns=((transform.rotationDegrees%360.0)+360.0)%360.0
    val (width,height,rgba)=if (turns<1e-9 || 360.0-turns<1e-9) {
        Triple(sourceWidth,sourceHeight,reflected(asset.rgba,sourceWidth,sourceHeight,transform.mirrorX,transform.mirrorY))
    } else {
        val width=max(1,ceil(b.width/transform.scaleX).toInt()); val height=max(1,ceil(b.height/transform.scaleY).toInt())
        require(width.toLong()*height<=LayerSizeBudget.MAX_PIXELS) { "Invalid/oversized placement" }
        val image=BufferedImage(width,height,BufferedImage.TYPE_INT_ARGB_PRE)
        image.createGraphics().let { g -> try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.scale(width/b.width.toDouble(),height/b.height.toDouble()); g.translate(-b.left.toDouble(),-b.top.toDouble())
            g.transform(transform.affine())
            g.drawImage(PreviewRenderer.rasterImage(sourceWidth,sourceHeight,asset.rgba),0,0,null)
        } finally { g.dispose() } }
        val rgba=ByteArray(width*height*4)
        val pixels=image.getRGB(0,0,width,height,null,0,width)
        pixels.forEachIndexed { i,p -> rgba[i*4]=(p ushr 16).toByte();rgba[i*4+1]=(p ushr 8).toByte();rgba[i*4+2]=p.toByte();rgba[i*4+3]=(p ushr 24).toByte() }
        Triple(width,height,rgba)
    }
    return WorkspacePngAsset(asset.public.copy(pixelWidth=width,pixelHeight=height,placement=WorkspaceCanvasPlacement("canvas_top_left_y_down",
        b,width,height,b.width/width,b.height/height,asset.public.placement.sourceViewId)),rgba,asset.originalPng)
}

/** [rgba] with its columns reversed when [mirrorX] and its rows when [mirrorY]; the same array when neither. */
private fun reflected(rgba: ByteArray, width: Int, height: Int, mirrorX: Boolean, mirrorY: Boolean): ByteArray {
    if (!mirrorX && !mirrorY) return rgba
    val out=ByteArray(rgba.size)
    for (y in 0 until height) {
        val from=if (mirrorY) height-1-y else y
        if (!mirrorX) { System.arraycopy(rgba,from*width*4,out,y*width*4,width*4); continue }
        for (x in 0 until width) System.arraycopy(rgba,(from*width+width-1-x)*4,out,(y*width+x)*4,4)
    }
    return out
}
