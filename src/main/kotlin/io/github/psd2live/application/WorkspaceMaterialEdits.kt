package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.project.*
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.*
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Files read for import, held in this process until the edit that adds them to the document is prepared. Staged
 * content is immutable and named by its digest, so the same import stages under the same token.
 */
internal object WorkspaceMaterialStaging {
    private val staged = object : LinkedHashMap<String, List<WorkspaceMaterialFiles.Entry>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<WorkspaceMaterialFiles.Entry>>?) = size > 16
    }

    fun stage(entries: List<WorkspaceMaterialFiles.Entry>): String {
        require(entries.isNotEmpty()) { "Nothing to import: no supported image in the given paths" }
        val token = StableIds.stem("staged_", JsonArray(entries.map { entry -> buildJsonObject {
            put("name", entry.name); put("folder", JsonArray(entry.folder.map(::JsonPrimitive))); put("kind", entry.kind.name)
            put("raster", WorkspaceRevisions.rasterDigest(entry.raster.rgba)); put("w", entry.raster.width); put("h", entry.raster.height)
            entry.placement?.let { put("placement", "${it.left},${it.top},${it.width},${it.height} on ${entry.placementWidth}x${entry.placementHeight}") }
            entry.svg?.let { put("svg", WorkspaceRevisions.sha256(it.encodeToByteArray())) }
            put("origin", entry.origin); put("opacity", entry.opacity); put("visible", entry.visible)
            if (entry.tags.isNotEmpty()) put("tags", JsonArray(entry.tags.map(::JsonPrimitive)))
            if (entry.reference) put("reference", true)
        } }))
        synchronized(staged) { staged[token] = entries }
        return token
    }

    fun get(token: String): List<WorkspaceMaterialFiles.Entry> = synchronized(staged) { staged[token] }
        ?: throw IllegalArgumentException("The staged import $token is no longer held; import the files again")
}

/**
 * The material library and placing materials on the canvas, as pure candidate edits. The library is document data
 * ([MaterialLibrary]): every edit of it is one history node like any other. A placed layer is a source layer showing a
 * material's pixels ([WorkspaceLayout.layerMaterials]); after the first generation it waits for the next one.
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
    const val ADOPT = "material_adopt_layers"
    val supported = setOf(ADD, FOLDER, MOVE, RENAME, DELETE, TAG, RESOLUTION, PLACE, UNLINK, FORK, ADOPT, REFERENCE, ADD_REFERENCE, ORDER_REFERENCE, WorkspaceReferenceModes.OP, WorkspaceReferenceOpacity.OP, CROP, MARK_REFERENCE) + WorkspaceMaterialPixels.supported +
        WorkspaceDrawingEdits.supported + WorkspaceMaterialPeel.supported + WorkspaceHdVector.edits
    const val MAX_NAME = 128
    private const val PLACED_ASSET_PREFIX = "mat_asset_"

    fun targetedPlacement(edit: WorkspaceDocumentOperation): Boolean = edit.operation == PLACE &&
        listOf("parent_deformer_id", "anchor_layer_id").any { edit.request[it]?.jsonPrimitive?.contentOrNull != null }

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel,
              work: WorkspaceRasterWork = WorkspaceRasterWork.Direct): WorkspaceDocument {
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
            ADD -> add(document, WorkspaceMaterialStaging.get(text("staging")), optional("folder_id")).let { added ->
                // as_reference: the first new material becomes a further reference image, fitted to the canvas.
                if (request["as_reference"]?.jsonPrimitive?.boolean != true) added else {
                    val first = added.layout.materials.items.drop(document.layout.materials.items.size).firstOrNull()
                        ?: throw IllegalArgumentException("Nothing was imported to use as the reference image")
                    addReference(added, buildJsonObject { put("material_id", first.id); if (request["reference_under"]?.jsonPrimitive?.boolean == true) put("under", true) })
                }
            }
            FOLDER -> createFolder(document, text("name"), optional("parent_id"), optional("id"))
            MOVE -> move(document, strings("ids").orEmpty(), optional("folder_id"))
            RENAME -> rename(document, text("id"), text("name"))
            DELETE -> delete(document, strings("ids").orEmpty())
            TAG -> tag(document, strings("ids").orEmpty(), strings("set"), strings("add").orEmpty(), strings("remove").orEmpty())
            UNLINK, FORK -> WorkspaceMaterialLinks.forkLayers(document, strings("layer_ids").orEmpty())
            ADOPT -> WorkspaceMaterialLinks.adopt(document, WorkspaceMaterialLinks.unlinked(document).toSet())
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

    private fun rect(value: JsonObject) = LayerCanvasRect(value.getValue("left").jsonPrimitive.float, value.getValue("top").jsonPrimitive.float,
        value.getValue("width").jsonPrimitive.float, value.getValue("height").jsonPrimitive.float)

    private fun WorkspaceDocument.withLibrary(library: MaterialLibrary): WorkspaceDocument =
        if (library == layout.materials) this else copy(layout = layout.copy(materials = library))

    private fun requireName(name: String): String = name.trim().also {
        require(it.isNotEmpty() && it.length <= MAX_NAME && it.none(Char::isISOControl)) { "A name must be 1-$MAX_NAME printable characters" }
    }

    private fun requireFolder(library: MaterialLibrary, id: String?) {
        if (id != null) requireNotNull(library.folder(id)) { "Material folder not found: $id" }
    }

    private fun taken(library: MaterialLibrary): (String) -> Boolean {
        val ids = library.folders.mapTo(HashSet()) { it.id } + library.items.map { it.id }
        return { it in ids }
    }

    /** [entries] added under [folderId], each under its folder path, the folders made as needed. */
    fun add(document: WorkspaceDocument, entries: List<WorkspaceMaterialFiles.Entry>, folderId: String?,
            checkCancelled: () -> Unit = {}): WorkspaceDocument =
        addEntries(document, entries, folderId, emptyList(), checkCancelled).first

    internal fun addEntries(document: WorkspaceDocument, entries: List<WorkspaceMaterialFiles.Entry>, folderId: String?,
                           placedAssetIds: List<String?>, checkCancelled: () -> Unit): Pair<WorkspaceDocument, List<String>> {
        val library = document.layout.materials
        requireFolder(library, folderId)
        val folders = ArrayList(library.folders); val items = ArrayList(library.items)
        val ids = HashSet<String>().apply { folders.mapTo(this) { it.id }; items.mapTo(this) { it.id } }
        // The folder standing for a PSD or CMO3 keeps the file's name, so the browser can show what it was read from.
        fun folderFor(entry: WorkspaceMaterialFiles.Entry): String? {
            var parent = folderId
            for ((index, name) in entry.folder.withIndex()) {
                val existing = folders.firstOrNull { it.parentId == parent && it.name == name }
                parent = existing?.id ?: StableIds.fresh(StableIds.stem("folder_", parent, name)) { it in ids }.also { id ->
                    ids += id
                    folders += MaterialFolder(id, requireName(name), parent, origin = if (index == entry.fileFolder) entry.origin.substringBefore('#') else "")
                }
            }
            return parent
        }
        val placedItems = if (placedAssetIds.any { it != null }) indexPlacedAssets(document) else mutableMapOf()
        if (entries.size >= 8) {
            val caller = Thread.currentThread()
            entries.parallelStream().forEach { entry ->
                if (!caller.isInterrupted) WorkspaceRevisions.rasterDigest(entry.raster.rgba)
            }
        }
        val linked = entries.mapIndexed { index, entry ->
            checkCancelled()
            val folder = folderFor(entry)
            val digest = WorkspaceRevisions.rasterDigest(entry.raster.rgba)
            val name = requireName(entry.name)
            // A drawing renders with the document's drawing kit, which a file read on its own cannot know.
            val raster = entry.svg?.let { WorkspaceVectorDrawing.render(it, document.layout.drawingKit, entry.raster.width, entry.raster.height) } ?: entry.raster
            val candidate = MaterialItem("", name, folder, entry.kind, raster, entry.placement, entry.svg,
                origin = entry.origin, opacity = entry.opacity, visible = entry.visible,
                placementWidth = entry.placementWidth, placementHeight = entry.placementHeight, tags = entry.tags, reference = entry.reference)
            val assetStem = placedAssetIds.getOrNull(index)?.let { assetId -> placedAssetStem(assetId, candidate, digest) }
            val existing = assetStem?.let(placedItems::get)?.firstOrNull { item ->
                item.copy(id = "", origin = candidate.origin, raster = raster) == candidate &&
                    WorkspaceMaterialLinks.shows(item.raster, raster)
            }
            if (existing != null) existing.id else {
                val stem = assetStem ?: StableIds.stem("mat_", folder, entry.name, digest, entry.origin)
                val id = StableIds.fresh(stem) { it in ids }
                ids += id
                val item = candidate.copy(id = id)
                items += item
                assetStem?.let { placedItems.getOrPut(it) { arrayListOf() }.add(item) }
                id
            }
        }
        return document.withLibrary(MaterialLibrary(folders, items)) to linked
    }

    private fun placedAssetStem(assetId: String, item: MaterialItem, digest: String) =
        StableIds.stem(PLACED_ASSET_PREFIX, assetId, item.folderId, item.name, digest, item.raster.width, item.raster.height,
            item.placement, item.placementWidth, item.placementHeight, item.opacity, item.visible, item.reference)

    /** Match old library items by the link and origin written by the original Layers adoption. */
    private fun indexPlacedAssets(document: WorkspaceDocument): MutableMap<String, MutableList<MaterialItem>> {
        fun stemOf(id: String) = id.substringBeforeLast('_').takeIf { id.substringAfterLast('_').toIntOrNull() != null } ?: id
        val byLayer = document.source.layers.mapNotNull { layer ->
            (layer as? WorkspaceSourceMetadata)?.sourceAssetId?.let { layer.id.raw to it }
        }.toMap()
        val originPrefix = "${WorkspaceMaterialLinks.LAYERS_FOLDER}#"
        val result = mutableMapOf<String, MutableList<MaterialItem>>()
        for (item in document.layout.materials.items) {
            val stem = if (item.id.startsWith(PLACED_ASSET_PREFIX)) {
                PLACED_ASSET_PREFIX + item.id.removePrefix(PLACED_ASSET_PREFIX).substringBefore('_')
            } else {
                if (!item.origin.startsWith(originPrefix)) continue
                val layerId = item.origin.removePrefix(originPrefix)
                val assetId = byLayer[layerId] ?: continue
                if (document.layout.layerMaterials[layerId] != item.id || layerId in document.deletedLayerIds) continue
                val digest = WorkspaceRevisions.rasterDigest(item.raster.rgba)
                // A fork or a material imported from elsewhere is an independent item.
                val oldStem = StableIds.stem("mat_", item.folderId, item.name, digest, item.origin)
                if (item.id != oldStem && stemOf(item.id) != oldStem) continue
                placedAssetStem(assetId, item, digest)
            }
            result.getOrPut(stem) { arrayListOf() }.add(item)
        }
        return result
    }

    /**
     * [document] with its source layers added as materials in a folder named [folderName], after [fileName] unless
     * given (its groups as subfolders), each layer linked to its own material ([WorkspaceLayout.layerMaterials]); only
     * layers [only] names when given. The materials share the layers' pixels. [sharePlacedAssets] lets equivalent
     * snapshots of one placed legacy asset use a single material. Placement and pixel defaults belong to each variant.
     */
    fun addLinked(document: WorkspaceDocument, fileName: String,
                  folderName: String = fileName.substringBeforeLast('.').ifEmpty { fileName },
                  checkCancelled: () -> Unit = {}, only: Set<String>? = null, sharePlacedAssets: Boolean = false): WorkspaceDocument {
        val layers = document.source.layers.filter { it.raster.width > 0 && it.raster.height > 0 && (only == null || it.id.raw in only) }
        if (layers.isEmpty()) return document
        val art = if (only == null) document.source else WorkspaceSourceArt(document.source.widthPx, document.source.heightPx, layers, document.source.groups)
        // Entries come in the layers' order; a reference layer's material places as a reference again.
        val entries = WorkspaceMaterialFiles.layered(art, listOf(WorkspaceMaterialFiles.name(folderName, "source")), fileName, checkCancelled)
            .mapIndexed { index, entry -> entry.copy(fileFolder = 0, reference = layers.getOrNull(index)?.id?.raw in document.layout.referenceLayerIds) }
        val placedAssetIds = if (sharePlacedAssets) layers.map { (it as? WorkspaceSourceMetadata)?.sourceAssetId } else emptyList()
        val (added, itemIds) = addEntries(document, entries, null, placedAssetIds, checkCancelled)
        return added.copy(layout = added.layout.copy(layerMaterials = added.layout.layerMaterials + layers.map { it.id.raw }.zip(itemIds)))
    }

    /**
     * [document] with [entries] (matching its present non-empty layers in order, e.g. from a Layout manifest) added
     * as materials and linked via `layerMaterials`, preserving vector items and re-syncing pixels when rendered with
     * the document's drawing kit.
     */
    fun addLinkedEntries(document: WorkspaceDocument, entries: List<WorkspaceMaterialFiles.Entry>,
                         checkCancelled: () -> Unit = {}): WorkspaceDocument {
        val layers = document.source.layers.filter { it.raster.width > 0 && it.raster.height > 0 }
        if (layers.isEmpty() || entries.isEmpty()) return document
        require(layers.size == entries.size) { "Expected ${layers.size} material entries, got ${entries.size}" }
        val (added, itemIds) = addEntries(document, entries, null, emptyList(), checkCancelled)
        val links = added.layout.layerMaterials + layers.map { it.id.raw }.zip(itemIds)
        val byLayer = layers.mapIndexed { index, layer -> layer.id.raw to added.layout.materials.item(itemIds[index]) }
            .filter { (layerId, item) -> item != null && !WorkspaceMaterialLinks.shows(layers.first { it.id.raw == layerId }.raster, item.raster) }
            .associate { (layerId, item) -> layerId to requireNotNull(item).raster }
        val updatedSource = if (byLayer.isEmpty()) added.source else WorkspaceSourceArt(
            added.source.widthPx, added.source.heightPx,
            added.source.layers.map { layer ->
                val raster = byLayer[layer.id.raw] ?: return@map layer
                val meta = layer as? WorkspaceSourceMetadata
                WorkspaceSourceLayer(layer.id, layer.name, layer.groupPath, layer.kind, layer.visible, layer.order, layer.bounds,
                    layer.opacity, layer.clipped, layer.blend, layer.channelMask, raster, meta?.sourceAssetId, meta?.sourceSpatialReferenceId,
                    meta?.derived == true, meta?.rect, meta?.layerTransform)
            },
            added.source.groups,
        )
        return added.copy(source = updatedSource, layout = added.layout.copy(layerMaterials = links))
    }

    fun createFolder(document: WorkspaceDocument, name: String, parentId: String?, id: String?): WorkspaceDocument {
        val library = document.layout.materials
        requireFolder(library, parentId)
        val folderId = id?.also { require(!taken(library)(it) && it.matches(Regex("[A-Za-z0-9_.:-]{1,64}"))) { "Folder id is taken or invalid: $it" } }
            ?: StableIds.fresh(StableIds.stem("folder_", parentId, name)) { taken(library)(it) }
        return document.withLibrary(library.copy(folders = library.folders + MaterialFolder(folderId, requireName(name), parentId)))
    }

    fun move(document: WorkspaceDocument, ids: List<String>, folderId: String?): WorkspaceDocument {
        require(ids.size in 1..1024 && ids.distinct().size == ids.size) { "Give 1..1024 distinct ids" }
        val library = document.layout.materials
        requireFolder(library, folderId)
        ids.forEach { id ->
            require(library.item(id) != null || library.folder(id) != null) { "Material not found: $id" }
            if (library.folder(id) != null) require(folderId == null || folderId !in library.subtree(id)) { "A folder cannot move into itself" }
        }
        val moving = ids.toSet()
        return document.withLibrary(MaterialLibrary(
            library.folders.map { if (it.id in moving) it.copy(parentId = folderId) else it },
            library.items.map { if (it.id in moving) it.copy(folderId = folderId) else it }))
    }

    fun rename(document: WorkspaceDocument, id: String, name: String): WorkspaceDocument {
        val library = document.layout.materials
        val trimmed = requireName(name)
        return when {
            library.item(id) != null -> document.withLibrary(library.copy(items = library.items.map { if (it.id == id) it.copy(name = trimmed) else it }))
            library.folder(id) != null -> document.withLibrary(library.copy(folders = library.folders.map { if (it.id == id) it.copy(name = trimmed) else it }))
            else -> throw IllegalArgumentException("Material not found: $id")
        }
    }

    /** The layers showing [itemIds], by item. */
    fun references(document: WorkspaceDocument, itemIds: Set<String>): Map<String, List<String>> {
        val present = document.source.layers.mapTo(HashSet()) { it.id.raw } - document.deletedLayerIds
        return document.layout.layerMaterials.filter { (layer, item) -> item in itemIds && layer in present }.entries
            .groupBy({ it.value }, { it.key }).mapValues { it.value.sorted() }
    }

    /** [ids] - items and folders with everything in them - removed; refused while a layer shows one of the items. */
    fun delete(document: WorkspaceDocument, ids: List<String>): WorkspaceDocument {
        require(ids.size in 1..1024 && ids.distinct().size == ids.size) { "Give 1..1024 distinct ids" }
        val library = document.layout.materials
        val folders = HashSet<String>(); val items = HashSet<String>()
        for (id in ids) when {
            library.folder(id) != null -> folders += library.subtree(id)
            library.item(id) != null -> items += id
            else -> throw IllegalArgumentException("Material not found: $id")
        }
        library.items.filter { it.folderId in folders }.mapTo(items) { it.id }
        val used = references(document, items)
        document.layout.references.firstOrNull { it.materialId in items }?.let {
            throw IllegalArgumentException("Reference image ${it.id} shows ${it.materialId}; remove or change it with layout_set_reference first")
        }
        require(used.isEmpty()) {
            "Materials in use cannot be deleted; delete these layers first: " + used.entries.joinToString("; ") { (item, layers) -> "$item by ${layers.joinToString()}" }
        }
        // A deleted layer's link goes with the material; undoing the deletion brings both back.
        val links = document.layout.layerMaterials.filterValues { it !in items }
        return document.copy(layout = document.layout.copy(layerMaterials = links,
            materials = MaterialLibrary(library.folders.filter { it.id !in folders }, library.items.filter { it.id !in items })))
    }

    fun tag(document: WorkspaceDocument, ids: List<String>, set: List<String>?, add: List<String>, remove: List<String>): WorkspaceDocument {
        require(ids.size in 1..1024 && ids.distinct().size == ids.size) { "Give 1..1024 distinct ids" }
        require(set != null || add.isNotEmpty() || remove.isNotEmpty()) { "Give set, add or remove" }
        require(set == null || (add.isEmpty() && remove.isEmpty())) { "set replaces the tags; do not combine it with add or remove" }
        fun normalized(values: List<String>) = values.map { LayerTags.normalize(it).also(LayerTags::requireValid) }.toSet()
        val replacing = set?.let(::normalized); val adding = normalized(add); val removing = normalized(remove)
        fun next(tags: Set<String>): Set<String> = (replacing ?: (tags - removing + adding)).also {
            require(!(LayerTags.LEFT in it && LayerTags.RIGHT in it)) { "Tags hold left or right, not both" }
        }
        val library = document.layout.materials
        ids.forEach { require(library.item(it) != null || library.folder(it) != null) { "Material not found: $it" } }
        val targets = ids.toSet()
        return document.withLibrary(MaterialLibrary(
            library.folders.map { if (it.id in targets) it.copy(tags = next(it.tags)) else it },
            library.items.map { if (it.id in targets) it.copy(tags = next(it.tags)) else it }))
    }

    /** Items [ids] - and every item in folders among them - placed as reference layers by default ([reference] true) or not. */
    fun markReference(document: WorkspaceDocument, ids: List<String>, reference: Boolean): WorkspaceDocument {
        require(ids.size in 1..1024 && ids.distinct().size == ids.size) { "Give 1..1024 distinct ids" }
        val library = document.layout.materials
        val folders = HashSet<String>(); val items = HashSet<String>()
        for (id in ids) when {
            library.folder(id) != null -> folders += library.subtree(id)
            library.item(id) != null -> items += id
            else -> throw IllegalArgumentException("Material not found: $id")
        }
        return document.withLibrary(library.copy(items = library.items.map {
            if ((it.id in items || it.folderId in folders) && it.reference != reference) it.copy(reference = reference) else it
        }))
    }

    /**
     * Vector item [id] rendered at [width] x [height] pixels, or at [density] texture pixels per canvas unit; every
     * layer showing it takes the new raster over its unchanged rectangle, as an image replacement does.
     */
    fun resolution(document: WorkspaceDocument, model: RigPreviewModel, id: String, width: Int?, height: Int?,
                   density: Float? = null): WorkspaceDocument {
        val library = document.layout.materials
        val item = library.item(id) ?: throw IllegalArgumentException("Material not found: $id")
        val recipe = document.layout.hdRasterRecipe(item)
        val drawing = recipe?.svg ?: item.svg
        require(drawing != null && (item.kind == MaterialKind.VECTOR || recipe != null)) { "Material has no scalable drawing: $id" }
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
            val spanW = rects.maxOfOrNull { it.width } ?: item.placement?.width ?: WorkspaceVectorDrawing.viewBox(drawing).width
            val spanH = rects.maxOfOrNull { it.height } ?: item.placement?.height ?: WorkspaceVectorDrawing.viewBox(drawing).height
            WorkspaceVectorDrawing.clampRasterSize(spanW * d, spanH * d)
        }
        if (item.raster.width == targetW && item.raster.height == targetH) return document
        val guide = WorkspaceVectorDrawing.render(drawing, document.layout.drawingKit, targetW, targetH)
        val raster = if (recipe == null) guide else HdFusion.render(recipe.track, requireNotNull(item.hdOriginal), guide)
        var next = document.withLibrary(library.copy(items = library.items.map { if (it.id == id) it.copy(raster = raster) else it }))
        for (layer in references(document, setOf(id))[id].orEmpty()) next = WorkspaceDocumentEdits.replaceImage(next, model, layer, raster)
        return next
    }

    private fun placeInHierarchy(document: WorkspaceDocument, previousLayerCount: Int, model: RigPreviewModel,
                                 parent: String?, anchor: String?, inFront: Boolean,
                                 checkCancelled: () -> Unit): WorkspaceDocument {
        require(parent == null || model.rig.puppet.deformers.any { it.id.raw == parent }) { "Parent deformer not found: $parent" }
        val ids = document.source.layers.drop(previousLayerCount).sortedBy { it.order }.map { it.id.raw }
        val ordered = WorkspaceDrawOrderEdits.beside(document, model, anchor, ids, inFront, separateSlots = true)
        // Reference creation bypasses the ordinary generators, including when part of a folder.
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
     * Material [materialId] placed on the canvas as new source layers: an item as one layer, a folder as one layer per
     * item in it, each folder becoming a source group. The default size is the item's own placement (a PSD layer's
     * place), else one material pixel per canvas unit fitted into the canvas; [rect] gives an item's rectangle, [at]
     * centres the placement there. The tags of the item and of the folders above it become the layer's tags. [reference]
     * places every layer as a reference layer, or none; null follows each item ([MaterialItem.reference]).
     */
    fun place(document: WorkspaceDocument, model: RigPreviewModel, materialId: String, rect: LayerCanvasRect?, at: List<Float>?,
              layerId: String?, reference: Boolean? = null): WorkspaceDocument {
        val library = document.layout.materials
        val single = library.item(materialId)
        val folder = library.folder(materialId)
        require(single != null || folder != null) { "Material not found: $materialId" }
        require(rect == null || single != null) { "rect places a single item; place a folder at a point" }
        require(layerId == null || single != null) { "layer_id names the layer of a single item" }
        val items = single?.let(::listOf) ?: run {
            val folders = library.subtree(materialId)
            library.items.filter { it.folderId in folders }
        }
        require(items.isNotEmpty()) { "The folder holds no material: $materialId" }
        val width = document.source.widthPx.toFloat(); val height = document.source.heightPx.toFloat()
        // A PSD layer keeps its place in the PSD, the PSD's canvas centred on this one and shrunk to fit it: the
        // same place when both canvases are one size. A place on a canvas of unknown size is centred as a whole.
        fun fitted(cw: Float, ch: Float, r: LayerCanvasRect): LayerCanvasRect {
            if (cw == width && ch == height) return r
            val scale = minOf(1f, width / cw, height / ch)
            val dx = (width - cw * scale) / 2f; val dy = (height - ch * scale) / 2f
            return LayerCanvasRect(dx + r.left * scale, dy + r.top * scale, r.width * scale, r.height * scale)
        }
        val unknown = items.mapNotNull { item -> item.placement?.takeIf { item.placementWidth <= 0 || item.placementHeight <= 0 } }
        val unknownSpan = if (unknown.isEmpty()) null else LayerCanvasRect(unknown.minOf { it.left }, unknown.minOf { it.top },
            unknown.maxOf { it.right } - unknown.minOf { it.left }, unknown.maxOf { it.bottom } - unknown.minOf { it.top })
        fun natural(item: MaterialItem): LayerCanvasRect {
            val place = item.placement ?: run {
                val scale = minOf(1f, width / item.raster.width, height / item.raster.height)
                val w = item.raster.width * scale; val h = item.raster.height * scale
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
        val source = document.source
        val existing = HashSet<String>().apply { source.layers.mapTo(this) { it.id.raw }; addAll(document.deletedLayerIds) }
        var minOrder = source.layers.minOfOrNull { it.order } ?: 0
        val groups = source.groups.toMutableList()
        val root = folder?.let { library.path(it.parentId) }.orEmpty()
        val added = ArrayList<SourceLayer>()
        val links = LinkedHashMap<String, String>()
        val tags = LinkedHashMap<String, Set<String>>()
        val references = LinkedHashSet<String>()
        for (item in items) {
            val id = (if (single != null) layerId else null)?.also {
                require(it !in existing && it.matches(Regex("[A-Za-z0-9_.:#-]{1,96}"))) { "layer_id is taken or invalid: $it" }
            } ?: StableIds.fresh(StableIds.stem("placed_", item.id)) { it in existing }
            existing += id
            val place = placements.getValue(item)
            require(place.width > 0f && place.height > 0f && listOf(place.left, place.top, place.width, place.height).all(Float::isFinite)) {
                "A placement needs a finite positive size" }
            // A folder placed whole keeps its folders as source groups, under the canvas root.
            val path = if (folder != null) library.path(item.folderId).drop(root.size).joinToString("/") else ""
            if (path.isNotEmpty()) {
                val parts = path.split('/')
                for (depth in 1..parts.size) {
                    val prefix = parts.take(depth).joinToString("/")
                    if (groups.none { it.path == prefix }) groups += WorkspaceSourceGroup(prefix, parts[depth - 1], true, 1f, false, LayerBlend.Normal, true)
                }
            }
            val bounds = enclosing(place)
            added += WorkspaceSourceLayer(LayerId(id), item.name, path, SourceLayerKind.Raster, item.visible, --minOrder, bounds,
                item.opacity, false, LayerBlend.Normal, ChannelMask.ALL, item.raster, null, null, false,
                rect = place.takeUnless { it == LayerCanvasRect.of(bounds) })
            links[id] = item.id
            if (reference ?: item.reference) references += id
            tags[id] = library.ancestry(item.folderId).flatMapTo(LinkedHashSet()) { it.tags } + item.tags
        }
        // Placed last, they paint over every layer already there.
        val art = WorkspaceSourceArt(source.widthPx, source.heightPx, source.layers + added, groups)
        val generation = document.layout.generation
        var next = document.copy(source = art, layerVisibility = document.layerVisibility,
            layout = document.layout.copy(layerMaterials = document.layout.layerMaterials + links,
                // A reference layer never waits for a generation: none reads it.
                generation = if (generation.generated) generation.copy(pendingLayerIds = generation.pendingLayerIds + (links.keys - references)) else generation,
                referenceLayerIds = document.layout.referenceLayerIds + references))
        // The tags the item and its folders carry: semantic words classify the layer, the rest stay as the user's tags.
        for ((id, set) in tags) {
            if (set.isEmpty()) continue
            val resolution = LayerTags.resolve(set)
            if (resolution.tag != SemanticTag.UNKNOWN || resolution.side != Side.NONE)
                next = next.copy(layerOverrides = next.layerOverrides + (id to LayerClassificationOverride(LayerType.PRESET, resolution.tag, resolution.side)))
            if (resolution.user.isNotEmpty()) next = next.copy(layout = next.layout.copy(layerTags = next.layout.layerTags + (id to resolution.user)))
        }
        return next
    }

    private fun WorkspaceDocument.withReferences(references: List<LayoutReference>) =
        if (references == layout.references) this else copy(layout = layout.copy(references = references))

    /**
     * A reference image set, changed or cleared ([LayoutReference]): the one `id` names, else the first, made when
     * there is none; material_id null removes it. A new material without a rect is fitted into the canvas and
     * centred, scaled up or down; omitted fields keep their values.
     */
    fun reference(document: WorkspaceDocument, request: JsonObject): WorkspaceDocument {
        val references = document.layout.references
        val id = request["id"]?.jsonPrimitive?.content
        val current = if (id == null) references.firstOrNull()
            else references.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Reference image not found: $id")
        if (request["material_id"] is JsonNull) return document.withReferences(references.filter { it !== current })
        val next = referenceFrom(document, current, request, current?.id ?: LayoutReference.FIRST_ID)
        return document.withReferences(if (current == null) references + next else references.map { if (it === current) next else it })
    }

    /** A further reference image, on top of the others (`layout_add_reference`). */
    fun addReference(document: WorkspaceDocument, request: JsonObject): WorkspaceDocument {
        val references = document.layout.references
        val material = requireNotNull(request["material_id"]?.takeUnless { it is JsonNull }) { "Give material_id" }.jsonPrimitive.content
        val taken = references.mapTo(HashSet()) { it.id }
        val id = if (LayoutReference.FIRST_ID !in taken) LayoutReference.FIRST_ID
            else StableIds.fresh(StableIds.stem("ref_", material, references.size)) { it in taken }
        return document.withReferences(references + referenceFrom(document, null, request, id))
    }

    /** Reference image [id] moved to [index] in the drawing order (`layout_order_reference`). */
    fun orderReference(document: WorkspaceDocument, id: String, index: Int): WorkspaceDocument {
        val references = document.layout.references
        val moving = references.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Reference image not found: $id")
        require(index in references.indices) { "index is 0..${references.lastIndex}" }
        return document.withReferences(references.filter { it !== moving }.toMutableList().apply { add(index, moving) })
    }

    private fun referenceFrom(document: WorkspaceDocument, current: LayoutReference?, request: JsonObject, id: String): LayoutReference {
        val materialId = request["material_id"]?.jsonPrimitive?.content ?: current?.materialId
            ?: throw IllegalArgumentException("No reference is set; give material_id")
        val item = document.layout.materials.item(materialId) ?: throw IllegalArgumentException("Material item not found: $materialId")
        val width = document.source.widthPx.toFloat(); val height = document.source.heightPx.toFloat()
        val rect = request["rect"]?.jsonObject?.let(::rect)
            ?: current?.rect?.takeIf { current.materialId == materialId }
            ?: run {
                val scale = minOf(width / item.raster.width, height / item.raster.height)
                val w = item.raster.width * scale; val h = item.raster.height * scale
                LayerCanvasRect((width - w) / 2f, (height - h) / 2f, w, h)
            }
        require(rect.width > 0f && rect.height > 0f && listOf(rect.left, rect.top, rect.width, rect.height).all(Float::isFinite)) { "rect needs a finite positive size" }
        val opacity = request["opacity"]?.jsonPrimitive?.float ?: current?.opacity ?: 0.5f
        require(opacity in 0f..1f) { "opacity is 0..1" }
        val rotation = request["rotation"]?.jsonPrimitive?.float ?: current?.rotation ?: 0f
        require(rotation.isFinite()) { "rotation must be finite" }
        val pins = WorkspaceLayoutEdits.requestedPoints(request) ?: current?.pins.orEmpty()
        require(pins.size <= WorkspaceLayoutEdits.MAX_POINTS && pins.all { point -> point.size <= WorkspaceLayoutEdits.MAX_PINNED && point.values.all(Float::isFinite) }) {
            "pins hold at most ${WorkspaceLayoutEdits.MAX_POINTS} points of at most ${WorkspaceLayoutEdits.MAX_PINNED} finite values" }
        return LayoutReference(materialId, rect, opacity, request["visible"]?.jsonPrimitive?.boolean ?: current?.visible ?: true, id,
            ((rotation % 360f) + 360f) % 360f, request["locked"]?.jsonPrimitive?.boolean ?: current?.locked ?: false,
            request["under"]?.jsonPrimitive?.boolean ?: current?.under ?: false, pins)
    }

    /**
     * A new item holding the pixels of [rect] (the item's pixels) or of [canvasRect] (canvas units, through where the
     * item sits as the reference image, else its own placement on this canvas) of item [id], losslessly. The new
     * item's placement is where those pixels sit on the canvas, so placing it lands on the reference.
     */
    fun crop(document: WorkspaceDocument, id: String, rect: LayerCanvasRect?, canvasRect: LayerCanvasRect?, name: String?, newId: String?,
             folderId: String?, folderGiven: Boolean): WorkspaceDocument {
        val library = document.layout.materials
        val item = library.item(id) ?: throw IllegalArgumentException("Material item not found: $id")
        require((rect == null) != (canvasRect == null)) { "Give rect (material pixels) or canvas_rect (canvas units), not both" }
        val canvasW = document.source.widthPx; val canvasH = document.source.heightPx
        // Where the item's pixels sit on this canvas: the reference rectangle, else its own placement made for this canvas.
        val sits = document.layout.references.firstOrNull { it.materialId == id && it.rotation == 0f }?.rect
            ?: item.placement?.takeIf { item.placementWidth == canvasW && item.placementHeight == canvasH }
        val sx = sits?.let { it.width / item.raster.width }; val sy = sits?.let { it.height / item.raster.height }
        val pixels = rect ?: run {
            val on = requireNotNull(sits) { "canvas_rect needs the item to be the reference image or placed on this canvas; give rect in its pixels" }
            val c = requireNotNull(canvasRect)
            LayerCanvasRect((c.left - on.left) / sx!!, (c.top - on.top) / sy!!, c.width / sx, c.height / sy)
        }
        val left = floor(pixels.left.toDouble()).toInt().coerceIn(0, item.raster.width - 1)
        val top = floor(pixels.top.toDouble()).toInt().coerceIn(0, item.raster.height - 1)
        val right = ceil(pixels.right.toDouble() - 1e-4).toInt().coerceIn(left + 1, item.raster.width)
        val bottom = ceil(pixels.bottom.toDouble() - 1e-4).toInt().coerceIn(top + 1, item.raster.height)
        val w = right - left; val h = bottom - top
        val source = item.raster
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) System.arraycopy(source.rgba, ((top + y) * source.width + left) * 4, rgba, y * w * 4, w * 4)
        val raster = LayerRaster(w, h, rgba)
        val placement = sits?.let { LayerCanvasRect(it.left + left * sx!!, it.top + top * sy!!, w * sx, h * sy) }
        val folder = if (folderGiven) folderId else item.folderId
        requireFolder(library, folder)
        val itemName = requireName(name ?: "${item.name} ${left},${top} ${w}x${h}")
        val taken = taken(library)
        val itemId = newId?.also { require(!taken(it) && it.matches(Regex("[A-Za-z0-9_.:-]{1,64}"))) { "new_id is taken or invalid: $it" } }
            ?: StableIds.fresh(StableIds.stem("mat_", id, left, top, w, h)) { taken(it) }
        val cropped = MaterialItem(itemId, itemName, folder, MaterialKind.BITMAP, raster, placement, tags = item.tags,
            origin = "crop:$id#$left,$top,$w,$h", placementWidth = if (placement != null) canvasW else 0, placementHeight = if (placement != null) canvasH else 0)
        return document.withLibrary(library.copy(items = library.items + cropped))
    }

    /** The integer bounds enclosing [rect]. */
    fun enclosing(rect: LayerCanvasRect): LayerBounds {
        val left = floor(rect.left.toDouble()).toInt(); val top = floor(rect.top.toDouble()).toInt()
        val right = maxOf(left + 1, ceil(rect.right.toDouble() - 1e-4).toInt()); val bottom = maxOf(top + 1, ceil(rect.bottom.toDouble() - 1e-4).toInt())
        return LayerBounds(left, top, right - left, bottom - top)
    }
}
