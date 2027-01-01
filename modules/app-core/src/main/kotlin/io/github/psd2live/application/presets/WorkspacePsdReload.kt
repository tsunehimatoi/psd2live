/** Refreshes external PSD art without replacing the project or unaffected authored geometry. */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.*
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureEdits
import io.github.psd2live.application.atlas.WorkspaceTextureImage

/** Refresh external art without replacing the project or regenerating unaffected authored geometry. */
object WorkspacePsdReload {
    private val pipeline = PSD2LivePipeline()

    fun prepare(document: WorkspaceDocument, model: RigPreviewModel, original: SourceArt, incoming: SourceArt,
                checkpoint: () -> Unit = {}): WorkspaceDocument {
        require(document.atlas.mode != io.github.psd2live.document.atlas.AtlasMode.EXTERNAL) { tr("psdReload.sourceRequired") }
        require(original.widthPx == incoming.widthPx && original.heightPx == incoming.heightPx &&
            document.source.widthPx == original.widthPx && document.source.heightPx == original.heightPx) { tr("psdReload.canvasChanged") }
        val previous = original.layers.associateBy { it.id.raw }
        val refreshed = incoming.layers.associateBy { it.id.raw }
        // Folders are organisation only: they may be added, removed or renamed, and layers may move between them.
        require(previous.size == original.layers.size && refreshed.size == incoming.layers.size &&
            refreshed.keys.containsAll(previous.keys)) { tr("psdReload.layersChanged") }
        // Validate every layer before preparing any replacement, including hidden and empty layers.
        incoming.layers.forEach { next ->
            checkpoint()
            val old = previous[next.id.raw] ?: document.source.layers.singleOrNull { it.id == next.id } ?: return@forEach
            // Its rectangle may change (art that grows past its old edge); the layer itself must stay the same one.
            require(old.name == next.name &&
                old.opacity == next.opacity && old.blend == next.blend && old.clipped == next.clipped &&
                old.channelMask == next.channelMask && old.kind == next.kind) { tr("psdReload.layersChanged") }
        }
        var candidate = document
        val work = object : WorkspaceRasterWork {
            override fun checkpoint() = checkpoint.invoke()
            override fun progress(fraction: Float, message: String) = checkpoint()
        }
        incoming.layers.forEach { layer ->
            checkpoint()
            val current = candidate.source.layers.singleOrNull { it.id == layer.id }
            // Add external layers after existing-layer edits, so their Layout preview never enters a mesh migration.
            if (layer.id.raw !in previous && current == null) return@forEach
            val old = previous[layer.id.raw]
            if (current == null) {
                // A local split/deletion is retained when its external source has not changed.
                require(old != null && samePixels(old, layer)) {
                    tr("psdReload.layerUnavailable", layer.name)
                }
                return@forEach
            }
            // A layer unchanged in the external PSD keeps any local painting or texture replacement in the project.
            if (old != null && old.bounds == layer.bounds && samePixels(old, layer)) return@forEach
            if (layer.raster.width <= 0 || layer.raster.height <= 0) {
                if (hasPaintedPixels(current.raster)) {
                    val width = current.raster.width.coerceAtLeast(1)
                    val height = current.raster.height.coerceAtLeast(1)
                    val empty = io.github.psd2live.document.art.LayerRaster(width, height, ByteArray(width * height * 4))
                    candidate = WorkspaceTextureEdits.apply(candidate, workingModel(candidate, model),
                        WorkspaceTextureEdit.ReplaceImage(layer.id.raw, WorkspaceTextureImage.Raster(empty)), checkpoint)
                }
            } else if (current.bounds != layer.bounds ||
                current.raster.width != layer.raster.width || current.raster.height != layer.raster.height ||
                !current.raster.rgba.contentEquals(layer.raster.rgba)) {
                val hasMesh = model.rig.puppet.drawables.any { it.mesh != null && model.rig.layerIdByDrawableId[it.id.raw] == layer.id.raw }
                if (current.bounds != layer.bounds || current.raster.width != layer.raster.width || current.raster.height != layer.raster.height) {
                    if (!hasMesh || layer.id.raw in WorkspaceLayoutPreview.pendingIds(candidate)) {
                        candidate = candidate.copy(
                            source = WorkspaceSourceArt(candidate.source.widthPx, candidate.source.heightPx,
                                candidate.source.layers.map { if (it.id != layer.id) it else (WorkspaceSourceLayer.copyOf(it, it.order) as WorkspaceSourceLayer)
                                    .copy(bounds = layer.bounds, raster = layer.raster, rect = null) }, candidate.source.groups),
                        )
                        return@forEach
                    }
                    // A new rectangle: an image replacement would stretch the pixels over the old one, so paint them over
                    // the new one and rebuild the mesh from them, migrating its forms, weights, paths and glue.
                    val working = workingModel(candidate, model)
                    val painted = WorkspaceRasterEdits.prepare(candidate, working, WorkspacePaintRaster(layer.id.raw, layer.raster,
                        rebuildMesh = true, rect = LayerCanvasRect.of(layer.bounds)), work)
                    // Painting crops or expands the asset rect; keep the PSD's own raster and rectangle so the next reload
                    // matches, and shift the rebuilt mesh's assetUvs back into the PSD layer's local raster origin.
                    val paintedRect = painted.source.layers.singleOrNull { it.id == layer.id }?.canvasRect()
                    val shiftedScene = if (painted.scene.meshes.isNotEmpty() && paintedRect != null &&
                        (paintedRect.left != layer.bounds.left.toFloat() || paintedRect.top != layer.bounds.top.toFloat())
                    ) {
                        val dx = paintedRect.left - layer.bounds.left.toFloat()
                        val dy = paintedRect.top - layer.bounds.top.toFloat()
                        painted.scene.copy(
                            meshes = painted.scene.meshes.map { m ->
                                if (m.layerId == layer.id.raw) m.shiftedAssetUvs(dx, dy) else m
                            },
                        )
                    } else painted.scene
                    candidate = painted.copy(
                        source = WorkspaceSourceArt(painted.source.widthPx, painted.source.heightPx,
                            painted.source.layers.map { if (it.id != layer.id) it else (WorkspaceSourceLayer.copyOf(it, it.order) as WorkspaceSourceLayer)
                                .copy(bounds = layer.bounds, raster = layer.raster, rect = null) }, painted.source.groups),
                        scene = shiftedScene,
                    )
                    return@forEach
                }
                val working = workingModel(candidate, model)
                val replaced = WorkspaceTextureEdits.apply(candidate, working,
                    WorkspaceTextureEdit.ReplaceImage(layer.id.raw, WorkspaceTextureImage.Raster(layer.raster)), checkpoint)
                val nextSource = working.analysis.source.let { source -> WorkspaceSourceArt(source.widthPx, source.heightPx,
                    source.layers.map { if (it.id == layer.id) replaced.source.layers.single { next -> next.id == layer.id } else it }, source.groups) }
                val uncovered = MeshCoverage.uncovered(working.copy(analysis = working.analysis.copy(source = nextSource)), layer.id.raw)
                if (uncovered != null && uncovered > 0f && layer.id.raw !in WorkspaceLayoutPreview.pendingIds(candidate)) {
                    // Reuse paint's topology migration: meshes, forms, weights, paths and glue stay bound.
                    val afterReplace = workingModel(replaced, model)
                    candidate = WorkspaceRasterEdits.prepare(replaced, afterReplace, WorkspacePaintRaster(layer.id.raw, layer.raster,
                        rebuildMesh = true, preserveSourceRaster = true, rect = current.canvasRect()), work)
                } else candidate = replaced
            }
        }
        val pending = candidate.layout.generation.pendingLayerIds.toMutableSet()
        var layers = candidate.source.layers
        var visibility = candidate.layerVisibility
        // The PSD's folders replace the old ones; folders added inside psd2live are kept. A folder's visibility hides its
        // layers, as Photoshop shows them; the rig only knows layer visibility.
        val external = original.groups.mapTo(HashSet()) { it.path } + incoming.groups.map { it.path }
        val groups = incoming.groups.map { WorkspaceSourceGroup(it.path, it.name, it.visible, it.opacity, it.clipped, it.blend, it.passThrough) } +
            candidate.source.groups.filter { it.path !in external }
        var addedAny = false
        var orderChanged = false
        incoming.layers.forEach { layer ->
            checkpoint()
            val current = layers.singleOrNull { it.id == layer.id }
            val isShown = shown(layer, incoming.groups)
            if (layer.id.raw !in previous && current == null) {
                layers = layers + WorkspaceSourceLayer.copyOf(layer, layer.order)
                pending += layer.id.raw
                visibility = visibility + (layer.id.raw to isShown)
                addedAny = true
            } else if (current != null) {
                if (current.order != layer.order) orderChanged = true
                if (current.visible != layer.visible || current.groupPath != layer.groupPath || current.order != layer.order) {
                    layers = layers.map { if (it.id != layer.id) it else
                        (WorkspaceSourceLayer.copyOf(it, layer.order) as WorkspaceSourceLayer).copy(visible = layer.visible, groupPath = layer.groupPath) }
                }
                if (shown(current, candidate.source.groups) != isShown) visibility = visibility + (layer.id.raw to isShown)
            }
            // A formerly empty/hidden source layer needs its first mesh even if its visibility did not change.
            if (isShown && current != null &&
                model.rig.puppet.drawables.none { it.mesh != null && model.rig.layerIdByDrawableId[it.id.raw] == layer.id.raw } &&
                hasPaintedPixels(layer.raster)) pending += layer.id.raw
        }
        if (addedAny || orderChanged) {
            layers = syncLayerOrder(layers, incoming)
        }
        if (layers !== candidate.source.layers || groups != candidate.source.groups || visibility != candidate.layerVisibility ||
            pending != candidate.layout.generation.pendingLayerIds) {
            val nextScene = if (candidate.scene.meshes.isNotEmpty() && visibility != candidate.layerVisibility) {
                candidate.scene.copy(
                    meshes = candidate.scene.meshes.map { m ->
                        val v = m.layerId?.let(visibility::get)
                        if (v != null && v != m.visible) m.copy(visible = v) else m
                    },
                )
            } else candidate.scene
            candidate = candidate.copy(source = WorkspaceSourceArt(candidate.source.widthPx, candidate.source.heightPx, layers, groups),
                layerVisibility = visibility, layout = candidate.layout.copy(generation = candidate.layout.generation.copy(pendingLayerIds = pending)),
                scene = nextScene)
        }
        // Sync any newly added or unbacked PSD layers directly into AssetPool (zero post-hoc reconciliation).
        val addedLayerIds = candidate.source.layers.mapTo(LinkedHashSet()) { it.id.raw } - document.source.layers.mapTo(HashSet()) { it.id.raw }
        val unbackedIds = candidate.source.layers.filter { candidate.assetIdOfLayer(it.id.raw) == null && it.raster.width > 0 && it.raster.height > 0 }
            .mapTo(LinkedHashSet()) { it.id.raw }
        val toIngest = addedLayerIds + unbackedIds
        if (toIngest.isNotEmpty() || candidate.assets.assets.isNotEmpty()) {
            // Ensure updated pixels of existing layers also update their backing AssetPool entries when source was rewritten.
            var pool = candidate.assets
            val backedMapping = LinkedHashMap(candidate.layerAssetIds())
            val origAssetByLayer = document.layerAssetIds()
            for (layer in candidate.source.layers) {
                val aid = backedMapping[layer.id.raw] ?: origAssetByLayer[layer.id.raw] ?: continue
                val existingAsset = pool.asset(aid) ?: continue
                backedMapping[layer.id.raw] = aid
                if (layer.raster.width > 0 && layer.raster.height > 0 &&
                    (existingAsset.width != layer.raster.width || existingAsset.height != layer.raster.height ||
                        !existingAsset.raster.rgba.contentEquals(layer.raster.rgba))
                ) {
                    pool = pool.updatePixels(aid, io.github.psd2live.document.asset.DirectRasterPixelData(layer.raster),
                        origin = io.github.psd2live.document.asset.AssetOrigin.PSD_LAYER)
                }
            }
            val (finalPool, backed) = io.github.psd2live.document.asset.AssetPoolBuilder.rebind(
                source = candidate.source,
                pool = pool,
                layerAssetIds = backedMapping,
                origin = io.github.psd2live.document.asset.AssetOrigin.PSD_LAYER,
                folderName = WorkspaceMaterialEdits.LAYERS_FOLDER,
                referenceLayerIds = candidate.layout.referenceLayerIds,
            )
            val syncedScene = if (candidate.scene.meshes.isNotEmpty()) {
                candidate.scene.copy(layers = backed.records)
            } else candidate.scene
            candidate = candidate.copy(source = backed, assets = finalPool, scene = syncedScene)
        }
        if (candidate.scene.meshes.isNotEmpty()) {
            val meshedLayers = candidate.scene.meshes.mapNotNullTo(HashSet()) { it.layerId }
            val toMaterialize = candidate.source.layers.filter { layer ->
                layer.id.raw in candidate.layout.generation.pendingLayerIds &&
                    layer.id.raw !in meshedLayers &&
                    hasPaintedPixels(layer.raster) &&
                    candidate.assetIdOfLayer(layer.id.raw) != null
            }
            if (toMaterialize.isNotEmpty()) {
                val cfg = candidate.config()
                val layerIndexById = candidate.source.layers.withIndex().associate { (idx, l) -> l.id.raw to idx }
                val orderByLayer = candidate.scene.meshes.filter { it.layerId != null }.associate { requireNotNull(it.layerId) to it.drawOrder }.toMutableMap()
                val takenMeshIds = candidate.scene.meshes.mapTo(HashSet()) { it.id }
                val stubs = ArrayList<Pair<io.github.psd2live.document.art.SourceLayer, io.github.psd2live.document.scene.ArtMeshNode>>()
                for (layer in toMaterialize) {
                    checkpoint()
                    val assetId = candidate.assetIdOfLayer(layer.id.raw) ?: continue
                    if (candidate.assets.asset(assetId) == null) continue
                    val idx = layerIndexById[layer.id.raw] ?: 0
                    val prevOrder = (idx - 1 downTo 0).firstNotNullOfOrNull { i -> orderByLayer[candidate.source.layers[i].id.raw] }
                    val nextOrder = (idx + 1 until candidate.source.layers.size).firstNotNullOfOrNull { i -> orderByLayer[candidate.source.layers[i].id.raw] }
                    val drawOrder = when {
                        prevOrder != null && nextOrder != null -> (prevOrder + nextOrder) * 0.5f
                        prevOrder != null -> prevOrder + 1f
                        nextOrder != null -> nextOrder - 1f
                        else -> 500f
                    }
                    val meshId = StableIds.fresh(StableIds.stem("ArtMesh", layer.name, layer.id.raw)) { it in takenMeshIds }
                    takenMeshIds += meshId
                    stubs += layer to io.github.psd2live.document.scene.ArtMeshNode(
                        id = meshId,
                        name = layer.name,
                        assetId = assetId,
                        layerId = layer.id.raw,
                        restPositions = FloatArray(0),
                        assetUvs = FloatArray(0),
                        indices = IntArray(0),
                        drawOrder = drawOrder,
                        opacity = layer.opacity,
                        visible = candidate.layerVisibility[layer.id.raw] ?: layer.visible,
                    )
                    orderByLayer[layer.id.raw] = drawOrder
                }
                if (stubs.isNotEmpty()) {
                    var rebuilt = candidate.scene.copy(
                        meshes = candidate.scene.meshes + stubs.map { it.second },
                        rootChildren = candidate.scene.rootChildren + stubs.map { io.github.psd2live.document.scene.SceneChildRef.MeshRef(it.second.id) },
                        layers = (candidate.source as? io.github.psd2live.document.asset.AssetBackedSourceArt)?.records ?: candidate.scene.layers,
                    )
                    for ((layer, stub) in stubs) {
                        val meshSettings = candidate.meshOverrides[layer.id.raw] ?: cfg.defaultMeshSettings(null)
                        val nextAttempt = runCatching {
                            io.github.psd2live.core.scene.SceneMutations.rebuildMeshFromAsset(
                                scene = rebuilt,
                                assets = candidate.assets,
                                meshId = stub.id,
                                layer = layer,
                                settings = meshSettings,
                                alphaThreshold = cfg.alphaThresholdFor(layer.id.raw),
                                coverAllAlpha = cfg.alphaCoverageFor(layer.id.raw),
                            )
                        }.getOrNull()
                        if (nextAttempt != null) rebuilt = nextAttempt
                        else rebuilt = rebuilt.removeMeshes(setOf(stub.id))
                    }
                    candidate = candidate.withScene(rebuilt)
                }
            }
        }
        return candidate
    }

    private fun samePixels(a: io.github.psd2live.document.art.SourceLayer, b: io.github.psd2live.document.art.SourceLayer) =
        a.raster.width == b.raster.width && a.raster.height == b.raster.height && a.raster.rgba.contentEquals(b.raster.rgba)

    private fun hasPaintedPixels(raster: io.github.psd2live.document.art.LayerRaster) =
        (3 until raster.rgba.size step 4).any { raster.rgba[it].toInt() != 0 }

    private fun workingModel(document: WorkspaceDocument, base: RigPreviewModel): RigPreviewModel {
        if (document.source === base.analysis.source && document.rigEdits === base.config.rigEdits) return base
        val byId = document.source.layers.associateBy { it.id }
        val layers = base.analysis.layers.map { cl ->
            val next = byId[cl.source.id] ?: return@map cl
            if (next === cl.source) cl else cl.copy(source = CanvasDensity.canvasLayer(next))
        }
        return base.copy(
            analysis = base.analysis.copy(source = document.source, layers = layers),
            config = document.config(),
        )
    }

    private fun syncLayerOrder(
        layers: List<io.github.psd2live.document.art.SourceLayer>,
        incoming: SourceArt,
    ): List<io.github.psd2live.document.art.SourceLayer> {
        val byId = layers.associateBy { it.id.raw }
        val incomingIds = incoming.layers.mapTo(HashSet()) { it.id.raw }
        if (layers.all { it.id.raw in incomingIds }) {
            return incoming.layers.mapNotNull { byId[it.id.raw] }
        }
        val placed = LinkedHashSet<String>()
        val ordered = mutableListOf<io.github.psd2live.document.art.SourceLayer>()
        for (layer in incoming.layers) {
            val item = byId[layer.id.raw] ?: continue
            if (placed.add(item.id.raw)) ordered += item
        }
        for (layer in layers) {
            if (placed.add(layer.id.raw)) ordered += layer
        }
        return ordered.mapIndexed { index, layer ->
            val nextOrder = ordered.size - 1 - index
            if (layer.order == nextOrder) layer else WorkspaceSourceLayer.copyOf(layer, nextOrder)
        }
    }

    private fun shown(layer: io.github.psd2live.document.art.SourceLayer, groups: List<io.github.psd2live.document.art.SourceGroup>) = layer.visible &&
        groups.none { !it.visible && (layer.groupPath == it.path || layer.groupPath.startsWith(it.path + "/")) }
}
