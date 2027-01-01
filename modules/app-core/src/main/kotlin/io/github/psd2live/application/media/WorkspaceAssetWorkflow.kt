/** Auxiliary PNG asset workflow: prepare references, register/reprocess/preview generated assets, and place layers. */
package io.github.psd2live.application

import io.github.psd2live.core.PreviewRenderer
import io.github.psd2live.core.StableIds
import io.github.psd2live.core.import.LayerSizeBudget
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.WorkspaceSourceMetadata
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.project.WorkspaceAddLayerRequest
import io.github.psd2live.project.WorkspaceAssetPreview
import io.github.psd2live.project.WorkspaceCanvasPlacement
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceImportedPngAsset
import io.github.psd2live.project.WorkspaceLayerInsertion
import io.github.psd2live.project.WorkspacePngAsset
import io.github.psd2live.project.WorkspacePngImportRequest
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.WorkspaceViewSpatialMetadata
import io.github.psd2live.project.WorkspaceWorkflowResult
import io.github.psd2live.project.placementForGeneratedPng
import io.github.psd2live.project.preview
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Immutable auxiliary workflow operations backed directly by [WorkspaceStore] and [WorkspaceDocument.assets]
 * (`AssetPool`), as the sole image asset store.
 */
class WorkspaceAssetWorkflow(
    private val projectId: String,
    private val revision: String,
    private val document: WorkspaceDocument,
    private val store: WorkspaceStore,
    private val checkCancelled: () -> Unit = {},
) {
    fun record(id: String, kind: String): JsonObject =
        store.loadWorkflow(projectId, id).also { require(it.text("kind") == kind) { "Expected $kind record" } }

    fun asset(id: String): WorkspacePngAsset {
        store.loadAsset(projectId, id)?.let { return it }
        document.assets.asset(id)?.let { pooled ->
            val raster = pooled.raster
            val placementRect = pooled.defaultPlacement ?: LayerCanvasRect(0f, 0f, raster.width.toFloat(), raster.height.toFloat())
            val bounds = Bounds(placementRect.left, placementRect.top, placementRect.left + placementRect.width, placementRect.top + placementRect.height)
            val imported = WorkspaceImportedPngAsset(
                id = pooled.id.raw,
                sha256 = pooled.pixels.sha256,
                pixelWidth = raster.width,
                pixelHeight = raster.height,
                placement = WorkspaceCanvasPlacement(
                    "canvas_top_left_y_down",
                    bounds,
                    raster.width,
                    raster.height,
                    bounds.width / raster.width,
                    bounds.height / raster.height,
                    pooled.sourceUri,
                ),
            )
            return WorkspacePngAsset(imported, raster.rgba, pooled.pixels.encodedPngOrNull())
        }
        throw IllegalArgumentException("Asset not found: $id")
    }

    fun inspect(id: String): WorkspaceAssetPreview {
        val asset = asset(id)
        val referenceId = asset.public.details["reference_id"]?.jsonPrimitive?.content ?: return asset.preview()
        val details = JsonObject(
            asset.public.details + mapOf(
                "reference" to publicRecord(record(referenceId, "reference")),
                "registrations" to JsonArray(store.registrationsForAsset(projectId, id)),
                "orientation_diagnostic" to JsonPrimitive("Compare original and processed images first. Cleanup never reflects. Each registration records explicit reflection and anchor handedness. Source placement and parent/flip channels are checked against texture coordinates before committing; inspect the layer and parent with object_get for inherited motion."),
            ),
        )
        return asset.copy(public = asset.public.copy(details = details)).preview()
    }

    private fun save(kind: String, fields: JsonObject): JsonObject {
        val value = JsonObject(
            fields + mapOf(
                "id" to JsonPrimitive("$kind-${UUID.randomUUID()}"),
                "kind" to JsonPrimitive(kind),
                "version" to JsonPrimitive(2),
                "project_id" to JsonPrimitive(projectId),
            ),
        )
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
        val rect = (a["source_canvas_rect"] as? JsonObject)?.rect() ?: Bounds(
            layer.bounds.left.toFloat(),
            layer.bounds.top.toFloat(),
            (layer.bounds.left + layer.bounds.width).toFloat(),
            (layer.bounds.top + layer.bounds.height).toFloat(),
        )
        val targetAnchors = a.points("target_anchors")
        require(targetAnchors.size >= 2) { "Specify target_anchors in source canvas coordinates (root and tip, optionally side)" }
        val longEdge = a.number("target_long_edge", 1024.0).toInt()
        require(longEdge in 64..4096)
        val scale = longEdge / max(rect.width, rect.height).toDouble()
        val width = max(1, (rect.width * scale).roundToInt())
        val height = max(1, (rect.height * scale).roundToInt())
        fun render(context: Boolean): BufferedImage {
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE)
            val g = image.createGraphics()
            try {
                g.color = Color(matte.drop(1).toInt(16))
                g.fillRect(0, 0, width, height)
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                g.scale(width / rect.width.toDouble(), height / rect.height.toDouble())
                g.translate(-rect.left.toDouble(), -rect.top.toDouble())
                if (context) g.drawImage(PreviewRenderer.composite(document.source), 0, 0, null)
                else PreviewRenderer.drawLayer(g, layer)
            } finally {
                g.dispose()
            }
            return image
        }
        val clean = png(render(false))
        checkCancelled()
        val context = render(true)
        context.createGraphics().let { g ->
            try {
                g.color = Color.RED
                targetAnchors.forEach { (name, p) ->
                    val x = ((p.x - rect.left) * width / rect.width).roundToInt()
                    val y = ((p.y - rect.top) * height / rect.height).roundToInt()
                    g.drawOval(x - 5, y - 5, 10, 10)
                    g.drawString(name, x + 7, y)
                }
            } finally {
                g.dispose()
            }
        }
        val contextPng = png(context)
        checkCancelled()
        val r = save(
            "reference",
            buildJsonObject {
                put("revision_id", revision)
                put("source_layer_id", sourceId)
                put("piece_id", a.text("piece_id"))
                put("coordinate_space", "canvas_top_left_y_down")
                put("pose_kind", "source_raster")
                put("canvas_width", document.source.widthPx)
                put("canvas_height", document.source.heightPx)
                put("source_canvas_rect", rect.json())
                put("pixel_width", width)
                put("pixel_height", height)
                put(
                    "pixel_to_canvas",
                    WorkspacePlacementTransform(rect.left.toDouble(), rect.top.toDouble(), rect.width / width.toDouble(), rect.height / height.toDouble()).json(),
                )
                put("background_color", matte)
                put("target_anchors", a.getValue("target_anchors"))
                a["source_parent_id"]?.let { put("source_parent_id", it) }
                put("occlusion", a["occlusion"] ?: JsonPrimitive(""))
                putJsonArray("calibration_layer_ids") {
                    val ids = emptySet<String>().ifEmpty {
                        document.source.layers.filter { (it as? WorkspaceSourceMetadata)?.derived != true }.map { it.id.raw }.toSet()
                    }
                    ids.sorted().forEach { add(JsonPrimitive(it)) }
                }
                put(
                    "generation_brief",
                    "Paint only ${a.text("piece_id")} as its own complete root-to-tip volume. Preserve reference frame and direction where possible, extend under declared occluders, and retain padding. Use UNIFORM $matte background; no transparency claim, checkerboard, labels or cast shadows. Red labels are context only. If the generator recenters the content, use landmark registration, never assume its position was retained.",
                )
                put("_clean_png", Base64.getEncoder().encodeToString(clean))
                put("_context_png", Base64.getEncoder().encodeToString(contextPng))
            },
        )
        store.persistSpatial(
            projectId,
            r.text("id"),
            WorkspaceViewSpatialMetadata(
                pixelWidth = width,
                pixelHeight = height,
                canvasWidth = document.source.widthPx.toFloat(),
                canvasHeight = document.source.heightPx.toFloat(),
                requestedViewRect = rect,
                viewRect = rect,
                canvasUnitsPerPixelX = rect.width / width,
                canvasUnitsPerPixelY = rect.height / height,
            ),
        )
        return WorkspaceWorkflowResult(publicRecord(r), listOf(clean, contextPng))
    }

    fun register(a: JsonObject): WorkspaceWorkflowResult {
        checkCancelled()
        val asset = asset(a.text("asset_id"))
        val referenceId = asset.public.details["reference_id"]?.jsonPrimitive?.content
            ?: a["reference_id"]?.jsonPrimitive?.content
            ?: throw IllegalArgumentException("reference_id is required for an asset imported without one")
        val ref = record(referenceId, "reference")
        val mode = a.text("mode")
        var residual = 0.0
        var conflict = false
        val transform = when (mode) {
            "frame" -> {
                val pixels = (a["generated_pixel_rect"] as? JsonObject)?.rect()
                    ?: Bounds(0f, 0f, asset.public.pixelWidth.toFloat(), asset.public.pixelHeight.toFloat())
                require(pixels.left >= 0 && pixels.top >= 0 && pixels.right <= asset.public.pixelWidth && pixels.bottom <= asset.public.pixelHeight) {
                    "generated_pixel_rect outside PNG"
                }
                val canvas = (a["source_canvas_rect"] as? JsonObject)?.rect() ?: ref.getValue("source_canvas_rect").jsonObject.rect()
                val frame = registerFrame(pixels, canvas, a.flag("allow_stretch"))
                val mirrorX = a.flag("mirror_x")
                val mirrorY = a.flag("mirror_y")
                frame.copy(
                    x = frame.x + if (mirrorX) (pixels.left + pixels.right) * frame.scaleX else 0.0,
                    y = frame.y + if (mirrorY) (pixels.top + pixels.bottom) * frame.scaleY else 0.0,
                    mirrorX = mirrorX,
                    mirrorY = mirrorY,
                )
            }
            "landmarks" -> {
                val source = a.points("generated_anchors")
                val targets = if (a.containsKey("target_anchors")) a.points("target_anchors") else ref.points("target_anchors")
                require(source.size >= 2 && source.keys.all { it in targets }) { "Every generated anchor must have a target anchor" }
                source.values.forEach {
                    require(it.x in 0.0..asset.public.pixelWidth.toDouble() && it.y in 0.0..asset.public.pixelHeight.toDouble()) {
                        "Generated anchors are PNG pixel coordinates"
                    }
                }
                val fit = registerLandmarks(source.values.toList(), source.keys.map { targets.getValue(it) }, a.flag("mirror_x"), a.flag("mirror_y"))
                residual = fit.rmsError
                conflict = fit.orientationConflict
                fit.transform
            }
            "absolute" -> WorkspacePlacementTransform.parse(requireNotNull(a["transform"] as? JsonObject) { "absolute mode requires transform" }).also {
                require(a.flag("allow_stretch") || abs(it.scaleX - it.scaleY) / max(it.scaleX, it.scaleY) < .005) {
                    "Nonuniform scaling requires allow_stretch=true"
                }
            }
            else -> throw IllegalArgumentException("mode must be frame, landmarks or absolute")
        }
        val bounds = transform.bounds(asset.public.pixelWidth, asset.public.pixelHeight)
        require(bounds.width > 0 && bounds.height > 0 && bounds.width.toDouble() * bounds.height <= 16_777_216) {
            "Placement exceeds raster size budget"
        }
        val r = save(
            "registration",
            buildJsonObject {
                put("asset_id", asset.public.id)
                put("reference_id", referenceId)
                put("mode", mode)
                put("transform", transform.json())
                put("canvas_bounds", bounds.json())
                put("anchor_rms_canvas_units", residual)
                put("orientation_conflict", conflict)
                put("orientation", if (transform.mirrorX xor transform.mirrorY) "explicit_reflection" else "preserved")
                put("generated_anchors", a["generated_anchors"] ?: JsonObject(emptyMap()))
                put("target_anchors", a["target_anchors"] ?: ref.getValue("target_anchors"))
                put("source_revision", ref.getValue("revision_id"))
                put("current_revision", revision)
                put(
                    "advice",
                    if (conflict) "Anchor handedness conflicts. Inspect original vs reference; correct anchor labels or explicitly request mirror. No automatic reflection applied."
                    else "Inspect assembled position; residual is diagnostic, not a contour-equality gate.",
                )
            },
        )
        val preview = placedAsset(asset, r).preview().png
        checkCancelled()
        return WorkspaceWorkflowResult(r, listOf(preview))
    }

    fun reprocess(a: JsonObject): WorkspaceWorkflowResult {
        val previous = asset(a.text("asset_id"))
        val referenceId = previous.public.details.text("reference_id")
        record(referenceId, "reference")
        val spatial = store.loadSpatial(projectId, referenceId) ?: error("Reference spatial metadata missing")
        val saved = decodeAndProcessPngAsset(
            WorkspacePngImportRequest(
                png = requireNotNull(previous.originalPng) { "This asset kept no original PNG to reprocess" },
                spatialReferenceId = referenceId,
                solidBackground = a["solid_background"]?.jsonPrimitive?.content
                    ?: previous.public.details["solid_background"]?.jsonPrimitive?.contentOrNull,
                backgroundTolerance = a.number("background_tolerance", previous.public.details.number("background_tolerance", 16.0)).toInt(),
                requireTransparency = true,
                referenceId = referenceId,
                processing = a["processing"] as? JsonObject ?: JsonObject(emptyMap()),
            ),
            spatial = spatial,
            checkCancelled = checkCancelled,
        )
        store.persistAsset(projectId, saved)
        return WorkspaceWorkflowResult(
            buildJsonObject {
                put("asset_id", saved.public.id)
                put("details", saved.public.details)
            },
            listOf(saved.preview().png),
        )
    }

    fun preview(a: JsonObject): WorkspaceWorkflowResult {
        val entries = requireNotNull(a["placements"] as? JsonArray) { "placements is required" }.map { it.jsonObject }
        require(entries.isNotEmpty())
        val excluded = a.strings("replace_layer_ids").toSet()
        require(excluded.all { id -> document.source.layers.any { it.id.raw == id } }) { "Unknown replace_layer_ids" }
        val canvas = BufferedImage(document.source.widthPx, document.source.heightPx, BufferedImage.TYPE_INT_ARGB_PRE)
        val g = canvas.createGraphics()
        val background = a["background_color"]?.jsonPrimitive?.content
        val remaining = document.source.layers.filter { it.id.raw !in excluded && document.layerVisibility[it.id.raw] != false }
        val ordered = remaining.map { it.id.raw to (it as SourceLayer?) }.toMutableList()
        val placed = linkedMapOf<String, WorkspacePngAsset>()
        entries.forEachIndexed { i, e ->
            val reg = record(e.text("registration_id"), "registration")
            val image = placedAsset(asset(reg.text("asset_id")), reg)
            val key = "preview-$i"
            placed[key] = image
            val anchor = e["reference_layer_id"]?.jsonPrimitive?.content
            val mode = e["insertion"]?.jsonPrimitive?.content ?: "top"
            val index = when (mode) {
                "top" -> ordered.size
                "bottom" -> 0
                "above", "below" -> ordered.indexOfFirst { it.first == anchor }.also {
                    require(it >= 0) { "Preview insertion anchor not present" }
                } + if (mode == "above") 1 else 0
                else -> throw IllegalArgumentException("insertion must be top, bottom, above or below")
            }
            ordered.add(index, key to null)
        }
        try {
            if (background != null) {
                require(Regex("#[0-9a-fA-F]{6}").matches(background))
                g.color = Color(background.drop(1).toInt(16))
                g.fillRect(0, 0, canvas.width, canvas.height)
            }
            for ((key, layer) in ordered) {
                if (layer != null) {
                    if (!(document.layerVisibility[layer.id.raw] ?: layer.visible) || layer.opacity <= 0) continue
                    g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, layer.opacity)
                    PreviewRenderer.drawLayer(g, layer)
                } else {
                    val item = placed.getValue(key)
                    g.composite = AlphaComposite.SrcOver
                    val r = item.public.placement.canvasRect
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    g.drawImage(
                        PreviewRenderer.rasterImage(item.public.pixelWidth, item.public.pixelHeight, item.rgba),
                        java.awt.geom.AffineTransform(
                            r.width / item.public.pixelWidth.toDouble(),
                            0.0,
                            0.0,
                            r.height / item.public.pixelHeight.toDouble(),
                            r.left.toDouble(),
                            r.top.toDouble(),
                        ),
                        null,
                    )
                }
            }
        } finally {
            g.dispose()
        }
        val viewport = (a["source_canvas_rect"] as? JsonObject)?.rect()
            ?: Bounds(0f, 0f, canvas.width.toFloat(), canvas.height.toFloat())
        val longEdge = a.number("target_long_edge", 1024.0).toInt()
        require(longEdge in 64..4096)
        val s = longEdge / max(viewport.width, viewport.height).toDouble()
        val output = BufferedImage(
            max(1, (viewport.width * s).roundToInt()),
            max(1, (viewport.height * s).roundToInt()),
            BufferedImage.TYPE_INT_ARGB_PRE,
        )
        output.createGraphics().let { q ->
            try {
                q.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                q.scale(s, s)
                q.translate(-viewport.left.toDouble(), -viewport.top.toDouble())
                q.drawImage(canvas, 0, 0, null)
            } finally {
                q.dispose()
            }
        }
        return WorkspaceWorkflowResult(
            buildJsonObject {
                put("revision_id", revision)
                put("pose_kind", "source_raster")
                put("canvas_rect", viewport.json())
                put("placements", a.getValue("placements"))
                put("history_changed", false)
            },
            listOf(png(output)),
        )
    }
}

private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

fun decodeAndProcessPngAsset(
    request: WorkspacePngImportRequest,
    spatial: WorkspaceViewSpatialMetadata,
    checkCancelled: () -> Unit = {},
): WorkspacePngAsset {
    require(request.png.size >= PNG_SIGNATURE.size && request.png.copyOfRange(0, PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)) {
        "asset import accepts PNG data only"
    }
    checkCancelled()
    val decoded = javax.imageio.stream.MemoryCacheImageInputStream(request.png.inputStream()).use { input ->
        val readers = ImageIO.getImageReaders(input)
        require(readers.hasNext()) { "The supplied bytes are not a decodable PNG" }
        val reader = readers.next()
        try {
            reader.input = input
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            require(width > 0 && height > 0 && width.toLong() * height <= 16_777_216) { "PNG exceeds 16 megapixels" }
            checkCancelled()
            reader.read(0)
        } finally {
            reader.dispose()
        }
    }
    checkCancelled()
    val matte = if (request.referenceId != null && request.solidBackground != null) {
        processGeneratedMatte(decoded, request.solidBackground, request.backgroundTolerance, request.processing, checkCancelled)
    } else null
    val image = matte?.image ?: request.solidBackground?.let { cleanGeneratedMatte(decoded, it, request.backgroundTolerance, checkCancelled) } ?: decoded
    if (request.requireTransparency) {
        val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        require(pixels.any { it ushr 24 == 0 } && pixels.any { it ushr 24 > 0 }) {
            "Asset needs transparent background and visible pixels. Supply native alpha or an explicit solid_background for matte removal; a checkerboard is not transparency."
        }
    }
    require(image.width > 0 && image.height > 0) { "PNG dimensions must be positive" }
    val placement = if (request.referenceId != null) {
        WorkspaceCanvasPlacement(
            spatial.coordinateSpace,
            spatial.viewRect,
            image.width,
            image.height,
            spatial.viewRect.width / image.width,
            spatial.viewRect.height / image.height,
            request.spatialReferenceId,
        )
    } else {
        spatial.placementForGeneratedPng(
            sourceViewId = request.spatialReferenceId,
            imagePixelWidth = image.width,
            imagePixelHeight = image.height,
            sourcePixelRect = request.sourcePixelRect,
        )
    }
    val rgba = bufferedImageToRgba(image, checkCancelled)
    val digest = sha256Hex(if (request.solidBackground == null) request.png else png(image))
    val placementKey = listOf(
        placement.canvasRect.left,
        placement.canvasRect.top,
        placement.canvasRect.right,
        placement.canvasRect.bottom,
    ).joinToString(":")
    val details = if (request.referenceId == null) JsonObject(emptyMap()) else buildJsonObject {
        put("version", JsonPrimitive(2))
        put("reference_id", JsonPrimitive(request.referenceId))
        put("solid_background", JsonPrimitive(request.solidBackground))
        put("background_tolerance", JsonPrimitive(request.backgroundTolerance))
        put("registration_required", JsonPrimitive(true))
        put("processing", request.processing)
        put("diagnostics", matte?.diagnostics ?: buildJsonObject { put("mode", JsonPrimitive("native_alpha")) })
        put("raw_sha256", JsonPrimitive(sha256Hex(request.png)))
        var left = image.width
        var top = image.height
        var right = 0
        var bottom = 0
        for (i in 0 until image.width * image.height) {
            if (i % 4096 == 0) checkCancelled()
            if ((rgba[i * 4 + 3].toInt() and 255) > 0) {
                left = minOf(left, i % image.width)
                top = minOf(top, i / image.width)
                right = maxOf(right, i % image.width + 1)
                bottom = maxOf(bottom, i / image.width + 1)
            }
        }
        if (right > left && bottom > top) put("content_pixel_rect", Bounds(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()).json())
    }
    val id = "asset-${sha256Hex("$digest|$placementKey|${placement.sourceViewId}|$details".encodeToByteArray()).take(24)}"
    val imported = WorkspaceImportedPngAsset(id, digest, image.width, image.height, placement, details)
    checkCancelled()
    return WorkspacePngAsset(imported, rgba, request.png.copyOf())
}

fun WorkspaceDocument.addLayer(
    asset: WorkspacePngAsset,
    request: WorkspaceAddLayerRequest,
    checkCancelled: () -> Unit = {},
): Pair<WorkspaceDocument, String> {
    val rawId = request.layerId?.trim().orEmpty().ifEmpty {
        StableIds.fresh(StableIds.stem("agent:", request.copy(layerId = null, expectedState = "", taskId = null))) { id ->
            source.layers.any { it.id.raw == id }
        }
    }
    require(rawId.none(Char::isISOControl)) { "Layer ID contains control characters" }
    require(source.layers.none { it.id.raw == rawId }) { "Layer ID already exists: $rawId" }
    val name = request.name.trim()
    require(name.isNotEmpty()) { "Layer name must not be blank" }
    require(request.opacity.isFinite() && request.opacity in 0f..1f) { "Layer opacity must be within 0..1" }
    val tag = enumValueOfField<SemanticTag>(request.semanticTag, "semantic_tag")
    val side = enumValueOfField<Side>(request.side, "side")
    val normalized = normalizeAssetRaster(asset, request.trimTransparent, checkCancelled)
    val added = WorkspaceSourceLayer(
        id = LayerId(rawId),
        name = name,
        groupPath = request.groupPath.trim('/'),
        kind = SourceLayerKind.Raster,
        visible = request.visible,
        order = 0,
        bounds = normalized.bounds,
        opacity = request.opacity,
        clipped = false,
        blend = LayerBlend.Normal,
        channelMask = ChannelMask.ALL,
        raster = normalized.raster,
        sourceAssetId = asset.public.id,
        sourceSpatialReferenceId = asset.public.placement.sourceViewId,
        derived = true,
        rect = normalized.rect,
    )
    val painterOrder = source.layers.toMutableList()
    val insertionIndex = when (val insertion = request.insertion) {
        WorkspaceLayerInsertion.Top -> painterOrder.size
        WorkspaceLayerInsertion.Bottom -> 0
        is WorkspaceLayerInsertion.Above -> painterOrder.anchorIndex(insertion.layerId) + 1
        is WorkspaceLayerInsertion.Below -> painterOrder.anchorIndex(insertion.layerId)
    }
    painterOrder.add(insertionIndex, added)
    val ordered = painterOrder.mapIndexed { index, layer ->
        WorkspaceSourceLayer.copyOf(layer, order = painterOrder.lastIndex - index)
    }
    val nextSource = WorkspaceSourceArt(source.widthPx, source.heightPx, ordered, source.groups.toList())
    val override = LayerClassificationOverride(type = LayerType.PRESET, tag = tag, side = side)
    val nextParents = if (request.parentDeformerId == null) parentOverrides else parentOverrides + (rawId to request.parentDeformerId)
    val (pool, backed) = AssetPoolBuilder.rebind(
        source = nextSource,
        pool = assets,
        layerAssetIds = layerAssetIds(),
        origin = AssetOrigin.USER_IMPORT,
        folderName = WorkspaceMaterialEdits.LAYERS_FOLDER,
        sourceUri = asset.public.id,
        referenceLayerIds = layout.referenceLayerIds,
    )
    val finalDoc = copy(
        source = backed,
        assets = pool,
        layerVisibility = layerVisibility + (rawId to request.visible),
        layerOverrides = layerOverrides + (rawId to override),
        parentOverrides = nextParents,
    )
    return finalDoc to rawId
}

fun WorkspaceDocument.replacePlacedLayer(
    layerId: String,
    asset: WorkspacePngAsset,
    checkCancelled: () -> Unit = {},
): WorkspaceDocument {
    val normalized = normalizeAssetRaster(asset, true, checkCancelled)
    val backed = source as? AssetBackedSourceArt
    val existingAssetId = backed?.assetIdOf(layerId)
    if (backed != null && existingAssetId != null && assets.asset(existingAssetId) != null) {
        val nextAssets = assets.updatePixels(
            existingAssetId,
            DirectRasterPixelData(normalized.raster),
            origin = AssetOrigin.USER_IMPORT,
        )
        val nextSource = backed.withAssets(nextAssets).updateRecord(layerId) { rec ->
            rec.copy(bounds = normalized.bounds, rect = normalized.rect)
        }
        return copy(source = nextSource, assets = nextAssets)
    }
    val next = source.layers.map { layer ->
        if (layer.id.raw != layerId) layer
        else (WorkspaceSourceLayer.copyOf(layer, layer.order) as WorkspaceSourceLayer).copy(
            bounds = normalized.bounds,
            raster = normalized.raster,
            rect = normalized.rect,
        )
    }
    val (pool, rebound) = AssetPoolBuilder.rebind(
        source = WorkspaceSourceArt(source.widthPx, source.heightPx, next, source.groups),
        pool = assets,
        layerAssetIds = layerAssetIds(),
        origin = AssetOrigin.USER_IMPORT,
        referenceLayerIds = layout.referenceLayerIds,
    )
    return copy(source = rebound, assets = pool)
}

fun decodePngBase64(raw: String): ByteArray {
    val payload = raw.substringAfter("base64,", raw).filterNot(Char::isWhitespace)
    return runCatching { Base64.getDecoder().decode(payload) }
        .getOrElse { throw IllegalArgumentException("png_base64 is not valid Base64") }
}

fun png(image: BufferedImage): ByteArray = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()

fun placedAsset(asset: WorkspacePngAsset, registration: JsonObject): WorkspacePngAsset {
    require(registration.text("asset_id") == asset.public.id)
    val transform = WorkspacePlacementTransform.parse(registration.getValue("transform").jsonObject)
    val sourceWidth = asset.public.pixelWidth
    val sourceHeight = asset.public.pixelHeight
    val b = transform.bounds(sourceWidth, sourceHeight)
    require(
        listOf(b.left, b.top, b.right, b.bottom).all { it.isFinite() } && b.width > 0 && b.height > 0 &&
            (ceil(b.right.toDouble()) - floor(b.left.toDouble())) * (ceil(b.bottom.toDouble()) - floor(b.top.toDouble())) <= LayerSizeBudget.MAX_PIXELS,
    ) { "Invalid/oversized placement" }
    val turns = ((transform.rotationDegrees % 360.0) + 360.0) % 360.0
    val (width, height, rgba) = if (turns < 1e-9 || 360.0 - turns < 1e-9) {
        Triple(sourceWidth, sourceHeight, reflected(asset.rgba, sourceWidth, sourceHeight, transform.mirrorX, transform.mirrorY))
    } else {
        val width = max(1, ceil(b.width / transform.scaleX).toInt())
        val height = max(1, ceil(b.height / transform.scaleY).toInt())
        require(width.toLong() * height <= LayerSizeBudget.MAX_PIXELS) { "Invalid/oversized placement" }
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE)
        image.createGraphics().let { g ->
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                g.scale(width / b.width.toDouble(), height / b.height.toDouble())
                g.translate(-b.left.toDouble(), -b.top.toDouble())
                g.transform(transform.affine())
                g.drawImage(PreviewRenderer.rasterImage(sourceWidth, sourceHeight, asset.rgba), 0, 0, null)
            } finally {
                g.dispose()
            }
        }
        val rgba = ByteArray(width * height * 4)
        val pixels = image.getRGB(0, 0, width, height, null, 0, width)
        pixels.forEachIndexed { i, p ->
            rgba[i * 4] = (p ushr 16).toByte()
            rgba[i * 4 + 1] = (p ushr 8).toByte()
            rgba[i * 4 + 2] = p.toByte()
            rgba[i * 4 + 3] = (p ushr 24).toByte()
        }
        Triple(width, height, rgba)
    }
    return WorkspacePngAsset(
        asset.public.copy(
            pixelWidth = width,
            pixelHeight = height,
            placement = WorkspaceCanvasPlacement(
                "canvas_top_left_y_down",
                b,
                width,
                height,
                b.width / width,
                b.height / height,
                asset.public.placement.sourceViewId,
            ),
        ),
        rgba,
        asset.originalPng,
    )
}

private data class NormalizedRaster(val bounds: LayerBounds, val raster: LayerRaster, val rect: LayerCanvasRect?)

private fun normalizeAssetRaster(asset: WorkspacePngAsset, trimTransparent: Boolean, checkCancelled: () -> Unit): NormalizedRaster {
    checkCancelled()
    val rect = asset.public.placement.canvasRect
    require(listOf(rect.left, rect.top, rect.right, rect.bottom).all { it.isFinite() }) {
        "Asset placement is outside the canvas coordinate range"
    }
    val width = asset.public.pixelWidth
    val height = asset.public.pixelHeight
    require(width > 0 && height > 0 && asset.rgba.size == width * height * 4) { "Invalid RGBA buffer length" }
    val crop = (if (trimTransparent) alphaBounds(width, height, asset.rgba, checkCancelled) else intArrayOf(0, 0, width, height))
        ?: throw IllegalArgumentException("Generated PNG is fully transparent")
    val (cropLeft, cropTop, cropRight, cropBottom) = crop.toList()
    val unitsX = rect.width / width
    val unitsY = rect.height / height
    val canvas = LayerCanvasRect(
        rect.left + cropLeft * unitsX,
        rect.top + cropTop * unitsY,
        (cropRight - cropLeft) * unitsX,
        (cropBottom - cropTop) * unitsY,
    )
    LayerSizeBudget.require(cropRight - cropLeft, cropBottom - cropTop, canvas)
    val (bounds, stored) = LayerSizeBudget.enclosing(canvas)
    val rgba = if (cropLeft == 0 && cropTop == 0 && cropRight == width && cropBottom == height) asset.rgba.copyOf() else {
        val rowBytes = (cropRight - cropLeft) * 4
        ByteArray(rowBytes * (cropBottom - cropTop)).also { out ->
            for (y in cropTop until cropBottom) {
                if ((y - cropTop) % 256 == 0) checkCancelled()
                System.arraycopy(asset.rgba, (y * width + cropLeft) * 4, out, (y - cropTop) * rowBytes, rowBytes)
            }
        }
    }
    return NormalizedRaster(bounds, LayerRaster(cropRight - cropLeft, cropBottom - cropTop, rgba), stored)
}

private fun MutableList<SourceLayer>.anchorIndex(layerId: String): Int {
    indexOfFirst { it.id.raw == layerId }.takeIf { it >= 0 }?.let { return it }
    val baseId = layerId.removeSuffix(":l").removeSuffix(":r")
    return indexOfFirst { it.id.raw == baseId }.takeIf { it >= 0 }
        ?: throw IllegalArgumentException("Insertion anchor layer not found: $layerId")
}

private fun alphaBounds(width: Int, height: Int, rgba: ByteArray, checkCancelled: () -> Unit): IntArray? {
    var minX = width
    var minY = height
    var maxX = -1
    var maxY = -1
    for (y in 0 until height) {
        checkCancelled()
        for (x in 0 until width) {
            if (rgba[(y * width + x) * 4 + 3].toInt() == 0) continue
            minX = minOf(minX, x)
            minY = minOf(minY, y)
            maxX = maxOf(maxX, x)
            maxY = maxOf(maxY, y)
        }
    }
    return if (maxX < minX || maxY < minY) null else intArrayOf(minX, minY, maxX + 1, maxY + 1)
}

private fun bufferedImageToRgba(image: BufferedImage, checkCancelled: () -> Unit = {}): ByteArray {
    val rgba = ByteArray(image.width * image.height * 4)
    var offset = 0
    for (y in 0 until image.height) {
        for (x in 0 until image.width) {
            if (x == 0) checkCancelled()
            val argb = image.getRGB(x, y)
            rgba[offset++] = (argb ushr 16).toByte()
            rgba[offset++] = (argb ushr 8).toByte()
            rgba[offset++] = argb.toByte()
            rgba[offset++] = (argb ushr 24).toByte()
        }
    }
    return rgba
}

private fun reflected(rgba: ByteArray, width: Int, height: Int, mirrorX: Boolean, mirrorY: Boolean): ByteArray {
    if (!mirrorX && !mirrorY) return rgba
    val out = ByteArray(rgba.size)
    for (y in 0 until height) {
        val from = if (mirrorY) height - 1 - y else y
        if (!mirrorX) {
            System.arraycopy(rgba, from * width * 4, out, y * width * 4, width * 4)
            continue
        }
        for (x in 0 until width) {
            System.arraycopy(rgba, (from * width + width - 1 - x) * 4, out, (y * width + x) * 4, 4)
        }
    }
    return out
}

private inline fun <reified T : Enum<T>> enumValueOfField(raw: String, field: String): T =
    runCatching { enumValueOf<T>(raw.trim().uppercase()) }
        .getOrElse { throw IllegalArgumentException("Unknown $field: $raw") }

private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes)
    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
