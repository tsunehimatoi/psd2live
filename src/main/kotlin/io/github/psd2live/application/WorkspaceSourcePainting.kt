package io.github.psd2live.application

import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.project.WorkspaceDocument

import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.MouthLipLayer
import io.github.psd2live.core.PaintSpace
import io.github.psd2live.core.RasterPaintEngine
import io.github.psd2live.core.RasterPaintShape
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerRaster
import java.awt.image.BufferedImage
import kotlin.math.floor

/** Layer-local eyedropper in source canvas coordinates; sampling never creates an edit. */
internal fun WorkspaceDocument.sampleSourceColor(layerId: String, x: Int, y: Int): List<Int> {
    require(x in 0 until source.widthPx && y in 0 until source.heightPx) { "Sample point is outside the canvas" }
    val layer = source.layers.singleOrNull { it.id.raw == layerId }
        ?: throw IllegalArgumentException("Source layer not found: $layerId")
    // The raster pixel under the canvas pixel's centre: a dense layer answers with its own pixel there.
    val space = LayerSpace.of(layer)
    val localX = floor(space.canvasToRasterX(x + 0.5f)).toInt()
    val localY = floor(space.canvasToRasterY(y + 0.5f)).toInt()
    if (localX !in 0 until layer.raster.width || localY !in 0 until layer.raster.height) return listOf(0, 0, 0, 0)
    val start = (localY * layer.raster.width + localX) * 4
    return (0..3).map { layer.raster.rgba[start + it].toInt() and 255 }
}

/** Seeds a canvas-sized paint image from the layer's saved raster and placement. */
internal fun WorkspaceDocument.sourceLayerImage(id: String, checkpoint: () -> Unit = {}): BufferedImage {
    checkpoint()
    val layer = source.layers.singleOrNull { it.id.raw == id }
        ?: throw IllegalArgumentException("Source layer not found: $id")
    require(source.widthPx.toLong() * source.heightPx <= 16_777_216) { "Painting requires a canvas of at most 16 megapixels" }
    val width = source.widthPx
    val height = source.heightPx
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val raster = BufferedImage(layer.raster.width, layer.raster.height, BufferedImage.TYPE_INT_ARGB)
    val original = layer.raster.rgba
    for (i in 0 until layer.raster.width * layer.raster.height) {
        if (i % layer.raster.width == 0) checkpoint()
        val at = i * 4
        raster.setRGB(i % layer.raster.width, i / layer.raster.width,
            ((original[at + 3].toInt() and 255) shl 24) or
                ((original[at].toInt() and 255) shl 16) or
                ((original[at + 1].toInt() and 255) shl 8) or
                (original[at + 2].toInt() and 255))
    }
    val graphics = image.createGraphics()
    try {
        graphics.composite = java.awt.AlphaComposite.Src
        graphics.drawImage(raster, layer.bounds.left, layer.bounds.top,
            layer.bounds.width, layer.bounds.height, null)
    } finally { graphics.dispose() }
    return image
}

internal fun WorkspaceDocument.paintSourceImage(arguments: JsonObject,
    work: WorkspaceRasterWork = WorkspaceRasterWork.Direct): BufferedImage {
    work.progress(0f, "Preparing source pixels")
    val image = sourceLayerImage(arguments.getValue("layer_id").jsonPrimitive.content, work::checkpoint)
    paintRasterGesture(image, arguments, work)
    return image
}

/**
 * A layer's pixels ready to paint on: [image] in [space], the layer's own raster grid over the canvas (the
 * canvas itself for a layer at one pixel per canvas unit).
 */
internal class LayerPaintImage(val space: PaintSpace, val image: BufferedImage)

/** A lip outline ([MouthLipLayer]) is drawn again from its mouth layer and the mouth settings on every build: no pixels to paint. */
internal const val GENERATED_LIP_PAINT = "Lip outlines are generated from the mouth layer and cannot be painted: change them with " +
    "the settings mouthColor, mouthThickness and mouthShape, or turn mouthOutlineEnabled off and paint the mouth layer"

/** Seeds a paint image of layer [id] in its own raster space ([PaintSpace.of]). */
internal fun WorkspaceDocument.layerPaintImage(id: String, checkpoint: () -> Unit = {}): LayerPaintImage {
    checkpoint()
    val layer = source.layers.singleOrNull { it.id.raw == id }
        ?: throw IllegalArgumentException(if (MouthLipLayer.isLipId(id)) GENERATED_LIP_PAINT else "Source layer not found: $id")
    val space = PaintSpace.of(layer, source.widthPx, source.heightPx)
    return LayerPaintImage(space, space.image(layer, checkpoint))
}

/** One gesture painted on layer `layer_id`'s pixels in its own raster space, with the area it touched. */
internal fun WorkspaceDocument.paintLayerImage(arguments: JsonObject,
    work: WorkspaceRasterWork = WorkspaceRasterWork.Direct): Pair<LayerPaintImage, java.awt.Rectangle?> {
    work.progress(0f, "Preparing source pixels")
    val painting = layerPaintImage(arguments.getValue("layer_id").jsonPrimitive.content, work::checkpoint)
    var touched: java.awt.Rectangle? = null
    paintRasterGesture(painting.image, arguments, work, before = { touched = touched?.union(it) ?: java.awt.Rectangle(it) },
        space = painting.space)
    return painting to touched
}

/**
 * A `transform` gesture's `matrix`, in canvas units, as the map it makes of [space]'s raster pixels: the same map
 * seen through the canvas-to-raster scale.
 */
internal fun rasterTransformMatrix(arguments: JsonObject, space: PaintSpace): FloatArray {
    val m = arguments.getValue("matrix").jsonArray.map { it.jsonPrimitive.float }
    require(m.size == 6 && m.all(Float::isFinite)) { "matrix must be six numbers a b c d e f" }
    fun mapped(x: Float, y: Float): Pair<Float, Float> {
        val cx = space.imageToCanvasX(x); val cy = space.imageToCanvasY(y)
        return space.canvasToImageX(m[0] * cx + m[2] * cy + m[4]) to space.canvasToImageY(m[1] * cx + m[3] * cy + m[5])
    }
    val (ox, oy) = mapped(0f, 0f); val (ux, uy) = mapped(1f, 0f); val (vx, vy) = mapped(0f, 1f)
    return floatArrayOf(ux - ox, uy - oy, vx - ox, vy - oy, ox, oy)
}

/**
 * A private session and a durable single gesture use the same raster processor. Gesture coordinates, radii and
 * widths are canvas units; [space] maps them onto [image]'s pixels, so a dense layer paints at its own density.
 */
internal fun paintRasterGesture(image: BufferedImage, arguments: JsonObject,
    work: WorkspaceRasterWork = WorkspaceRasterWork.Direct, before: (java.awt.Rectangle) -> Unit = {},
    space: PaintSpace = PaintSpace.canvas(image.width, image.height),
    /** What `clear`, `fill` and `gradient` cover, and what `transform` lifts, in raster pixels; the whole raster when null. */
    area: java.awt.Rectangle? = null,
    /** The share of each pixel a `transform` lifts; all of [area] when null. */
    selection: io.github.psd2live.core.PaintSelection? = null,
    /** Where a stroke's `symmetry` mirrors it, in canvas units: the middle of the canvas the session paints on. */
    symmetryAxes: Pair<Float, Float>? = null) {
    val width = image.width; val height = image.height
    work.progress(0.05f, "Rasterizing paint gesture")
    val mode = arguments.getValue("mode").jsonPrimitive.content
    val rgba = arguments["color"]?.jsonArray?.map { it.jsonPrimitive.int } ?: listOf(0, 0, 0, 255)
    require(rgba.size == 4 && rgba.all { it in 0..255 }) { "color must be four RGBA bytes" }
    val color = (rgba[3] shl 24) or (rgba[0] shl 16) or (rgba[1] shl 8) or rgba[2]
    val opacity = arguments["opacity"]?.jsonPrimitive?.float ?: 1f
    require(opacity.isFinite() && opacity in 0f..1f) { "opacity must be 0..1" }
    fun point(value: JsonElement): Pair<Float, Float> {
        val numbers = value.jsonArray.map { it.jsonPrimitive.float }
        require(numbers.size == 2 && numbers.all(Float::isFinite)) { "point must be [x,y]" }
        return space.canvasToImageX(numbers[0]) to space.canvasToImageY(numbers[1])
    }
    /**
     * The stroke's points and, with `symmetry`, their mirror images across the canvas middle, each a path of raster
     * points. They go into one stroke, so where they overlap they land once, as a stroke crossing itself does.
     */
    fun paths(): List<List<Pair<Float, Float>>> {
        val raw = arguments.getValue("points").jsonArray.map { value ->
            value.jsonArray.map { it.jsonPrimitive.float }.also { require(it.size == 2 && it.all(Float::isFinite)) { "point must be [x,y]" } }
        }
        require(raw.size in 1..512) { "Use 1..512 stroke points" }
        val symmetry = arguments["symmetry"]?.jsonPrimitive?.content?.let { io.github.psd2live.core.PaintSymmetry.valueOf(it.uppercase()) }
            ?: io.github.psd2live.core.PaintSymmetry.OFF
        val (ax, ay) = if (symmetry == io.github.psd2live.core.PaintSymmetry.OFF) 0f to 0f
            else requireNotNull(symmetryAxes) { "symmetry needs a paint session" }
        val images = raw.map { (x, y) -> symmetry.images(x, y, ax, ay) }
        return images.first().indices.map { image ->
            images.map { space.canvasToImageX(it[image].first) to space.canvasToImageY(it[image].second) }
        }
    }
    fun RasterPaintEngine.Stroke.trace(tip: RasterPaintEngine.Tip) = paths().forEach { points ->
        if (points.size == 1) addSegment(points[0].first, points[0].second, points[0].first, points[0].second, tip, work::checkpoint)
        else points.zipWithNext().forEach { (a, b) -> addSegment(a.first, a.second, b.first, b.second, tip, work::checkpoint) }
    }
    when (mode) {
        "clear" -> {
            val region = (area ?: java.awt.Rectangle(0, 0, width, height)).intersection(java.awt.Rectangle(0, 0, width, height))
            if (!region.isEmpty) {
                before(region)
                image.setRGB(region.x, region.y, region.width, region.height, IntArray(region.width * region.height), 0, region.width)
            }
        }
        "brush", "pencil", "eraser" -> {
            val radius = arguments["radius"]?.jsonPrimitive?.float ?: 8f
            val hardness = arguments["hardness"]?.jsonPrimitive?.float ?: 1f
            require(radius.isFinite() && radius in 0.5f..512f && hardness.isFinite() && hardness in 0f..1f)
            val stroke = RasterPaintEngine.Stroke(width, height)
            val tip = RasterPaintEngine.Tip(space.imageLength(radius), if (mode == "pencil") 1f else hardness, antialias = mode != "pencil")
            stroke.trace(tip)
            stroke.bounds?.let { before(it); stroke.land(image, color, opacity, mode == "eraser", it, work::checkpoint) }
        }
        "bucket" -> {
            val (x, y) = point(arguments.getValue("point"))
            val tolerance = arguments["tolerance"]?.jsonPrimitive?.int ?: 0
            require(tolerance in 0..255)
            RasterPaintEngine.floodFill(image, x.toInt(), y.toInt(), color, tolerance, before = before, checkpoint = work::checkpoint,
                opacity = opacity, contiguous = arguments["contiguous"]?.jsonPrimitive?.boolean ?: true)
        }
        "blur" -> {
            val radius = arguments["radius"]?.jsonPrimitive?.float ?: 8f
            val hardness = arguments["hardness"]?.jsonPrimitive?.float ?: 0.5f
            require(radius.isFinite() && radius in 0.5f..512f && hardness.isFinite() && hardness in 0f..1f)
            val stroke = RasterPaintEngine.Stroke(width, height)
            val tip = RasterPaintEngine.Tip(space.imageLength(radius), hardness)
            stroke.trace(tip)
            stroke.bounds?.let { claimed ->
                val kernel = blurKernel(tip.radius)
                val padded = java.awt.Rectangle(claimed.x - kernel, claimed.y - kernel, claimed.width + 2 * kernel, claimed.height + 2 * kernel)
                    .intersection(java.awt.Rectangle(0, 0, width, height))
                before(claimed)
                val original = image.getRGB(padded.x, padded.y, padded.width, padded.height, null, 0, padded.width)
                stroke.landBlur(image, original, padded, claimed, opacity, kernel)
            }
        }
        "fill" -> {
            // A session hands the selection's bounds, or the layer's own area, and confines the result afterwards.
            val region = (area ?: java.awt.Rectangle(0, 0, width, height)).intersection(java.awt.Rectangle(0, 0, width, height))
            if (!region.isEmpty) {
                before(region)
                RasterPaintEngine.gradient(image, 0f, 0f, 0f, 0f, color, color, false, opacity, region, work::checkpoint)
            }
        }
        "gradient" -> {
            val (x0, y0) = point(arguments.getValue("from"))
            val (x1, y1) = point(arguments.getValue("to"))
            val end = arguments["end_color"]?.jsonArray?.map { it.jsonPrimitive.int } ?: listOf(rgba[0], rgba[1], rgba[2], 0)
            require(end.size == 4 && end.all { it in 0..255 }) { "end_color must be four RGBA bytes" }
            val region = (area ?: java.awt.Rectangle(0, 0, width, height)).intersection(java.awt.Rectangle(0, 0, width, height))
            if (!region.isEmpty) {
                before(region)
                RasterPaintEngine.gradient(image, x0, y0, x1, y1, color, (end[3] shl 24) or (end[0] shl 16) or (end[1] shl 8) or end[2],
                    arguments["kind"]?.jsonPrimitive?.content == "radial", opacity, region, work::checkpoint)
            }
        }
        "shape" -> {
            val (x0, y0) = point(arguments.getValue("from"))
            val (x1, y1) = point(arguments.getValue("to"))
            val shape = RasterPaintShape.valueOf(arguments.getValue("shape").jsonPrimitive.content.uppercase())
            val strokeWidth = arguments["stroke_width"]?.jsonPrimitive?.float ?: 1f
            require(strokeWidth.isFinite() && strokeWidth in 1f..512f)
            val imageWidth = space.imageLength(strokeWidth)
            before(RasterPaintEngine.shapeArea(x0.toInt(), y0.toInt(), x1.toInt(), y1.toInt(), imageWidth,
                java.awt.Rectangle(0, 0, width, height)))
            RasterPaintEngine.drawShape(image, x0.toInt(), y0.toInt(), x1.toInt(), y1.toInt(),
                shape, color, opacity, imageWidth, arguments["filled"]?.jsonPrimitive?.boolean ?: false)
        }
        "transform" -> {
            val matrix = rasterTransformMatrix(arguments, space)
            require(io.github.psd2live.core.PaintPixelTransform.inverse(matrix) != null) { "matrix squashes the pixels flat" }
            val raster = java.awt.Rectangle(0, 0, width, height)
            val region = (area ?: raster).intersection(raster)
            if (!region.isEmpty) {
                val target = io.github.psd2live.core.PaintPixelTransform.mappedBounds(matrix, region, width, height)
                before(if (target.isEmpty) region else region.union(target))
                val floating = io.github.psd2live.core.PaintPixelTransform.lifted(image, region, selection)
                io.github.psd2live.core.PaintPixelTransform.clear(image, region, selection)
                io.github.psd2live.core.PaintPixelTransform.place(image, floating, region, matrix,
                    arguments["smooth"]?.jsonPrimitive?.boolean ?: true, work::checkpoint)
            }
        }
        "contour_fill_stroke" -> {
            val fillEnabled = arguments["fill_enabled"]?.jsonPrimitive?.boolean ?: true
            val strokeEnabled = arguments["stroke_enabled"]?.jsonPrimitive?.boolean ?: true
            val fillColor = arguments["fill_color"]?.jsonArray?.map { it.jsonPrimitive.int }?.let { c ->
                require(c.size == 4 && c.all { it in 0..255 }) { "fill_color must be four RGBA bytes" }
                (c[3] shl 24) or (c[0] shl 16) or (c[1] shl 8) or c[2]
            } ?: color
            val strokeColor = arguments["stroke_color"]?.jsonArray?.map { it.jsonPrimitive.int }?.let { c ->
                require(c.size == 4 && c.all { it in 0..255 }) { "stroke_color must be four RGBA bytes" }
                (c[3] shl 24) or (c[0] shl 16) or (c[1] shl 8) or c[2]
            } ?: 0xFF5A3B32.toInt()
            val fillOpacity = arguments["fill_opacity"]?.jsonPrimitive?.float ?: 1f
            val strokeOpacity = arguments["stroke_opacity"]?.jsonPrimitive?.float ?: 1f
            val strokeWidth = arguments["stroke_width"]?.jsonPrimitive?.float ?: 2f
            val smoothness = arguments["smoothness"]?.jsonPrimitive?.float ?: 0.5f
            val placement = arguments["stroke_placement"]?.jsonPrimitive?.content?.let {
                io.github.psd2live.core.MeshStrokePlacement.valueOf(it.trim().uppercase())
            } ?: io.github.psd2live.core.MeshStrokePlacement.INSIDE
            io.github.psd2live.core.MeshSolidFillStroke.renderOnImage(
                image = image,
                space = space,
                options = io.github.psd2live.core.MeshFillStrokeOptions(
                    fillEnabled = fillEnabled,
                    fillColor = fillColor,
                    fillOpacity = fillOpacity,
                    strokeEnabled = strokeEnabled,
                    strokeColor = strokeColor,
                    strokeWidth = strokeWidth,
                    strokeOpacity = strokeOpacity,
                    strokePlacement = placement,
                    smoothness = smoothness,
                ),
                selection = selection,
                before = before,
                checkpoint = work::checkpoint,
            )
        }
        else -> throw IllegalArgumentException("Unknown paint mode: $mode")
    }
    work.progress(0.2f, "Rasterized paint gesture")
}

/** The blur brush's box radius for a tip of [radius] raster pixels: a quarter of the tip, 1..16 pixels. */
internal fun blurKernel(radius: Float): Int = (radius / 4f).toInt().coerceIn(1, 16)

/** Pure raster-only fixture edit; application commits additionally preserve and migrate rig inputs. */
internal fun WorkspaceDocument.paintSource(arguments: JsonObject): WorkspaceDocument {
    val id = arguments.getValue("layer_id").jsonPrimitive.content
    val layer = source.layers.single { it.id.raw == id }
    val width = source.widthPx; val height = source.heightPx
    val image = paintSourceImage(arguments)
    var left = width; var top = height; var right = 0; var bottom = 0
    for (y in 0 until height) for (x in 0 until width) if (image.getRGB(x, y) ushr 24 != 0) {
        left = minOf(left, x); top = minOf(top, y); right = maxOf(right, x + 1); bottom = maxOf(bottom, y + 1)
    }
    if (right <= left || bottom <= top) {
        left = 0; top = 0; right = 1; bottom = 1
    }
    val output = ByteArray((right - left) * (bottom - top) * 4)
    for (y in top until bottom) for (x in left until right) {
        val pixel = image.getRGB(x, y)
        val at = ((y - top) * (right - left) + x - left) * 4
        output[at] = (pixel ushr 16).toByte(); output[at + 1] = (pixel ushr 8).toByte()
        output[at + 2] = pixel.toByte(); output[at + 3] = (pixel ushr 24).toByte()
    }
    val nextBounds = LayerBounds(left, top, right - left, bottom - top)
    val nextRaster = LayerRaster(right - left, bottom - top, output)
    val backed = source as? io.github.psd2live.document.asset.AssetBackedSourceArt
    val assetId = backed?.assetIdOf(id)
    if (backed != null && assetId != null && assets.asset(assetId) != null) {
        val beforeAsset = assets.require(assetId)
        val beforeRecord = backed.record(id)
        var padLeft = 0
        var padTop = 0
        if (beforeRecord != null) {
            val oldRect = beforeRecord.rect ?: io.github.psd2live.document.LayerCanvasRect.of(beforeRecord.bounds)
            val newRect = io.github.psd2live.document.LayerCanvasRect.of(nextBounds)
            val oldW = beforeAsset.width
            val oldH = beforeAsset.height
            if (oldW > 0 && oldH > 0) {
                val scaleX = oldRect.width / oldW.toFloat()
                val scaleY = oldRect.height / oldH.toFloat()
                if (scaleX > 1e-6f) padLeft = kotlin.math.round((oldRect.left - newRect.left) / scaleX).toInt().coerceAtLeast(0)
                if (scaleY > 1e-6f) padTop = kotlin.math.round((oldRect.top - newRect.top) / scaleY).toInt().coerceAtLeast(0)
            }
        }
        val paintRefs = layout.references.mapNotNull { ref ->
            if (ref.materialId == assetId.raw) io.github.psd2live.core.paint.PaintReferenceRect(ref.id, assetId, ref.rect, ref.rotation) else null
        }
        val paintResult = io.github.psd2live.core.paint.AssetPaintEngine.replaceAssetPixels(
            assets = assets,
            source = backed,
            scene = scene,
            assetId = assetId,
            replacement = nextRaster,
            fullReplace = true,
            padLeft = padLeft,
            padTop = padTop,
            targetLayerId = id,
            references = paintRefs,
        )
        val nextSource = paintResult.source.updateRecord(id) { rec ->
            rec.copy(bounds = nextBounds, rect = null, derived = true)
        }
        val nextLayout = if (paintResult.updatedReferenceRects.isEmpty()) layout else {
            layout.copy(
                references = layout.references.map { ref ->
                    paintResult.updatedReferenceRects[ref.id]?.let { ref.copy(rect = it) } ?: ref
                },
            )
        }
        return copy(source = nextSource, assets = paintResult.assets, scene = paintResult.scene, layout = nextLayout)
    }
    val updated = (WorkspaceSourceLayer.copyOf(layer, layer.order) as WorkspaceSourceLayer).copy(
        bounds = nextBounds,
        raster = nextRaster,
        sourceAssetId = null, sourceSpatialReferenceId = null, derived = true,
    )
    return copy(source = WorkspaceSourceArt(width, height,
        source.layers.map { if (it.id.raw == id) updated else it }, source.groups))
}
