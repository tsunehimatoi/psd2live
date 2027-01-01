/** Texture edit models, read-only atlas views, placement collision checks, and pure atlas mutation candidates. */
package io.github.psd2live.application.atlas

import io.github.psd2live.application.WorkspaceCapture
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceGenerationEdits
import io.github.psd2live.application.WorkspaceLayerTransform
import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.application.WorkspaceMaterialFiles
import io.github.psd2live.application.WorkspaceVectorDrawing
import io.github.psd2live.application.decodePngBase64
import io.github.psd2live.codec.FileKind
import io.github.psd2live.codec.FormatRegistry
import io.github.psd2live.codec.image.RasterCodec
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.LayerImageReplace
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StableIds
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.atlas.IslandMaskBuilder
import io.github.psd2live.core.atlas.PageBitmaskGrid
import io.github.psd2live.core.atlas.UvIsland
import io.github.psd2live.core.atlas.UvIslandExtractor
import io.github.psd2live.core.defaultMeshSettings
import io.github.psd2live.core.import.LayerImport
import io.github.psd2live.core.textureLayer
import io.github.psd2live.core.scene.SceneMutations
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasLockConflict
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.canvasRect
import io.github.psd2live.document.displayedRect
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.document.storedCanvasRect
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.config
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.ByteBuffer
import java.nio.file.Path

/** How a replacement raster of another aspect ratio lies on the layer's unchanged canvas rectangle. */
enum class WorkspaceImageFit { STRETCH, CONTAIN }

/** Explicit manual tile coordinate pin on an atlas page. */
data class AtlasTilePin(val page: Int, val x: Int, val y: Int, val rotation: Float = 0f) {
    init {
        require(page >= 0 && x >= 0 && y >= 0) { "Atlas tile pin coordinates must be non-negative" }
        require(rotation.isFinite()) { "Atlas tile pin rotation must be finite" }
    }
}

/** Where a replacement image comes from. A file is read only by the single command, after its state check. */
sealed interface WorkspaceTextureImage {
    data class File(val path: Path) : WorkspaceTextureImage
    class Png(val bytes: ByteArray) : WorkspaceTextureImage
    class Raster(val raster: LayerRaster) : WorkspaceTextureImage
    data class Material(val id: String) : WorkspaceTextureImage
    data class Vector(val name: String, val svg: String, val naturalWidth: Int, val naturalHeight: Int, val origin: String) : WorkspaceTextureImage
}

/** One texture edit. Each is a pure document candidate; single commands and atomic batches share it. */
sealed interface WorkspaceTextureEdit {
    val operation: String

    data class SetCanvasRect(val layerId: String, val rect: LayerCanvasRect) : WorkspaceTextureEdit {
        override val operation get() = "layer_set_canvas_rect"
    }

    data class ReplaceImage(
        val layerId: String,
        val image: WorkspaceTextureImage,
        val fit: WorkspaceImageFit = WorkspaceImageFit.STRETCH,
        val rebuildMesh: Boolean = false,
    ) : WorkspaceTextureEdit {
        override val operation get() = "layer_replace_image"
    }

    data class SetPixelDensity(val layerIds: List<String>, val density: Float?, val lock: Boolean? = null) : WorkspaceTextureEdit {
        override val operation get() = "layer_set_pixel_density"
    }

    data class SetTile(val layerId: String, val pin: AtlasTilePin?) : WorkspaceTextureEdit {
        override val operation get() = "atlas_set_tile"
    }

    data class SetBudget(
        val pageSize: Int? = null,
        val maxPages: Int? = null,
        val padding: Int? = null,
        val auto: Boolean? = null,
        val bleedEdgeColors: Boolean? = null,
        val rotationMode: AtlasRotationMode? = null,
        val compressUniformRegions: Boolean? = null,
        val allowHollowNesting: Boolean? = null,
        val shrinkTailPage: Boolean? = null,
    ) : WorkspaceTextureEdit {
        override val operation get() = "atlas_set_budget"
    }

    data class Pack(val byMesh: Boolean = true, val layerIds: List<String>? = null) : WorkspaceTextureEdit {
        override val operation get() = "atlas_pack"
    }

    data class TakeOver(val auto: Boolean = true, val byMesh: Boolean = true) : WorkspaceTextureEdit {
        override val operation get() = "atlas_take_over"
    }
}

/** A committed texture edit and the atlas the new state packs into. */
data class WorkspaceTextureResult(
    val mutation: WorkspaceMutationResult,
    val layerIds: List<String>,
    val atlasFit: Float,
    val notices: List<String> = emptyList(),
)

/** Diagnostic notices when [atlas] exceeds [config] or shrinks tiles below requested density. */
fun atlasBudgetNotices(
    atlas: PackedAtlas,
    config: AtlasPackConfig,
    overrides: Map<String, AtlasIslandOverride>,
): List<String> {
    val notices = atlas.notices.toMutableList()
    val remedy = "Arrange the atlas again with atlas_pack, or raise page_size or max_pages with atlas_set_budget."
    if (atlas.pages.size > config.maxPages) {
        if (notices.none { "more than the budget" in it }) {
            notices += "Textures take ${atlas.pages.size} atlas pages, more than the budget of ${config.maxPages}."
        }
        notices += remedy
    }
    val shrunk = atlas.placementByLayerId.filter { (id, placement) ->
        if (id in atlas.collapsedLayerIds) return@filter false
        val wanted = (overrides[id]?.density ?: 1f) * atlas.fit
        minOf(placement.scaleX, placement.scaleY) < wanted * 0.99f
    }
    if (shrunk.isNotEmpty()) {
        val least = shrunk.values.minOf { minOf(it.scaleX, it.scaleY) }
        notices += "Textures of ${shrunk.keys.sorted().joinToString()} are stored below the density asked for (down to " +
            "${String.format(java.util.Locale.ROOT, "%.0f", least * 100)}%) to fit the page."
        if (remedy !in notices) notices += remedy
    }
    return notices
}

/** One layer's atlas tile; `(x, y, width, height)` is the post-rotation AABB in texture pixels. */
data class WorkspaceAtlasTile(
    val layerId: String,
    val page: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val scaleX: Float,
    val scaleY: Float,
    val density: Float,
    val locked: Boolean,
    val pinned: Boolean,
    val shaped: Boolean = false,
    val rotation: Float = 0f,
    val sourceX: Int = 0,
    val sourceY: Int = 0,
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    val rotatedOffsetX: Float = 0f,
    val rotatedOffsetY: Float = 0f,
    val kind: AtlasIslandKind = AtlasIslandKind.NORMAL,
    val collapsedRgba: Int = 0,
) {
    /** Unrotated scaled dimensions `(contentWidth, contentHeight)` of the tile's source crop. */
    fun unrotatedContentSize(): Pair<Float, Float> {
        if (kind != AtlasIslandKind.NORMAL) return width.toFloat() to height.toFloat()
        if (sourceWidth > 0 && sourceHeight > 0 && scaleX > 0f && scaleY > 0f) {
            return (sourceWidth * scaleX).coerceAtLeast(1f) to (sourceHeight * scaleY).coerceAtLeast(1f)
        }
        val norm = AtlasIslandPlacement.normalizeAngleDeg(rotation)
        return if (norm == 90f || norm == -90f) height.toFloat() to width.toFloat() else width.toFloat() to height.toFloat()
    }

    /** Computes the post-rotation AABB size `(width, height)` at [targetRotation] and [scaleFactor]. */
    fun rotatedAabbSize(targetRotation: Float = rotation, scaleFactor: Float = 1f): Pair<Int, Int> {
        if (kind != AtlasIslandKind.NORMAL) {
            return Math.round(width * scaleFactor).coerceAtLeast(1) to Math.round(height * scaleFactor).coerceAtLeast(1)
        }
        val norm = AtlasIslandPlacement.normalizeAngleDeg(targetRotation)
        if (norm == AtlasIslandPlacement.normalizeAngleDeg(rotation)) {
            return Math.round(width * scaleFactor).coerceAtLeast(1) to Math.round(height * scaleFactor).coerceAtLeast(1)
        }
        val (cw, ch) = unrotatedContentSize()
        val sw = cw * scaleFactor
        val sh = ch * scaleFactor
        return when (norm) {
            0f, 180f -> kotlin.math.ceil(sw).toInt().coerceAtLeast(1) to kotlin.math.ceil(sh).toInt().coerceAtLeast(1)
            90f, -90f -> kotlin.math.ceil(sh).toInt().coerceAtLeast(1) to kotlin.math.ceil(sw).toInt().coerceAtLeast(1)
            else -> {
                val rad = Math.toRadians(norm.toDouble())
                val c = kotlin.math.abs(kotlin.math.cos(rad)).toFloat()
                val s = kotlin.math.abs(kotlin.math.sin(rad)).toFloat()
                kotlin.math.ceil(sw * c + sh * s).toInt().coerceAtLeast(1) to
                    kotlin.math.ceil(sw * s + sh * c).toInt().coerceAtLeast(1)
            }
        }
    }
}

data class WorkspaceAtlasPage(val index: Int, val width: Int, val height: Int, val tileCount: Int, val occupancy: Float)

data class WorkspaceAtlasSnapshot(
    val config: AtlasPackConfig,
    val pages: List<WorkspaceAtlasPage>,
    val fit: Float,
    val notices: List<String>,
    val tiles: List<WorkspaceAtlasTile>,
    val auto: Boolean = true,
) {
    /** Compatibility alias exposing [config] as `budget`. */
    val budget: AtlasPackConfig get() = config
}

/** One layer's committed texture: where it sits on the canvas, its pixels, its override and its tile. */
data class WorkspaceLayerTexture(
    val layerId: String,
    val name: String,
    val canvasRect: LayerCanvasRect,
    val bounds: LayerBounds,
    val rasterWidth: Int,
    val rasterHeight: Int,
    val nativeDensityX: Float,
    val nativeDensityY: Float,
    val override: AtlasIslandOverride,
    val deleted: Boolean,
    val tile: WorkspaceAtlasTile?,
    val fit: Float,
)

/** A read of one committed version; later commits and reloads cannot mix into it. */
class WorkspaceTextureView constructor(private val capture: WorkspaceCapture<RigPreviewModel>) {
    val projectId: String get() = capture.projectId
    val state: String get() = capture.state
    val revision: String get() = capture.revision
    val historyNodeId: String get() = capture.historyHead

    private val model get() = capture.model
    private val document get() = capture.document

    fun presentationOrigin(preview: RigPreviewModel): io.github.psd2live.util.PresentationOrigin? =
        if (preview === capture.model) io.github.psd2live.util.PresentationOrigin(
            capture.revision,
            capture.state,
            capture.observation?.takeIf {
                it.state == capture.state && it.revision == capture.revision &&
                    it.edit.projectId == capture.projectId && it.edit.loadingIdentity == capture.loadingIdentity
            },
        ) else null

    private fun overrideForLayer(id: String): AtlasIslandOverride {
        document.atlas.overrides[id]?.let { return it }
        val meshId = document.scene.meshes.firstOrNull { it.layerId == id }?.id
        return meshId?.let(document.atlas.overrides::get) ?: AtlasIslandOverride()
    }

    private fun planPlacementFor(id: String): AtlasIslandPlacement? {
        val plan = document.atlas.plan ?: model.atlas.plan ?: return null
        val meshId = document.scene.meshes.firstOrNull { it.layerId == id || it.id == id }?.id
        return (meshId?.let(plan::placementForMesh))
            ?: plan.placementForMesh(id)
            ?: plan.placements[id]
    }

    private fun canonicalTileIds(): List<String> {
        if (document.atlas.mode == AtlasMode.EXTERNAL) return emptyList()
        val placements = model.atlas.placementByLayerId
        if (placements.isEmpty()) return emptyList()
        val aliasMeshIds = HashSet<String>()
        for (mesh in document.scene.meshes) {
            val lid = mesh.layerId
            if (lid != null && lid != mesh.id && lid in placements) {
                aliasMeshIds += mesh.id
            }
        }
        return placements.keys.asSequence()
            .filter { it !in aliasMeshIds }
            .sorted()
            .toList()
    }

    private fun tile(id: String): WorkspaceAtlasTile? {
        val placement = model.atlas.placementByLayerId[id] ?: return null
        val override = overrideForLayer(id)
        val planPlacement = planPlacementFor(id)
        val kind = planPlacement?.kind ?: if (placement.collapsed) AtlasIslandKind.SOLID_COLLAPSED else AtlasIslandKind.NORMAL
        return WorkspaceAtlasTile(
            layerId = id,
            page = placement.page,
            x = placement.x,
            y = placement.y,
            width = placement.width,
            height = placement.height,
            scaleX = placement.scaleX,
            scaleY = placement.scaleY,
            density = override.density,
            locked = override.locked,
            pinned = override.locked,
            shaped = planPlacement?.shaped ?: (override.shaped ?: false),
            rotation = placement.rotation,
            sourceX = planPlacement?.sourceX ?: placement.sourceX,
            sourceY = planPlacement?.sourceY ?: placement.sourceY,
            sourceWidth = planPlacement?.sourceWidth ?: placement.sourceWidth,
            sourceHeight = planPlacement?.sourceHeight ?: placement.sourceHeight,
            rotatedOffsetX = planPlacement?.rotatedOffsetX ?: placement.rotatedOffsetX,
            rotatedOffsetY = planPlacement?.rotatedOffsetY ?: placement.rotatedOffsetY,
            kind = kind,
            collapsedRgba = planPlacement?.collapsedRgba ?: 0,
        )
    }

    fun layer(layerId: String): WorkspaceLayerTexture {
        val layer = document.source.layers.firstOrNull { it.id.raw == layerId }
            ?: model.analysis.layers.firstOrNull { it.source.id.raw == layerId }?.source?.textureLayer
            ?: throw IllegalArgumentException("Layer not found: $layerId")
        val shown = layer.displayedRect() ?: layer.canvasRect()
        val space = LayerSpace(shown.left, shown.top, shown.width, shown.height, layer.raster.width, layer.raster.height)
        return WorkspaceLayerTexture(
            layerId = layerId,
            name = layer.name,
            canvasRect = shown,
            bounds = layer.bounds,
            rasterWidth = layer.raster.width,
            rasterHeight = layer.raster.height,
            nativeDensityX = space.scaleX,
            nativeDensityY = space.scaleY,
            override = overrideForLayer(layerId),
            deleted = false,
            tile = tile(layerId),
            fit = model.atlas.fit,
        )
    }

    fun atlas(): WorkspaceAtlasSnapshot {
        val tiles = canonicalTileIds().mapNotNull(::tile)
        val pages = model.atlas.pages.mapIndexed { index, page ->
            val onPage = tiles.filter { it.page == index }
            val area = page.width.toLong() * page.height
            val seenBoxes = HashSet<Long>(onPage.size * 2)
            var used = 0.0
            for (t in onPage) {
                val key = (t.x.toLong() and 0xFFFFL) or
                    ((t.y.toLong() and 0xFFFFL) shl 16) or
                    ((t.width.toLong() and 0xFFFFL) shl 32) or
                    ((t.height.toLong() and 0xFFFFL) shl 48)
                if (seenBoxes.add(key)) used += t.width.toDouble() * t.height
            }
            WorkspaceAtlasPage(
                index,
                page.width,
                page.height,
                onPage.size,
                if (area == 0L) 0f else (used / area).toFloat().coerceIn(0f, 1f),
            )
        }
        val config = document.atlas.config
        val notices = atlasBudgetNotices(model.atlas, config, document.atlas.overrides)
        val isAuto = document.atlas.mode == AtlasMode.AUTO && !model.atlas.arranged
        return WorkspaceAtlasSnapshot(config, pages, model.atlas.fit, notices, tiles, isAuto)
    }

    fun pagePng(page: Int): ByteArray {
        require(page in model.atlas.pages.indices) { "Atlas page $page does not exist; the atlas has ${model.atlas.pages.size} page(s)" }
        return model.atlas.pages[page].png
    }

    /** Stable content/recipe key of atlas [page] for thumbnail caching across unrelated edits. */
    fun pageContentKey(page: Int): String {
        val p = model.atlas.pages.getOrNull(page) ?: return ""
        return p.contentKey.ifEmpty { "${p.width}x${p.height}@${System.identityHashCode(p.image)}" }
    }

    /** Directly downsamples the resident [model.atlas.pages] image without any PNG encode/decode round-trip. */
    fun pageThumbnail(page: Int, targetPx: Int = 64): LayerRaster? {
        val atlasPage = model.atlas.pages.getOrNull(page) ?: return null
        val image = atlasPage.image
        val srcW = image.width
        val srcH = image.height
        if (srcW <= 0 || srcH <= 0) return null
        val scale = minOf(1.0, targetPx.coerceAtLeast(1).toDouble() / maxOf(srcW, srcH))
        val w = (srcW * scale).toInt().coerceAtLeast(1)
        val h = (srcH * scale).toInt().coerceAtLeast(1)
        val out = ByteArray(w * h * 4)
        val db = image.raster.dataBuffer as? java.awt.image.DataBufferInt
        val isIntArgb = db != null && db.numBanks == 1 &&
            (image.type == java.awt.image.BufferedImage.TYPE_INT_ARGB || image.type == java.awt.image.BufferedImage.TYPE_INT_ARGB_PRE) &&
            image.raster.sampleModelTranslateX == 0 && image.raster.sampleModelTranslateY == 0 &&
            db.data.size >= srcW * srcH
        val isPremul = isIntArgb && image.type == java.awt.image.BufferedImage.TYPE_INT_ARGB_PRE
        val data = db?.data
        for (y in 0 until h) {
            val sy = if (scale >= 1.0) y else ((y + 0.5) / scale).toInt().coerceIn(0, srcH - 1)
            val srcRow = sy * srcW
            for (x in 0 until w) {
                val sx = if (scale >= 1.0) x else ((x + 0.5) / scale).toInt().coerceIn(0, srcW - 1)
                val argb = if (isIntArgb) data!![srcRow + sx] else image.getRGB(sx, sy)
                val a = (argb ushr 24) and 0xFF
                val off = (y * w + x) * 4
                if (a == 0) {
                    out[off] = 0; out[off + 1] = 0; out[off + 2] = 0; out[off + 3] = 0
                } else if (isPremul && a < 255) {
                    val r = (((argb ushr 16) and 0xFF) * 255 + (a ushr 1)) / a
                    val g = (((argb ushr 8) and 0xFF) * 255 + (a ushr 1)) / a
                    val b = ((argb and 0xFF) * 255 + (a ushr 1)) / a
                    out[off] = r.coerceIn(0, 255).toByte()
                    out[off + 1] = g.coerceIn(0, 255).toByte()
                    out[off + 2] = b.coerceIn(0, 255).toByte()
                    out[off + 3] = a.toByte()
                } else {
                    out[off] = ((argb ushr 16) and 0xFF).toByte()
                    out[off + 1] = ((argb ushr 8) and 0xFF).toByte()
                    out[off + 2] = (argb and 0xFF).toByte()
                    out[off + 3] = a.toByte()
                }
            }
        }
        return LayerRaster(w, h, out)
    }

    private val layersById: Map<String, io.github.psd2live.core.ClassifiedLayer> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        model.analysis.layers.associateBy { it.source.id.raw }
    }

    /** Resident baked image of [page] when already decoded in memory (never forces lazy external PNG decode). */
    fun pageImage(page: Int): java.awt.image.BufferedImage? =
        model.atlas.pages.getOrNull(page)?.takeIf { it.hasDecodedImage }?.image

    /** Exact match against [other] without relying on alias key counts in [PackedAtlas.placementByLayerId]. */
    fun matchesAtlas(other: io.github.psd2live.core.PackedAtlas?): Boolean {
        if (other == null) return false
        if (other === model.atlas) return true
        if (other.pages.size != model.atlas.pages.size) return false
        for (i in model.atlas.pages.indices) {
            if (other.pages[i].width != model.atlas.pages[i].width || other.pages[i].height != model.atlas.pages[i].height) return false
        }
        if (other.placementByLayerId.size != model.atlas.placementByLayerId.size) return false
        return model.atlas.placementByLayerId.all { (k, v) -> other.placementByLayerId[k] == v }
    }

    fun tileRaster(layerId: String): LayerRaster? {
        if (layerId !in model.atlas.placementByLayerId) return null
        val planPlacement = planPlacementFor(layerId)
        if (planPlacement != null) {
            if (planPlacement.kind != AtlasIslandKind.NORMAL) return null
            document.assets.asset(planPlacement.assetId)?.let { return it.raster }
        }
        val layer = layersById[layerId] ?: return null
        return layer.source.textureLayer.raster
    }

    fun pageLayers(page: Int): List<String> = canonicalTileIds().filter { model.atlas.placementByLayerId[it]?.page == page }

    fun placed(tile: WorkspaceAtlasTile): WorkspaceAtlasPlacements.Placed {
        val layer = layersById[tile.layerId]?.source?.textureLayer
        val w = layer?.let { if (it === it.textureLayer) it.bounds.width else it.rasterWidth } ?: tile.width
        val h = layer?.let { if (it === it.textureLayer) it.bounds.height else it.rasterHeight } ?: tile.height
        return WorkspaceAtlasPlacements.Placed(
            tile.layerId, tile.page, tile.x, tile.y, tile.width, tile.height, tile.rotation,
            w.coerceAtLeast(1), h.coerceAtLeast(1),
        )
    }

    fun conflicts(placements: Map<String, WorkspaceAtlasTile>): List<WorkspaceAtlasPlacements.Conflict> {
        val snap = atlas()
        val dimsByPage = snap.pages.associate { it.index to (it.width to it.height) }
        val defaultDims = snap.config.pageSize to snap.config.pageSize
        return WorkspaceAtlasPlacements.conflicts(
            moved = placements.values.map(::placed),
            standing = snap.tiles.map(::placed),
            padding = snap.config.safetyMarginPx,
            pageSize = snap.config.pageSize,
            maxPages = snap.config.maxPages,
            pageDimensions = { page ->
                if (snap.config.shrinkTailPage) {
                    val cur = dimsByPage[page]
                    if (cur != null) maxOf(cur.first, snap.config.pageSize) to maxOf(cur.second, snap.config.pageSize)
                    else defaultDims
                } else {
                    dimsByPage[page] ?: defaultDims
                }
            },
        )
    }
}

class WorkspaceTileCollision(val layerIds: List<String>) : IllegalArgumentException(
    "This placement would push tiles ${layerIds.joinToString()} off their spots (past the page, or overlapping another tile); " +
        "nothing was changed. Check placements with atlas_check_placement first; to make room, atlas_pack the atlas or raise its budget " +
        "with atlas_set_budget",
)

/** Geometry placement rule shared by drag preview and `atlas_check_placement`. */
object WorkspaceAtlasPlacements {
    class Placed(
        val layerId: String,
        val page: Int,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val rotation: Float,
        val rasterWidth: Int,
        val rasterHeight: Int,
    )

    class Conflict(val layerId: String, val outsidePage: Boolean, val overlaps: List<String>)

    fun outside(tile: Placed, pageSize: Int, maxPages: Int): Boolean = outside(tile, pageSize, pageSize, maxPages)

    fun outside(tile: Placed, pageWidth: Int, pageHeight: Int, maxPages: Int): Boolean {
        if (tile.page !in 0 until maxPages) return true
        return tile.x < 0 || tile.y < 0 || tile.x + tile.width > pageWidth || tile.y + tile.height > pageHeight
    }

    fun meet(a: Placed, b: Placed, padding: Int): Boolean {
        if (a.page != b.page || a.layerId == b.layerId) return false
        return a.x < b.x + b.width + padding && b.x < a.x + a.width + padding &&
            a.y < b.y + b.height + padding && b.y < a.y + a.height + padding
    }

    fun conflicts(
        moved: List<Placed>,
        standing: List<Placed>,
        padding: Int,
        pageSize: Int,
        maxPages: Int,
        pageDimensions: (Int) -> Pair<Int, Int> = { pageSize to pageSize },
    ): List<Conflict> {
        val movedIds = moved.mapTo(HashSet()) { it.layerId }
        val others = standing.filter { it.layerId !in movedIds } + moved
        return moved.map { tile ->
            val (pageWidth, pageHeight) = pageDimensions(tile.page)
            Conflict(
                tile.layerId,
                outside(tile, pageWidth, pageHeight, maxPages),
                others.filter { meet(tile, it, padding) }.map { it.layerId }.sorted(),
            )
        }
    }
}

/** Pure texture candidates operating strictly on `(AssetPool, SceneState, AtlasState)`. */
object WorkspaceTextureEdits {
    val supported = setOf(
        "layer_set_canvas_rect", "layer_replace_image", "layer_set_pixel_density",
        "atlas_set_tile", "atlas_set_budget", "atlas_pack", "atlas_take_over",
    )

    const val MIN_DENSITY = 1f / 64f
    const val MAX_DENSITY = 16f
    private const val MAX_PIXELS = 16L * 1024 * 1024
    private const val MAX_PNG_BYTES = 64 * 1024 * 1024
    private val pageSizes = (8..14).map { 1 shl it }

    fun apply(
        operation: WorkspaceDocumentOperation,
        document: WorkspaceDocument,
        model: RigPreviewModel,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument = apply(document, model, parse(operation), checkCancelled)

    fun parse(operation: WorkspaceDocumentOperation): WorkspaceTextureEdit {
        val request = operation.request
        fun text(key: String) = request.getValue(key).jsonPrimitive.content
        fun int(key: String) = request[key]?.jsonPrimitive?.int
        return when (operation.operation) {
            "layer_set_canvas_rect" -> {
                val rect = request.getValue("rect").jsonObject
                fun value(key: String) = rect.getValue(key).jsonPrimitive.float
                WorkspaceTextureEdit.SetCanvasRect(text("layer_id"), LayerCanvasRect(value("left"), value("top"), value("width"), value("height")))
            }
            "layer_replace_image" -> {
                val path = request["path"]?.jsonPrimitive?.content
                val png = request["png_base64"]?.jsonPrimitive?.content
                val material = request["material_id"]?.jsonPrimitive?.content
                require(listOfNotNull(path, png, material).size == 1) { "Give exactly one of path, png_base64 or material_id" }
                val image = if (path != null) WorkspaceTextureImage.File(Path.of(path).also {
                    require(it.isAbsolute) { "Provide an absolute local path" }
                }) else if (material != null) WorkspaceTextureImage.Material(material)
                else WorkspaceTextureImage.Png(decodePngBase64(requireNotNull(png)))
                WorkspaceTextureEdit.ReplaceImage(
                    text("layer_id"),
                    image,
                    request["fit"]?.jsonPrimitive?.content?.let { WorkspaceImageFit.valueOf(it.uppercase()) } ?: WorkspaceImageFit.STRETCH,
                    request["rebuild_mesh"]?.jsonPrimitive?.boolean ?: false,
                )
            }
            "layer_set_pixel_density" -> WorkspaceTextureEdit.SetPixelDensity(
                request.getValue("layer_ids").jsonArray.map { it.jsonPrimitive.content },
                request.getValue("density").let { if (it is JsonNull) null else it.jsonPrimitive.float },
                request["lock"]?.jsonPrimitive?.boolean,
            )
            "atlas_set_tile" -> WorkspaceTextureEdit.SetTile(
                text("layer_id"),
                request.getValue("pin").let { pin ->
                    if (pin is JsonNull) null else pin.jsonObject.let {
                        AtlasTilePin(
                            it.getValue("page").jsonPrimitive.int,
                            it.getValue("x").jsonPrimitive.int,
                            it.getValue("y").jsonPrimitive.int,
                            AtlasIslandPlacement.normalizeAngleDeg(it["rotation"]?.jsonPrimitive?.float ?: 0f),
                        )
                    }
                },
            )
            "atlas_set_budget" -> {
                val safetyMargin = int("safety_margin")
                val paddingAlias = int("padding")
                if (safetyMargin != null && paddingAlias != null) {
                    require(safetyMargin == paddingAlias) { "safety_margin ($safetyMargin) and padding ($paddingAlias) conflict" }
                }
                WorkspaceTextureEdit.SetBudget(
                    pageSize = int("page_size"),
                    maxPages = int("max_pages"),
                    padding = safetyMargin ?: paddingAlias,
                    auto = request["auto"]?.jsonPrimitive?.boolean,
                    bleedEdgeColors = request["bleed_edge_colors"]?.jsonPrimitive?.boolean,
                    rotationMode = request["rotation_mode"]?.jsonPrimitive?.contentOrNull?.let { raw ->
                        AtlasRotationMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                            ?: throw IllegalArgumentException("Unknown rotation_mode: $raw")
                    },
                    compressUniformRegions = request["compress_uniform_regions"]?.jsonPrimitive?.boolean,
                    allowHollowNesting = request["allow_hollow_nesting"]?.jsonPrimitive?.boolean,
                    shrinkTailPage = request["shrink_tail_page"]?.jsonPrimitive?.boolean,
                )
            }
            "atlas_pack" -> WorkspaceTextureEdit.Pack(
                (request["shape"]?.jsonPrimitive?.content ?: "mesh") == "mesh",
                request["layer_ids"]?.jsonArray?.map { it.jsonPrimitive.content },
            )
            "atlas_take_over" -> WorkspaceTextureEdit.TakeOver(
                auto = request["auto"]?.jsonPrimitive?.boolean ?: true,
                byMesh = (request["shape"]?.jsonPrimitive?.content ?: "mesh") == "mesh",
            )
            else -> throw IllegalArgumentException("Not a texture operation: ${operation.operation}")
        }
    }

    fun apply(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        edit: WorkspaceTextureEdit,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument {
        checkCancelled()
        if (edit is WorkspaceTextureEdit.ReplaceImage && edit.image is WorkspaceTextureImage.Material) {
            val asset = document.assets.asset(edit.image.id) ?: throw IllegalArgumentException("Material not found: ${edit.image.id}")
            sourceLayer(document, edit.layerId)
            val currentAssetId = document.assetIdOfLayer(edit.layerId)
            val raster = asset.raster
            val sameAsset = currentAssetId == asset.id && !edit.rebuildMesh
            if (sameAsset && edit.fit == WorkspaceImageFit.STRETCH) return document
            if (edit.fit == WorkspaceImageFit.STRETCH && !edit.rebuildMesh) {
                val rebound = document.rebindLayerAsset(edit.layerId, asset.id)
                return WorkspaceGenerationEdits.replacedGenerated(rebound, edit.layerId)
            }
            val replaced = apply(document, model, edit.copy(image = WorkspaceTextureImage.Raster(raster), rebuildMesh = false), checkCancelled)
            val rebound = if (edit.fit == WorkspaceImageFit.STRETCH) replaced.rebindLayerAsset(edit.layerId, asset.id) else replaced
            return if (edit.rebuildMesh) rebuildLayerMeshAfterAssetUpdate(rebound, model, edit.layerId, checkCancelled) else rebound
        }
        if (edit is WorkspaceTextureEdit.ReplaceImage && edit.image is WorkspaceTextureImage.Vector) {
            val layer = sourceLayer(document, edit.layerId)
            val shown = layer.displayedRect()
            val (w, h) = WorkspaceVectorDrawing.clampRasterSize(
                maxOf(edit.image.naturalWidth.toFloat(), shown?.width ?: 1f),
                maxOf(edit.image.naturalHeight.toFloat(), shown?.height ?: 1f),
            )
            val raster = WorkspaceVectorDrawing.render(edit.image.svg, document.layout.drawingKit, w, h)
            val entry = WorkspaceMaterialFiles.Entry(
                name = edit.image.name,
                folder = listOf(WorkspaceMaterialEdits.LAYERS_FOLDER),
                kind = AssetKind.VECTOR,
                raster = raster,
                placement = layer.storedCanvasRect ?: LayerCanvasRect.of(layer.bounds),
                svg = edit.image.svg,
                origin = edit.image.origin,
                placementWidth = document.source.widthPx,
                placementHeight = document.source.heightPx,
            )
            val (withItem, assetIds) = WorkspaceMaterialEdits.addEntries(document, listOf(entry), null, checkCancelled)
            val assetId = assetIds.single()
            val next = withItem.rebindLayerAsset(edit.layerId, assetId)
            val generated = WorkspaceGenerationEdits.replacedGenerated(next, edit.layerId)
            return if (edit.rebuildMesh) rebuildLayerMeshAfterAssetUpdate(generated, model, edit.layerId, checkCancelled) else generated
        }
        val edited = when (edit) {
            is WorkspaceTextureEdit.SetCanvasRect -> canvasRect(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.ReplaceImage -> replace(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.SetPixelDensity -> density(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.SetTile -> tile(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.SetBudget -> budget(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.Pack -> pack(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.TakeOver -> takeOver(document, model, edit, checkCancelled)
        }
        return if (edit is WorkspaceTextureEdit.ReplaceImage && (edited !== document || edit.rebuildMesh)) {
            val generated = WorkspaceGenerationEdits.replacedGenerated(edited, edit.layerId)
            if (edit.rebuildMesh) rebuildLayerMeshAfterAssetUpdate(generated, model, edit.layerId, checkCancelled) else generated
        } else edited
    }

    fun requireKept(before: WorkspaceDocument, beforeModel: RigPreviewModel, after: WorkspaceDocument, afterModel: RigPreviewModel) {
        if (after.atlas.mode == AtlasMode.EXTERNAL) return
        val afterDocPlan = after.atlas.plan
        val afterModelPlan = afterModel.atlas.plan
        val afterPlan = afterDocPlan ?: afterModelPlan ?: return
        val beforePlan = before.atlas.plan ?: beforeModel.atlas.plan
        val beforeConflictIds = buildSet {
            before.atlas.plan?.lockedConflicts?.forEach { add(it.islandId) }
            beforeModel.atlas.plan?.lockedConflicts?.forEach { add(it.islandId) }
        }
        val collidingLayers = LinkedHashSet<String>()
        fun addIslandLayers(islandId: String, plan: AtlasLayoutPlan) {
            val placement = plan.placements[islandId]
            if (placement != null) {
                collidingLayers += layerIdsForPlacement(after, placement)
            } else {
                collidingLayers += islandId
            }
        }
        for (conflict in afterDocPlan?.lockedConflicts.orEmpty()) {
            if (conflict.islandId !in beforeConflictIds) {
                addIslandLayers(conflict.islandId, afterDocPlan!!)
            }
        }
        for (conflict in afterModelPlan?.lockedConflicts.orEmpty()) {
            if (conflict.islandId !in beforeConflictIds) {
                addIslandLayers(conflict.islandId, afterModelPlan!!)
            }
        }
        for (placement in afterPlan.placements.values) {
            val pageSpec = afterPlan.pages.getOrNull(placement.page)
            val outsidePage = pageSpec == null ||
                placement.x < 0 || placement.y < 0 ||
                placement.x + placement.width > pageSpec.width ||
                placement.y + placement.height > pageSpec.height
            val newlyPastBudget = placement.page !in 0 until after.atlas.config.maxPages &&
                beforePlan?.placements?.get(placement.islandId)?.page != placement.page
            if (outsidePage || newlyPastBudget) {
                collidingLayers += layerIdsForPlacement(after, placement)
            }
        }
        if (collidingLayers.isNotEmpty()) {
            throw WorkspaceTileCollision(collidingLayers.sorted())
        }
    }

    private fun layerIdsForPlacement(document: WorkspaceDocument, placement: AtlasIslandPlacement): List<String> =
        placement.meshIds.map { mid -> document.scene.mesh(mid)?.layerId ?: mid }.distinct().ifEmpty { listOf(placement.islandId) }

    val placementEdits = setOf("atlas_set_tile", "layer_set_pixel_density")
    val relayoutEdits = setOf("atlas_set_budget", "atlas_pack", "atlas_take_over", "layer_replace_image")

    fun changedLayers(edit: WorkspaceTextureEdit, before: WorkspaceDocument, after: WorkspaceDocument): List<String> = when (edit) {
        is WorkspaceTextureEdit.SetCanvasRect -> listOf(edit.layerId).filter { before.source !== after.source }
        is WorkspaceTextureEdit.ReplaceImage -> listOf(edit.layerId).filter { before.source !== after.source || before.assets !== after.assets }
        is WorkspaceTextureEdit.SetTile -> listOf(edit.layerId).filter { before.atlas != after.atlas }
        is WorkspaceTextureEdit.SetPixelDensity -> edit.layerIds.filter { before.atlas != after.atlas }.sorted()
        is WorkspaceTextureEdit.Pack -> if (before.atlas != after.atlas) {
            edit.layerIds?.sorted() ?: allAtlasLayerIds(after)
        } else emptyList()
        else -> if (before.atlas != after.atlas) allAtlasLayerIds(after) else emptyList()
    }

    private fun allAtlasLayerIds(document: WorkspaceDocument): List<String> {
        val fromPlan = document.atlas.plan?.placements?.values.orEmpty().flatMap { p ->
            p.meshIds.map { mid -> document.scene.mesh(mid)?.layerId ?: mid }
        }
        if (fromPlan.isNotEmpty()) return fromPlan.distinct().sorted()
        val fromMeshes = document.scene.meshes.map { it.layerId ?: it.id }
        if (fromMeshes.isNotEmpty()) return fromMeshes.distinct().sorted()
        return document.source.layers.map { it.id.raw }.distinct().sorted()
    }

    private fun sourceLayer(document: WorkspaceDocument, id: String): SourceLayer =
        document.source.layers.singleOrNull { it.id.raw == id }
            ?: throw IllegalArgumentException("Source layer not found: $id")

    private fun requireTextureLayer(document: WorkspaceDocument, model: RigPreviewModel, id: String) {
        require(
            document.source.layers.any { it.id.raw == id } ||
                model.analysis.layers.any { it.source.id.raw == id } ||
                document.scene.meshes.any { it.id == id || it.layerId == id },
        ) {
            "Layer not found: $id"
        }
    }

    private fun canvasRect(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        edit: WorkspaceTextureEdit.SetCanvasRect,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument {
        checkCancelled()
        val layer = sourceLayer(document, edit.layerId)
        val rect = edit.rect
        require(rect.width > 0f && rect.height > 0f) { "Canvas rectangle needs a positive width and height" }
        val shown = requireNotNull(layer.displayedRect()) { "The layer is turned; move it with layer_transform" }
        require(shown.width > 0f && shown.height > 0f) { "The layer has no area to scale" }
        val sx = rect.width / shown.width
        val sy = rect.height / shown.height
        if (sx == 1f && sy == 1f && rect.left == shown.left && rect.top == shown.top) return document
        val delta = LayerTransform(sx, 0f, 0f, sy, rect.left - shown.left * sx, rect.top - shown.top * sy)
        return WorkspaceLayerTransform.apply(
            document,
            model,
            JsonObject(mapOf(
                "layer_id" to JsonPrimitive(edit.layerId),
                "matrix" to JsonArray(delta.toList().map(::JsonPrimitive)),
            )),
        )
    }

    fun rebuildLayerMeshAfterAssetUpdate(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        layerId: String,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument {
        checkCancelled()
        val layer = document.source.layers.firstOrNull { it.id.raw == layerId } ?: return document
        if (document.scene.meshes.isEmpty()) return document
        val targetMeshes = document.scene.meshes.filter { it.layerId == layerId || it.id == layerId }
        if (targetMeshes.isEmpty()) return document
        val cfg = document.config()
        val meshSettings = document.meshOverrides[layerId] ?: cfg.defaultMeshSettings(null)
        val alphaThreshold = cfg.alphaThresholdFor(layerId)
        val coverAllAlpha = cfg.alphaCoverageFor(layerId)
        val boundAssetId = document.assetIdOfLayer(layerId)
        var nextScene = document.scene
        for (mesh in targetMeshes) {
            checkCancelled()
            if (boundAssetId != null && mesh.assetId != boundAssetId && document.assets.asset(boundAssetId) != null) {
                nextScene = nextScene.updateMesh(mesh.id) { it.copy(assetId = boundAssetId) }
            }
            val currentMesh = nextScene.requireMesh(mesh.id)
            if (document.assets.asset(currentMesh.assetId) == null) continue
            nextScene = SceneMutations.rebuildMeshFromAsset(
                scene = nextScene,
                assets = document.assets,
                meshId = mesh.id,
                layer = layer,
                settings = meshSettings,
                alphaThreshold = alphaThreshold,
                coverAllAlpha = coverAllAlpha,
            )
        }
        return document.withScene(nextScene)
    }

    private fun replace(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        edit: WorkspaceTextureEdit.ReplaceImage,
        checkCancelled: () -> Unit,
    ): WorkspaceDocument {
        val layer = sourceLayer(document, edit.layerId)
        val raster = raster(edit.image, checkCancelled)
        checkCancelled()
        val fit = if (edit.fit == WorkspaceImageFit.CONTAIN) LayerImageReplace.Fit.CONTAIN else LayerImageReplace.Fit.STRETCH
        val laid = if (fit == LayerImageReplace.Fit.CONTAIN) {
            val rect = layer.storedCanvasRect ?: LayerCanvasRect.of(layer.bounds)
            LayerImageReplace.contained(raster, rect.width / rect.height)
        } else raster
        val samePixels = laid.width == layer.raster.width && laid.height == layer.raster.height &&
            laid.rgba.contentEquals(layer.raster.rgba)
        if (samePixels && !edit.rebuildMesh) return document

        val currentAssetId = document.assetIdOfLayer(edit.layerId)
        return if (currentAssetId != null && document.assets.asset(currentAssetId) != null) {
            val graph = io.github.psd2live.application.asset.AssetReferenceGraph.build(document)
            val soleUser = graph.usagesOf(currentAssetId).let { !it.isShared && it.referenceIds.isEmpty() }
            if (soleUser) {
                val oldAsset = document.assets.require(currentAssetId)
                val updatedDoc = document.withAssetPixels(currentAssetId, DirectRasterPixelData(laid), clearVector = true)
                if (!edit.rebuildMesh && oldAsset.width > 0 && oldAsset.height > 0 &&
                    (laid.width != oldAsset.width || laid.height != oldAsset.height)
                ) {
                    val sx = laid.width.toFloat() / oldAsset.width.toFloat()
                    val sy = laid.height.toFloat() / oldAsset.height.toFloat()
                    val rescaledScene = updatedDoc.scene.copy(
                        meshes = updatedDoc.scene.meshes.map { mesh ->
                            if (mesh.assetId != currentAssetId) mesh else {
                                mesh.copy(
                                    assetUvs = FloatArray(mesh.assetUvs.size) { i ->
                                        mesh.assetUvs[i] * if (i % 2 == 0) sx else sy
                                    },
                                )
                            }
                        },
                    )
                    updatedDoc.withScene(rescaledScene)
                } else updatedDoc
            } else {
                val existing = document.assets.require(currentAssetId)
                val taken = document.assets.folders.mapTo(HashSet()) { it.id } + document.assets.assets.map { it.id.raw }
                val newId = AssetId(StableIds.fresh(StableIds.stem("mat_", currentAssetId.raw, edit.layerId)) { it in taken })
                val copy = existing.copy(
                    id = newId,
                    kind = AssetKind.BITMAP,
                    svg = null,
                    pixels = DirectRasterPixelData(laid),
                    defaultPlacement = layer.storedCanvasRect ?: LayerCanvasRect.of(layer.bounds),
                )
                document.withAssets(document.assets.insertAssetAfter(currentAssetId, copy)).rebindLayerAsset(edit.layerId, newId)
            }
        } else {
            val replacedResult = LayerImageReplace.replace(
                document.source,
                document.rigEdits,
                WorkspaceSettingsCodec.decode(document.settings).meshTrace,
                edit.layerId,
                raster,
                fit,
            )
            document.copy(source = replacedResult.source)
        }
    }

    fun raster(image: WorkspaceTextureImage, checkCancelled: () -> Unit = {}): LayerRaster = when (image) {
        is WorkspaceTextureImage.Raster -> image.raster
        is WorkspaceTextureImage.Png -> decodePng(image.bytes, checkCancelled)
        is WorkspaceTextureImage.File -> throw IllegalArgumentException(
            "A file path is read only by a single layer_replace_image; in a batch give png_base64",
        )
        is WorkspaceTextureImage.Material -> throw IllegalArgumentException("A material is read with the document")
        is WorkspaceTextureImage.Vector -> throw IllegalArgumentException("A vector drawing is rendered with the document")
    }

    private fun overrideKeysForLayer(document: WorkspaceDocument, layerId: String): List<String> {
        val meshIds = document.scene.meshes.filter { it.layerId == layerId }.map { it.id }
        return if (meshIds.isNotEmpty()) meshIds else listOf(layerId)
    }

    private fun islandIdsForLayers(
        document: WorkspaceDocument,
        layerIds: Collection<String>,
        plan: AtlasLayoutPlan? = document.atlas.plan,
    ): Set<String> {
        val resolvedPlan = plan ?: return emptySet()
        val targetKeys = LinkedHashSet<String>()
        for (lid in layerIds) {
            targetKeys += lid
            targetKeys += overrideKeysForLayer(document, lid)
        }
        val out = LinkedHashSet<String>()
        for (placement in resolvedPlan.placements.values) {
            if (placement.islandId in targetKeys || placement.meshIds.any { it in targetKeys }) {
                out += placement.islandId
            }
        }
        return out
    }

    private fun density(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        edit: WorkspaceTextureEdit.SetPixelDensity,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument {
        checkCancelled()
        require(edit.layerIds.size in 1..128 && edit.layerIds.distinct().size == edit.layerIds.size) { "Give 1..128 unique layer ids" }
        edit.density?.let { require(it.isFinite() && it in MIN_DENSITY..MAX_DENSITY) { "Density must lie in $MIN_DENSITY..$MAX_DENSITY" } }
        edit.layerIds.forEach { requireTextureLayer(document, model, it) }
        val nextDensity = edit.density ?: 1f
        val overrides = document.atlas.overrides.toMutableMap()
        for (layerId in edit.layerIds) {
            for (key in overrideKeysForLayer(document, layerId)) {
                val cur = overrides[key] ?: AtlasIslandOverride()
                val updated = cur.copy(density = nextDensity, locked = edit.lock ?: cur.locked)
                if (updated.isDefault) overrides.remove(key) else overrides[key] = updated
            }
        }
        if (document.atlas.mode == AtlasMode.EXTERNAL) {
            return document.withAtlas(document.atlas.copy(overrides = overrides))
        }
        val config = document.atlas.config
        if (document.atlas.mode == AtlasMode.MANUAL) {
            val basePlan = document.atlas.plan?.takeIf { it.placements.isNotEmpty() }
                ?: model.atlas.plan?.takeIf { it.placements.isNotEmpty() }
            if (basePlan != null) {
                val targetKeys = LinkedHashSet<String>()
                for (lid in edit.layerIds) {
                    targetKeys += lid
                    targetKeys += overrideKeysForLayer(document, lid)
                }
                val islands = if (document.scene.meshes.isNotEmpty()) {
                    UvIslandExtractor.extractFromMeshes(
                        assets = document.assets,
                        meshes = document.scene.meshes,
                        config = config,
                        overrides = overrides,
                        existingPlacements = basePlan.placements,
                        checkCancelled = checkCancelled,
                    )
                } else emptyList()
                val islandById = islands.associateBy { it.id }
                val resizedIslandIds = LinkedHashSet<String>()
                val updatedPlacements = basePlan.placements.mapValues { (islandId, placement) ->
                    checkCancelled()
                    val targeted = islandId in targetKeys || placement.meshIds.any { it in targetKeys }
                    if (!targeted || placement.kind != AtlasIslandKind.NORMAL) {
                        placement
                    } else {
                        resizedIslandIds += islandId
                        val island = islandById[islandId]
                        val locked = island?.locked ?: (
                            overrides[islandId]?.locked
                                ?: placement.meshIds.any { overrides[it]?.locked == true }
                            )
                        val density = island?.density ?: nextDensity
                        val nextScale = density * (if (locked) 1f else basePlan.fit)
                        val (nextW, nextH, nextRotOffX, nextRotOffY) = recomputePlacementGeometry(
                            placement = placement,
                            island = island,
                            targetRot = AtlasIslandPlacement.normalizeAngleDeg(placement.rotationDeg),
                            scaleX = nextScale,
                            scaleY = nextScale,
                            config = config,
                        )
                        placement.copy(
                            width = nextW,
                            height = nextH,
                            scaleX = nextScale,
                            scaleY = nextScale,
                            rotatedOffsetX = nextRotOffX,
                            rotatedOffsetY = nextRotOffY,
                        )
                    }
                }
                val nextPages = expandAdaptivePagesForPlacements(basePlan.pages, updatedPlacements.values, config)
                val candidatePlan = basePlan.copy(
                    mode = AtlasMode.MANUAL,
                    config = config,
                    pages = nextPages,
                    placements = updatedPlacements,
                    lockedConflicts = emptyList(),
                )
                val validatedPlan = validateManualPlanConflicts(candidatePlan, islands, config, resizedIslandIds, checkCancelled)
                return document.withAtlas(AtlasState(mode = AtlasMode.MANUAL, config = config, overrides = overrides, plan = validatedPlan))
            }
        }
        val nextAtlas = resolveAtlasState(
            document = document,
            config = config,
            mode = document.atlas.mode,
            overrides = overrides,
            keepExistingPlan = false,
            repackOnlyIds = null,
            checkCancelled = checkCancelled,
        )
        return document.withAtlas(nextAtlas)
    }

    private fun tile(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        edit: WorkspaceTextureEdit.SetTile,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument {
        checkCancelled()
        requireTextureLayer(document, model, edit.layerId)
        val config = document.atlas.config
        val pin = edit.pin
        val keys = overrideKeysForLayer(document, edit.layerId)
        if (pin != null) {
            val hasPlacement = edit.layerId in model.atlas.placementByLayerId ||
                document.atlas.plan?.placements?.values?.any { p ->
                    p.islandId == edit.layerId || keys.any { it in p.meshIds }
                } == true
            require(hasPlacement) { "Layer ${edit.layerId} has no atlas tile to pin" }
            require(pin.page in 0 until config.maxPages) { "Page ${pin.page} is outside the budget of ${config.maxPages} page(s)" }
        }
        val overrides = document.atlas.overrides.toMutableMap()
        for (key in keys) {
            val cur = overrides[key] ?: AtlasIslandOverride()
            val updated = cur.copy(locked = pin != null)
            if (updated.isDefault) overrides.remove(key) else overrides[key] = updated
        }
        if (pin == null) {
            val currentPlan = document.atlas.plan
            val nextPlan = if (currentPlan != null && document.atlas.mode == AtlasMode.MANUAL && document.scene.meshes.isNotEmpty()) {
                val islands = UvIslandExtractor.extractFromMeshes(
                    assets = document.assets,
                    meshes = document.scene.meshes,
                    config = config,
                    overrides = overrides,
                    existingPlacements = currentPlan.placements,
                    checkCancelled = checkCancelled,
                )
                validateManualPlanConflicts(currentPlan, islands, config, emptySet(), checkCancelled)
            } else currentPlan
            return document.withAtlas(AtlasState(mode = document.atlas.mode, config = config, overrides = overrides, plan = nextPlan))
        }
        val basePlan = document.atlas.plan?.takeIf { it.placements.isNotEmpty() }
            ?: model.atlas.plan?.takeIf { it.placements.isNotEmpty() }
            ?: if (document.scene.meshes.isNotEmpty()) {
                AtlasEngine.solve(
                    assets = document.assets,
                    meshes = document.scene.meshes,
                    config = config,
                    mode = if (document.atlas.mode == AtlasMode.EXTERNAL) AtlasMode.AUTO else document.atlas.mode,
                    overrides = document.atlas.overrides,
                    checkCancelled = checkCancelled,
                ).first
            } else null
        requireNotNull(basePlan) { "Layer ${edit.layerId} has no atlas plan to pin" }
        val islands = if (document.scene.meshes.isNotEmpty()) {
            UvIslandExtractor.extractFromMeshes(
                assets = document.assets,
                meshes = document.scene.meshes,
                config = config,
                overrides = overrides,
                existingPlacements = basePlan.placements,
                checkCancelled = checkCancelled,
            )
        } else emptyList()
        val islandById = islands.associateBy { it.id }
        val targetRot = AtlasIslandPlacement.normalizeAngleDeg(pin.rotation)
        val movedIslandIds = LinkedHashSet<String>()
        val updatedPlacements = basePlan.placements.mapValues { (islandId, placement) ->
            checkCancelled()
            if (keys.any { it in placement.meshIds } || placement.islandId == edit.layerId) {
                movedIslandIds += islandId
                val (nextW, nextH, nextRotOffX, nextRotOffY) = recomputePlacementGeometry(
                    placement = placement,
                    island = islandById[islandId],
                    targetRot = targetRot,
                    scaleX = placement.scaleX,
                    scaleY = placement.scaleY,
                    config = config,
                )
                placement.copy(
                    page = pin.page,
                    x = pin.x,
                    y = pin.y,
                    width = nextW,
                    height = nextH,
                    rotationDeg = targetRot,
                    rotatedOffsetX = nextRotOffX,
                    rotatedOffsetY = nextRotOffY,
                )
            } else placement
        }
        val rawPages = if (pin.page >= basePlan.pages.size) {
            basePlan.pages + (basePlan.pages.size..pin.page).map { idx ->
                val defaultDim = if (config.shrinkTailPage) AtlasPackConfig.MIN_PAGE_SIZE else config.pageSize
                AtlasPageSpec(idx, defaultDim, defaultDim)
            }
        } else basePlan.pages
        val nextPages = expandAdaptivePagesForPlacements(rawPages, updatedPlacements.values, config)
        val candidatePlan = basePlan.copy(
            mode = AtlasMode.MANUAL,
            config = config,
            pages = nextPages,
            placements = updatedPlacements,
            lockedConflicts = emptyList(),
        )
        val validatedPlan = validateManualPlanConflicts(candidatePlan, islands, config, movedIslandIds, checkCancelled)
        val nextAtlas = AtlasState(mode = AtlasMode.MANUAL, config = config, overrides = overrides, plan = validatedPlan)
        return document.withAtlas(nextAtlas)
    }

    /**
     * When adaptive page sizing ([AtlasPackConfig.shrinkTailPage]) is active in `MANUAL` mode, grows any
     * adaptively shrunk page up to the smallest Cubism power-of-two tier (`<= config.pageSize`) enclosing a
     * manually moved or upscaled placement so valid edits within the page budget ceiling succeed cleanly.
     */
    private fun expandAdaptivePagesForPlacements(
        pages: List<AtlasPageSpec>,
        placements: Collection<AtlasIslandPlacement>,
        config: AtlasPackConfig,
    ): List<AtlasPageSpec> {
        if (!config.shrinkTailPage || pages.isEmpty()) return pages
        val next = pages.toMutableList()
        var changed = false
        for (p in placements) {
            if (p.page !in next.indices) continue
            val spec = next[p.page]
            if (p.x < 0 || p.y < 0) continue
            val reqW = p.x.toLong() + p.width.toLong()
            val reqH = p.y.toLong() + p.height.toLong()
            if (reqW <= spec.width && reqH <= spec.height) continue
            val needed = maxOf(reqW, reqH)
            if (needed > config.pageSize) continue
            var dim = AtlasPackConfig.MIN_PAGE_SIZE
            while (dim < needed && dim < config.pageSize) dim = dim shl 1
            dim = dim.coerceAtMost(config.pageSize)
            if (dim != spec.width || dim != spec.height) {
                next[p.page] = AtlasPageSpec(spec.index, dim, dim)
                changed = true
            }
        }
        return if (changed) next else pages
    }

    private data class RotatedPlacementGeometry(
        val width: Int,
        val height: Int,
        val rotatedOffsetX: Float,
        val rotatedOffsetY: Float,
    )

    private fun recomputePlacementGeometry(
        placement: AtlasIslandPlacement,
        island: UvIsland?,
        targetRot: Float,
        scaleX: Float,
        scaleY: Float,
        config: AtlasPackConfig,
    ): RotatedPlacementGeometry {
        if (placement.kind != AtlasIslandKind.NORMAL) {
            return RotatedPlacementGeometry(placement.width, placement.height, 0f, 0f)
        }
        if (island != null) {
            val baseCore = IslandMaskBuilder.buildBaseCore(island, targetRot, scaleX, config, scaleY)
            return RotatedPlacementGeometry(
                width = kotlin.math.ceil(baseCore.baseSpanX).toInt().coerceAtLeast(1),
                height = kotlin.math.ceil(baseCore.baseSpanY).toInt().coerceAtLeast(1),
                rotatedOffsetX = baseCore.baseRotatedOffsetX,
                rotatedOffsetY = baseCore.baseRotatedOffsetY,
            )
        }
        val normRot = AtlasIslandPlacement.normalizeAngleDeg(targetRot)
        val sw = placement.sourceWidth * scaleX
        val sh = placement.sourceHeight * scaleY
        return when (normRot) {
            0f, 180f -> RotatedPlacementGeometry(
                width = kotlin.math.ceil(sw).toInt().coerceAtLeast(1),
                height = kotlin.math.ceil(sh).toInt().coerceAtLeast(1),
                rotatedOffsetX = 0f,
                rotatedOffsetY = 0f,
            )
            90f, -90f -> RotatedPlacementGeometry(
                width = kotlin.math.ceil(sh).toInt().coerceAtLeast(1),
                height = kotlin.math.ceil(sw).toInt().coerceAtLeast(1),
                rotatedOffsetX = 0f,
                rotatedOffsetY = 0f,
            )
            else -> {
                val rad = Math.toRadians(normRot.toDouble())
                val c = kotlin.math.abs(kotlin.math.cos(rad)).toFloat()
                val s = kotlin.math.abs(kotlin.math.sin(rad)).toFloat()
                RotatedPlacementGeometry(
                    width = kotlin.math.ceil(sw * c + sh * s).toInt().coerceAtLeast(1),
                    height = kotlin.math.ceil(sw * s + sh * c).toInt().coerceAtLeast(1),
                    rotatedOffsetX = 0f,
                    rotatedOffsetY = 0f,
                )
            }
        }
    }

    private fun validateManualPlanConflicts(
        plan: AtlasLayoutPlan,
        islands: List<UvIsland>,
        config: AtlasPackConfig,
        prioritizedIds: Set<String>,
        checkCancelled: () -> Unit = {},
    ): AtlasLayoutPlan {
        val islandById = islands.associateBy { it.id }
        val orderedPlacements = ArrayList<AtlasIslandPlacement>(plan.placements.size)
        for ((id, p) in plan.placements) if (id !in prioritizedIds) orderedPlacements += p
        for ((id, p) in plan.placements) if (id in prioritizedIds) orderedPlacements += p

        val cell = config.cellSizePx
        val marginCells = IslandMaskBuilder.ceilDiv(config.safetyMarginPx, cell)
        val grids = HashMap<Int, PageBitmaskGrid>()
        val placedBoxes = ArrayList<AtlasIslandPlacement>()
        val conflicts = ArrayList<AtlasLockConflict>()
        val conflictIds = LinkedHashSet<String>()

        for (p in orderedPlacements) {
            checkCancelled()
            val pageSpec = plan.pages.getOrNull(p.page)
            val outOfBounds = p.page !in 0 until config.maxPages ||
                pageSpec == null ||
                p.x < 0 || p.y < 0 ||
                p.x + p.width > pageSpec.width ||
                p.y + p.height > pageSpec.height
            if (outOfBounds) {
                if (conflictIds.add(p.islandId)) {
                    conflicts += AtlasLockConflict(
                        p.islandId,
                        "Locked island lies outside page bounds at (${p.x}, ${p.y}) on page ${p.page}",
                    )
                }
                continue
            }
            val island = islandById[p.islandId]
            if (island != null) {
                val mask = IslandMaskBuilder.buildMask(island, p.rotationDeg, p.scaleX, p.scaleY, config)
                val grid = grids.getOrPut(p.page) {
                    PageBitmaskGrid((pageSpec.width / cell).coerceAtLeast(1), (pageSpec.height / cell).coerceAtLeast(1))
                }
                val placeCx = (p.x / cell) - marginCells
                val placeCy = (p.y / cell) - marginCells
                if (grid.collidesClipped(mask, placeCx, placeCy)) {
                    if (conflictIds.add(p.islandId)) {
                        conflicts += AtlasLockConflict(
                            p.islandId,
                            "Locked island overlaps neighbor at (${p.x}, ${p.y}) on page ${p.page}",
                        )
                    }
                }
                grid.stamp(mask, placeCx, placeCy)
            } else {
                val pad = config.safetyMarginPx
                val overlaps = placedBoxes.any { other ->
                    other.page == p.page &&
                        p.x < other.x + other.width + pad && other.x < p.x + p.width + pad &&
                        p.y < other.y + other.height + pad && other.y < p.y + p.height + pad
                }
                if (overlaps && conflictIds.add(p.islandId)) {
                    conflicts += AtlasLockConflict(
                        p.islandId,
                        "Locked island overlaps neighbor at (${p.x}, ${p.y}) on page ${p.page}",
                    )
                }
                placedBoxes += p
            }
        }
        return plan.copy(lockedConflicts = conflicts)
    }

    private fun budget(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        edit: WorkspaceTextureEdit.SetBudget,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument {
        checkCancelled()
        require(
            edit.pageSize != null || edit.maxPages != null || edit.padding != null || edit.auto != null ||
                edit.bleedEdgeColors != null || edit.rotationMode != null || edit.compressUniformRegions != null ||
                edit.allowHollowNesting != null || edit.shrinkTailPage != null,
        ) { "Give page_size, max_pages, padding, auto, or a packing policy option" }
        edit.pageSize?.let { require(it in pageSizes) { "page_size must be a power of two in 256..16384" } }
        edit.maxPages?.let { require(it in 1..64) { "max_pages must lie in 1..64" } }
        edit.padding?.let { require(it in 0..32) { "padding must lie in 0..32" } }
        val current = document.atlas.config
        val nextConfig = current.copy(
            pageSize = edit.pageSize ?: current.pageSize,
            maxPages = edit.maxPages ?: current.maxPages,
            safetyMarginPx = edit.padding ?: current.safetyMarginPx,
            bleedEdgeColors = edit.bleedEdgeColors ?: current.bleedEdgeColors,
            rotationMode = edit.rotationMode ?: current.rotationMode,
            compressUniformRegions = edit.compressUniformRegions ?: current.compressUniformRegions,
            allowHollowNesting = edit.allowHollowNesting ?: current.allowHollowNesting,
            shrinkTailPage = edit.shrinkTailPage ?: current.shrinkTailPage,
        )
        val nextSettings = JsonObject(document.settings + (WorkspaceSettingsCodec.ATLAS to WorkspaceSettingsCodec.encodeAtlasConfig(nextConfig)))
        val nextMode = when (edit.auto) {
            true -> AtlasMode.AUTO
            false -> AtlasMode.MANUAL
            null -> document.atlas.mode
        }
        val budgeted = document.copy(settings = nextSettings)
        if (nextMode == AtlasMode.EXTERNAL) {
            return budgeted.withAtlas(budgeted.atlas.copy(config = nextConfig))
        }
        val keepExisting = nextMode == AtlasMode.MANUAL && document.atlas.mode != AtlasMode.EXTERNAL
        val nextAtlas = resolveAtlasState(
            document = budgeted,
            config = nextConfig,
            mode = nextMode,
            overrides = budgeted.atlas.overrides,
            keepExistingPlan = keepExisting,
            checkCancelled = checkCancelled,
        )
        if (edit.auto == false && document.atlas.mode == AtlasMode.EXTERNAL) {
            val plan = nextAtlas.plan
            if (plan != null && (plan.pages.size > nextConfig.maxPages || plan.lockedConflicts.isNotEmpty())) {
                throw IllegalArgumentException(
                    "The textures do not fit the atlas budget even at the smallest scale; raise the page size or page count",
                )
            }
        }
        return budgeted.withAtlas(nextAtlas)
    }

    private fun pack(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        edit: WorkspaceTextureEdit.Pack,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument {
        checkCancelled()
        edit.layerIds?.let { ids ->
            require(ids.isNotEmpty() && ids.distinct().size == ids.size) { "Give unique layer ids to arrange" }
            ids.forEach {
                require(it in model.atlas.placementByLayerId || document.scene.meshes.any { m -> m.id == it || m.layerId == it }) {
                    "Layer $it has no atlas tile"
                }
            }
        }
        val config = document.atlas.config
        val keepExisting = edit.layerIds != null && document.atlas.mode != AtlasMode.EXTERNAL
        val baselinePlan = if (keepExisting) {
            document.atlas.plan?.takeIf { it.placements.isNotEmpty() }
                ?: model.atlas.plan?.takeIf { it.placements.isNotEmpty() }
                ?: if (document.scene.meshes.isNotEmpty()) {
                    AtlasEngine.solve(
                        assets = document.assets,
                        meshes = document.scene.meshes,
                        config = config,
                        mode = document.atlas.mode,
                        overrides = document.atlas.overrides,
                        checkCancelled = checkCancelled,
                    ).first
                } else null
        } else null
        val overrides = document.atlas.overrides.toMutableMap()
        val targetKeys: List<String> = if (edit.layerIds != null) {
            edit.layerIds.flatMap { overrideKeysForLayer(document, it) }.distinct()
        } else {
            (document.scene.meshes.map { it.id } + document.source.layers.map { it.id.raw }).distinct()
        }
        for (key in targetKeys) {
            val cur = overrides[key] ?: AtlasIslandOverride()
            val updated = cur.copy(shaped = edit.byMesh)
            if (updated.isDefault) overrides.remove(key) else overrides[key] = updated
        }
        val repackIds = edit.layerIds?.let { islandIdsForLayers(document, it, baselinePlan) }
        val nextAtlas = resolveAtlasState(
            document = document,
            config = config,
            mode = AtlasMode.MANUAL,
            overrides = overrides,
            keepExistingPlan = keepExisting,
            repackOnlyIds = repackIds,
            existingPlanOverride = baselinePlan,
            checkCancelled = checkCancelled,
        )
        val plan = nextAtlas.plan
        if (plan != null && (plan.pages.size > config.maxPages || plan.lockedConflicts.isNotEmpty())) {
            throw IllegalArgumentException(
                "The textures do not fit the atlas budget even at the smallest scale; raise the page size or page count",
            )
        }
        return document.withAtlas(nextAtlas)
    }

    private fun takeOver(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        edit: WorkspaceTextureEdit.TakeOver,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument {
        checkCancelled()
        val config = document.atlas.config
        val nextSettings = if (WorkspaceSettingsCodec.ATLAS in document.settings) document.settings
            else JsonObject(document.settings + (WorkspaceSettingsCodec.ATLAS to WorkspaceSettingsCodec.encodeAtlasConfig(config)))
        val nextMode = if (edit.auto) AtlasMode.AUTO else AtlasMode.MANUAL
        val overrides = document.atlas.overrides.toMutableMap()
        val targetKeys = (document.scene.meshes.map { it.id } + document.source.layers.map { it.id.raw }).distinct()
        for (key in targetKeys) {
            val cur = overrides[key] ?: AtlasIslandOverride()
            val updated = cur.copy(shaped = edit.byMesh)
            if (updated.isDefault) overrides.remove(key) else overrides[key] = updated
        }
        val budgeted = document.copy(settings = nextSettings)
        val nextAtlas = resolveAtlasState(
            document = budgeted,
            config = config,
            mode = nextMode,
            overrides = overrides,
            keepExistingPlan = false,
            checkCancelled = checkCancelled,
        )
        return budgeted.withAtlas(nextAtlas)
    }

    private fun resolveAtlasState(
        document: WorkspaceDocument,
        config: AtlasPackConfig,
        mode: AtlasMode,
        overrides: Map<String, AtlasIslandOverride>,
        keepExistingPlan: Boolean,
        repackOnlyIds: Set<String>? = null,
        existingPlanOverride: AtlasLayoutPlan? = null,
        checkCancelled: () -> Unit = {},
    ): AtlasState {
        checkCancelled()
        if (document.scene.meshes.isEmpty()) {
            return AtlasState(mode = mode, config = config, overrides = overrides, plan = document.atlas.plan?.copy(mode = mode, config = config))
        }
        val existingPlan = if (keepExistingPlan) existingPlanOverride ?: document.atlas.plan else null
        val solved = AtlasEngine.solve(
            assets = document.assets,
            meshes = document.scene.meshes,
            config = config,
            mode = mode,
            overrides = overrides,
            existingPlan = existingPlan,
            repackOnlyIds = repackOnlyIds,
            checkCancelled = checkCancelled,
        ).first
        return AtlasState(mode = mode, config = config, overrides = overrides, plan = solved)
    }

    fun decodePng(bytes: ByteArray, checkCancelled: () -> Unit = {}): LayerRaster {
        require(bytes.size in 1..MAX_PNG_BYTES) { "PNG must hold 1 byte to 64 MiB" }
        val codec = FormatRegistry.detect(bytes, "image.png") as? RasterCodec
        require(codec?.kind == FileKind.Png && bytes.size >= 24 && bytes.copyOfRange(12, 16).decodeToString() == "IHDR") {
            "png_base64 is not a PNG image"
        }
        val width = ByteBuffer.wrap(bytes).getInt(16).toLong()
        val height = ByteBuffer.wrap(bytes).getInt(20).toLong()
        require(width > 0 && height > 0 && width * height <= MAX_PIXELS) { "Image exceeds 16 megapixels" }
        checkCancelled()
        val image = requireNotNull(codec).read(bytes)
        checkCancelled()
        return LayerRaster(image.width, image.height, image.rgba)
    }

    fun decodeFile(path: Path, checkCancelled: () -> Unit): LayerRaster {
        val image = LayerImport.decodeRasterFile(path.toFile(), checkCancelled)
        return LayerRaster(image.width, image.height, image.rgba)
    }
}

/** Triangle projection helper for UI atlas overlay inspection. */
object WorkspaceAtlasFootprints {
    fun trianglesForLayer(model: RigPreviewModel, id: String): List<FloatArray> {
        val atlas = model.atlas
        val out = ArrayList<FloatArray>()
        for (drawable in model.rig.puppet.drawables) {
            val mesh = drawable.mesh ?: continue
            val layerId = model.rig.layerIdByDrawableId[drawable.id.raw] ?: continue
            if (layerId != id) continue
            val indices = mesh.indices
            if (indices.size < 3) continue
            val at = atlas.placementByLayerId[layerId] ?: continue
            val page = atlas.pages.getOrNull(at.page) ?: continue
            val uv = mesh.uvs
            for (t in 0 until indices.size - 2 step 3) {
                out += FloatArray(6) { k ->
                    val vertex = indices[t + k / 2]
                    at.toRaster(uv[vertex * 2] * page.width, uv[vertex * 2 + 1] * page.height)[k % 2]
                }
            }
        }
        return out
    }
}
