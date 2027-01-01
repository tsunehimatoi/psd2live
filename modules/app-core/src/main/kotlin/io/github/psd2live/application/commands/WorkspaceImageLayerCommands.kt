/** Image and SVG layer import command decoding rasters off-thread and committing as one transaction. */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.project.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.SourceLayerKind
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.ceil
import kotlin.math.roundToInt
import io.github.psd2live.core.import.LayerImport
import io.github.psd2live.core.import.LayerSizeBudget

/** Decode privately, then publish the complete insertion as one document transaction. */
class WorkspaceImageLayerCommands(private val runtime: WorkspaceRuntime<RigPreviewModel>) {
    private val commands = WorkspaceDocumentCommands(runtime)

    private class PreparedImport(
        val layer: WorkspaceSourceLayer,
        val svgEntry: WorkspaceMaterialFiles.Entry?,
    )

    suspend fun importImages(projectId: String, state: String, paths: List<Path>, insertion: ImageLayerInsertion, summary: String,
                             author: MutationAuthor,
                             beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> }): WorkspaceLayerCommit {
        val before = runtime.capture()
        if (before.state != state) throw WorkspaceConflict(state, before.state)
        require(before.projectId == projectId) { "Operation targets another project" }
        val context = currentCoroutineContext()
        val job = context[WorkspaceLayerJobExecution]
        job?.check(OP)
        context.ensureActive()
        require(paths.size in 1..128) { "Import requires 1..128 image paths" }
        require(paths.all { it.isAbsolute }) { "Image paths must be absolute" }
        val parent = insertion.parentDeformerId
        require(parent == null || before.model.rig.puppet.deformers.any { it.id.raw == parent }) { "Parent deformer not found" }
        require(insertion.anchorLayerId == null || before.document.source.layers.any { it.id.raw == insertion.anchorLayerId } ||
            before.model.rig.puppet.drawables.any { it.id.raw == insertion.anchorLayerId }) { "Anchor layer not found: ${insertion.anchorLayerId}" }
        val canvasW = before.document.source.widthPx
        val canvasH = before.document.source.heightPx
        val kit = before.document.layout.drawingKit
        val imports = runInterruptible(Dispatchers.Default) {
            var pixels = 0L
            // A fresh ID per imported layer: undoing an import and importing the same file again never revives state kept
            // under the earlier layer's ID.
            val taken = before.document.source.layers.mapTo(HashSet()) { it.id.raw }
            paths.mapIndexed { index, path ->
                context.ensureActive()
                context[WorkspaceJobContext]?.progress(0.05f + 0.2f * index / paths.size, "Reading image ${index + 1}/${paths.size}")
                val file = path.toFile()
                val displayName = LayerImport.displayNameOf(file)
                val id = StableIds.fresh(StableIds.stem("import:", displayName, index, before.state)) { it in taken }
                taken += id
                if (LayerImport.isSvgFile(file)) {
                    require(Files.isRegularFile(path) && Files.size(path) <= WorkspaceVectorDrawing.MAX_LENGTH) {
                        "SVG must be a readable file of at most ${WorkspaceVectorDrawing.MAX_LENGTH / 1024 / 1024} MiB: ${file.name}"
                    }
                    val prepared = WorkspaceVectorDrawing.prepareExternal(Files.readString(path))
                    val baseRect = LayerImport.fittedRect(
                        prepared.viewBox.width.roundToInt().coerceAtLeast(1),
                        prepared.viewBox.height.roundToInt().coerceAtLeast(1),
                        canvasW,
                        canvasH,
                    )
                    val rect = insertion.centre?.let { LayerImport.centred(baseRect, it, canvasW, canvasH) } ?: baseRect
                    val (w, h) = WorkspaceVectorDrawing.clampRasterSize(
                        maxOf(prepared.naturalWidth.toFloat(), ceil(rect.width)),
                        maxOf(prepared.naturalHeight.toFloat(), ceil(rect.height)),
                    )
                    val raster = WorkspaceVectorDrawing.render(prepared.svg, kit, w, h)
                    pixels += w.toLong() * h
                    require(pixels <= 33_554_432L) { "Image batch exceeds 32 megapixels" }
                    LayerSizeBudget.require(raster.width, raster.height, rect)
                    val (bounds, stored) = LayerSizeBudget.enclosing(rect)
                    val layer = WorkspaceSourceLayer(
                        id = LayerId(id),
                        name = displayName,
                        groupPath = "",
                        kind = SourceLayerKind.Raster,
                        visible = true,
                        order = 0,
                        bounds = bounds,
                        opacity = 1f,
                        clipped = false,
                        blend = LayerBlend.Normal,
                        channelMask = ChannelMask.ALL,
                        raster = raster,
                        sourceAssetId = null,
                        sourceSpatialReferenceId = null,
                        derived = true,
                        rect = stored,
                    )
                    val entry = WorkspaceMaterialFiles.Entry(
                        name = displayName,
                        folder = listOf(IMPORTED_FOLDER),
                        kind = io.github.psd2live.document.asset.AssetKind.VECTOR,
                        raster = raster,
                        placement = rect,
                        svg = prepared.svg,
                        origin = file.name,
                        placementWidth = canvasW,
                        placementHeight = canvasH,
                        assetOrigin = io.github.psd2live.document.asset.AssetOrigin.HD_VECTOR,
                    )
                    PreparedImport(layer, entry)
                } else {
                    val image = LayerImport.decodeRasterFile(file, { context.ensureActive() })
                    pixels += image.width.toLong() * image.height
                    require(pixels <= 33_554_432L) { "Image batch exceeds 32 megapixels" }
                    PreparedImport(
                        LayerImport.placedLayer(image, canvasW, canvasH, displayName, id,
                            checkCancelled = { context.ensureActive() }, centre = insertion.centre),
                        null,
                    )
                }
            }
        }
        val layers = imports.map { it.layer }
        val svgByLayer = imports.mapNotNull { imp -> imp.svgEntry?.let { imp.layer.id.raw to it } }
        context.ensureActive()
        val ids = layers.map { it.id.raw }
        val layerIds = ids.toSet()
        val rasterLayerIds = layerIds - svgByLayer.mapTo(HashSet()) { it.first }
        val committed = commands.executeCandidate(projectId, state, summary, author, mutation = { document, model ->
            context.ensureActive()
            val existingBindings = document.layerAssetIds()
            val all = document.source.layers + layers
            val source = WorkspaceSourceArt(document.source.widthPx, document.source.heightPx,
                all.mapIndexed { index, layer -> WorkspaceSourceLayer.copyOf(layer, all.lastIndex - index) }, document.source.groups)
            // Its mesh exists immediately in the authored rig. Explicit generation can later adopt that same topology.
            val candidate = document.copy(source = source, layerVisibility = document.layerVisibility + ids.associateWith { true },
                layout = if (insertion.reference) document.layout.copy(referenceLayerIds = document.layout.referenceLayerIds + ids)
                    else document.layout.copy(generation = document.layout.generation.let { it.copy(pendingLayerIds = it.pendingLayerIds + ids) }),
                layerOverrides = document.layerOverrides + ids.associateWith { LayerClassificationOverride(LayerType.PRESET, SemanticTag.UNKNOWN, Side.NONE) })
            // Each image enters AssetPool once and backs its layer directly while preserving all existing layer-asset links.
            var linked = if (rasterLayerIds.isEmpty()) candidate else
                WorkspaceMaterialEdits.addLinked(
                    candidate, IMPORTED_FOLDER, IMPORTED_FOLDER,
                    checkCancelled = { context.ensureActive() },
                    only = rasterLayerIds,
                    origin = io.github.psd2live.document.asset.AssetOrigin.USER_IMPORT,
                    existingLayerAssetIds = existingBindings,
                )
            if (svgByLayer.isNotEmpty()) {
                val (withVectors, vectorIds) = WorkspaceMaterialEdits.addEntries(linked, svgByLayer.map { it.second }, null, checkCancelled = { context.ensureActive() })
                val mapping = existingBindings + withVectors.layerAssetIds() + svgByLayer.map { it.first }.zip(vectorIds)
                val (pool, backed) = io.github.psd2live.document.asset.AssetPoolBuilder.rebind(
                    source = withVectors.source,
                    pool = withVectors.assets,
                    layerAssetIds = mapping,
                    referenceLayerIds = withVectors.layout.referenceLayerIds,
                )
                linked = withVectors.copy(source = backed, assets = pool)
            }
            val placed = WorkspaceLayerInsertionEdits.materialize(linked, model, layerIds, parent) { context.ensureActive() }
            insertion.anchorLayerId?.let { anchor -> WorkspaceDrawOrderEdits.beside(placed, model, anchor, ids, insertion.inFront) } ?: placed
        }, beforeCommit = { captured, document, model ->
            context.ensureActive()
            context[WorkspaceJobContext]?.progress(0.95f, "Committing imported images")
            if (parent != null) {
                val meshes = model.rig.puppet.drawables.groupBy { model.rig.ownLayerIdByDrawableId[it.id.raw] }
                for (id in ids) {
                    val mesh = meshes[id]?.singleOrNull()
                    require(mesh?.mesh != null && mesh.parentDeformerId?.raw == parent) { "Could not place layer $id under $parent" }
                }
            }
            validateRegisteredNeutral(model, layerIds)
            beforeCommit(captured, document, model)
        })
        val mutation = WorkspaceMutationResult(committed.capture.historyHead, committed.capture.revision,
            if (committed.applied) ids else emptyList(), summary,
            affectedObjectIds = if (committed.applied) WorkspaceDocumentCommands.createdObjectIds(before.model.rig.puppet,
                committed.capture.model.rig.puppet) else emptyList(), applied = committed.applied,
            state = committed.capture.state, projectId = committed.capture.projectId)
        job?.committed(OP, mutation.layerResult())
        return WorkspaceLayerCommit(committed, mutation)
    }

    companion object {
        const val OP = "layer_import_images"
        /** The library folder imported images' materials go in. */
        const val IMPORTED_FOLDER = "Imported images"
    }

}
