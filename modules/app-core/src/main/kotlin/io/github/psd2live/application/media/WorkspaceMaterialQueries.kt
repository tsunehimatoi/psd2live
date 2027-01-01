/**
 * Read-only queries over the workspace [io.github.psd2live.document.asset.AssetPool]:
 * listing, details, reference counts, PNG/preview rendering, and PSD folder export.
 */
package io.github.psd2live.application

import io.github.psd2live.core.PreviewRenderer
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.project.WorkspaceSourceGroup
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceGroup
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.ImageAsset
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Reading the authoritative [AssetPool] of one captured document: listing, details, previews and PSD export. */
object WorkspaceMaterialQueries {
    fun item(item: ImageAsset, references: Int): JsonObject = buildJsonObject {
        put("id", item.id.raw); put("name", item.name); item.folderId?.let { put("folder_id", it) }
        put("kind", item.kind.name.lowercase()); put("width", item.width); put("height", item.height)
        put("origin", item.origin.name.lowercase())
        put("read_only", item.isReadOnly)
        putJsonArray("tags") { item.tags.sorted().forEach { add(JsonPrimitive(it)) } }
        item.defaultPlacement?.let { rect -> putJsonArray("placement") { listOf(rect.left, rect.top, rect.width, rect.height).forEach { add(JsonPrimitive(it)) } } }
        put("references", references)
        if (item.defaultReference) put("reference", true)
    }

    fun folder(folder: AssetFolder, pool: AssetPool): JsonObject = buildJsonObject {
        put("id", folder.id); put("name", folder.name); folder.parentId?.let { put("parent_id", it) }
        if (folder.origin.isNotEmpty()) put("origin", folder.origin)
        putJsonArray("tags") { folder.tags.sorted().forEach { add(JsonPrimitive(it)) } }
        put("folders", pool.folders.count { it.parentId == folder.id }); put("items", pool.assets.count { it.folderId == folder.id })
    }

    /** Active non-deleted layer IDs referencing each raw asset ID. */
    fun references(state: WorkspaceLayoutState): Map<String, List<String>> {
        val present = state.layers.mapTo(HashSet()) { it.id.raw }
        return state.layerAssetIds.filterKeys { it in present }.entries.groupBy({ it.value.raw }, { it.key })
    }

    /**
     * Exact reference count for [assetId] across active layers, unlayered ArtMeshes, reference overlays,
     * and HD-derived assets (`hdOriginalAssetId`), backed by [io.github.psd2live.application.asset.AssetReferenceGraph].
     */
    fun referenceCount(state: WorkspaceLayoutState, assetId: AssetId): Int {
        state.assetReferenceCounts?.get(assetId.raw)?.let { return it }
        val present = state.layers.mapTo(HashSet()) { it.id.raw }
        val layerCount = state.layerAssetIds.count { (lid, aid) -> lid in present && aid == assetId }
        val refCount = state.references.count { it.assetId == assetId }
        val hdCount = state.assets.assets.count { it.id != assetId && it.hdOriginalAssetId == assetId }
        return layerCount + refCount + hdCount
    }

    /** Whether [item] is an unreferenced user asset (read-only `MODIFIER_DERIVED` assets are never marked unused). */
    fun isUnused(state: WorkspaceLayoutState, item: ImageAsset): Boolean {
        if (item.origin == AssetOrigin.MODIFIER_DERIVED) return false
        return referenceCount(state, item.id) == 0
    }

    fun list(state: WorkspaceLayoutState, request: JsonObject): JsonObject {
        val pool = state.assets
        val folderId = request["folder_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        if (folderId != null) requireNotNull(pool.folder(folderId)) { "Material folder not found: $folderId" }
        val recursive = request["recursive"]?.jsonPrimitive?.boolean ?: false
        val query = request["query"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        val kind = request["kind"]?.jsonPrimitive?.content
        val unused = request["unused"]?.jsonPrimitive?.boolean ?: false
        val scope = if (folderId == null) null else pool.subtree(folderId)
        fun inScope(parent: String?) = if (recursive) scope == null || parent in scope else parent == folderId
        fun matches(name: String, tags: Set<String>) = query == null || name.contains(query, ignoreCase = true) ||
            tags.any { it.equals(query, ignoreCase = true) }
        val folders = pool.folders.filter { inScope(it.parentId) && matches(it.name, it.tags) && kind == null && !unused }
        val items = pool.assets.filter {
            inScope(it.folderId) && matches(it.name, it.tags + pool.ancestry(it.folderId).flatMap { f -> f.tags }) &&
                (kind == null || it.kind.name.equals(kind, ignoreCase = true)) && (!unused || isUnused(state, it))
        }
        val offset = request["offset"]?.jsonPrimitive?.int ?: 0
        val limit = request["limit"]?.jsonPrimitive?.int ?: 64
        require(offset >= 0 && limit >= 1) { "offset must be at least 0 and limit at least 1" }
        val rows = folders.map { folder(it, pool) } + items.map { item(it, referenceCount(state, it.id)) }
        return buildJsonObject {
            folderId?.let { put("folder_id", it) }
            putJsonArray("path") { pool.ancestry(folderId).reversed().forEach { add(buildJsonObject { put("id", it.id); put("name", it.name) }) } }
            put("total", rows.size)
            state.reference?.let { reference -> putJsonObject("reference") {
                put("material_id", reference.assetId.raw)
                putJsonArray("rect") { reference.rect.let { listOf(it.left, it.top, it.width, it.height) }.forEach { add(JsonPrimitive(it)) } }
                put("opacity", reference.opacity); put("visible", reference.visible)
            } }
            if (state.references.isNotEmpty()) putJsonArray("references") {
                for (reference in state.references) add(buildJsonObject {
                    put("id", reference.id); put("material_id", reference.assetId.raw)
                    putJsonArray("rect") { reference.rect.let { listOf(it.left, it.top, it.width, it.height) }.forEach { add(JsonPrimitive(it)) } }
                    put("opacity", reference.opacity); put("visible", reference.visible); put("rotation", reference.rotation)
                    put("locked", reference.locked); put("under", reference.under)
                })
            }
            put("folders", JsonArray(rows.take(folders.size).drop(offset).take(limit)))
            val itemRows = rows.drop(folders.size)
            val itemOffset = (offset - folders.size).coerceAtLeast(0)
            val itemLimit = (limit - (folders.size - offset).coerceAtLeast(0).coerceAtMost(limit)).coerceAtLeast(0)
            put("items", JsonArray(itemRows.drop(itemOffset).take(itemLimit)))
            if (offset.toLong() + limit < rows.size) put("next", offset + limit)
        }
    }

    fun get(state: WorkspaceLayoutState, id: String, includeSvg: Boolean = false): JsonObject {
        val pool = state.assets
        val references = references(state)
        pool.asset(id)?.let { item ->
            return JsonObject(item(item, referenceCount(state, item.id)) + buildJsonObject {
                put("type", "item")
                putJsonArray("layers") { references[id].orEmpty().sorted().forEach { add(JsonPrimitive(it)) } }
                putJsonArray("folder_path") { pool.path(item.folderId).forEach { add(JsonPrimitive(it)) } }
                if (item.kind == AssetKind.VECTOR) {
                    val svg = requireNotNull(item.svg)
                    put("vector_size", JsonArray(WorkspaceMaterialFiles.svgSize(svg).toList().map(::JsonPrimitive)))
                    putJsonArray("svg_parts") {
                        WorkspaceVectorSplit.inspectParts(svg).forEach { part ->
                            add(buildJsonObject {
                                put("index", part.index)
                                part.id?.let { put("id", it) }
                                put("tag", part.tag)
                                put("name", part.name)
                                put("child_count", part.childCount)
                            })
                        }
                    }
                }
                if (includeSvg) item.svg?.let { put("svg", it) }
            })
        }
        val folder = pool.folder(id) ?: throw IllegalArgumentException("Material not found: $id")
        return JsonObject(folder(folder, pool) + buildJsonObject {
            put("type", "folder")
            putJsonArray("folder_path") { pool.path(folder.id).forEach { add(JsonPrimitive(it)) } }
        })
    }

    fun layers(pool: AssetPool, folderId: String, canvasWidth: Int, canvasHeight: Int): SourceArt {
        val folders = pool.subtree(folderId)
        val items = pool.assets.filter { it.folderId in folders }
        require(items.isNotEmpty()) { "The folder holds no material: $folderId" }
        val root = pool.path(folderId).size
        var cursor = 0f
        val placed = items.map { item ->
            val rect = item.defaultPlacement ?: LayerCanvasRect(cursor, 0f, item.width.toFloat(), item.height.toFloat()).also { cursor += it.width }
            item to rect
        }
        val width = maxOf(canvasWidth, ceil(placed.maxOf { it.second.right }.toDouble()).toInt())
        val height = maxOf(canvasHeight, ceil(placed.maxOf { it.second.bottom }.toDouble()).toInt())
        val groups = LinkedHashMap<String, SourceGroup>()
        val layers = placed.mapIndexed { index, (item, rect) ->
            val path = pool.path(item.folderId).drop(root)
            for (depth in 1..path.size) {
                val prefix = path.take(depth).joinToString("/")
                if (prefix !in groups) {
                    groups[prefix] = WorkspaceSourceGroup(prefix, path[depth - 1], true, 1f, false, LayerBlend.Normal, true)
                }
            }
            val bounds = WorkspaceMaterialEdits.enclosing(rect)
            WorkspaceSourceLayer(LayerId(item.id.raw), item.name, path.joinToString("/"), SourceLayerKind.Raster, item.visible, placed.lastIndex - index,
                bounds, item.opacity, false, LayerBlend.Normal, ChannelMask.ALL, item.raster, null, null, false,
                rect = rect.takeUnless { it == LayerCanvasRect.of(bounds) })
        }
        return WorkspaceSourceArt(width, height, layers, groups.values.toList())
    }

    fun preview(state: WorkspaceLayoutState, id: String, size: Int): Pair<JsonObject, ByteArray> {
        require(size in 16..4096) { "size must be 16..4096" }
        val pool = state.assets
        val image: BufferedImage = pool.asset(id)?.let { val r = it.raster; PreviewRenderer.rasterImage(r.width, r.height, r.rgba) }
            ?: pool.folder(id)?.let { PreviewRenderer.composite(layers(pool, id, 1, 1).let { art -> cropped(art) }) }
            ?: throw IllegalArgumentException("Material not found: $id")
        val scale = minOf(1.0, size.toDouble() / maxOf(image.width, image.height))
        val width = (image.width * scale).roundToInt().coerceAtLeast(1); val height = (image.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = if (scale == 1.0) image else BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { out ->
            val g = out.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(image, 0, 0, width, height, null); g.dispose()
        }
        val png = ByteArrayOutputStream().use { out -> javax.imageio.ImageIO.write(scaled, "png", out); out.toByteArray() }
        return buildJsonObject { put("id", id); put("width", width); put("height", height) } to png
    }

    fun png(state: WorkspaceLayoutState, id: String): Triple<ByteArray, Int, Int> {
        val item = state.assets.asset(id) ?: throw IllegalArgumentException("Material item not found: $id")
        item.pixels.encodedPngOrNull()?.let { return Triple(it, item.width, item.height) }
        val r = item.raster
        val image = PreviewRenderer.rasterImage(r.width, r.height, r.rgba)
        return Triple(ByteArrayOutputStream().use { out -> javax.imageio.ImageIO.write(image, "png", out); out.toByteArray() }, r.width, r.height)
    }

    private fun cropped(art: SourceArt): SourceArt {
        val left = art.layers.minOf { it.bounds.left }; val top = art.layers.minOf { it.bounds.top }
        val right = art.layers.maxOf { it.bounds.left + it.bounds.width }; val bottom = art.layers.maxOf { it.bounds.top + it.bounds.height }
        return WorkspaceSourceArt(right - left, bottom - top, art.layers.map { layer ->
            (WorkspaceSourceLayer.copyOf(layer, layer.order) as WorkspaceSourceLayer).let { copy ->
                copy.copy(bounds = LayerBounds(layer.bounds.left - left, layer.bounds.top - top, layer.bounds.width, layer.bounds.height),
                    rect = copy.rect?.let { LayerCanvasRect(it.left - left, it.top - top, it.width, it.height) })
            }
        }, art.groups)
    }

    fun psd(state: WorkspaceLayoutState, id: String): Pair<ByteArray, Int> {
        val pool = state.assets
        requireNotNull(pool.folder(id)) { "Material folder not found: $id" }
        val art = layers(pool, id, state.canvasWidth, state.canvasHeight)
        val ordered = art.layers.sortedByDescending { it.order }
        return io.github.psd2live.codec.psd.PsdWriter.write(art.widthPx, art.heightPx, ordered, art.groups, fitToBounds = true) to ordered.size
    }
}
