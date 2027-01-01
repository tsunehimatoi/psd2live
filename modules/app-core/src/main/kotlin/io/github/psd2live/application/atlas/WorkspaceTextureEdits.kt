/** Pure texture edit parsing, layer image/rect mutations, and conflict verification on document candidates. */
package io.github.psd2live.application.atlas

import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceGenerationEdits
import io.github.psd2live.application.WorkspaceLayerTransform
import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.application.WorkspaceMaterialFiles
import io.github.psd2live.application.WorkspaceVectorDrawing
import io.github.psd2live.application.asset.AssetReferenceGraph
import io.github.psd2live.application.decodePngBase64
import io.github.psd2live.codec.FileKind
import io.github.psd2live.codec.FormatRegistry
import io.github.psd2live.codec.image.RasterCodec
import io.github.psd2live.core.LayerImageReplace
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StableIds
import io.github.psd2live.core.defaultMeshSettings
import io.github.psd2live.core.import.LayerImport
import io.github.psd2live.core.scene.SceneMutations
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.displayedRect
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.document.storedCanvasRect
import io.github.psd2live.project.WorkspaceDocument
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
    internal val pageSizes = (8..14).map { 1 shl it }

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
            is WorkspaceTextureEdit.SetPixelDensity -> atlasDensityEdit(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.SetTile -> atlasTileEdit(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.SetBudget -> atlasBudgetEdit(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.Pack -> atlasPackEdit(document, model, edit, checkCancelled)
            is WorkspaceTextureEdit.TakeOver -> atlasTakeOverEdit(document, model, edit, checkCancelled)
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

    internal fun requireTextureLayer(document: WorkspaceDocument, model: RigPreviewModel, id: String) {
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
            val graph = AssetReferenceGraph.build(document)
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
