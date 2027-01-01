/** UI-local raster paint session, selection state, and transform preview buffer. */
package io.github.psd2live.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import io.github.psd2live.application.WorkspacePaintRaster
import io.github.psd2live.application.WorkspaceRasterWork
import io.github.psd2live.application.blurKernel
import io.github.psd2live.application.paintRasterGesture
import io.github.psd2live.application.rasterTransformMatrix
import io.github.psd2live.core.MeshFillStrokeOptions
import io.github.psd2live.core.PaintPixelTransform
import io.github.psd2live.core.PaintRasterSession
import io.github.psd2live.core.PaintSelection
import io.github.psd2live.core.PaintSelectionOp
import io.github.psd2live.core.PaintSpace
import io.github.psd2live.core.RasterPaintEngine
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.PaintUpload
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

internal data class PaintStrokeRecord(val id: String, val name: String)

/** Pixels lifted off the local paint buffer for an interactive free transform. */
class PaintLift(val region: Rectangle, val pixels: IntArray)

/**
 * Self-contained UI-local brush, selection, and transform preview buffer.
 *
 * Commits directly to the authoritative document via [io.github.psd2live.core.paint.AssetPaintEngine]
 * with zero application-side paint session wall.
 */
class PaintSession internal constructor(
    val projectId: String?,
    val workspaceState: String,
    val layerId: String,
    val layerName: String,
    image: BufferedImage,
    internal val space: PaintSpace = PaintSpace.canvas(image.width, image.height),
    val canvasWidth: Int = image.width,
    val canvasHeight: Int = image.height,
    val materialId: String? = null,
    val paintsMaterial: Boolean = false,
) {
    private val lock = Any()
    private val buffer = PaintRasterSession(layerId, layerName, image, copyImage(image))
    private var active = false
    private var lifted = false
    private var committing = false
    private var closed = false
    private val changedRegions = ArrayList<Rectangle>()

    val docWidth: Int = image.width
    val docHeight: Int = image.height
    val originX: Float get() = space.originX
    val originY: Float get() = space.originY
    val scaleX: Float get() = space.scaleX
    val scaleY: Float get() = space.scaleY

    /**
     * Where the canvas shows the layer's own frame after the layer was moved, scaled or turned as a whole;
     * identity for a layer never moved.
     */
    var frame: LayerTransform = LayerTransform.IDENTITY

    val shownCorners: FloatArray
        get() {
            val l = originX
            val t = originY
            val r = originX + docWidth / scaleX
            val b = originY + docHeight / scaleY
            return floatArrayOf(
                frame.x(l, t), frame.y(l, t),
                frame.x(r, t), frame.y(r, t),
                frame.x(l, b), frame.y(l, b),
                frame.x(r, b), frame.y(r, b),
            )
        }

    fun toFrame(x: Float, y: Float): Pair<Float, Float> = frame.inverse().let { it.x(x, y) to it.y(x, y) }

    val workingImage: BufferedImage get() = synchronized(lock) { copyImage(buffer.workingImage) }

    var isDirty by mutableStateOf(false)
        private set
    internal val strokeRecords = mutableStateListOf<PaintStrokeRecord>()
    var currentStrokeIndex by mutableStateOf(0)
        private set
    val strokeCount: Int get() = strokeRecords.size - 1
    var previewTiles by mutableStateOf<List<PreviewTile>>(emptyList())
        private set

    class PreviewTile(val x: Int, val y: Int, val width: Int, val height: Int, val image: ImageBitmap)

    var gpuPreview: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                markDirty(Rectangle(0, 0, docWidth, docHeight))
                refreshPreview()
            }
        }

    var gpuVersion by mutableStateOf(0)
        private set

    private val previewLock = Any()
    private val gpuDirty = ArrayList<Rectangle>()
    private val published = HashMap<Long, PreviewTile>()
    private val stale = HashMap<Long, Long>()
    private var dirtyVersion = 0L

    private var selection: PaintSelection? = null
    private var selectionRevision = 0
    private var outlineRevision = -1

    val hasSelection: Boolean get() = selectionBounds != null
    var selectionBounds by mutableStateOf<Rectangle?>(null)
        private set
    var selectionOutline by mutableStateOf(FloatArray(0))
        private set

    init {
        buffer.onChanged = { regions -> changedRegions.addAll(regions) }
        sync()
        markDirty(Rectangle(0, 0, docWidth, docHeight))
        refreshPreview()
    }

    private fun writable(allowActive: Boolean = false) {
        check(!closed) { "Paint session is closed" }
        check(!committing && (!active || allowActive)) { "Paint stroke is currently busy" }
    }

    private fun tile(x: Int, y: Int, width: Int, height: Int): BufferedImage = synchronized(lock) {
        BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also {
            it.setRGB(0, 0, width, height, buffer.workingImage.getRGB(x, y, width, height, null, 0, width), 0, width)
        }
    }

    internal fun takeGpuUpload(full: Boolean): PaintUpload? {
        val area = synchronized(previewLock) {
            val rect = if (full) Rectangle(0, 0, docWidth, docHeight) else {
                if (gpuDirty.isEmpty()) return null
                gpuDirty.reduce { a, b -> a.union(b) }.intersection(Rectangle(0, 0, docWidth, docHeight))
            }
            gpuDirty.clear()
            rect
        }
        if (area.isEmpty) return null
        val w = area.width
        val h = area.height
        val bytes = ByteArray(w * h * 4)
        synchronized(lock) {
            val img = buffer.workingImage
            val direct = (img.raster.dataBuffer as? java.awt.image.DataBufferInt)?.data
            val sample = img.raster.sampleModel as? java.awt.image.SinglePixelPackedSampleModel
            if (direct != null && sample != null && img.type == BufferedImage.TYPE_INT_ARGB &&
                img.raster.parent == null && img.raster.sampleModelTranslateX == 0 && img.raster.sampleModelTranslateY == 0
            ) {
                val stride = sample.scanlineStride
                var dst = 0
                for (row in 0 until h) {
                    val srcRow = (area.y + row) * stride + area.x
                    for (col in 0 until w) {
                        val c = direct[srcRow + col]
                        val a = c ushr 24
                        if (a == 0) {
                            dst += 4
                        } else if (a == 255) {
                            bytes[dst++] = (c ushr 16).toByte()
                            bytes[dst++] = (c ushr 8).toByte()
                            bytes[dst++] = c.toByte()
                            bytes[dst++] = (-1).toByte()
                        } else {
                            bytes[dst++] = (((c ushr 16 and 0xff) * a + 127) / 255).toByte()
                            bytes[dst++] = (((c ushr 8 and 0xff) * a + 127) / 255).toByte()
                            bytes[dst++] = (((c and 0xff) * a + 127) / 255).toByte()
                            bytes[dst++] = a.toByte()
                        }
                    }
                }
            } else {
                val argb = img.getRGB(area.x, area.y, w, h, null, 0, w)
                for (i in argb.indices) {
                    val c = argb[i]
                    val a = c ushr 24
                    if (a == 0) continue
                    val o = i * 4
                    bytes[o] = (((c ushr 16 and 0xff) * a + 127) / 255).toByte()
                    bytes[o + 1] = (((c ushr 8 and 0xff) * a + 127) / 255).toByte()
                    bytes[o + 2] = (((c and 0xff) * a + 127) / 255).toByte()
                    bytes[o + 3] = a.toByte()
                }
            }
        }
        return PaintUpload(area.x, area.y, w, h, bytes)
    }

    private var lastSyncedStrokeCount = -1
    private var lastSyncedTopStrokeId: String? = null

    private fun publish() {
        val regions = synchronized(lock) {
            changedRegions.toList().also { changedRegions.clear() }
        }
        regions.forEach(::markDirty)
        sync()
        val isActive = synchronized(lock) { active }
        if (!isActive) refreshPreview()
    }

    private fun sync() {
        val dirty: Boolean
        val idx: Int
        val records: List<PaintStrokeRecord>?
        val selRev: Int
        val selBounds: Rectangle?
        val selOutline: FloatArray?
        synchronized(lock) {
            dirty = buffer.isDirty && !closed
            idx = buffer.currentStrokeIndex
            val rawRecords = buffer.strokeRecords
            val topId = rawRecords.lastOrNull()?.id
            records = if (rawRecords.size == lastSyncedStrokeCount && topId == lastSyncedTopStrokeId) {
                null
            } else {
                lastSyncedStrokeCount = rawRecords.size
                lastSyncedTopStrokeId = topId
                rawRecords.map {
                    PaintStrokeRecord(it.id, if (it.id == "init") tr("editor.paint.strokeInitial") else it.name)
                }
            }
            selRev = selectionRevision
            if (selRev != outlineRevision) {
                selBounds = selection?.bounds
                selOutline = selection?.outline() ?: FloatArray(0)
            } else {
                selBounds = null
                selOutline = null
            }
        }
        if (selRev != outlineRevision) {
            outlineRevision = selRev
            selectionBounds = selBounds
            selectionOutline = selOutline ?: FloatArray(0)
        }
        if (isDirty != dirty) isDirty = dirty
        if (currentStrokeIndex != idx) currentStrokeIndex = idx
        if (records != null) {
            strokeRecords.clear()
            strokeRecords.addAll(records)
        }
    }

    private fun markDirty(rect: Rectangle) {
        val area = rect.intersection(Rectangle(0, 0, docWidth, docHeight))
        if (area.isEmpty) return
        synchronized(previewLock) {
            gpuDirty += Rectangle(area)
            val version = ++dirtyVersion
            for (ty in area.y / PREVIEW_TILE until (area.y + area.height + PREVIEW_TILE - 1) / PREVIEW_TILE) {
                for (tx in area.x / PREVIEW_TILE until (area.x + area.width + PREVIEW_TILE - 1) / PREVIEW_TILE) {
                    stale[(tx.toLong() shl 32) or (ty.toLong() and 0xFFFFFFFFL)] = version
                }
            }
        }
    }

    fun refreshPreview() {
        if (gpuPreview) {
            synchronized(previewLock) { if (gpuDirty.isNotEmpty()) gpuVersion++ }
            return
        }
        val dirty = synchronized(previewLock) { stale.toMap() }
        if (dirty.isEmpty()) return
        for ((key, version) in dirty) {
            val x = (key ushr 32).toInt() * PREVIEW_TILE
            val y = (key and 0xFFFFFFFFL).toInt() * PREVIEW_TILE
            val width = min(PREVIEW_TILE, docWidth - x)
            val height = min(PREVIEW_TILE, docHeight - y)
            if (width > 0 && height > 0) {
                val tileImg = PreviewTile(x, y, width, height, tile(x, y, width, height).toImageBitmapFast())
                synchronized(previewLock) {
                    if (stale[key] == version) {
                        published[key] = tileImg
                        stale.remove(key)
                    }
                }
            }
        }
        synchronized(previewLock) { previewTiles = published.values.toList() }
    }

    internal fun beginStroke() {
        synchronized(lock) {
            writable()
            active = true
            buffer.beginStroke()
        }
        publish()
    }

    internal fun segment(
        x0: Float, y0: Float, x1: Float, y1: Float,
        tip: RasterPaintEngine.Tip, color: Color, opacity: Float, erase: Boolean, lockAlpha: Boolean = false,
    ) {
        val changed = synchronized(lock) {
            writable(allowActive = true)
            check(active) { "No live paint stroke" }
            val rasterTip = if (space.isCanvas) tip else RasterPaintEngine.Tip(space.imageLength(tip.radius), tip.hardness, tip.antialias)
            buffer.stroke().addSegment(
                space.canvasToImageX(x0), space.canvasToImageY(y0),
                space.canvasToImageX(x1), space.canvasToImageY(y1),
                rasterTip,
            )?.let {
                buffer.landSegment(it, color.toArgb(), opacity, erase, selection, lockAlpha)
                true
            } ?: false
        }
        if (changed) publish()
    }

    internal fun blurSegment(x0: Float, y0: Float, x1: Float, y1: Float, tip: RasterPaintEngine.Tip, strength: Float) {
        val changed = synchronized(lock) {
            writable(allowActive = true)
            check(active) { "No live paint stroke" }
            val rasterTip = if (space.isCanvas) tip else RasterPaintEngine.Tip(space.imageLength(tip.radius), tip.hardness, tip.antialias)
            buffer.stroke().addSegment(
                space.canvasToImageX(x0), space.canvasToImageY(y0),
                space.canvasToImageX(x1), space.canvasToImageY(y1),
                rasterTip,
            )?.let {
                buffer.landBlurSegment(it, strength, blurKernel(rasterTip.radius), selection)
                true
            } ?: false
        }
        if (changed) publish()
    }

    internal fun abandonStroke() {
        synchronized(lock) {
            if (closed) return
            buffer.abandonStroke()
            active = false
            lifted = false
        }
        publish()
    }

    fun recordStroke(name: String) {
        synchronized(lock) {
            writable(allowActive = true)
            buffer.recordStroke(name)
            active = false
        }
        publish()
    }

    fun canUndo(): Boolean = synchronized(lock) { !closed && !active && buffer.canUndo() }
    fun canRedo(): Boolean = synchronized(lock) { !closed && !active && buffer.canRedo() }

    fun undo() {
        synchronized(lock) {
            writable()
            buffer.undo()
        }
        publish()
    }

    fun redo() {
        synchronized(lock) {
            writable()
            buffer.redo()
        }
        publish()
    }

    fun jumpToStroke(index: Int) {
        synchronized(lock) {
            writable()
            require(index in buffer.strokeRecords.indices) { "Paint stroke index is out of range" }
            buffer.jumpToStroke(index)
        }
        publish()
    }

    fun discard() {
        synchronized(lock) {
            if (!closed && !committing) {
                buffer.discard()
                closed = true
                active = false
                lifted = false
            }
        }
        publish()
    }

    fun dismiss() {
        synchronized(lock) {
            if (!committing && !closed) {
                buffer.discard()
                closed = true
                active = false
                lifted = false
            }
        }
        publish()
    }

    /** Marks the buffer as committing without discarding its raster pixels so background commit can freeze them. */
    internal fun beginCommit() {
        synchronized(lock) {
            committing = true
            active = false
        }
    }

    internal fun finishCommit() {
        synchronized(lock) {
            committing = false
            closed = true
        }
        publish()
    }

    internal fun retryCommit() {
        synchronized(lock) {
            committing = false
        }
    }

    fun sample(x: Int, y: Int): Int = synchronized(lock) {
        require(x in 0 until canvasWidth && y in 0 until canvasHeight) { "Sample point is outside the canvas" }
        val (px, py) = space.imagePixel(x, y) ?: return 0
        buffer.workingImage.getRGB(px, py)
    }

    fun clear(name: String) = gesture(buildJsonObject { put("mode", "clear") }, name)

    fun bucket(x: Int, y: Int, color: Color, tolerance: Int, name: String, contiguous: Boolean = true, lockAlpha: Boolean = false) =
        gesture(
            buildJsonObject {
                put("mode", "bucket")
                put("point", JsonArray(listOf(JsonPrimitive(x), JsonPrimitive(y))))
                put("tolerance", tolerance)
                put("color", rgba(color))
                put("contiguous", contiguous)
                put("lock_alpha", lockAlpha)
            },
            name,
        )

    fun shape(
        x0: Int, y0: Int, x1: Int, y1: Int,
        shape: PaintShape, color: Color, opacity: Float, strokeWidth: Float, filled: Boolean, name: String, lockAlpha: Boolean = false,
    ) = gesture(
        buildJsonObject {
            put("mode", "shape")
            put("from", JsonArray(listOf(JsonPrimitive(x0), JsonPrimitive(y0))))
            put("to", JsonArray(listOf(JsonPrimitive(x1), JsonPrimitive(y1))))
            put("shape", shape.name.lowercase())
            put("color", rgba(color))
            put("opacity", opacity)
            put("stroke_width", strokeWidth)
            put("filled", filled)
            put("lock_alpha", lockAlpha)
        },
        name,
    )

    fun fill(color: Color, opacity: Float, name: String, lockAlpha: Boolean = false) = gesture(
        buildJsonObject {
            put("mode", "fill")
            put("color", rgba(color))
            put("opacity", opacity)
            put("lock_alpha", lockAlpha)
        },
        name,
    )

    fun contourFillStroke(options: MeshFillStrokeOptions, name: String, lockAlpha: Boolean) = gesture(
        buildJsonObject {
            put("mode", "contour_fill_stroke")
            put("lock_alpha", lockAlpha)
            put("fill_enabled", options.fillEnabled)
            put("fill_color", rgba(Color(options.fillColor)))
            put("fill_opacity", options.fillOpacity)
            put("stroke_enabled", options.strokeEnabled)
            put("stroke_color", rgba(Color(options.strokeColor)))
            put("stroke_width", options.strokeWidth)
            put("stroke_opacity", options.strokeOpacity)
            put("stroke_placement", options.strokePlacement.name.lowercase())
            put("smoothness", options.smoothness)
        },
        name,
    )

    fun gradient(
        x0: Float, y0: Float, x1: Float, y1: Float,
        from: Color, to: Color, radial: Boolean, opacity: Float, name: String, lockAlpha: Boolean = false,
    ) = gesture(
        buildJsonObject {
            put("mode", "gradient")
            put("from", JsonArray(listOf(JsonPrimitive(x0), JsonPrimitive(y0))))
            put("to", JsonArray(listOf(JsonPrimitive(x1), JsonPrimitive(y1))))
            put("color", rgba(from))
            put("end_color", rgba(to))
            put("kind", if (radial) "radial" else "linear")
            put("opacity", opacity)
            put("lock_alpha", lockAlpha)
        },
        name,
    )

    private fun transformRegion(): Rectangle? =
        selection?.bounds ?: PaintPixelTransform.contentBounds(buffer.workingImage, Rectangle(0, 0, docWidth, docHeight))

    internal fun lift(): PaintLift? {
        val taken = synchronized(lock) {
            writable()
            val region = transformRegion() ?: return null
            val pixels = PaintPixelTransform.lifted(buffer.workingImage, region, selection)
            buffer.willWrite(region)
            PaintPixelTransform.clear(buffer.workingImage, region, selection)
            active = true
            lifted = true
            PaintLift(region, pixels)
        }
        publish()
        return taken
    }

    fun transform(matrix: LayerTransform, smooth: Boolean, name: String) = gesture(
        buildJsonObject {
            put("mode", "transform")
            put("matrix", JsonArray(matrix.toList().map(::JsonPrimitive)))
            put("smooth", smooth)
        },
        name,
    )

    private fun gesture(request: JsonObject, name: String) {
        synchronized(lock) {
            val mode = request.getValue("mode").jsonPrimitive.content
            val isTransform = mode == "transform"
            val isContour = mode == "contour_fill_stroke"
            writable(allowActive = isTransform && lifted)
            if (lifted) {
                buffer.abandonStroke()
                active = false
                lifted = false
            }
            val lockAlpha = request["lock_alpha"]?.jsonPrimitive?.boolean ?: false
            require(!lockAlpha || (mode != "eraser" && mode != "clear")) {
                "lock_alpha does not apply to $mode: paint the colour with a brush instead"
            }
            val area = if (isTransform) {
                transformRegion() ?: return@synchronized
            } else {
                gestureArea()
            }
            try {
                paintRasterGesture(
                    image = buffer.workingImage,
                    arguments = request,
                    work = WorkspaceRasterWork.Direct,
                    before = { buffer.willWrite(it) },
                    space = space,
                    area = area,
                    selection = selection.takeIf { isTransform || isContour },
                    symmetryAxes = canvasWidth / 2f to canvasHeight / 2f,
                )
                if (!isTransform && (!isContour || lockAlpha)) {
                    buffer.confinePending(if (isContour) null else selection, lockAlpha)
                }
                buffer.recordStroke(name)
                if (isTransform) {
                    selection?.let { current ->
                        selection = PaintPixelTransform.mapSelection(current, rasterTransformMatrix(request, space))
                        selectionRevision++
                    }
                }
            } catch (failure: Throwable) {
                buffer.abandonStroke()
                throw failure
            }
        }
        publish()
    }

    private fun gestureArea(): Rectangle {
        selection?.bounds?.let { return it }
        val layer = space.layerArea()
        val painted = buffer.touched?.let { if (layer.isEmpty) it else layer.union(it) } ?: layer
        if (!painted.isEmpty) return painted
        val left = floor(space.canvasToImageX(0f)).toInt()
        val top = floor(space.canvasToImageY(0f)).toInt()
        val right = ceil(space.canvasToImageX(canvasWidth.toFloat())).toInt()
        val bottom = ceil(space.canvasToImageY(canvasHeight.toFloat())).toInt()
        return Rectangle(left, top, right - left, bottom - top).intersection(Rectangle(0, 0, docWidth, docHeight))
    }

    fun select(request: JsonObject) {
        synchronized(lock) {
            writable()
            val w = docWidth
            val h = docHeight
            fun point(value: JsonElement): Pair<Float, Float> {
                val n = value.jsonArray.map { it.jsonPrimitive.float }
                require(n.size == 2 && n.all(Float::isFinite)) { "point must be [x,y]" }
                return space.canvasToImageX(n[0]) to space.canvasToImageY(n[1])
            }
            val antialias = request["antialias"]?.jsonPrimitive?.boolean ?: true
            val mode = request.getValue("mode").jsonPrimitive.content
            val shape: PaintSelection? = when (mode) {
                "all" -> PaintSelection.all(w, h)
                "none" -> null
                "invert" -> selection?.inverted()
                "feather" -> selection?.feathered(space.imageLength(request.getValue("radius").jsonPrimitive.float))
                "expand" -> selection?.grown(space.imageLength(request.getValue("radius").jsonPrimitive.float))
                "contract" -> selection?.grown(-space.imageLength(request.getValue("radius").jsonPrimitive.float))
                "opaque" -> PaintSelection.opaque(buffer.workingImage)
                "quick" -> PaintSelection.quick(
                    buffer.workingImage,
                    request.getValue("points").jsonArray.flatMap { point(it).toList() }.toFloatArray(),
                    space.imageLength(request.getValue("radius").jsonPrimitive.float),
                    request["tolerance"]?.jsonPrimitive?.int ?: 32,
                )
                "rectangle", "ellipse" -> {
                    val (x0, y0) = point(request.getValue("from"))
                    val (x1, y1) = point(request.getValue("to"))
                    if (mode == "rectangle") PaintSelection.rectangle(w, h, x0, y0, x1, y1, antialias)
                    else PaintSelection.ellipse(w, h, x0, y0, x1, y1, antialias)
                }
                "lasso" -> PaintSelection.polygon(
                    w, h,
                    request.getValue("points").jsonArray.flatMap { point(it).toList() }.toFloatArray(),
                    antialias,
                )
                "wand" -> {
                    val (x, y) = point(request.getValue("point"))
                    PaintSelection.wand(
                        buffer.workingImage,
                        floor(x).toInt(),
                        floor(y).toInt(),
                        request["tolerance"]?.jsonPrimitive?.int ?: 32,
                        request["contiguous"]?.jsonPrimitive?.boolean ?: true,
                    )
                }
                else -> throw IllegalArgumentException("Unknown selection mode: $mode")
            }
            val op = PaintSelectionOp.valueOf((request["op"]?.jsonPrimitive?.content ?: "replace").uppercase())
            val current = selection
            val next = when {
                mode in WHOLE_SELECTION_MODES -> shape
                current == null -> shape.takeIf { op == PaintSelectionOp.REPLACE || op == PaintSelectionOp.ADD }
                else -> current.combine(requireNotNull(shape), op)
            }
            selection = next?.takeUnless { it.isEmpty }
            selectionRevision++
        }
        publish()
    }

    /** Freezes the layer paint buffer into a [WorkspacePaintRaster] for direct [io.github.psd2live.core.paint.AssetPaintEngine] commit. */
    internal fun freezeLayerRaster(rebuildMesh: Boolean, preserveSourceRaster: Boolean, checkpoint: () -> Unit = {}): WorkspacePaintRaster {
        val region = synchronized(lock) {
            check(!closed) { "Paint session is closed" }
            committing = true
            val area = space.layerArea()
            buffer.touched?.let { if (area.isEmpty) it else area.union(it) } ?: area
        }
        return try {
            WorkspacePaintRaster.capture(layerId, buffer.workingImage, space, region, rebuildMesh, preserveSourceRaster, checkpoint)
        } catch (failure: Throwable) {
            synchronized(lock) { committing = false }
            throw failure
        }
    }

    /** Freezes the material paint buffer into a straight-RGBA [LayerRaster] for direct `material_set_pixels` commit. */
    internal fun freezeMaterialRaster(): LayerRaster {
        val image = synchronized(lock) {
            check(!closed) { "Paint session is closed" }
            committing = true
            copyImage(buffer.workingImage)
        }
        val argb = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        val rgba = ByteArray(argb.size * 4)
        for (i in argb.indices) {
            val p = argb[i]
            val a = p ushr 24
            if (a == 0) continue
            rgba[i * 4] = (p shr 16).toByte()
            rgba[i * 4 + 1] = (p shr 8).toByte()
            rgba[i * 4 + 2] = p.toByte()
            rgba[i * 4 + 3] = a.toByte()
        }
        return LayerRaster(image.width, image.height, rgba)
    }

    private fun rgba(color: Color): JsonArray {
        val argb = color.toArgb()
        return JsonArray(listOf(argb ushr 16 and 255, argb ushr 8 and 255, argb and 255, argb ushr 24 and 255).map(::JsonPrimitive))
    }

    companion object {
        const val MATERIAL_PREFIX = "material:"
        const val PREVIEW_TILE = 512
        private val WHOLE_SELECTION_MODES = setOf("all", "none", "invert", "feather", "expand", "contract")

        private fun copyImage(source: BufferedImage): BufferedImage =
            BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_ARGB).also { target ->
                target.setRGB(0, 0, source.width, source.height, source.getRGB(0, 0, source.width, source.height, null, 0, source.width), 0, source.width)
            }
    }
}
