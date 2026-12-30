package io.github.psd2live.application

import io.github.psd2live.core.LayerImageReplace
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.paint.AssetPaintDab
import io.github.psd2live.core.paint.AssetPaintEngine
import io.github.psd2live.core.paint.PaintReferenceRect
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.BufferedImage
import java.util.Base64
import io.github.psd2live.application.atlas.WorkspaceImageFit
import io.github.psd2live.application.atlas.WorkspaceTextureEdits

/**
 * Single-channel Immediate-Mode pixel edits of a material item in [WorkspaceDocument.assets],
 * routed directly through [AssetPaintEngine] with zero staging buffer wall.
 */
internal object WorkspaceMaterialPixels {
    const val PAINT = "material_paint"
    const val ADJUST = "material_adjust"
    const val SET_PIXELS = "material_set_pixels"
    const val REPLACE_IMAGE = "material_replace_image"
    val supported = setOf(PAINT, ADJUST, SET_PIXELS, REPLACE_IMAGE)
    val flips = listOf("horizontal", "vertical")

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel,
              work: WorkspaceRasterWork = WorkspaceRasterWork.Direct): WorkspaceDocument {
        val request = operation.request
        val id = request.getValue("id").jsonPrimitive.content
        val item = document.assets.asset(id) ?: throw IllegalArgumentException("Material not found: $id")
        require(!item.isReadOnly) { "Read-only generated asset cannot be edited directly: $id" }
        if (operation.operation == REPLACE_IMAGE) {
            val path = request["path"]?.jsonPrimitive?.contentOrNull
            val pngBase64 = request["png_base64"]?.jsonPrimitive?.contentOrNull
            require(listOfNotNull(path, pngBase64).size == 1) { "Give exactly one of path or png_base64" }
            val rawRaster = if (path != null) {
                WorkspaceTextureEdits.decodeFile(java.nio.file.Path.of(path), work::checkpoint)
            } else {
                WorkspaceTextureEdits.decodePng(decodePngBase64(requireNotNull(pngBase64)), work::checkpoint)
            }
            require(rawRaster.width > 0 && rawRaster.height > 0) { "Replacement raster is empty" }
            require(rawRaster.rgba.size.toLong() == rawRaster.width.toLong() * rawRaster.height * 4) { "Replacement raster does not match its size" }
            require(rawRaster.width.toLong() * rawRaster.height <= LayerImageReplace.MAX_PIXELS) { "Image exceeds 16 megapixels" }
            val fit = request["fit"]?.jsonPrimitive?.content?.let { WorkspaceImageFit.valueOf(it.uppercase()) } ?: WorkspaceImageFit.STRETCH
            val rebuildMesh = request["rebuild_mesh"]?.jsonPrimitive?.boolean ?: false
            val laid = if (fit == WorkspaceImageFit.CONTAIN) {
                val aspect = item.defaultPlacement?.takeIf { it.width > 0f && it.height > 0f }?.let { it.width / it.height }
                    ?: (item.width.toFloat() / item.height)
                LayerImageReplace.contained(rawRaster, aspect)
            } else rawRaster
            val currentRaster = item.raster
            if (laid.width == currentRaster.width && laid.height == currentRaster.height &&
                laid.rgba.contentEquals(currentRaster.rgba) && item.kind == AssetKind.BITMAP && !rebuildMesh) return document
            return replace(document, model, item, laid, rebuildMesh, work::checkpoint)
        }
        val currentRaster = item.raster
        var padLeftPx = 0
        var padTopPx = 0
        val raster = when (operation.operation) {
            SET_PIXELS -> decodeInlineRaster(request, work::checkpoint).also {
                require(it.width > 0 && it.height > 0) { "Replacement raster is empty" }
                require(it.width.toLong() * it.height <= LayerImageReplace.MAX_PIXELS) { "Image exceeds 16 megapixels" }
                require(it.rgba.size.toLong() == it.width.toLong() * it.height * 4) { "Replacement raster does not match its size" }
                padLeftPx = (request["pad_left"]?.jsonPrimitive?.int ?: 0).coerceAtLeast(0)
                padTopPx = (request["pad_top"]?.jsonPrimitive?.int ?: 0).coerceAtLeast(0)
            }
            PAINT -> paint(currentRaster, request, work)
            ADJUST -> adjust(currentRaster, Adjustment.of(request), work::checkpoint)
            else -> throw IllegalArgumentException("Not a material pixel edit: ${operation.operation}")
        }
        if (raster.width == currentRaster.width && raster.height == currentRaster.height &&
            raster.rgba.contentEquals(currentRaster.rgba) && item.kind == AssetKind.BITMAP) return document
        val shiftOnResize = operation.operation == SET_PIXELS &&
            (raster.width != currentRaster.width || raster.height != currentRaster.height || padLeftPx != 0 || padTopPx != 0)
        return replace(
            document = document,
            model = model,
            item = item,
            raster = raster,
            shiftReferencesOnResize = shiftOnResize,
            padLeftPx = padLeftPx.toFloat(),
            padTopPx = padTopPx.toFloat(),
            checkCancelled = work::checkpoint,
        )
    }

    private fun decodeInlineRaster(request: JsonObject, checkpoint: () -> Unit): LayerRaster {
        val pngBase64 = request["png_base64"]?.jsonPrimitive?.contentOrNull
        if (pngBase64 != null) {
            return WorkspaceTextureEdits.decodePng(decodePngBase64(pngBase64), checkpoint)
        }
        val rgbaBase64 = request["rgba_base64"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("material_set_pixels requires png_base64 or rgba_base64 with width and height")
        val width = request.getValue("width").jsonPrimitive.int
        val height = request.getValue("height").jsonPrimitive.int
        return LayerRaster(width, height, Base64.getDecoder().decode(rgbaBase64))
    }

    /** Direct Immediate-Mode circular brush/eraser dab commit through [AssetPaintEngine.paintAsset]. */
    fun paintDabs(
        document: WorkspaceDocument,
        assetId: AssetId,
        dabs: List<AssetPaintDab>,
        targetLayerId: String? = null,
        targetMeshId: String? = null,
    ): WorkspaceDocument {
        val backed = document.source as? AssetBackedSourceArt
            ?: throw IllegalStateException("Asset painting requires AssetBackedSourceArt")
        val paintRefs = document.layout.references.mapNotNull { ref ->
            if (ref.materialId == assetId.raw) PaintReferenceRect(ref.id, assetId, ref.rect, ref.rotation) else null
        }
        val result = AssetPaintEngine.paintAsset(
            assets = document.assets,
            source = backed,
            scene = document.scene,
            assetId = assetId,
            dabs = dabs,
            targetLayerId = targetLayerId,
            targetMeshId = targetMeshId,
            references = paintRefs,
        )
        val nextLayout = if (result.updatedReferenceRects.isEmpty()) document.layout else {
            document.layout.copy(
                references = document.layout.references.map { ref ->
                    result.updatedReferenceRects[ref.id]?.let { ref.copy(rect = it) } ?: ref
                },
            )
        }
        return document.copy(assets = result.assets, source = result.source, scene = result.scene, layout = nextLayout)
    }

    /** Updates [item] directly in [WorkspaceDocument.assets] through [AssetPaintEngine.replaceAssetPixels]. */
    fun replace(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        item: ImageAsset,
        raster: LayerRaster,
        rebuildMesh: Boolean = false,
        checkCancelled: () -> Unit = {},
        shiftReferencesOnResize: Boolean = false,
        padLeftPx: Float = 0f,
        padTopPx: Float = 0f,
    ): WorkspaceDocument {
        val oldWidth = item.width
        val oldHeight = item.height
        val refs = WorkspaceMaterialEdits.references(document, setOf(item.id.raw))[item.id.raw].orEmpty()
        var next = WorkspaceMaterialEdits.pinGenerationForLayers(document, refs)
        val backed = next.source as? AssetBackedSourceArt
        if (backed != null) {
            val paintRefs = next.layout.references.mapNotNull { ref ->
                if (ref.materialId == item.id.raw) PaintReferenceRect(ref.id, item.id, ref.rect, ref.rotation) else null
            }
            val paintResult = AssetPaintEngine.replaceAssetPixels(
                assets = next.assets,
                source = backed,
                scene = next.scene,
                assetId = item.id,
                replacement = raster,
                fullReplace = true,
                padLeft = if (shiftReferencesOnResize) kotlin.math.round(padLeftPx).toInt().coerceAtLeast(0) else 0,
                padTop = if (shiftReferencesOnResize) kotlin.math.round(padTopPx).toInt().coerceAtLeast(0) else 0,
                references = paintRefs,
                preserveCanvasRect = !shiftReferencesOnResize,
            )
            val nextLayout = if (paintResult.updatedReferenceRects.isEmpty()) next.layout else {
                next.layout.copy(
                    references = next.layout.references.map { ref ->
                        paintResult.updatedReferenceRects[ref.id]?.let { ref.copy(rect = it) } ?: ref
                    },
                )
            }
            next = next.copy(
                assets = paintResult.assets,
                source = paintResult.source,
                scene = paintResult.scene,
                layout = nextLayout,
            )
        } else {
            next = next.withAssetPixels(item.id, DirectRasterPixelData(raster), origin = AssetOrigin.PAINTED, clearVector = true)
            if (shiftReferencesOnResize) {
                next = WorkspaceRasterEdits.shiftAssetReferencesOnResize(
                    document = next,
                    assetId = item.id,
                    oldWidth = oldWidth,
                    oldHeight = oldHeight,
                    newWidth = raster.width,
                    newHeight = raster.height,
                    padLeftPx = padLeftPx,
                    padTopPx = padTopPx,
                )
            }
        }
        if (rebuildMesh) {
            for (layer in refs) {
                checkCancelled()
                next = WorkspaceTextureEdits.rebuildLayerMeshAfterAssetUpdate(next, model, layer)
            }
        }
        for (layer in refs) {
            next = WorkspaceGenerationEdits.replacedGenerated(next, layer)
        }
        return next
    }

    /** Most gestures one `material_paint` carries: a painting session's strokes, applied as one edit. */
    const val MAX_GESTURES = 512

    /**
     * The paint gestures of a `material_paint` request in the item's pixel coordinates, in order: its `gestures`, or
     * the request itself as one gesture ([paintRasterGesture]'s arguments).
     */
    fun gestures(request: JsonObject): List<JsonObject> {
        val list = request["gestures"]?.jsonArray?.map { it.jsonObject }
        require((list == null) != ("mode" !in request)) { "Give either mode (one gesture) or gestures" }
        return (list ?: listOf(request)).also { require(it.size in 1..MAX_GESTURES) { "Give 1..$MAX_GESTURES gestures" } }
    }

    /** [request]'s gestures ([gestures]) painted on [raster] in turn. */
    fun paint(raster: LayerRaster, request: JsonObject, work: WorkspaceRasterWork = WorkspaceRasterWork.Direct): LayerRaster {
        val image = image(raster)
        for (gesture in gestures(request)) paintRasterGesture(image, gesture, work)
        return raster(image)
    }

    /** The adjustments of a `material_adjust` request: a flip, then hue, saturation, lightness and contrast. */
    data class Adjustment(val flip: String? = null, val hue: Float = 0f, val saturation: Float = 0f, val lightness: Float = 0f,
                          val contrast: Float = 0f) {
        val colour: Boolean get() = hue != 0f || saturation != 0f || lightness != 0f || contrast != 0f

        companion object {
            fun of(request: JsonObject): Adjustment {
                fun number(key: String, range: ClosedFloatingPointRange<Float>) = request[key]?.jsonPrimitive?.float?.also {
                    require(it.isFinite() && it in range) { "$key must be in ${range.start.toInt()}..${range.endInclusive.toInt()}" }
                } ?: 0f
                val flip = request["flip"]?.jsonPrimitive?.content?.also { require(it in flips) { "flip is horizontal or vertical" } }
                return Adjustment(flip, number("hue", -180f..180f), number("saturation", -100f..100f), number("lightness", -100f..100f),
                    number("contrast", -100f..100f)).also { require(it.flip != null || it.colour) { "Give flip or a colour adjustment" } }
            }
        }
    }

    fun adjust(raster: LayerRaster, adjustment: Adjustment, checkpoint: () -> Unit = {}): LayerRaster {
        val width = raster.width; val height = raster.height
        val source = raster.rgba
        val out = ByteArray(source.size)
        for (y in 0 until height) {
            if (y % 64 == 0) checkpoint()
            for (x in 0 until width) {
                val from = when (adjustment.flip) {
                    "horizontal" -> y * width + (width - 1 - x)
                    "vertical" -> (height - 1 - y) * width + x
                    else -> y * width + x
                } * 4
                val to = (y * width + x) * 4
                for (c in 0..3) out[to + c] = source[from + c]
            }
        }
        if (adjustment.colour) colour(out, adjustment, checkpoint)
        return LayerRaster(width, height, out)
    }

    private fun colour(rgba: ByteArray, a: Adjustment, checkpoint: () -> Unit) {
        val hue = a.hue / 360f
        val saturation = a.saturation / 100f
        val lightness = a.lightness / 100f
        // -100 flattens to grey, +100 steepens four times.
        val contrast = if (a.contrast >= 0f) 1f + 3f * a.contrast / 100f else 1f + a.contrast / 100f
        val hsl = FloatArray(3)
        for (i in 0 until rgba.size / 4) {
            if (i % 65536 == 0) checkpoint()
            val o = i * 4
            if (rgba[o + 3].toInt() == 0) continue
            var r = (rgba[o].toInt() and 255) / 255f; var g = (rgba[o + 1].toInt() and 255) / 255f; var b = (rgba[o + 2].toInt() and 255) / 255f
            if (hue != 0f || saturation != 0f || lightness != 0f) {
                toHsl(r, g, b, hsl)
                hsl[0] = ((hsl[0] + hue) % 1f + 1f) % 1f
                hsl[1] = (hsl[1] * (1f + saturation)).coerceIn(0f, 1f)
                hsl[2] = if (lightness >= 0f) hsl[2] + (1f - hsl[2]) * lightness else hsl[2] * (1f + lightness)
                val q = if (hsl[2] < 0.5f) hsl[2] * (1f + hsl[1]) else hsl[2] + hsl[1] - hsl[2] * hsl[1]
                val p = 2f * hsl[2] - q
                r = channel(p, q, hsl[0] + 1f / 3f); g = channel(p, q, hsl[0]); b = channel(p, q, hsl[0] - 1f / 3f)
            }
            if (a.contrast != 0f) { r = (r - 0.5f) * contrast + 0.5f; g = (g - 0.5f) * contrast + 0.5f; b = (b - 0.5f) * contrast + 0.5f }
            rgba[o] = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            rgba[o + 1] = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            rgba[o + 2] = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        }
    }

    private fun toHsl(r: Float, g: Float, b: Float, out: FloatArray) {
        val max = maxOf(r, g, b); val min = minOf(r, g, b)
        val l = (max + min) / 2f
        if (max == min) { out[0] = 0f; out[1] = 0f; out[2] = l; return }
        val d = max - min
        out[1] = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
        out[0] = when (max) {
            r -> ((g - b) / d + if (g < b) 6f else 0f)
            g -> (b - r) / d + 2f
            else -> (r - g) / d + 4f
        } / 6f
        out[2] = l
    }

    private fun channel(p: Float, q: Float, t0: Float): Float {
        val t = (t0 % 1f + 1f) % 1f
        return when {
            t < 1f / 6f -> p + (q - p) * 6f * t
            t < 0.5f -> q
            t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
            else -> p
        }
    }

    fun image(raster: LayerRaster): BufferedImage {
        val image = BufferedImage(raster.width, raster.height, BufferedImage.TYPE_INT_ARGB)
        val pixels = IntArray(raster.width * raster.height) { i ->
            val o = i * 4
            ((raster.rgba[o + 3].toInt() and 255) shl 24) or ((raster.rgba[o].toInt() and 255) shl 16) or
                ((raster.rgba[o + 1].toInt() and 255) shl 8) or (raster.rgba[o + 2].toInt() and 255)
        }
        image.setRGB(0, 0, raster.width, raster.height, pixels, 0, raster.width)
        return image
    }

    fun raster(image: BufferedImage): LayerRaster {
        val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        val rgba = ByteArray(pixels.size * 4)
        for (i in pixels.indices) {
            val p = pixels[i]; val o = i * 4
            val alpha = p ushr 24
            // A pixel painted fully transparent keeps no colour, as a layer's erased pixels do.
            if (alpha == 0) continue
            rgba[o] = (p shr 16).toByte(); rgba[o + 1] = (p shr 8).toByte(); rgba[o + 2] = p.toByte(); rgba[o + 3] = alpha.toByte()
        }
        return LayerRaster(image.width, image.height, rgba)
    }
}
