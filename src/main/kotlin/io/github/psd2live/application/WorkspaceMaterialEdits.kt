package io.github.psd2live.application

import io.github.psd2live.application.asset.AssetReferenceGraph
import io.github.psd2live.core.import.LayerSizeBudget
import io.github.psd2live.core.LayerTags
import io.github.psd2live.core.RigHitAreas
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StableIds
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.PartRole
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
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.asset.SceneLayerRole
import io.github.psd2live.document.displayedRect
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceSourceGroup
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Authoritative operations over [WorkspaceDocument.assets] (`AssetPool`) and asset-backed canvas placements.
 *
 * Single Source of Truth:
 * - Every pixel buffer lives once in [WorkspaceDocument.assets].
 * - Placing an asset appends a lightweight [SceneLayerRecord] holding its [AssetId] with zero pixel duplication.
 * - Sharing vs. uniqueness is always explicit: [makeUnique] clones an asset on explicit request; no edit silently forks.
 */
internal object WorkspaceMaterialEdits {
    const val ADD = "material_add"
    const val FOLDER = "material_folder_create"
    const val MOVE = "material_move"
    const val RENAME = "material_rename"
    const val DELETE = "material_delete"
    const val TAG = "material_tag"
    const val RESOLUTION = "material_set_resolution"
    const val PLACE = "layer_place"
    const val UNLINK = "material_unlink"
    const val REFERENCE = "layout_set_reference"
    const val CROP = "material_crop"
    const val MARK_REFERENCE = "material_mark_reference"
    const val ADD_REFERENCE = "layout_add_reference"
    const val ORDER_REFERENCE = "layout_order_reference"
    const val FORK = "material_fork"
    const val MAKE_UNIQUE = "asset_make_unique"
    const val PURGE_UNUSED = "asset_purge_unused"
    const val ADOPT = "material_adopt_layers"
    const val LAYERS_FOLDER = "Layers"

    val supported = setOf(
        ADD, FOLDER, MOVE, RENAME, DELETE, TAG, RESOLUTION, PLACE, UNLINK, FORK, MAKE_UNIQUE, PURGE_UNUSED, ADOPT,
        REFERENCE, ADD_REFERENCE, ORDER_REFERENCE, WorkspaceReferenceModes.OP, WorkspaceReferenceOpacity.OP,
        CROP, MARK_REFERENCE,
    ) + WorkspaceMaterialPixels.supported + WorkspaceDrawingEdits.supported + WorkspaceMaterialPeel.supported + WorkspaceHdVector.edits

    const val MAX_NAME = 128

    fun targetedPlacement(edit: WorkspaceDocumentOperation): Boolean = edit.operation == PLACE &&
        listOf("parent_deformer_id", "anchor_layer_id").any { edit.request[it]?.jsonPrimitive?.contentOrNull != null }

    fun apply(
        operation: WorkspaceDocumentOperation,
        document: WorkspaceDocument,
        model: RigPreviewModel,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): WorkspaceDocument {
        val request = operation.request
        if (operation.operation in WorkspaceHdVector.edits)
            return WorkspaceHdVector.apply(operation, document, model, work)
        if (operation.operation in WorkspaceMaterialPixels.supported) return WorkspaceMaterialPixels.apply(operation, document, model, work)
        if (operation.operation in WorkspaceDrawingEdits.supported) return WorkspaceDrawingEdits.apply(operation, document, model, work)
        if (operation.operation in WorkspaceMaterialPeel.supported) return WorkspaceMaterialPeel.apply(operation, document, work)
        fun text(key: String) = request.getValue(key).jsonPrimitive.content
        fun optional(key: String) = request[key]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        fun strings(key: String) = request[key]?.jsonArray?.map { it.jsonPrimitive.content }
        return when (operation.operation) {
            ADD -> {
                val paths = request.getValue("paths").jsonArray.map { java.nio.file.Path.of(it.jsonPrimitive.content) }
                val entries = WorkspaceMaterialFiles.read(paths, work::checkpoint)
                add(document, entries, optional("folder_id")).let { added ->
                    if (request["as_reference"]?.jsonPrimitive?.boolean != true) added else {
                        val first = added.assets.assets.drop(document.assets.assets.size).firstOrNull()
                            ?: throw IllegalArgumentException("Nothing was imported to use as the reference image")
                        addReference(added, buildJsonObject {
                            put("material_id", first.id.raw)
                            if (request["reference_under"]?.jsonPrimitive?.boolean == true) put("under", true)
                        })
                    }
                }
            }
            FOLDER -> createFolder(document, text("name"), optional("parent_id"), optional("id"))
            MOVE -> move(document, strings("ids").orEmpty(), optional("folder_id"))
            RENAME -> rename(document, text("id"), text("name"))
            DELETE -> delete(document, model, strings("ids").orEmpty(), cascade = request["cascade"]?.jsonPrimitive?.boolean ?: false)
            TAG -> tag(document, strings("ids").orEmpty(), strings("set"), strings("add").orEmpty(), strings("remove").orEmpty())
            UNLINK, FORK, MAKE_UNIQUE -> makeUnique(document, strings("layer_ids").orEmpty())
            PURGE_UNUSED -> purgeUnused(document, model)
            ADOPT -> document.withIngestedAssets(AssetOrigin.USER_IMPORT, LAYERS_FOLDER)
            RESOLUTION -> resolution(document, model, text("id"), request["width"]?.jsonPrimitive?.intOrNull,
                request["height"]?.jsonPrimitive?.intOrNull, request["density"]?.jsonPrimitive?.floatOrNull)
            PLACE -> place(document, model, text("material_id"), request["rect"]?.jsonObject?.let(::rect),
                request["at"]?.jsonArray?.map { it.jsonPrimitive.float }?.also { require(it.size == 2) { "at takes [x, y]" } },
                optional("layer_id"), request["reference"]?.jsonPrimitive?.boolean).let { placed ->
                    val parent = optional("parent_deformer_id")
                    val anchor = optional("anchor_layer_id")
                    if (parent == null && anchor == null) placed else
                        placeInHierarchy(placed, document.source.layers.size, model, parent, anchor,
                            request["in_front"]?.jsonPrimitive?.boolean ?: true, work::checkpoint)
                }
            REFERENCE -> reference(document, request)
            ADD_REFERENCE -> addReference(document, request)
            WorkspaceReferenceOpacity.OP -> WorkspaceReferenceOpacity.apply(document, model, request)
            WorkspaceReferenceModes.OP -> WorkspaceReferenceModes.apply(document, model, request)
            ORDER_REFERENCE -> orderReference(document, text("id"), request.getValue("index").jsonPrimitive.int)
            MARK_REFERENCE -> markReference(document, strings("ids").orEmpty(), request.getValue("reference").jsonPrimitive.boolean)
            CROP -> crop(document, text("id"), request["rect"]?.jsonObject?.let(::rect), request["canvas_rect"]?.jsonObject?.let(::rect),
                optional("name"), optional("new_id"), if ("folder_id" in request) optional("folder_id") else null, "folder_id" in request)
            else -> throw IllegalArgumentException("Not a material edit: ${operation.operation}")
        }
    }

    private fun rect(value: JsonObject) = LayerCanvasRect(
        value.getValue("left").jsonPrimitive.float,
        value.getValue("top").jsonPrimitive.float,
        value.getValue("width").jsonPrimitive.float,
        value.getValue("height").jsonPrimitive.float,
    )

    private fun requireName(name: String): String = name.trim().also {
        require(it.isNotEmpty() && it.length <= MAX_NAME && it.none(Char::isISOControl)) { "A name must be 1-$MAX_NAME printable characters" }
    }

    private fun requireFolder(pool: AssetPool, id: String?) {
        if (id != null) {
            val folder = requireNotNull(pool.folder(id)) { "Material folder not found: $id" }
            require(!folder.systemReadOnly) { "System folder is read-only: ${folder.name}" }
        }
    }

    private fun taken(pool: AssetPool): (String) -> Boolean {
        val ids = pool.folders.mapTo(HashSet()) { it.id } + pool.assets.map { it.id.raw }
        return { it in ids }
    }

    /** [entries] added under [folderId], each under its folder path, the folders made as needed. */
    fun add(
        document: WorkspaceDocument,
        entries: List<WorkspaceMaterialFiles.Entry>,
        folderId: String?,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument = addEntries(document, entries, folderId, checkCancelled).first

    internal fun addEntries(
        document: WorkspaceDocument,
        entries: List<WorkspaceMaterialFiles.Entry>,
        folderId: String?,
        checkCancelled: () -> Unit = {},
        originOverride: AssetOrigin? = null,
    ): Pair<WorkspaceDocument, List<AssetId>> {
        val pool = document.assets
        requireFolder(pool, folderId)
        val folders = ArrayList(pool.folders)
        val assets = ArrayList(pool.assets)
        val ids = HashSet<String>().apply { folders.mapTo(this) { it.id }; assets.mapTo(this) { it.id.raw } }
        fun folderFor(entry: WorkspaceMaterialFiles.Entry): String? {
            var parent = folderId
            for ((index, name) in entry.folder.withIndex()) {
                val existing = folders.firstOrNull { it.parentId == parent && it.name == name }
                parent = existing?.id ?: StableIds.fresh(StableIds.stem("folder_", parent, name)) { it in ids }.also { id ->
                    ids += id
                    folders += AssetFolder(id, requireName(name), parent, origin = if (index == entry.fileFolder) entry.origin.substringBefore('#') else "")
                }
            }
            return parent
        }
        if (entries.size >= 8) {
            val caller = Thread.currentThread()
            entries.parallelStream().forEach { entry ->
                if (!caller.isInterrupted) WorkspaceRevisions.rasterDigest(entry.raster.rgba)
            }
        }
        val addedIds = entries.map { entry ->
            checkCancelled()
            val folder = folderFor(entry)
            val digest = WorkspaceRevisions.rasterDigest(entry.raster.rgba)
            val name = requireName(entry.name)
            val raster = entry.svg?.let { WorkspaceVectorDrawing.render(it, document.layout.drawingKit, entry.raster.width, entry.raster.height) } ?: entry.raster
            val pixels = if (entry.svg == null && entry.pixels != null) entry.pixels else DirectRasterPixelData(raster)
            val origin = originOverride ?: entry.assetOrigin
            val stem = StableIds.stem("mat_", folder, entry.name, digest, entry.origin)
            val id = AssetId(StableIds.fresh(stem) { it in ids })
            ids += id.raw
            assets += ImageAsset(
                id = id,
                name = name,
                folderId = folder,
                kind = entry.kind,
                origin = origin,
                pixels = pixels,
                svg = entry.svg,
                defaultPlacement = entry.placement,
                placementWidth = entry.placementWidth,
                placementHeight = entry.placementHeight,
                tags = entry.tags,
                sourceUri = entry.origin,
                opacity = entry.opacity,
                visible = entry.visible,
                defaultReference = entry.reference,
            )
            id
        }
        return document.withAssets(AssetPool(folders, assets)) to addedIds
    }

    /**
     * Ingests [document]'s source layers into [WorkspaceDocument.assets] under [folderName] and rebinds [document.source]
     * as an [AssetBackedSourceArt] sharing the exact same pixel buffers (zero pixel copy).
     */
    fun addLinked(
        document: WorkspaceDocument,
        fileName: String,
        folderName: String = fileName.substringBeforeLast('.').ifEmpty { fileName },
        checkCancelled: () -> Unit = {},
        only: Set<String>? = null,
        origin: AssetOrigin = AssetOrigin.PSD_LAYER,
        existingLayerAssetIds: Map<String, AssetId> = document.layerAssetIds(),
    ): WorkspaceDocument {
        val layers = document.source.layers.filter { it.raster.width > 0 && it.raster.height > 0 && (only == null || it.id.raw in only) }
        if (layers.isEmpty()) return document
        val art = if (only == null) document.source
            else io.github.psd2live.document.WorkspaceSourceArt(document.source.widthPx, document.source.heightPx, layers, document.source.groups)
        val entries = WorkspaceMaterialFiles.layered(art, listOf(WorkspaceMaterialFiles.name(folderName, "source")), fileName, checkCancelled, origin)
            .mapIndexed { index, entry -> entry.copy(fileFolder = 0, reference = layers.getOrNull(index)?.id?.raw in document.layout.referenceLayerIds) }
        val (added, assetIds) = addEntries(document, entries, null, checkCancelled, originOverride = origin)
        val mapping = existingLayerAssetIds + added.layerAssetIds() + layers.map { it.id.raw }.zip(assetIds)
        val (pool, backed) = AssetPoolBuilder.rebind(
            source = added.source,
            pool = added.assets,
            layerAssetIds = mapping,
            origin = origin,
            folderName = folderName,
            sourceUri = fileName,
            referenceLayerIds = added.layout.referenceLayerIds,
        )
        return added.copy(source = backed, assets = pool)
    }

    /**
     * Ingests [entries] (matching [document]'s present non-empty layers in order, e.g. from a Layout manifest) into
     * [WorkspaceDocument.assets] and binds [document.source] directly onto those [ImageAsset] entries.
     */
    fun addLinkedEntries(
        document: WorkspaceDocument,
        entries: List<WorkspaceMaterialFiles.Entry>,
        checkCancelled: () -> Unit = {},
    ): WorkspaceDocument {
        val layers = document.source.layers.filter { it.raster.width > 0 && it.raster.height > 0 }
        if (layers.isEmpty() || entries.isEmpty()) return document
        require(layers.size == entries.size) { "Expected ${layers.size} material entries, got ${entries.size}" }
        val (added, assetIds) = addEntries(document, entries, null, checkCancelled)
        val mapping = added.layerAssetIds() + layers.map { it.id.raw }.zip(assetIds)
        val (pool, backed) = AssetPoolBuilder.rebind(
            source = added.source,
            pool = added.assets,
            layerAssetIds = mapping,
            referenceLayerIds = added.layout.referenceLayerIds,
        )
        return added.copy(source = backed, assets = pool)
    }

    /**
     * Explicit `asset_make_unique` / `material_fork`: clones the shared [ImageAsset] for each layer in [layerIds]
     * and rebinds only that layer to the newly allocated asset. Single-owner layers stay untouched; unbacked layers
     * are ingested cleanly.
     */
    fun makeUnique(document: WorkspaceDocument, layerIds: Collection<String>): WorkspaceDocument {
        val ids = layerIds.toSet()
        if (ids.isEmpty()) return document
        var next = document
        for (layerId in ids) {
            val layer = next.source.layers.singleOrNull { it.id.raw == layerId }
                ?: throw IllegalArgumentException("Layer not found: $layerId")
            val currentAssetId = next.assetIdOfLayer(layerId)
            val currentAsset = currentAssetId?.let(next.assets::asset)
            if (currentAsset == null) {
                next = addLinked(next, LAYERS_FOLDER, LAYERS_FOLDER, only = setOf(layerId), origin = AssetOrigin.USER_IMPORT)
                continue
            }
            val graph = AssetReferenceGraph.build(next)
            val usages = graph.usagesOf(currentAsset.id)
            if (!usages.isShared) continue
            val isTaken = taken(next.assets)
            val newId = AssetId(StableIds.fresh(StableIds.stem("mat_", currentAsset.id.raw, layerId)) { isTaken(it) })
            val copy = currentAsset.copy(
                id = newId,
                pixels = DirectRasterPixelData(layer.raster),
                defaultPlacement = layer.displayedRect() ?: currentAsset.defaultPlacement,
            )
            val nextPool = next.assets.insertAssetAfter(currentAsset.id, copy)
            next = next.withAssets(nextPool).rebindLayerAsset(layerId, newId)
        }
        return next
    }

    /** Removes every unreferenced user asset from [WorkspaceDocument.assets] in one undoable edit. */
    fun purgeUnused(document: WorkspaceDocument, model: RigPreviewModel? = null): WorkspaceDocument {
        val unusedIds = AssetReferenceGraph.build(document, model).unusedAssets().mapTo(HashSet()) { it.id }
        if (unusedIds.isEmpty()) return document
        return document.withAssets(document.assets.removeAssets(unusedIds))
    }

    fun createFolder(document: WorkspaceDocument, name: String, parentId: String?, id: String?): WorkspaceDocument {
        val pool = document.assets
        requireFolder(pool, parentId)
        val folderId = id?.also { require(!taken(pool)(it) && it.matches(Regex("[A-Za-z0-9_.:-]{1,64}"))) { "Folder id is taken or invalid: $it" } }
            ?: StableIds.fresh(StableIds.stem("folder_", parentId, name)) { taken(pool)(it) }
        return document.withAssets(pool.putFolder(AssetFolder(folderId, requireName(name), parentId)))
    }

    fun move(document: WorkspaceDocument, ids: List<String>, folderId: String?): WorkspaceDocument {
        require(ids.size in 1..1024 && ids.distinct().size == ids.size) { "Give 1..1024 distinct ids" }
        val pool = document.assets
        requireFolder(pool, folderId)
        ids.forEach { id ->
            val asset = pool.asset(id)
            val folder = pool.folder(id)
            require(asset != null || folder != null) { "Material not found: $id" }
            if (asset != null) require(!asset.isReadOnly) { "Read-only generated asset cannot be moved: $id" }
            if (folder != null) {
                require(!folder.systemReadOnly) { "System folder cannot be moved: ${folder.name}" }
                require(folderId == null || folderId !in pool.subtree(id)) { "A folder cannot move into itself" }
            }
        }
        val moving = ids.toSet()
        return document.withAssets(AssetPool(
            folders = pool.folders.map { if (it.id in moving) it.copy(parentId = folderId) else it },
            assets = pool.assets.map { if (it.id.raw in moving) it.copy(folderId = folderId) else it },
        ))
    }

    fun rename(document: WorkspaceDocument, id: String, name: String): WorkspaceDocument {
        val pool = document.assets
        val trimmed = requireName(name)
        val asset = pool.asset(id)
        if (asset != null) {
            require(!asset.isReadOnly) { "Read-only generated asset cannot be renamed: $id" }
            return document.withAssets(pool.updateAsset(asset.id) { it.copy(name = trimmed) })
        }
        val folder = pool.folder(id) ?: throw IllegalArgumentException("Material not found: $id")
        require(!folder.systemReadOnly) { "System folder cannot be renamed: ${folder.name}" }
        return document.withAssets(pool.updateFolder(id) { it.copy(name = trimmed) })
    }

    /** The present layers referencing each asset in [itemIds], mapped by raw asset ID. */
    fun references(document: WorkspaceDocument, itemIds: Set<String>): Map<String, List<String>> {
        val graph = AssetReferenceGraph.build(document)
        return itemIds.mapNotNull { id ->
            val layers = graph.layersUsing(AssetId(id))
            if (layers.isEmpty()) null else id to layers
        }.toMap()
    }

    /**
     * Deletes [ids] (assets and folders with everything inside them).
     * - When [cascade] is false (default): refuses while any active layer or reference image uses an asset.
     * - When [cascade] is true: atomically removes every referencing layer, reference image, and ArtMesh too.
     */
    fun delete(
        document: WorkspaceDocument,
        model: RigPreviewModel? = null,
        ids: List<String>,
        cascade: Boolean = false,
    ): WorkspaceDocument {
        require(ids.size in 1..1024 && ids.distinct().size == ids.size) { "Give 1..1024 distinct ids" }
        val pool = document.assets
        val folders = HashSet<String>()
        val assetIds = HashSet<AssetId>()
        for (id in ids) when {
            pool.folder(id) != null -> {
                val f = pool.folder(id)!!
                require(!f.systemReadOnly) { "System folder is read-only and cannot be deleted: ${f.name}" }
                folders += pool.subtree(id)
            }
            pool.asset(id) != null -> {
                val a = pool.asset(id)!!
                require(!a.isReadOnly) { "Read-only generated asset cannot be deleted: $id" }
                assetIds += a.id
            }
            else -> throw IllegalArgumentException("Material not found: $id")
        }
        pool.assets.filter { it.folderId in folders }.forEach { asset ->
            require(!asset.isReadOnly) { "Read-only generated asset cannot be deleted: ${asset.id.raw}" }
            assetIds += asset.id
        }
        val rawIds = assetIds.mapTo(HashSet()) { it.raw }
        val graph = AssetReferenceGraph.build(document, model)
        val blockers = graph.deletionBlockers(assetIds)
        if (!cascade) {
            document.scene.references.firstOrNull { it.assetId.raw in rawIds }?.let {
                throw IllegalArgumentException("Reference image ${it.id} shows ${it.assetId.raw}; remove or change it with layout_set_reference first")
            }
            val usageBlockers = blockers.filterValues { it.isUsed }
            require(usageBlockers.isEmpty()) {
                "Materials in use cannot be deleted; delete these references first: " +
                    usageBlockers.entries.joinToString("; ") { (item, usage) ->
                        val parts = buildList {
                            if (usage.layerIds.isNotEmpty()) add("layers ${usage.layerIds.joinToString()}")
                            if (usage.unlayeredDrawableIds.isNotEmpty()) add("meshes ${usage.unlayeredDrawableIds.joinToString()}")
                            if (usage.referenceIds.isNotEmpty()) add("references ${usage.referenceIds.joinToString()}")
                            if (usage.hdDerivedAssetIds.isNotEmpty()) add("hd derived ${usage.hdDerivedAssetIds.joinToString { it.raw }}")
                        }
                        "${item.raw} by ${parts.joinToString(", ")}"
                    }
            }
            val remainingPool = pool.removeFolders(folders).removeAssets(assetIds)
            val cleanedSource = pruneDeletedRecordsReferencing(document.source, assetIds, remainingPool)
            return document.copy(source = cleanedSource, assets = remainingPool)
        }

        // Cascade delete: delegate directly to SceneDeleteMutation.delete.
        val targets = buildList<io.github.psd2live.application.scene.SceneDeleteTarget> {
            for (aid in assetIds) add(io.github.psd2live.application.scene.SceneDeleteTarget.Asset(aid, cascade = true))
            for (fid in folders) add(io.github.psd2live.application.scene.SceneDeleteTarget.AssetFolder(fid, cascade = true))
        }
        val res = io.github.psd2live.application.scene.SceneDeleteMutation.delete(document, document.scene, targets)
        return res.document.withScene(res.scene)
    }

    /** Strips any remaining layer records referencing deleted [removedAssets] or [removedLayers] cleanly. */
    private fun pruneDeletedRecordsReferencing(
        source: io.github.psd2live.document.art.SourceArt,
        removedAssets: Set<AssetId>,
        remainingPool: AssetPool,
        removedLayers: Set<String> = emptySet(),
    ): io.github.psd2live.document.art.SourceArt {
        if (source is AssetBackedSourceArt) {
            val kept = source.records.filterNot { it.assetId in removedAssets || it.id.raw in removedLayers }
            return AssetBackedSourceArt(
                widthPx = source.widthPx,
                heightPx = source.heightPx,
                assets = remainingPool,
                records = kept,
                groups = source.groups,
                spatialMetadataByLayerId = source.spatialMetadataByLayerId.filterKeys { id -> kept.any { it.id.raw == id } },
            ).withNormalizedOrders()
        }
        if (removedLayers.isEmpty() || source.layers.none { it.id.raw in removedLayers }) return source
        val kept = source.layers.filterNot { it.id.raw in removedLayers }
        return WorkspaceSourceArt(
            source.widthPx,
            source.heightPx,
            kept.mapIndexed { idx, layer -> WorkspaceSourceLayer.copyOf(layer, kept.lastIndex - idx) },
            source.groups,
        )
    }

    fun tag(document: WorkspaceDocument, ids: List<String>, set: List<String>?, add: List<String>, remove: List<String>): WorkspaceDocument {
        require(ids.size in 1..1024 && ids.distinct().size == ids.size) { "Give 1..1024 distinct ids" }
        require(set != null || add.isNotEmpty() || remove.isNotEmpty()) { "Give set, add or remove" }
        require(set == null || (add.isEmpty() && remove.isEmpty())) { "set replaces the tags; do not combine it with add or remove" }
        fun normalized(values: List<String>) = values.map { LayerTags.normalize(it).also(LayerTags::requireValid) }.toSet()
        val replacing = set?.let(::normalized); val adding = normalized(add); val removing = normalized(remove)
        fun nextTags(tags: Set<String>): Set<String> = (replacing ?: (tags - removing + adding)).also {
            require(!(LayerTags.LEFT in it && LayerTags.RIGHT in it)) { "Tags hold left or right, not both" }
        }
        val pool = document.assets
        ids.forEach { require(pool.asset(it) != null || pool.folder(it) != null) { "Material not found: $it" } }
        val targets = ids.toSet()
        return document.withAssets(AssetPool(
            folders = pool.folders.map { if (it.id in targets) it.copy(tags = nextTags(it.tags)) else it },
            assets = pool.assets.map { if (it.id.raw in targets) it.copy(tags = nextTags(it.tags)) else it },
        ))
    }

    /** Assets [ids] - and every asset in folders among them - placed as reference layers by default ([reference] true) or not. */
    fun markReference(document: WorkspaceDocument, ids: List<String>, reference: Boolean): WorkspaceDocument {
        require(ids.size in 1..1024 && ids.distinct().size == ids.size) { "Give 1..1024 distinct ids" }
        val pool = document.assets
        val folders = HashSet<String>(); val assetIds = HashSet<String>()
        for (id in ids) when {
            pool.folder(id) != null -> folders += pool.subtree(id)
            pool.asset(id) != null -> assetIds += id
            else -> throw IllegalArgumentException("Material not found: $id")
        }
        return document.withAssets(pool.copy(assets = pool.assets.map {
            if ((it.id.raw in assetIds || it.folderId in folders) && it.defaultReference != reference) it.copy(defaultReference = reference) else it
        }))
    }

    /**
     * Vector asset [id] rendered at [width] x [height] pixels, or at [density] texture pixels per canvas unit; every
     * layer referencing it immediately reads the updated pixels from [WorkspaceDocument.assets].
     */
    fun resolution(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        id: String,
        width: Int?,
        height: Int?,
        density: Float? = null,
    ): WorkspaceDocument {
        val pool = document.assets
        val asset = pool.asset(id) ?: throw IllegalArgumentException("Material not found: $id")
        val recipe = document.hdRasterRecipe(asset)
        val drawing = recipe?.svg ?: asset.svg
        require(drawing != null && (asset.kind == AssetKind.VECTOR || recipe != null)) { "Material has no scalable drawing: $id" }
        val explicitSize = width != null || height != null
        require(explicitSize xor (density != null)) { "Give width and height, or density, not both" }
        val (targetW, targetH) = if (explicitSize) {
            val w = requireNotNull(width) { "Give both width and height" }
            val h = requireNotNull(height) { "Give both width and height" }
            require(w in 1..WorkspaceMaterialFiles.MAX_VECTOR_SIDE && h in 1..WorkspaceMaterialFiles.MAX_VECTOR_SIDE &&
                w.toLong() * h <= LayerSizeBudget.MAX_PIXELS) {
                "Vector resolution must be 1..${WorkspaceMaterialFiles.MAX_VECTOR_SIDE} per side and at most 16 megapixels"
            }
            w to h
        } else {
            val d = requireNotNull(density)
            require(d.isFinite() && d in WorkspaceDrawingEdits.MIN_DENSITY..WorkspaceDrawingEdits.MAX_DENSITY) {
                "density must lie in ${WorkspaceDrawingEdits.MIN_DENSITY}..${WorkspaceDrawingEdits.MAX_DENSITY}"
            }
            val refs = references(document, setOf(id))[id].orEmpty()
            val rects = refs.mapNotNull { layerId -> document.source.layers.firstOrNull { it.id.raw == layerId }?.displayedRect() }
            val spanW = rects.maxOfOrNull { it.width } ?: asset.defaultPlacement?.width ?: WorkspaceVectorDrawing.viewBox(drawing).width
            val spanH = rects.maxOfOrNull { it.height } ?: asset.defaultPlacement?.height ?: WorkspaceVectorDrawing.viewBox(drawing).height
            WorkspaceVectorDrawing.clampRasterSize(spanW * d, spanH * d)
        }
        if (asset.width == targetW && asset.height == targetH) return document
        val guide = WorkspaceVectorDrawing.render(drawing, document.layout.drawingKit, targetW, targetH)
        val raster = if (recipe == null) guide else HdFusion.render(recipe.track, requireNotNull(asset.hdOriginal).decodeRaster(), guide)
        // Update shared asset pixels directly in AssetPool.
        val refs = references(document, setOf(id))[id].orEmpty()
        var next = document.withAssetPixels(asset.id, DirectRasterPixelData(raster), clearVector = false)
        for (layer in refs) next = WorkspaceGenerationEdits.replacedGenerated(next, layer)
        return next
    }

    internal fun pinGenerationForLayers(document: WorkspaceDocument, layerIds: Collection<String>): WorkspaceDocument = document

    private fun placeInHierarchy(
        document: WorkspaceDocument,
        previousLayerCount: Int,
        model: RigPreviewModel,
        parent: String?,
        anchor: String?,
        inFront: Boolean,
        checkCancelled: () -> Unit,
    ): WorkspaceDocument {
        require(parent == null || model.rig.puppet.deformers.any { it.id.raw == parent }) { "Parent deformer not found: $parent" }
        val ids = document.source.layers.drop(previousLayerCount).sortedBy { it.order }.map { it.id.raw }
        val ordered = WorkspaceDrawOrderEdits.beside(document, model, anchor, ids, inFront, separateSlots = true)
        val references = ids.filter { it in ordered.layout.referenceLayerIds }
        val classified = if (references.isEmpty()) ordered else ordered.copy(layerOverrides = ordered.layerOverrides +
            references.associateWith { LayerClassificationOverride(LayerType.PRESET, SemanticTag.UNKNOWN, Side.NONE) })
        return WorkspaceLayerInsertionEdits.materialize(classified, model, ids.toSet(), parent, checkCancelled)
    }

    /** A failed live modifier may be diagnosed without throwing, so check the rendered placement before publication. */
    fun validatePlacement(edit: WorkspaceDocumentOperation, before: WorkspaceDocument, candidate: WorkspaceDocument, model: RigPreviewModel) {
        val parent = edit.request["parent_deformer_id"]?.jsonPrimitive?.contentOrNull
        val placed = candidate.source.layers.drop(before.source.layers.size).mapTo(HashSet()) { it.id.raw }
        val orders = candidate.settings.getValue("drawOrderOverrides").jsonObject
        val meshes = model.rig.puppet.drawables.groupBy { model.rig.ownLayerIdByDrawableId[it.id.raw] }
        val anchor = edit.request["anchor_layer_id"]?.jsonPrimitive?.contentOrNull?.let { id ->
            requireNotNull(WorkspaceDrawOrderEdits.findAnchor(model, id)) { "Anchor layer is missing after placement: $id" }
        }
        val inFront = edit.request["in_front"]?.jsonPrimitive?.boolean ?: true
        for (id in placed) {
            val mesh = meshes[id]?.singleOrNull()
            require(mesh?.mesh != null && mesh.parentDeformerId?.raw == parent && mesh.drawOrder == orders.getValue(id).jsonPrimitive.float) {
                "Could not place layer $id under ${parent ?: "the model root"} at the requested draw order"
            }
            require(anchor == null || if (inFront) mesh.drawOrder > anchor.drawOrder else mesh.drawOrder < anchor.drawOrder) {
                "Layer $id is on the wrong side of anchor ${anchor?.id?.raw} after placement"
            }
        }
    }

    /**
     * Asset or folder [materialId] placed on the canvas as zero-pixel [SceneLayerRecord] references sharing the
     * authoritative [ImageAsset] entries in [WorkspaceDocument.assets].
     */
    fun place(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        materialId: String,
        rect: LayerCanvasRect?,
        at: List<Float>?,
        layerId: String?,
        reference: Boolean? = null,
    ): WorkspaceDocument {
        val pool = document.assets
        val single = pool.asset(materialId)
        val folder = pool.folder(materialId)
        require(single != null || folder != null) { "Material not found: $materialId" }
        require(rect == null || single != null) { "rect places a single item; place a folder at a point" }
        require(layerId == null || single != null) { "layer_id names the layer of a single item" }
        val items = single?.let(::listOf) ?: run {
            val folders = pool.subtree(materialId)
            pool.assets.filter { it.folderId in folders }
        }
        require(items.isNotEmpty()) { "The folder holds no material: $materialId" }
        val width = document.source.widthPx.toFloat(); val height = document.source.heightPx.toFloat()
        fun fitted(cw: Float, ch: Float, r: LayerCanvasRect): LayerCanvasRect {
            if (cw == width && ch == height) return r
            val scale = minOf(1f, width / cw, height / ch)
            val dx = (width - cw * scale) / 2f; val dy = (height - ch * scale) / 2f
            return LayerCanvasRect(dx + r.left * scale, dy + r.top * scale, r.width * scale, r.height * scale)
        }
        val unknown = items.mapNotNull { item -> item.defaultPlacement?.takeIf { item.placementWidth <= 0 || item.placementHeight <= 0 } }
        val unknownSpan = if (unknown.isEmpty()) null else LayerCanvasRect(
            unknown.minOf { it.left }, unknown.minOf { it.top },
            unknown.maxOf { it.right } - unknown.minOf { it.left }, unknown.maxOf { it.bottom } - unknown.minOf { it.top },
        )
        fun natural(item: ImageAsset): LayerCanvasRect {
            val place = item.defaultPlacement ?: run {
                val scale = minOf(1f, width / item.width, height / item.height)
                val w = item.width * scale; val h = item.height * scale
                return LayerCanvasRect((width - w) / 2f, (height - h) / 2f, w, h)
            }
            if (item.placementWidth > 0 && item.placementHeight > 0) return fitted(item.placementWidth.toFloat(), item.placementHeight.toFloat(), place)
            val span = requireNotNull(unknownSpan)
            val shifted = LayerCanvasRect(place.left - span.left, place.top - span.top, place.width, place.height)
            return fitted(span.width, span.height, shifted)
        }
        val placements = items.associateWith { if (rect != null) rect else natural(it) }.toMutableMap()
        if (at != null && rect == null) {
            val left = placements.values.minOf { it.left }; val top = placements.values.minOf { it.top }
            val right = placements.values.maxOf { it.right }; val bottom = placements.values.maxOf { it.bottom }
            val dx = at[0] - (left + right) / 2f; val dy = at[1] - (top + bottom) / 2f
            placements.replaceAll { _, r -> LayerCanvasRect(r.left + dx, r.top + dy, r.width, r.height) }
        }
        val baseDoc = if (document.source is AssetBackedSourceArt) document else document.withIngestedAssets(AssetOrigin.USER_IMPORT)
        val backed = baseDoc.source as AssetBackedSourceArt
        val existing = HashSet<String>().apply { backed.records.mapTo(this) { it.id.raw } }
        var minOrder = backed.records.minOfOrNull { it.order } ?: 0
        val groups = backed.groups.toMutableList()
        val root = folder?.let { baseDoc.assets.path(it.parentId) }.orEmpty()
        val addedRecords = ArrayList<SceneLayerRecord>()
        val addedLayerIds = LinkedHashSet<String>()
        val tags = LinkedHashMap<String, Set<String>>()
        val references = LinkedHashSet<String>()
        for (item in items) {
            val id = (if (single != null) layerId else null)?.also {
                require(it !in existing && it.matches(Regex("[A-Za-z0-9_.:#-]{1,96}"))) { "layer_id is taken or invalid: $it" }
            } ?: StableIds.fresh(StableIds.stem("placed_", item.id.raw)) { it in existing }
            existing += id
            val place = placements.getValue(item)
            require(place.width > 0f && place.height > 0f && listOf(place.left, place.top, place.width, place.height).all(Float::isFinite)) {
                "A placement needs a finite positive size"
            }
            val path = if (folder != null) baseDoc.assets.path(item.folderId).drop(root.size).joinToString("/") else ""
            if (path.isNotEmpty()) {
                val parts = path.split('/')
                for (depth in 1..parts.size) {
                    val prefix = parts.take(depth).joinToString("/")
                    if (groups.none { it.path == prefix }) groups += WorkspaceSourceGroup(prefix, parts[depth - 1], true, 1f, false, LayerBlend.Normal, true)
                }
            }
            val bounds = enclosing(place)
            val isRef = reference ?: item.defaultReference
            addedRecords += SceneLayerRecord(
                id = LayerId(id),
                assetId = item.id,
                name = item.name,
                groupPath = path,
                kind = SourceLayerKind.Raster,
                visible = item.visible,
                order = --minOrder,
                bounds = bounds,
                opacity = item.opacity,
                clipped = false,
                blend = LayerBlend.Normal,
                channelMask = ChannelMask.ALL,
                rect = place.takeUnless { it == LayerCanvasRect.of(bounds) },
                role = if (isRef) SceneLayerRole.REFERENCE_IN_STACK else SceneLayerRole.MODEL,
            )
            addedLayerIds += id
            if (isRef) references += id
            tags[id] = baseDoc.assets.ancestry(item.folderId).flatMapTo(LinkedHashSet()) { it.tags } + item.tags
        }
        val nextSource = backed.withAppendedRecords(addedRecords, baseDoc.assets, groups)
        val generation = baseDoc.layout.generation
        var next = baseDoc.copy(
            source = nextSource,
            layerVisibility = baseDoc.layerVisibility,
            layout = baseDoc.layout.copy(
                generation = if (generation.generated) generation.copy(pendingLayerIds = generation.pendingLayerIds + (addedLayerIds - references)) else generation,
                referenceLayerIds = baseDoc.layout.referenceLayerIds + references,
            ),
        )
        for ((id, set) in tags) {
            if (set.isEmpty()) continue
            val resolution = LayerTags.resolve(set)
            if (resolution.tag != SemanticTag.UNKNOWN || resolution.side != Side.NONE)
                next = next.copy(layerOverrides = next.layerOverrides + (id to LayerClassificationOverride(LayerType.PRESET, resolution.tag, resolution.side)))
            if (resolution.user.isNotEmpty()) next = next.copy(layout = next.layout.copy(layerTags = next.layout.layerTags + (id to resolution.user)))
        }
        return next
    }

    private fun WorkspaceDocument.withReferences(references: List<SceneReferenceNode>) =
        if (references == scene.references) this else copy(scene = scene.copy(references = references))

    fun reference(document: WorkspaceDocument, request: JsonObject): WorkspaceDocument {
        val references = document.scene.references
        val id = request["id"]?.jsonPrimitive?.content
        val current = if (id == null) references.firstOrNull()
            else references.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Reference image not found: $id")
        if (request["material_id"] is JsonNull) return document.withReferences(references.filter { it !== current })
        val next = referenceFrom(document, current, request, current?.id ?: SceneReferenceNode.FIRST_ID)
        return document.withReferences(if (current == null) references + next else references.map { if (it === current) next else it })
    }

    fun addReference(document: WorkspaceDocument, request: JsonObject): WorkspaceDocument {
        val references = document.scene.references
        val material = requireNotNull(request["material_id"]?.takeUnless { it is JsonNull }) { "Give material_id" }.jsonPrimitive.content
        val taken = references.mapTo(HashSet()) { it.id }
        val id = if (SceneReferenceNode.FIRST_ID !in taken) SceneReferenceNode.FIRST_ID
            else StableIds.fresh(StableIds.stem("ref_", material, references.size)) { it in taken }
        return document.withReferences(references + referenceFrom(document, null, request, id))
    }

    fun orderReference(document: WorkspaceDocument, id: String, index: Int): WorkspaceDocument {
        val references = document.scene.references
        val moving = references.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Reference image not found: $id")
        require(index in references.indices) { "index is 0..${references.lastIndex}" }
        return document.withReferences(references.filter { it !== moving }.toMutableList().apply { add(index, moving) })
    }

    private fun referenceFrom(document: WorkspaceDocument, current: SceneReferenceNode?, request: JsonObject, id: String): SceneReferenceNode {
        val materialId = request["material_id"]?.jsonPrimitive?.content ?: current?.assetId?.raw
            ?: throw IllegalArgumentException("No reference is set; give material_id")
        val item = document.assets.asset(materialId) ?: throw IllegalArgumentException("Material item not found: $materialId")
        val width = document.source.widthPx.toFloat(); val height = document.source.heightPx.toFloat()
        val rect = request["rect"]?.jsonObject?.let(::rect)
            ?: current?.rect?.takeIf { current.assetId.raw == materialId }
            ?: run {
                val scale = minOf(width / item.width, height / item.height)
                val w = item.width * scale; val h = item.height * scale
                LayerCanvasRect((width - w) / 2f, (height - h) / 2f, w, h)
            }
        require(rect.width > 0f && rect.height > 0f && listOf(rect.left, rect.top, rect.width, rect.height).all(Float::isFinite)) { "rect needs a finite positive size" }
        val opacity = request["opacity"]?.jsonPrimitive?.float ?: current?.opacity ?: 0.5f
        require(opacity in 0f..1f) { "opacity is 0..1" }
        val rotation = request["rotation"]?.jsonPrimitive?.float ?: current?.rotation ?: 0f
        require(rotation.isFinite()) { "rotation must be finite" }
        val pins = WorkspaceLayoutEdits.requestedPoints(request) ?: current?.pins.orEmpty()
        require(pins.size <= WorkspaceLayoutEdits.MAX_POINTS && pins.all { point -> point.size <= WorkspaceLayoutEdits.MAX_PINNED && point.values.all(Float::isFinite) }) {
            "pins hold at most ${WorkspaceLayoutEdits.MAX_POINTS} points of at most ${WorkspaceLayoutEdits.MAX_PINNED} finite values"
        }
        return SceneReferenceNode(
            id = id,
            assetId = AssetId(materialId),
            rect = rect,
            opacity = opacity,
            visible = request["visible"]?.jsonPrimitive?.boolean ?: current?.visible ?: true,
            rotation = ((rotation % 360f) + 360f) % 360f,
            locked = request["locked"]?.jsonPrimitive?.boolean ?: current?.locked ?: false,
            under = request["under"]?.jsonPrimitive?.boolean ?: current?.under ?: false,
            pins = pins,
        )
    }

    fun crop(
        document: WorkspaceDocument,
        id: String,
        rect: LayerCanvasRect?,
        canvasRect: LayerCanvasRect?,
        name: String?,
        newId: String?,
        folderId: String?,
        folderGiven: Boolean,
    ): WorkspaceDocument {
        val pool = document.assets
        val item = pool.asset(id) ?: throw IllegalArgumentException("Material item not found: $id")
        require((rect == null) != (canvasRect == null)) { "Give rect (material pixels) or canvas_rect (canvas units), not both" }
        val canvasW = document.source.widthPx; val canvasH = document.source.heightPx
        val sits = document.scene.references.firstOrNull { it.assetId.raw == id && it.rotation == 0f }?.rect
            ?: item.defaultPlacement?.takeIf { item.placementWidth == canvasW && item.placementHeight == canvasH }
        val sx = sits?.let { it.width / item.width }; val sy = sits?.let { it.height / item.height }
        val pixels = rect ?: run {
            val on = requireNotNull(sits) { "canvas_rect needs the item to be the reference image or placed on this canvas; give rect in its pixels" }
            val c = requireNotNull(canvasRect)
            LayerCanvasRect((c.left - on.left) / sx!!, (c.top - on.top) / sy!!, c.width / sx, c.height / sy)
        }
        val left = floor(pixels.left.toDouble()).toInt().coerceIn(0, item.width - 1)
        val top = floor(pixels.top.toDouble()).toInt().coerceIn(0, item.height - 1)
        val right = ceil(pixels.right.toDouble() - 1e-4).toInt().coerceIn(left + 1, item.width)
        val bottom = ceil(pixels.bottom.toDouble() - 1e-4).toInt().coerceIn(top + 1, item.height)
        val w = right - left; val h = bottom - top
        val source = item.raster
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) System.arraycopy(source.rgba, ((top + y) * source.width + left) * 4, rgba, y * w * 4, w * 4)
        val raster = LayerRaster(w, h, rgba)
        val placement = sits?.let { LayerCanvasRect(it.left + left * sx!!, it.top + top * sy!!, w * sx, h * sy) }
        val folder = if (folderGiven) folderId else item.folderId
        requireFolder(pool, folder)
        val itemName = requireName(name ?: "${item.name} ${left},${top} ${w}x${h}")
        val isTaken = taken(pool)
        val itemId = AssetId(
            newId?.also { require(!isTaken(it) && it.matches(Regex("[A-Za-z0-9_.:-]{1,64}"))) { "new_id is taken or invalid: $it" } }
                ?: StableIds.fresh(StableIds.stem("mat_", id, left, top, w, h)) { isTaken(it) },
        )
        val cropped = ImageAsset(
            id = itemId,
            name = itemName,
            folderId = folder,
            kind = AssetKind.BITMAP,
            origin = AssetOrigin.USER_IMPORT,
            pixels = DirectRasterPixelData(raster),
            defaultPlacement = placement,
            placementWidth = if (placement != null) canvasW else 0,
            placementHeight = if (placement != null) canvasH else 0,
            tags = item.tags,
            sourceUri = "crop:$id#$left,$top,$w,$h",
        )
        return document.withAssets(pool.putAsset(cropped))
    }

    /** The integer bounds enclosing [rect]. */
    fun enclosing(rect: LayerCanvasRect): LayerBounds {
        val left = floor(rect.left.toDouble()).toInt(); val top = floor(rect.top.toDouble()).toInt()
        val right = maxOf(left + 1, ceil(rect.right.toDouble() - 1e-4).toInt()); val bottom = maxOf(top + 1, ceil(rect.bottom.toDouble() - 1e-4).toInt())
        return LayerBounds(left, top, right - left, bottom - top)
    }
}
