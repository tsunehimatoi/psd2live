package io.github.psd2live.application

import io.github.psd2live.application.asset.AssetReferenceGraph
import io.github.psd2live.core.DepthSplit
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PaintPixels
import io.github.psd2live.core.PaintSpace
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.defaultMeshSettings
import io.github.psd2live.core.paint.AssetPaintEngine
import io.github.psd2live.core.paint.PaintReferenceRect
import io.github.psd2live.core.scene.SceneMutations
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.storedCanvasRect
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.BufferedImage

/**
 * Captured layer pixels, rather than a live paint session or a mutable preview: [raster] stretched over the canvas
 * rectangle [rect] at the layer's own density, or - when [rect] is null - a raster of the whole canvas at one pixel
 * per canvas unit.
 */
data class WorkspacePaintRaster(
    val layerId: String,
    val raster: LayerRaster,
    val rebuildMesh: Boolean,
    val preserveSourceRaster: Boolean = false,
    val rect: LayerCanvasRect? = null,
) {
    init {
        require(raster.width > 0 && raster.height > 0 && raster.width.toLong() * raster.height <= 16_777_216)
        require(raster.rgba.size.toLong() == raster.width.toLong() * raster.height * 4)
    }

    internal val pixels: PaintPixels get() = PaintPixels(raster, rect)

    companion object {
        internal fun capture(
            layerId: String,
            image: BufferedImage,
            space: PaintSpace,
            region: java.awt.Rectangle?,
            rebuildMesh: Boolean,
            preserveSourceRaster: Boolean = false,
            checkpoint: () -> Unit = {},
        ): WorkspacePaintRaster {
            val painted = space.crop(image, region, checkpoint)
            return WorkspacePaintRaster(
                layerId,
                painted.raster,
                rebuildMesh,
                preserveSourceRaster,
                painted.rect ?: LayerCanvasRect.of(painted.bounds),
            )
        }

        fun capture(
            layerId: String,
            image: BufferedImage,
            rebuildMesh: Boolean,
            preserveSourceRaster: Boolean = false,
            checkpoint: () -> Unit = {},
        ): WorkspacePaintRaster {
            require(image.width.toLong() * image.height <= 16_777_216) { "Painting requires a canvas of at most 16 megapixels" }
            val rgba = ByteArray(Math.multiplyExact(Math.multiplyExact(image.width, image.height), 4))
            val row = IntArray(image.width)
            for (y in 0 until image.height) {
                checkpoint()
                image.getRGB(0, y, image.width, 1, row, 0, image.width)
                for (x in 0 until image.width) {
                    val pixel = row[x]; val index = (y * image.width + x) * 4
                    rgba[index] = (pixel ushr 16).toByte(); rgba[index + 1] = (pixel ushr 8).toByte()
                    rgba[index + 2] = pixel.toByte(); rgba[index + 3] = (pixel ushr 24).toByte()
                }
            }
            return WorkspacePaintRaster(layerId, LayerRaster(image.width, image.height, rgba), rebuildMesh, preserveSourceRaster)
        }
    }
}

/**
 * Immediate-Mode raster paint commits.
 *
 * Painting writes directly into the single authoritative [io.github.psd2live.document.asset.AssetPool] entry
 * referenced by the layer:
 * - Zero silent `<name>+` overflow layer creation.
 * - Zero post-hoc pixel reconciliation or silent asset forking.
 * - Every layer sharing the same [io.github.psd2live.document.asset.AssetId] sees the painted pixels immediately.
 * - Existing mesh topology stays untouched unless [WorkspacePaintRaster.rebuildMesh] is explicitly requested.
 */
internal object WorkspaceRasterEdits {
    private val pipeline = PSD2LivePipeline()

    fun paint(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        arguments: JsonObject,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): WorkspaceDocument {
        val (painting, touched) = document.paintLayerImage(arguments, work)
        val region = painting.space.layerArea().let { area -> touched?.let { if (area.isEmpty) it else area.union(it) } ?: area }
        return prepare(
            document,
            model,
            WorkspacePaintRaster.capture(
                arguments.getValue("layer_id").jsonPrimitive.content,
                painting.image,
                painting.space,
                region,
                arguments["rebuild_mesh"]?.jsonPrimitive?.boolean ?: false,
                checkpoint = work::checkpoint,
            ),
            work,
        )
    }

    const val REBUILD_MESH = "layer_mesh_rebuild"

    fun rebuildMesh(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        layerId: String,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): WorkspaceDocument {
        val id = AssetPaintEngine.sourceLayerFor(model, model.analysis, layerId)?.id?.raw
            ?: document.source.layers.firstOrNull { it.id.raw == layerId }?.id?.raw
            ?: throw IllegalArgumentException("Layer not found: $layerId")
        val layer = document.source.layers.singleOrNull { it.id.raw == id }
            ?: throw IllegalArgumentException("Layer not found: $layerId")
        if (document.scene.meshes.isNotEmpty()) {
            val targetMeshes = document.scene.meshes.filter { it.layerId == id || it.id == layerId }
            if (targetMeshes.isNotEmpty()) {
                val preparedDoc = if (targetMeshes.any { document.assets.asset(it.assetId) == null }) {
                    document.withIngestedAssets()
                } else {
                    document
                }
                val cfg = preparedDoc.config()
                val meshSettings = preparedDoc.meshOverrides[id] ?: cfg.defaultMeshSettings(null)
                val alphaThreshold = cfg.alphaThresholdFor(id)
                val coverAllAlpha = cfg.alphaCoverageFor(id)
                var nextScene = preparedDoc.scene
                for (mesh in targetMeshes) {
                    work.checkpoint()
                    val resolvedMesh = if (preparedDoc.assets.asset(mesh.assetId) != null) {
                        mesh
                    } else {
                        val fallbackAssetId = preparedDoc.assetIdOfLayer(id)
                        if (fallbackAssetId != null) {
                            val rebound = mesh.copy(assetId = fallbackAssetId)
                            nextScene = nextScene.putMesh(rebound)
                            rebound
                        } else mesh
                    }
                    nextScene = SceneMutations.rebuildMeshFromAsset(
                        scene = nextScene,
                        assets = preparedDoc.assets,
                        meshId = resolvedMesh.id,
                        layer = layer,
                        settings = meshSettings,
                        alphaThreshold = alphaThreshold,
                        coverAllAlpha = coverAllAlpha,
                    )
                }
                return preparedDoc.withScene(nextScene)
            }
        }
        val assetId = document.assetIdOfLayer(id)
        val isShared = assetId != null && AssetReferenceGraph.build(document).isShared(assetId)
        if (isShared) {
            return prepare(
                document,
                model,
                WorkspacePaintRaster(
                    layerId,
                    layer.raster,
                    rebuildMesh = true,
                    rect = LayerSpace.of(layer).let { LayerCanvasRect(it.left, it.top, it.width, it.height) },
                ),
                work,
            )
        }
        val own = PaintSpace.of(layer, document.source.widthPx, document.source.heightPx).cropLayer(layer, work::checkpoint)
        val alphaFloor = if (model.config.alphaCoverageFor(id)) 0 else model.config.alphaThresholdFor(id)
        require((0 until own.raster.width * own.raster.height).any { (own.raster.rgba[it * 4 + 3].toInt() and 255) > alphaFloor }) {
            "Layer $layerId has no visible pixels to mesh"
        }
        return prepare(
            document,
            model,
            WorkspacePaintRaster(
                layerId,
                own.raster,
                rebuildMesh = true,
                rect = own.rect ?: LayerCanvasRect.of(own.bounds),
            ),
            work,
        )
    }

    fun prepare(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        request: WorkspacePaintRaster,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): WorkspaceDocument {
        work.progress(0.25f, "Preparing painted pixels")
        val canvasWidth = document.source.widthPx; val canvasHeight = document.source.heightPx
        if (request.rect == null) require(request.raster.width == canvasWidth && request.raster.height == canvasHeight) {
            "Paint image dimensions must match the source canvas"
        }
        val id = AssetPaintEngine.sourceLayerFor(model, model.analysis, request.layerId)?.id?.raw
            ?: throw IllegalArgumentException("Paint layer not found: ${request.layerId}")
        val layer = document.source.layers.singleOrNull { it.id.raw == id }
            ?: throw IllegalArgumentException("Paint target must be a source artwork layer: $id")
        val assetId = document.assetIdOfLayer(id)
        val graph = if (assetId != null) AssetReferenceGraph.build(document) else null
        val isShared = assetId != null && graph!!.isShared(assetId)

        val painted = PaintSpace.crop(request.pixels, canvasWidth, canvasHeight, work::checkpoint)
        val pixels = if (DepthSplit.isFrontLayer(model, id) || isShared) request.pixels
            else PaintPixels(painted.raster, painted.rect ?: LayerCanvasRect.of(painted.bounds))
        val samePixels = painted.samePixels(PaintSpace.of(layer, canvasWidth, canvasHeight).cropLayer(layer, work::checkpoint))
        val missingMesh = model.rig.puppet.drawables.none { drawable -> drawable.mesh != null && model.rig.ownLayerIdByDrawableId[drawable.id.raw] == id }
        val alphaFloor = if (model.config.alphaCoverageFor(id)) 0 else model.config.alphaThresholdFor(id)
        val visiblePixels = (0 until painted.raster.width * painted.raster.height).any {
            if (it % painted.raster.width == 0) work.checkpoint()
            (painted.raster.rgba[it * 4 + 3].toInt() and 255) > alphaFloor
        }
        val rebuild = visiblePixels && (request.rebuildMesh || missingMesh) && !DepthSplit.isFrontLayer(model, id)
        if (samePixels && !rebuild) return document

        if (assetId != null) {
            val targetAssetId = assetId
            val targetAsset = document.assets.require(targetAssetId)
            val space = PaintSpace.of(layer, canvasWidth, canvasHeight)
            val matRect = space.raster
            if (matRect != null && matRect.width == targetAsset.width && matRect.height == targetAsset.height) {
                val targetRect = expandedAssetRect(space, request.pixels, canvasWidth, canvasHeight, matRect, work)
                require(targetRect.width.toLong() * targetRect.height <= 16_777_216L) {
                    "Expanded asset exceeds 16 megapixels"
                }
                val padLeft = (matRect.x - targetRect.x).coerceAtLeast(0)
                val padTop = (matRect.y - targetRect.y).coerceAtLeast(0)
                val expanded = targetRect.width != matRect.width || targetRect.height != matRect.height || padLeft > 0 || padTop > 0
                val updatedRaster = sampleIntoAssetRect(space, request.pixels, canvasWidth, canvasHeight, targetRect, targetAsset.raster, work)
                if (!expanded && updatedRaster.rgba.contentEquals(targetAsset.raster.rgba) && !rebuild) return document
                val backedSource = document.source as? AssetBackedSourceArt
                var next = if (backedSource != null) {
                    val paintRefs = document.layout.references.mapNotNull { ref ->
                        if (ref.materialId == targetAssetId.raw) PaintReferenceRect(ref.id, targetAssetId, ref.rect, ref.rotation) else null
                    }
                    val paintResult = AssetPaintEngine.replaceAssetPixels(
                        assets = document.assets,
                        source = backedSource,
                        scene = document.scene,
                        assetId = targetAssetId,
                        replacement = updatedRaster,
                        fullReplace = true,
                        padLeft = padLeft,
                        padTop = padTop,
                        targetLayerId = id,
                        references = paintRefs,
                    )
                    val updatedLayout = if (paintResult.updatedReferenceRects.isEmpty()) document.layout else {
                        document.layout.copy(
                            references = document.layout.references.map { ref ->
                                paintResult.updatedReferenceRects[ref.id]?.let { ref.copy(rect = it) } ?: ref
                            },
                        )
                    }
                    document.copy(
                        assets = paintResult.assets,
                        source = paintResult.source,
                        scene = paintResult.scene,
                        layout = updatedLayout,
                    )
                } else {
                    var updated = document.withAssetPixels(targetAssetId, DirectRasterPixelData(updatedRaster), origin = AssetOrigin.PAINTED, clearVector = true)
                    if (expanded) {
                        updated = shiftAssetReferencesOnResize(
                            document = updated,
                            assetId = targetAssetId,
                            oldWidth = targetAsset.width,
                            oldHeight = targetAsset.height,
                            newWidth = targetRect.width,
                            newHeight = targetRect.height,
                            padLeftPx = padLeft.toFloat(),
                            padTopPx = padTop.toFloat(),
                        )
                    }
                    updated
                }
                if (rebuild && next.scene.meshes.isNotEmpty()) {
                    val updatedLayer = next.source.layers.singleOrNull { it.id.raw == id }
                    if (updatedLayer != null) {
                        val cfg = next.config()
                        val meshSettings = next.meshOverrides[id] ?: cfg.defaultMeshSettings(null)
                        var nextScene = next.scene
                        for (mesh in nextScene.meshes.filter { it.layerId == id || it.id == request.layerId }) {
                            work.checkpoint()
                            nextScene = SceneMutations.rebuildMeshFromAsset(
                                scene = nextScene,
                                assets = next.assets,
                                meshId = mesh.id,
                                layer = updatedLayer,
                                settings = meshSettings,
                                alphaThreshold = cfg.alphaThresholdFor(id),
                                coverAllAlpha = cfg.alphaCoverageFor(id),
                            )
                        }
                        next = next.withScene(nextScene)
                    }
                }
                work.progress(1f, "Prepared painted document")
                return next
            }
        }

        val replaced = (io.github.psd2live.document.WorkspaceSourceLayer.copyOf(layer, layer.order) as io.github.psd2live.document.WorkspaceSourceLayer).copy(
            bounds = painted.bounds,
            raster = painted.raster,
            rect = painted.rect,
        )
        val paintedSource = WorkspaceSourceArt(
            document.source.widthPx,
            document.source.heightPx,
            document.source.layers.map { if (it.id.raw == id) replaced else it },
            document.source.groups,
        )
        work.progress(1f, "Prepared painted document")
        return applyPaintedLayerToDocument(document, paintedSource, id)
    }

    /**
     * Commits the painted layer's pixels directly into [WorkspaceDocument.assets] (keeping [AssetBackedSourceArt]
     * bound to the single authoritative [io.github.psd2live.document.asset.AssetPool]) when the layer is asset-backed.
     */
    private fun applyPaintedLayerToDocument(
        document: WorkspaceDocument,
        paintedSource: io.github.psd2live.document.art.SourceArt,
        layerId: String,
    ): WorkspaceDocument {
        val backed = document.source as? AssetBackedSourceArt
        val assetId = backed?.assetIdOf(layerId)
        val updatedLayer = paintedSource.layers.firstOrNull { it.id.raw == layerId }
        if (backed == null || assetId == null || updatedLayer == null || document.assets.asset(assetId) == null) {
            return document.copy(source = paintedSource)
        }
        val beforeAsset = document.assets.asset(assetId)
        val beforeRecord = backed.record(layerId)
        var padLeft = 0
        var padTop = 0
        if (beforeAsset != null && beforeRecord != null) {
            val oldRect = beforeRecord.rect ?: LayerCanvasRect.of(beforeRecord.bounds)
            val newRect = updatedLayer.storedCanvasRect ?: LayerCanvasRect.of(updatedLayer.bounds)
            val oldW = beforeAsset.width
            val oldH = beforeAsset.height
            if (oldW > 0 && oldH > 0) {
                val scaleX = oldRect.width / oldW.toFloat()
                val scaleY = oldRect.height / oldH.toFloat()
                if (scaleX > 1e-6f) padLeft = kotlin.math.round((oldRect.left - newRect.left) / scaleX).toInt().coerceAtLeast(0)
                if (scaleY > 1e-6f) padTop = kotlin.math.round((oldRect.top - newRect.top) / scaleY).toInt().coerceAtLeast(0)
            }
        }
        val paintRefs = document.layout.references.mapNotNull { ref ->
            if (ref.materialId == assetId.raw) PaintReferenceRect(ref.id, assetId, ref.rect, ref.rotation) else null
        }
        val paintResult = AssetPaintEngine.replaceAssetPixels(
            assets = document.assets,
            source = backed,
            scene = document.scene,
            assetId = assetId,
            replacement = updatedLayer.raster,
            fullReplace = true,
            padLeft = padLeft,
            padTop = padTop,
            targetLayerId = layerId,
            references = paintRefs,
        )
        val nextAssets = paintResult.assets.updateAsset(assetId) { asset ->
            asset.copy(defaultPlacement = updatedLayer.storedCanvasRect ?: LayerCanvasRect.of(updatedLayer.bounds))
        }
        val nextBacked = paintResult.source.withAssets(nextAssets).updateRecord(layerId) { rec ->
            rec.copy(
                bounds = updatedLayer.bounds,
                rect = updatedLayer.storedCanvasRect,
            )
        }
        val nextLayout = if (paintResult.updatedReferenceRects.isEmpty()) document.layout else {
            document.layout.copy(
                references = document.layout.references.map { ref ->
                    paintResult.updatedReferenceRects[ref.id]?.let { ref.copy(rect = it) } ?: ref
                },
            )
        }
        return document.copy(
            source = nextBacked,
            assets = nextAssets,
            scene = paintResult.scene,
            layout = nextLayout,
        )
    }

    /**
     * Shifts and resizes every [io.github.psd2live.document.asset.SceneLayerRecord] and [io.github.psd2live.project.LayoutReference]
     * referencing [assetId] when the asset's pixel dimensions change from `([oldWidth], [oldHeight])` to `([newWidth], [newHeight])`
     * with origin shift `([padLeftPx], [padTopPx])` in asset pixels.
     */
    internal fun shiftAssetReferencesOnResize(
        document: WorkspaceDocument,
        assetId: io.github.psd2live.document.asset.AssetId,
        oldWidth: Int,
        oldHeight: Int,
        newWidth: Int,
        newHeight: Int,
        padLeftPx: Float,
        padTopPx: Float,
        skipLayerId: String? = null,
        updateDefaultPlacement: Boolean = true,
    ): WorkspaceDocument {
        if (oldWidth <= 0 || oldHeight <= 0 || newWidth <= 0 || newHeight <= 0) return document
        if (oldWidth == newWidth && oldHeight == newHeight && padLeftPx == 0f && padTopPx == 0f) return document
        fun resizedRect(oldRect: LayerCanvasRect, rotationDeg: Float = 0f): LayerCanvasRect {
            val sx = oldRect.width / oldWidth.toFloat()
            val sy = oldRect.height / oldHeight.toFloat()
            val nw = newWidth * sx
            val nh = newHeight * sy
            if (rotationDeg == 0f) {
                return LayerCanvasRect(oldRect.left - padLeftPx * sx, oldRect.top - padTopPx * sy, nw, nh)
            }
            val padRightPx = (newWidth - oldWidth).toFloat() - padLeftPx
            val padBottomPx = (newHeight - oldHeight).toFloat() - padTopPx
            val dcx = (padRightPx - padLeftPx) * 0.5f * sx
            val dcy = (padBottomPx - padTopPx) * 0.5f * sy
            val rad = Math.toRadians(rotationDeg.toDouble())
            val cosR = kotlin.math.cos(rad).toFloat()
            val sinR = kotlin.math.sin(rad).toFloat()
            val newCx = (oldRect.left + oldRect.width * 0.5f) + (dcx * cosR - dcy * sinR)
            val newCy = (oldRect.top + oldRect.height * 0.5f) + (dcx * sinR + dcy * cosR)
            return LayerCanvasRect(newCx - nw * 0.5f, newCy - nh * 0.5f, nw, nh)
        }

        var nextAssets = document.assets
        if (updateDefaultPlacement) {
            val currentAsset = nextAssets.asset(assetId)
            val oldPlacement = currentAsset?.defaultPlacement
            if (oldPlacement != null) {
                nextAssets = nextAssets.updateAsset(assetId) { it.copy(defaultPlacement = resizedRect(oldPlacement)) }
            }
        }
        val nextSource = when (val src = document.source) {
            is AssetBackedSourceArt -> {
                var changed = false
                val nextRecords = src.records.map { rec ->
                    if (rec.assetId != assetId || rec.id.raw == skipLayerId) rec
                    else {
                        val oldRect = rec.rect ?: LayerCanvasRect.of(rec.bounds)
                        val nextRect = resizedRect(oldRect)
                        val nextBounds = WorkspaceMaterialEdits.enclosing(nextRect)
                        val nextStoredRect = nextRect.takeUnless { it == LayerCanvasRect.of(nextBounds) }
                        if (nextBounds == rec.bounds && nextStoredRect == rec.rect) rec
                        else {
                            changed = true
                            rec.copy(bounds = nextBounds, rect = nextStoredRect)
                        }
                    }
                }
                val bound = src.withAssets(nextAssets)
                if (changed) bound.withRecords(nextRecords) else bound
            }
            else -> src
        }
        val nextRefs = document.layout.references.map { ref ->
            if (ref.materialId != assetId.raw) ref
            else ref.copy(rect = resizedRect(ref.rect, ref.rotation))
        }
        val nextLayout = if (nextRefs == document.layout.references) document.layout
            else document.layout.copy(references = nextRefs)
        return document.copy(source = nextSource, assets = nextAssets, layout = nextLayout)
    }

    /** Computes the union of [matRect] and any visible painted pixels from [pixels] projected into [space]. */
    private fun expandedAssetRect(
        space: PaintSpace,
        pixels: PaintPixels,
        canvasWidth: Int,
        canvasHeight: Int,
        matRect: java.awt.Rectangle,
        work: WorkspaceRasterWork,
    ): java.awt.Rectangle {
        val from = pixels.space(canvasWidth, canvasHeight)
        val rgba = pixels.raster.rgba
        val w = pixels.raster.width
        val h = pixels.raster.height
        var minX = matRect.x
        var minY = matRect.y
        var maxX = matRect.x + matRect.width
        var maxY = matRect.y + matRect.height
        var srcMinX = w
        var srcMinY = h
        var srcMaxX = -1
        var srcMaxY = -1
        for (y in 0 until h) {
            if (y % 64 == 0) work.checkpoint()
            val row = y * w * 4
            for (x in 0 until w) {
                if ((rgba[row + x * 4 + 3].toInt() and 0xFF) != 0) {
                    if (x < srcMinX) srcMinX = x
                    if (x > srcMaxX) srcMaxX = x
                    if (y < srcMinY) srcMinY = y
                    if (y > srcMaxY) srcMaxY = y
                }
            }
        }
        if (srcMaxX >= srcMinX && srcMaxY >= srcMinY) {
            val left = kotlin.math.floor(space.canvasToImageX(from.rasterToCanvasX(srcMinX.toFloat()))).toInt()
            val top = kotlin.math.floor(space.canvasToImageY(from.rasterToCanvasY(srcMinY.toFloat()))).toInt()
            val right = kotlin.math.ceil(space.canvasToImageX(from.rasterToCanvasX((srcMaxX + 1).toFloat()))).toInt()
            val bottom = kotlin.math.ceil(space.canvasToImageY(from.rasterToCanvasY((srcMaxY + 1).toFloat()))).toInt()
            minX = minOf(minX, left)
            minY = minOf(minY, top)
            maxX = maxOf(maxX, right)
            maxY = maxOf(maxY, bottom)
        }
        return java.awt.Rectangle(minX, minY, (maxX - minX).coerceAtLeast(1), (maxY - minY).coerceAtLeast(1))
    }

    private fun sampleIntoAssetRect(
        space: PaintSpace,
        pixels: PaintPixels,
        canvasWidth: Int,
        canvasHeight: Int,
        matRect: java.awt.Rectangle,
        before: LayerRaster,
        work: WorkspaceRasterWork,
    ): LayerRaster {
        val from = pixels.space(canvasWidth, canvasHeight)
        val srcRgba = pixels.raster.rgba
        val out = ByteArray(matRect.width * matRect.height * 4)
        for (y in 0 until matRect.height) {
            if (y % 64 == 0) work.checkpoint()
            val iy = matRect.y + y
            val fy = kotlin.math.floor(from.canvasToRasterY(space.imageToCanvasY(iy + 0.5f))).toInt()
            if (fy !in 0 until from.rasterHeight) continue
            for (x in 0 until matRect.width) {
                val ix = matRect.x + x
                val fx = kotlin.math.floor(from.canvasToRasterX(space.imageToCanvasX(ix + 0.5f))).toInt()
                if (fx !in 0 until from.rasterWidth) continue
                val srcOff = (fy * from.rasterWidth + fx) * 4
                val dstOff = (y * matRect.width + x) * 4
                out[dstOff] = srcRgba[srcOff]
                out[dstOff + 1] = srcRgba[srcOff + 1]
                out[dstOff + 2] = srcRgba[srcOff + 2]
                out[dstOff + 3] = srcRgba[srcOff + 3]
            }
        }
        return LayerRaster(matRect.width, matRect.height, out)
    }
}
