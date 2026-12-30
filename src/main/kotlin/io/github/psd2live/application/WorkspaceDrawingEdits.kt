package io.github.psd2live.application

import io.github.psd2live.core.LayerTags
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StableIds
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.displayedRect
import io.github.psd2live.project.DrawingKit
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.math.roundToInt
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureEdits

/**
 * Drawing parts as vectors on the canvas ([WorkspaceVectorDrawing]): a drawing is a vector material whose view box is
 * its place, rendered at a texture density, and the drawing kit its parts share. Redrawing a part carries the layers
 * showing it along, so a part can be drawn, placed, looked at and drawn again.
 */
internal object WorkspaceDrawingEdits {
    const val DRAW = "material_draw"
    const val KIT = "layout_set_drawing_kit"
    const val SPLIT = "material_split_svg"
    val supported = setOf(DRAW, KIT, SPLIT)
    const val MIN_DENSITY = 0.05f
    const val MAX_DENSITY = 16f
    private val ID = Regex("[A-Za-z0-9_.:-]{1,64}")

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel, work: WorkspaceRasterWork): WorkspaceDocument =
        when (operation.operation) {
            DRAW -> draw(document, model, operation.request)
            KIT -> kit(document, model, operation.request, work)
            SPLIT -> split(document, model, operation.request, work)
            else -> throw IllegalArgumentException("Not a drawing edit: ${operation.operation}")
        }

    /** A material's texture pixels per canvas unit, from its raster over its place. */
    fun density(item: ImageAsset): Float? = item.defaultPlacement?.let { place -> (item.width / place.width + item.height / place.height) / 2f }

    fun draw(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject): WorkspaceDocument {
        val id = request.getValue("id").jsonPrimitive.content
        val pool = document.assets
        val existing = pool.asset(id)
        if (existing == null) {
            require(id.matches(ID)) { "A material id is 1-64 letters, digits, _ . : -: $id" }
            require(pool.folder(id) == null) { "$id names a material folder" }
        } else require(existing.kind == AssetKind.VECTOR) { "$id is a bitmap material; draw under another id" }
        val edits = request["edits"]?.jsonArray?.map { edit ->
            val value = edit.jsonObject
            value.getValue("id").jsonPrimitive.content to value.getValue("set").jsonObject.mapValues { (_, v) -> if (v is JsonNull) null else v.jsonPrimitive.content }
        }.orEmpty()
        val drawn = request["svg"]?.jsonPrimitive?.content ?: existing?.svg ?: throw IllegalArgumentException("Give svg to draw a new material")
        val svg = WorkspaceVectorDrawing.normalized(if (edits.isEmpty()) drawn else WorkspaceVectorDrawing.patch(drawn, edits))
        val box = WorkspaceVectorDrawing.viewBox(svg)
        val density = request["density"]?.jsonPrimitive?.float ?: existing?.let(::density) ?: 1f
        require(density.isFinite() && density in MIN_DENSITY..MAX_DENSITY) { "density is $MIN_DENSITY..$MAX_DENSITY texture pixels per canvas unit" }
        val width = (box.width * density).roundToInt().coerceAtLeast(1)
        val height = (box.height * density).roundToInt().coerceAtLeast(1)
        val max = WorkspaceMaterialFiles.MAX_VECTOR_SIDE
        require(width <= max && height <= max) { "At density $density the drawing is $width x $height pixels, over $max a side; lower the density or draw the part in pieces" }
        val folderId = if ("folder_id" in request) request["folder_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content else existing?.folderId
        folderId?.let { requireNotNull(pool.folder(it)) { "Material folder not found: $it" } }
        val name = (request["name"]?.jsonPrimitive?.content ?: existing?.name ?: id).trim()
        require(name.isNotEmpty() && name.length <= 128 && name.none(Char::isISOControl)) { "A name must be 1-128 printable characters" }
        val pixels = existing?.takeIf { it.svg == svg && it.width == width && it.height == height }?.pixels
            ?: DirectRasterPixelData(WorkspaceVectorDrawing.render(svg, document.layout.drawingKit, width, height))
        val item = existing?.copy(
            name = name, folderId = folderId, pixels = pixels, defaultPlacement = box, svg = svg,
            placementWidth = document.source.widthPx, placementHeight = document.source.heightPx,
        ) ?: ImageAsset(
            id = AssetId(id), name = name, folderId = folderId, kind = AssetKind.VECTOR, origin = AssetOrigin.HD_VECTOR,
            pixels = pixels, svg = svg, defaultPlacement = box,
            placementWidth = document.source.widthPx, placementHeight = document.source.heightPx, sourceUri = "drawing",
        )
        if (existing == item) return document
        val refs = if (existing == null) emptyList() else WorkspaceMaterialEdits.references(document, setOf(existing.id.raw))[existing.id.raw].orEmpty()
        var next = WorkspaceMaterialEdits.pinGenerationForLayers(document, refs).withAssets(pool.putAsset(item))
        return if (existing == null) next else follow(next, model, existing, item)
    }

    /**
     * Layers referencing [before] already read [after]'s pixels via [WorkspaceDocument.assets]; move those over
     * [before]'s place to [after]'s so a part redrawn larger stays aligned.
     */
    fun follow(document: WorkspaceDocument, model: RigPreviewModel, before: ImageAsset, after: ImageAsset): WorkspaceDocument {
        var next = document
        val from = before.defaultPlacement; val to = after.defaultPlacement
        for (layerId in WorkspaceMaterialEdits.references(document, setOf(before.id.raw))[before.id.raw].orEmpty()) {
            val shown = next.source.layers.firstOrNull { it.id.raw == layerId }?.displayedRect()
            if (!after.pixels.samePixelsAs(before.pixels)) {
                next = WorkspaceGenerationEdits.replacedGenerated(next, layerId)
            }
            if (shown != null && from != null && to != null && from != to && same(shown, from))
                next = WorkspaceTextureEdits.apply(next, model, WorkspaceTextureEdit.SetCanvasRect(layerId, to))
        }
        return next
    }

    private fun same(a: LayerCanvasRect, b: LayerCanvasRect): Boolean {
        val tolerance = 1e-3f * maxOf(1f, b.width, b.height)
        return abs(a.left - b.left) <= tolerance && abs(a.top - b.top) <= tolerance && abs(a.width - b.width) <= tolerance && abs(a.height - b.height) <= tolerance
    }

    fun kit(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject, work: WorkspaceRasterWork): WorkspaceDocument {
        val current = document.layout.drawingKit ?: DrawingKit()
        val colors = LinkedHashMap(current.colors)
        request["colors"]?.jsonObject?.forEach { (name, value) ->
            if (value is JsonNull) colors.remove(name) else colors[name] = value.jsonPrimitive.content
        }
        val kit = DrawingKit(colors, request["styles"]?.jsonPrimitive?.content ?: current.styles, request["defs"]?.jsonPrimitive?.content ?: current.defs)
            .takeUnless { it.isEmpty }
        if (kit == document.layout.drawingKit) return document
        var next = document.copy(layout = document.layout.copy(drawingKit = kit))
        val drawings = document.assets.assets.filter { it.kind == AssetKind.VECTOR }
        val failures = ArrayList<String>()
        drawings.forEachIndexed { index, item ->
            work.checkpoint()
            work.progress(index.toFloat() / drawings.size.coerceAtLeast(1), "Drawing ${item.name} again")
            val raster = try {
                WorkspaceVectorDrawing.render(requireNotNull(item.svg), kit, item.width, item.height)
            } catch (e: IllegalArgumentException) { failures += "${item.id.raw}: ${e.message}"; return@forEachIndexed }
            if (raster.rgba.contentEquals(item.raster.rgba)) return@forEachIndexed
            val redrawn = item.copy(pixels = DirectRasterPixelData(raster))
            val refs = WorkspaceMaterialEdits.references(next, setOf(item.id.raw))[item.id.raw].orEmpty()
            next = WorkspaceMaterialEdits.pinGenerationForLayers(next, refs).withAssets(next.assets.putAsset(redrawn))
            next = follow(next, model, item, redrawn)
        }
        require(failures.isEmpty()) { "The kit would leave drawings unresolved - ${failures.joinToString("; ")}" }
        return next
    }

    fun split(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject, work: WorkspaceRasterWork): WorkspaceDocument {
        val givenId = request["id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        val givenLayerId = request["layer_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        require((givenId == null) != (givenLayerId == null)) { "Give id (a vector material) or layer_id (a layer showing one), not both" }

        val sourceLayer = givenLayerId?.let { layerId ->
            document.source.layers.singleOrNull { it.id.raw == layerId } ?: throw IllegalArgumentException("Source layer not found: $layerId")
        }
        val materialId = givenId ?: document.assetIdOfLayer(requireNotNull(givenLayerId))?.raw
            ?: throw IllegalArgumentException("Layer $givenLayerId is not linked to a material")
        val pool = document.assets
        val item = pool.asset(materialId) ?: throw IllegalArgumentException("Material item not found: $materialId")
        require(item.kind == AssetKind.VECTOR) { "Only a vector (SVG) material can be split: $materialId" }
        val svg = requireNotNull(item.svg)

        val mode = request["mode"]?.jsonPrimitive?.content ?: "groups"
        val requestedParts = request["parts"]?.jsonArray?.map { el ->
            val obj = el.jsonObject
            val explicitId = obj["id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content?.also {
                require(it.matches(ID)) { "A material id is 1-64 letters, digits, _ . : -: $it" }
            }
            val tags = obj["tags"]?.jsonArray?.mapTo(LinkedHashSet()) { t ->
                LayerTags.normalize(t.jsonPrimitive.content).also(LayerTags::requireValid)
            }.orEmpty()
            WorkspaceVectorSplit.PartSpec(
                id = explicitId,
                name = obj["name"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
                elements = obj.getValue("elements").jsonArray.map { it.jsonPrimitive.content },
                tags = tags,
            )
        }
        require(item.hdOriginal == null || !requestedParts.isNullOrEmpty()) {
            "An HD drawing requires explicit, artist-confirmed parts. Use the paint order preview to inspect it."
        }
        val keepRemainder = request["keep_remainder"]?.jsonPrimitive?.boolean ?: false
        val cropToBounds = request["crop_to_bounds"]?.jsonPrimitive?.boolean ?: true
        val basePlacement = sourceLayer?.displayedRect() ?: item.defaultPlacement ?: WorkspaceVectorDrawing.viewBox(svg)
        val inheritedDensity = sourceLayer?.let { l ->
            (l.raster.width / basePlacement.width + l.raster.height / basePlacement.height) / 2f
        } ?: density(item) ?: 1f
        val targetDensity = (request["density"]?.jsonPrimitive?.float ?: inheritedDensity)
            .coerceIn(MIN_DENSITY, MAX_DENSITY)

        val parts = WorkspaceVectorSplit.split(
            svg = svg,
            kit = document.layout.drawingKit,
            mode = mode,
            requestedParts = requestedParts,
            keepRemainder = keepRemainder,
            cropToBounds = cropToBounds,
            density = targetDensity,
            basePlacement = basePlacement,
            checkCancelled = work::checkpoint,
        )

        val destinationParent = if ("folder_id" in request) {
            request["folder_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content?.also {
                requireNotNull(pool.folder(it)) { "Material folder not found: $it" }
            }
        } else {
            item.folderId
        }

        val takenIds = HashSet<String>().apply {
            pool.folders.mapTo(this) { it.id }
            pool.assets.mapTo(this) { it.id.raw }
        }
        val folderName = "${item.name} parts".take(WorkspaceMaterialEdits.MAX_NAME)
        val splitFolderId = StableIds.fresh(StableIds.stem("folder_", destinationParent, item.id.raw, "parts")) { it in takenIds }
        takenIds += splitFolderId
        val newFolder = AssetFolder(splitFolderId, folderName, destinationParent, tags = item.tags, origin = item.sourceUri)

        val canvasW = document.source.widthPx
        val canvasH = document.source.heightPx
        val newItems = ArrayList<ImageAsset>(parts.size)
        for ((index, part) in parts.withIndex()) {
            val partId = part.id?.also {
                require(it !in takenIds) { "Material id is already taken: $it" }
            } ?: StableIds.fresh(StableIds.stem("mat_", item.id.raw, index, part.name)) { it in takenIds }
            takenIds += partId
            newItems += ImageAsset(
                id = AssetId(partId),
                name = part.name.trim().take(WorkspaceMaterialEdits.MAX_NAME).ifEmpty { "part ${index + 1}" },
                folderId = splitFolderId,
                kind = AssetKind.VECTOR,
                origin = AssetOrigin.HD_VECTOR,
                pixels = DirectRasterPixelData(part.raster),
                svg = part.svg,
                defaultPlacement = part.placement,
                placementWidth = canvasW,
                placementHeight = canvasH,
                tags = part.tags,
                sourceUri = "split:${item.id.raw}#$index",
                opacity = item.opacity,
                visible = item.visible,
                defaultReference = item.defaultReference,
            )
        }

        var next = document.withAssets(AssetPool(pool.folders + newFolder, pool.assets + newItems))

        val placeLayers = request["place_layers"]?.jsonPrimitive?.boolean ?: (givenLayerId != null)
        if (!placeLayers) return next

        val replaceSource = request["replace_source_layer"]?.jsonPrimitive?.boolean ?: (givenLayerId != null)
        val parentDeformerId = if (givenLayerId != null) {
            model.rig.puppet.drawables.firstOrNull { model.rig.ownLayerIdByDrawableId[it.id.raw] == givenLayerId }?.parentDeformerId?.raw
        } else null

        val takenLayers = HashSet<String>().apply {
            next.source.layers.mapTo(this) { it.id.raw }
        }
        val placedIds = ArrayList<String>(newItems.size)
        val isReference = givenLayerId != null && givenLayerId in document.layout.referenceLayerIds
        for (newItem in newItems) {
            work.checkpoint()
            val layerId = StableIds.fresh(StableIds.stem("placed_", newItem.id.raw)) { it in takenLayers }
            takenLayers += layerId
            placedIds += layerId
            next = WorkspaceMaterialEdits.place(next, model, newItem.id.raw, newItem.defaultPlacement, null, layerId, reference = isReference)
        }

        if (givenLayerId != null) {
            next = WorkspaceDrawOrderEdits.beside(next, model, givenLayerId, placedIds, inFront = true, separateSlots = true)
            if (parentDeformerId != null) {
                next = WorkspaceLayerInsertionEdits.materialize(next, model, placedIds.toSet(), parentDeformerId, work::checkpoint)
            }
            if (replaceSource) {
                next = WorkspaceLayerEdits.delete(next, model, givenLayerId)
            }
        } else {
            next = WorkspaceLayerInsertionEdits.materialize(next, model, placedIds.toSet(), null, work::checkpoint)
        }
        return next
    }
}
