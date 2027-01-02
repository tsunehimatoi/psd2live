/** Texture edit command models, read-only atlas views, collision rules, and triangle projection helpers. */
package io.github.psd2live.application.atlas

import io.github.psd2live.application.WorkspaceCapture
import io.github.psd2live.application.meshWithoutSource
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.canvasRect
import io.github.psd2live.document.displayedRect
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.rig.model.meshesAtRestOnCanvasRig
import io.github.psd2live.util.PresentationOrigin
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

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
            "${String.format(Locale.ROOT, "%.0f", least * 100)}%) to fit the page."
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
            0f, 180f -> ceil(sw).toInt().coerceAtLeast(1) to ceil(sh).toInt().coerceAtLeast(1)
            90f, -90f -> ceil(sh).toInt().coerceAtLeast(1) to ceil(sw).toInt().coerceAtLeast(1)
            else -> {
                val rad = Math.toRadians(norm.toDouble())
                val c = abs(cos(rad)).toFloat()
                val s = abs(sin(rad)).toFloat()
                ceil(sw * c + sh * s).toInt().coerceAtLeast(1) to
                    ceil(sw * s + sh * c).toInt().coerceAtLeast(1)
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

    fun presentationOrigin(preview: RigPreviewModel): PresentationOrigin? =
        if (preview === capture.model) PresentationOrigin(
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
            ?: return meshTexture(layerId) ?: throw IllegalArgumentException("Layer not found: $layerId")
        return texture(layerId, layer.name, layer.displayedRect() ?: layer.canvasRect(), layer.bounds, layer.raster.width, layer.raster.height)
    }

    /** The texture of a mesh no layer stands for: its part of an atlas page, over the canvas the mesh covers at rest. */
    private fun meshTexture(layerId: String): WorkspaceLayerTexture? = model.meshWithoutSource(layerId)?.let { mesh ->
        val frame = Cmo3ModelImport.meshFrame(model, mesh, meshesAtRestOnCanvasRig(model.rig.puppet))
        texture(layerId, mesh.name, LayerCanvasRect.of(frame.bounds), frame.bounds, frame.width, frame.height)
    }

    private fun texture(layerId: String, name: String, shown: LayerCanvasRect, bounds: LayerBounds, rasterWidth: Int, rasterHeight: Int): WorkspaceLayerTexture {
        val space = LayerSpace(shown.left, shown.top, shown.width, shown.height, rasterWidth, rasterHeight)
        return WorkspaceLayerTexture(
            layerId = layerId,
            name = name,
            canvasRect = shown,
            bounds = bounds,
            rasterWidth = rasterWidth,
            rasterHeight = rasterHeight,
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
        val db = image.raster.dataBuffer as? DataBufferInt
        val isIntArgb = db != null && db.numBanks == 1 &&
            (image.type == BufferedImage.TYPE_INT_ARGB || image.type == BufferedImage.TYPE_INT_ARGB_PRE) &&
            image.raster.sampleModelTranslateX == 0 && image.raster.sampleModelTranslateY == 0 &&
            db.data.size >= srcW * srcH
        val isPremul = isIntArgb && image.type == BufferedImage.TYPE_INT_ARGB_PRE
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

    private val layersById: Map<String, ClassifiedLayer> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        model.analysis.layers.associateBy { it.source.id.raw }
    }

    /** Resident baked image of [page] when already decoded in memory (never forces lazy external PNG decode). */
    fun pageImage(page: Int): BufferedImage? =
        model.atlas.pages.getOrNull(page)?.takeIf { it.hasDecodedImage }?.image

    /** Exact match against [other] without relying on alias key counts in [PackedAtlas.placementByLayerId]. */
    fun matchesAtlas(other: PackedAtlas?): Boolean {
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
