package io.github.psd2live.core.modifier

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.document.art.*
import io.github.psd2live.core.atlas.AtlasEngine

/** Modifier raster asset attachment and transparent AssetPool ingestion. */
internal object RigModifierRasterAssets {
    fun resolve(input: RigIR, outputs: List<ModifierRasterOutput>, checkpoint: () -> Unit): RigIR =
        attach(input, outputs, PipelineConfig(), checkpoint)

    fun sourceOrder(base: List<ClassifiedLayer>, assets: List<ClassifiedLayer>): List<ClassifiedLayer> {
        val ids = base.mapTo(HashSet()) { it.source.id.raw }
        val ribbons = assets.filter { MouthLipLayer.isLipId(it.source.id.raw) && it.source.id.raw.substringBeforeLast("::mouth-lip-") in ids }
        val byOwner = ribbons.groupBy { it.source.id.raw.substringBeforeLast("::mouth-lip-") }
        return base.flatMap { byOwner[it.source.id.raw].orEmpty().sortedBy { lip -> lip.source.id.raw } + it } +
            (assets - ribbons.toSet())
    }

    fun layers(rig: BuiltRig, config: PipelineConfig): List<ClassifiedLayer> {
        val sources = rig.puppet.sources.associateBy { it.id }
        return rig.modifierRasterAssets.mapNotNull { art ->
            val tile = requireNotNull(rig.puppet.atlas.tileById[io.github.psd2live.rig.model.AtlasTileId(art.tile)]) {
                "Stored modifier raster has no tile: ${art.tile}"
            }
            val reference = requireNotNull(tile.source) { "Stored modifier tile has no source: ${art.tile}" }
            val source = sources.getValue(reference.sourceId).layers.single { it.key == reference.layerKey }
            require(art.width == tile.width && art.height == tile.height &&
                art.width.toLong() * art.height * 4 == art.rgba.size.toLong()) { "Invalid stored modifier raster: ${art.tile}" }
            val layer = WorkspaceSourceLayer(LayerId(source.key), source.name, source.groupPath, SourceLayerKind.Raster,
                source.visible, Int.MAX_VALUE, LayerBounds(source.left, source.top, source.width, source.height), 1f, false,
                LayerBlend.Normal, ChannelMask.ALL, LayerRaster(art.width, art.height, art.rgba.shared()), null, null, true)
            CharacterAnalyzer.classify(layer, config)
        }
    }

    data class Ribbon(val owner: DrawableId, val drawable: Drawable, val asset: ClassifiedLayer, val paths: List<DeformPath>)

    fun attachRibbons(rig: RigIR, ribbons: List<Ribbon>, config: PipelineConfig): RigIR {
        if (ribbons.isEmpty()) return rig
        val generated = RigIrMapper.toIr(PuppetModel(emptyList(), emptyList(), emptyList(), ribbons.map { it.drawable },
            emptyList(), null, deformPaths = ribbons.flatMap { it.paths }))
        val meshes = generated.meshes.associateBy { it.id }
        val paths = generated.authoring.paths.groupBy { it.mesh }
        val owners = rig.meshes.associateBy { it.id }
        val outputs = ribbons.map { ribbon ->
            val source = ribbon.asset.source
            ModifierRasterOutput(owners.getValue(ribbon.owner.raw), meshes.getValue(ribbon.drawable.id.raw),
                io.github.psd2live.format.model.SourceLayer(source.id.raw, source.name, source.groupPath,
                    source.bounds.left, source.bounds.top, source.bounds.width, source.bounds.height, source.visible),
                ModifierAlgorithmResource(source.raster.rgba), paths[ribbon.drawable.id.raw].orEmpty(),
                ModifierRasterOutput.UvSpace.PAGE)
        }
        return attach(rig, outputs, config)
    }

    /** The same atomic resource boundary is used for generated and compatibility artwork. */
    fun attach(rig: RigIR, outputs: List<ModifierRasterOutput>, config: PipelineConfig, checkpoint: () -> Unit = {}): RigIR {
        if (outputs.isEmpty()) return rig
        ModifierRasterOutput.validate(rig, outputs, checkpoint)
        val sourceId = PuppetSourceAtlas.SOURCE_ID_RAW
        val existing = rig.authoring.sources.singleOrNull { it.id == sourceId }
        require(outputs.none { output -> existing?.layers?.any { it.key == output.layer.key } == true }) { "Modifier raster collides with existing artwork" }
        val tileIds = rig.textures.tiles.mapTo(HashSet()) { it.id }
        require(outputs.all { tileIds.add(PuppetSourceAtlas.tileIdFor(it.layer.key).raw) }) { "Modifier raster tile collision" }
        val rasters = outputs.map { output ->
            checkpoint()
            val pixels = output.pixels.read()
            RasterDigest.seed(pixels, output.pixels.digest)
            LayerRaster(output.layer.width, output.layer.height, pixels)
        }
        val assets = outputs.mapIndexed { index, output ->
            val source = output.layer
            CharacterAnalyzer.classify(WorkspaceSourceLayer(LayerId(source.key), source.name, source.groupPath, SourceLayerKind.Raster,
                source.visible, Int.MAX_VALUE, LayerBounds(source.left, source.top, source.width, source.height), 1f, false,
                LayerBlend.Normal, ChannelMask.ALL, rasters[index], null, null, true), config)
        }
        val packed = append(PackedAtlas(emptyList(), emptyMap()), assets, config)
        checkpoint()
        val offset = rig.textures.pages.size
        val meshes = outputs.map { output ->
            checkpoint()
            val placement = packed.placementByLayerId.getValue(output.layer.key)
            val geometry = requireNotNull(output.mesh.geometry)
            val uvs = if (output.uvSpace == ModifierRasterOutput.UvSpace.PAGE) geometry.uvs else {
                val page = packed.pages[placement.page]
                val values = geometry.uvs.toArray()
                for (i in values.indices step 2) {
                    val pixel = placement.toPage(values[i], values[i + 1])
                    values[i] = pixel[0] / page.width
                    values[i + 1] = pixel[1] / page.height
                }
                io.github.psd2live.format.model.Floats.wrap(values)
            }
            output.mesh.copy(page = placement.page + offset, tile = PuppetSourceAtlas.tileIdFor(output.layer.key).raw,
                geometry = geometry.copy(uvs = uvs))
        }
        val placedMeshes = rig.parts.flatMap { it.children }.filterIsInstance<io.github.psd2live.format.model.ChildRef.MeshRef>().mapTo(HashSet()) { it.id } +
            rig.rootChildren.filterIsInstance<io.github.psd2live.format.model.ChildRef.MeshRef>().map { it.id }
        val byOwner = outputs.filter { it.mesh.id !in placedMeshes }.groupBy { it.owner.id }
        val nativeLipIds = emptySet<String>()
        fun children(input: List<io.github.psd2live.format.model.ChildRef>) = input.flatMap { child ->
            val added = if (child is io.github.psd2live.format.model.ChildRef.MeshRef) byOwner[child.id].orEmpty() else emptyList()
            val (native, ordinary) = added.partition { it.mesh.id in nativeLipIds }
            ordinary.map { io.github.psd2live.format.model.ChildRef.MeshRef(it.mesh.id) } + child +
                native.map { io.github.psd2live.format.model.ChildRef.MeshRef(it.mesh.id) }
        }
        val source = existing?.copy(layers = existing.layers + outputs.map { it.layer }) ?: io.github.psd2live.format.model.SourceFile(
            sourceId, "artwork.psd", null, "psd", outputs.map { it.layer })
        val sources = if (existing == null) rig.authoring.sources + source else rig.authoring.sources.map { if (it.id == sourceId) source else it }
        val tiles = outputs.map { output ->
            val p = packed.placementByLayerId.getValue(output.layer.key)
            val origin = p.toPage(0f, 0f)
            io.github.psd2live.format.model.TextureTile(PuppetSourceAtlas.tileIdFor(output.layer.key).raw, output.layer.name,
                output.layer.width, output.layer.height,
                io.github.psd2live.format.model.TilePlacement(p.page + offset, origin[0], origin[1], p.scaleX, p.scaleY, p.rotation),
                io.github.psd2live.format.model.SourceRef(sourceId, output.layer.key, true))
        }
        val pages = RigBuildProfile.stage("modifier raster: encode pages") {
            packed.pages.parallelStream().map { TexturePage(it.width, it.height, Bytes.wrap(it.png)) }.toList()
        }
        val textures = rig.textures.copy(
            pages = rig.textures.pages + pages,
            tilePages = rig.textures.tilePages + packed.pages.map { io.github.psd2live.format.model.PageSize(it.width, it.height) },
            tiles = rig.textures.tiles + tiles,
            bindings = rig.textures.bindings + meshes.associate { it.id to it.page },
            tileArt = rig.textures.tileArt + outputs.mapIndexed { index, output ->
                val raster = rasters[index]
                TileArt(PuppetSourceAtlas.tileIdFor(output.layer.key).raw, raster.width, raster.height, Bytes.wrap(raster.rgba))
            })
        val changes = ModifierModelChanges(meshes = ModifierObjectChanges(added = meshes),
            parts = ModifierObjectChanges(updated = rig.parts.mapNotNull { part ->
                val updated = part.copy(children = children(part.children))
                if (updated == part) null else ModifierObjectUpdate(part, updated)
            }),
            rootChildren = ModifierFieldChange(rig.rootChildren, children(rig.rootChildren)),
            authoring = ModifierFieldChange(rig.authoring, rig.authoring.copy(sources = sources, paths = rig.authoring.paths + outputs.flatMap { it.paths })),
            textures = ModifierFieldChange(rig.textures, textures))
        val candidate = changes.apply(rig, checkpoint)
        val ordered = if (nativeLipIds.isEmpty()) candidate else {
            val byId = meshes.associateBy { it.id }
            val sourceOrder = rig.meshes.flatMap { mesh ->
                listOf(mesh) + byOwner[mesh.id].orEmpty().filter { it.mesh.id in nativeLipIds }.map { byId.getValue(it.mesh.id) }
            }
            candidate.copy(meshes = sourceOrder + meshes.filterNot { it.id in nativeLipIds })
        }
        return ordered.withPuppet(RigIrMapper.fromIr(ordered).withDerivedRenderRoot()).copy(textures = textures).also { checkpoint() }
    }

    /**
     * Ingests modifier-generated [tileArt] directly into [assets] under the transparent read-only
     * [io.github.psd2live.document.asset.AssetPool.GENERATED_FOLDER_ID] folder (`AssetOrigin.MODIFIER_DERIVED`),
     * deduplicating identical rasters by canonical RGBA SHA-256 against durable pool assets.
     *
     * Pass [ephemeralPreview] = `false` (default) for durable applied/frozen/migrated assets that must survive
     * save/reopen and UI projection, or `true` for transient live preview-only modifier rasters.
     *
     * Returns the updated [io.github.psd2live.document.asset.AssetPool] and a `tileId -> AssetId` map.
     */
    fun ingestIntoAssetPool(
        assets: io.github.psd2live.document.asset.AssetPool,
        tileArt: List<TileArt>,
        nameByTileId: Map<String, String> = emptyMap(),
        ephemeralPreview: Boolean = false,
    ): Pair<io.github.psd2live.document.asset.AssetPool, Map<String, io.github.psd2live.document.asset.AssetId>> {
        if (tileArt.isEmpty()) return assets to emptyMap()
        val existingByHash = LinkedHashMap<String, io.github.psd2live.document.asset.ImageAsset>()
        for (existing in assets.assets) {
            if (existing.ephemeralPreview) continue
            if (existing.kind == io.github.psd2live.document.asset.AssetKind.BITMAP && existing.pixels.hasCanonicalSha256) {
                existingByHash.putIfAbsent(existing.pixels.sha256, existing)
            }
        }
        val addedAssets = ArrayList<io.github.psd2live.document.asset.ImageAsset>(tileArt.size)
        val usedIds = assets.assets
            .filterNot { ephemeralPreview && it.ephemeralPreview }
            .mapTo(HashSet()) { it.id.raw }
        val tileToAsset = LinkedHashMap<String, io.github.psd2live.document.asset.AssetId>(tileArt.size)
        for (art in tileArt) {
            if (art.width <= 0 || art.height <= 0) continue
            val pixels = io.github.psd2live.document.asset.DirectRasterPixelData(
                LayerRaster(art.width, art.height, art.rgba.shared()),
            )
            val sha = pixels.sha256
            val matched = existingByHash[sha]
                ?: assets.findByContentHash(
                    sha256 = sha,
                    kind = io.github.psd2live.document.asset.AssetKind.BITMAP,
                    width = art.width,
                    height = art.height,
                    includeReadOnly = true,
                    includeEphemeralPreview = false,
                )
            if (matched != null) {
                tileToAsset[art.tile] = matched.id
                continue
            }
            val safeSlug = art.tile.lowercase().replace(Regex("[^a-z0-9_]+"), "_").trim('_').ifEmpty { "tile" }
            var candidateId = "mod_asset_$safeSlug"
            var suffix = 2
            while (!usedIds.add(candidateId)) {
                candidateId = "mod_asset_${safeSlug}_$suffix"
                suffix++
            }
            val asset = io.github.psd2live.document.asset.ImageAsset(
                id = io.github.psd2live.document.asset.AssetId(candidateId),
                name = nameByTileId[art.tile]?.takeIf { it.isNotBlank() } ?: art.tile,
                folderId = io.github.psd2live.document.asset.AssetPool.GENERATED_FOLDER_ID,
                kind = io.github.psd2live.document.asset.AssetKind.BITMAP,
                origin = io.github.psd2live.document.asset.AssetOrigin.MODIFIER_DERIVED,
                pixels = pixels,
                ephemeralPreview = ephemeralPreview,
            )
            existingByHash[sha] = asset
            addedAssets += asset
            tileToAsset[art.tile] = asset.id
        }
        val nextPool = if (ephemeralPreview) {
            assets.withModifierDerivedAssets(addedAssets)
        } else {
            assets.withDurableModifierDerivedAssets(addedAssets)
        }
        return nextPool to tileToAsset
    }

    private data class PackedAssetKey(
        val layerId: String,
        val width: Int,
        val height: Int,
        val pixelSha: String,
        val packConfig: io.github.psd2live.document.atlas.AtlasPackConfig,
    )

    private val packedAssetCache: MutableMap<PackedAssetKey, PackedAtlas> = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<PackedAssetKey, PackedAtlas>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PackedAssetKey, PackedAtlas>?): Boolean = size > 32
        },
    )

    internal data class UnifiedPackResult(
        val atlas: PackedAtlas,
        val rig: BuiltRig,
        val assets: io.github.psd2live.document.asset.AssetPool,
        val plan: io.github.psd2live.document.atlas.AtlasLayoutPlan,
    )

    /**
     * Unifies modifier-derived rasters (e.g. MouthLipLayer or plugin ModifierRasterOutput) directly into
     * [baseAssets] as first-class [io.github.psd2live.document.asset.ImageAsset]s (`AssetOrigin.MODIFIER_DERIVED`)
     * and packs them alongside all ordinary scene meshes through the single [AtlasEngine] pipeline instead of
     * appending separate tail pages.
     */
    fun repackUnified(
        baseAssets: io.github.psd2live.document.asset.AssetPool,
        baseScene: io.github.psd2live.document.scene.SceneState,
        effAtlasState: io.github.psd2live.document.atlas.AtlasState,
        baseAtlas: PackedAtlas,
        evaluated: BuiltRig,
        extra: List<ClassifiedLayer>,
        config: PipelineConfig,
        cache: io.github.psd2live.core.atlas.AtlasBuildCache,
    ): UnifiedPackResult? {
        if (extra.isEmpty() || effAtlasState.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL) return null
        val extraLayerIds = extra.mapTo(HashSet()) { it.source.id.raw }
        val sourcesById = evaluated.puppet.sources.associateBy { it.id }
        val tilesById = evaluated.puppet.atlas.tileById
        val extraTileArt = ArrayList<TileArt>(extra.size)
        val nameByTileId = LinkedHashMap<String, String>(extra.size)
        val tileIdByLayerKey = LinkedHashMap<String, String>(extra.size)
        for (art in evaluated.modifierRasterAssets) {
            val tile = tilesById[io.github.psd2live.rig.model.AtlasTileId(art.tile)] ?: continue
            val layerKey = tile.source?.layerKey ?: continue
            if (layerKey !in extraLayerIds) continue
            extraTileArt += art
            tileIdByLayerKey[layerKey] = art.tile
            val srcName = tile.source.let { ref ->
                sourcesById[ref.sourceId]?.layers?.firstOrNull { it.key == ref.layerKey }?.name
            }
            if (!srcName.isNullOrBlank()) nameByTileId[art.tile] = srcName
        }
        if (extraTileArt.isEmpty()) return null

        val (unifiedAssets, assetIdByTile) = ingestIntoAssetPool(
            assets = baseAssets,
            tileArt = extraTileArt,
            nameByTileId = nameByTileId,
            ephemeralPreview = true,
        )
        val baseMeshById = baseScene.meshes.associateBy { it.id }
        val baseMeshByLayerId = baseScene.meshes.mapNotNull { m -> m.layerId?.let { it to m } }.toMap()
        val evaluatedById = evaluated.puppet.drawables.associateBy { it.id.raw }
        val unifiedMeshes = ArrayList<io.github.psd2live.document.scene.ArtMeshNode>(baseScene.meshes.size + extra.size)
        val modifiedBaseAssetUvsById = HashMap<String, FloatArray>()
        val basePlan = baseAtlas.plan
        for (bm in baseScene.meshes) {
            val evalDrawable = evaluatedById[bm.id]
            val evalMesh = evalDrawable?.mesh
            val uvsChanged = if (evalMesh == null) {
                false
            } else if (evalMesh.uvs.size != bm.assetUvs.size || !evalMesh.indices.contentEquals(bm.indices)) {
                true
            } else {
                val basePlacement = basePlan?.placementForMesh(bm.id)
                val basePage = basePlacement?.let { basePlan.pages.getOrNull(it.page) }
                if (basePlacement != null && basePage != null) {
                    val assetMeta = unifiedAssets.asset(bm.assetId)
                    val projected = io.github.psd2live.core.scene.SceneStateMapper.projectAssetUvsToAtlas(
                        assetUvs = bm.assetUvs,
                        placement = basePlacement,
                        pageWidth = basePage.width,
                        pageHeight = basePage.height,
                        assetWidth = assetMeta?.width ?: basePlacement.sourceWidth,
                        assetHeight = assetMeta?.height ?: basePlacement.sourceHeight,
                    )
                    !projected.contentEquals(evalMesh.uvs)
                } else false
            }
            if (evalMesh != null && uvsChanged) {
                // Modifier changed this base mesh's topology or UVs (e.g. rig.scaffold or MouthModifier).
                // Unproject evaluated UVs via the single canonical SceneStateMapper.computeAssetUvs (handling NORMAL
                // and SOLID_COLLAPSED placements identically to modifier_apply).
                val layerKey = evaluated.layerIdByDrawableId[bm.id] ?: bm.layerId
                val oldPlacement = layerKey?.let(baseAtlas.placementByLayerId::get) ?: baseAtlas.placementByLayerId[bm.id]
                if (oldPlacement != null) {
                    val inv = io.github.psd2live.core.scene.SceneStateMapper.computeAssetUvs(
                        drawable = evalDrawable,
                        canvasPositions = evalMesh.positions,
                        layerId = layerKey,
                        layersById = emptyMap(),
                        atlas = baseAtlas,
                        plan = baseAtlas.plan,
                        assetRaster = unifiedAssets.asset(bm.assetId)?.raster,
                        puppetAtlas = evaluated.puppet.atlas,
                    )
                    modifiedBaseAssetUvsById[bm.id] = inv
                    unifiedMeshes += bm.copy(
                        restPositions = evalMesh.positions,
                        assetUvs = inv,
                        indices = evalMesh.indices,
                    )
                    continue
                }
            }
            unifiedMeshes += bm
        }

        val extraMeshIds = HashSet<String>()
        val extraAssetUvsByDrawableId = HashMap<String, FloatArray>()
        val intermediateTilePages = evaluated.puppet.atlas.pages
        for (drawable in evaluated.puppet.drawables) {
            val mesh = drawable.mesh ?: continue
            if (drawable.id.raw in baseMeshById) continue
            val layerId = evaluated.layerIdByDrawableId[drawable.id.raw] ?: continue
            if (layerId !in extraLayerIds) continue
            val tileId = drawable.atlasTileId?.raw ?: tileIdByLayerKey[layerId] ?: continue
            val assetId = assetIdByTile[tileId] ?: continue
            val asset = unifiedAssets.asset(assetId) ?: continue
            val tile = tilesById[io.github.psd2live.rig.model.AtlasTileId(tileId)]
            val tp = tile?.placement
            val pageW = tp?.let { intermediateTilePages.getOrNull(it.pageIndex)?.width } ?: asset.width
            val pageH = tp?.let { intermediateTilePages.getOrNull(it.pageIndex)?.height } ?: asset.height
            val uvs = mesh.uvs
            val assetUvs = unprojectTilePlacementUvs(uvs, tp, pageW, pageH, asset.width, asset.height)
            extraAssetUvsByDrawableId[drawable.id.raw] = assetUvs
            extraMeshIds += drawable.id.raw
            unifiedMeshes += io.github.psd2live.document.scene.ArtMeshNode(
                id = drawable.id.raw,
                name = drawable.name,
                assetId = assetId,
                layerId = layerId,
                restPositions = mesh.positions,
                assetUvs = assetUvs,
                indices = mesh.indices,
            )
        }
        if (extraMeshIds.isEmpty()) return null

        val packMode = effAtlasState.mode
        val packConfig = effAtlasState.config
        val atlasOutput = AtlasEngine.solveAndBake(
            assets = unifiedAssets,
            meshes = unifiedMeshes,
            config = packConfig,
            mode = packMode,
            overrides = effAtlasState.overrides,
            existingPlan = effAtlasState.plan,
            previousPages = cache.previousBakedPages(),
            cache = cache,
        )
        val plan = atlasOutput.plan
        val atlasPages = atlasOutput.pages.map { page -> cache.getOrCreateBakedPage(page) }
        val placementByLayer = LinkedHashMap<String, AtlasPlacement>()
        val collapsedLayers = LinkedHashSet<String>()
        val meshByIdAll = unifiedMeshes.associateBy { it.id }
        for (p in plan.placements.values) {
            val isCollapsed = p.kind == io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED ||
                p.kind == io.github.psd2live.document.atlas.AtlasIslandKind.EMPTY_COLLAPSED
            val ap = AtlasPlacement(
                page = p.page,
                x = p.x,
                y = p.y,
                width = p.width,
                height = p.height,
                scaleX = p.scaleX,
                scaleY = p.scaleY,
                rotation = p.rotationDeg,
                sourceX = p.sourceX,
                sourceY = p.sourceY,
                sourceWidth = p.sourceWidth,
                sourceHeight = p.sourceHeight,
                rotatedOffsetX = p.rotatedOffsetX,
                rotatedOffsetY = p.rotatedOffsetY,
                collapsed = isCollapsed,
            )
            val orderedMeshIds = if (isCollapsed) p.meshIds.sortedBy { meshByIdAll[it]?.layerId ?: it } else p.meshIds
            for (mid in orderedMeshIds) {
                val lk = meshByIdAll[mid]?.layerId
                if (lk != null) {
                    placementByLayer.putIfAbsent(lk, ap)
                    if (isCollapsed) collapsedLayers += lk
                }
                placementByLayer.putIfAbsent(mid, ap)
                if (isCollapsed) collapsedLayers += mid
            }
        }
        val placementOrder = placementByLayer.keys.withIndex().associate { it.value to it.index }
        val unifiedPackedAtlas = PackedAtlas(
            pages = atlasPages,
            placementByLayerId = placementByLayer,
            fit = plan.fit,
            notices = plan.notices,
            arranged = packMode != io.github.psd2live.document.atlas.AtlasMode.AUTO,
            collapsedLayerIds = collapsedLayers,
            plan = plan,
        )

        // Re-project every drawable (base, see-through copies, and modifier-derived) onto the unified atlas plan
        // via the single authoritative SceneStateMapper.projectAssetUvsToAtlas (matching SOLID_COLLAPSED & NORMAL).
        val pageSpecs = plan.pages
        fun projectUvs(assetUvs: FloatArray, placement: io.github.psd2live.document.atlas.AtlasIslandPlacement): FloatArray {
            val spec = pageSpecs[placement.page]
            val assetMeta = unifiedAssets.asset(placement.assetId)
            return io.github.psd2live.core.scene.SceneStateMapper.projectAssetUvsToAtlas(
                assetUvs = assetUvs,
                placement = placement,
                pageWidth = spec.width,
                pageHeight = spec.height,
                assetWidth = assetMeta?.width ?: placement.sourceWidth,
                assetHeight = assetMeta?.height ?: placement.sourceHeight,
            )
        }

        val updatedPageByDrawable = evaluated.pageByDrawableId.toMutableMap()
        val updatedUvsByMeshId = HashMap<String, FloatArray>(evaluated.puppet.drawables.size * 2)
        val updatedDrawables = evaluated.puppet.drawables.map { drawable ->
            val mesh = drawable.mesh ?: return@map drawable
            val ownId = drawable.id.raw
            val srcId = drawable.textureSourceId?.raw
            val layerId = evaluated.layerIdByDrawableId[ownId]
            val placement = plan.placementForMesh(ownId)
                ?: srcId?.let(plan::placementForMesh)
                ?: layerId?.let { lid -> baseMeshByLayerId[lid]?.id?.let(plan::placementForMesh) }
                ?: return@map drawable
            val assetUvs = extraAssetUvsByDrawableId[ownId]
                ?: modifiedBaseAssetUvsById[ownId]?.takeIf { it.size == mesh.uvs.size }
                ?: baseMeshById[ownId]?.assetUvs?.takeIf { it.size == mesh.uvs.size }
                // A copy with its texture source's UVs samples the same texels, also when a modifier changed those UVs.
                ?: srcId?.takeIf { evaluatedById[it]?.mesh?.uvs.contentEquals(mesh.uvs) }
                    ?.let { modifiedBaseAssetUvsById[it] ?: baseMeshById[it]?.assetUvs }
                    ?.takeIf { it.size == mesh.uvs.size }
                ?: run {
                    // For meshes whose topology was modified by a modifier (e.g. split/subdivided), unproject from
                    // old baseAtlas placement into asset pixels before projecting onto the unified placement.
                    val oldPlacement = layerId?.let(baseAtlas.placementByLayerId::get) ?: baseAtlas.placementByLayerId[ownId]
                    if (oldPlacement != null) {
                        val aid = baseMeshById[ownId]?.assetId ?: srcId?.let { baseMeshById[it]?.assetId }
                        io.github.psd2live.core.scene.SceneStateMapper.computeAssetUvs(
                            drawable = drawable,
                            canvasPositions = mesh.positions,
                            layerId = layerId,
                            layersById = emptyMap(),
                            atlas = baseAtlas,
                            plan = baseAtlas.plan,
                            assetRaster = aid?.let { unifiedAssets.asset(it)?.raster },
                            puppetAtlas = evaluated.puppet.atlas,
                        )
                    } else null
                }
            if (assetUvs == null) return@map drawable
            val newUvs = projectUvs(assetUvs, placement)
            updatedPageByDrawable[ownId] = placement.page
            updatedUvsByMeshId[ownId] = newUvs
            drawable.copy(texturePage = placement.page, mesh = io.github.psd2live.rig.model.DrawableMesh(mesh.positions, newUvs, mesh.indices))
        }

        val updatedPuppetTiles = evaluated.puppet.atlas.tiles.map { tile ->
            val layerKey = tile.source?.layerKey
            val ap = layerKey?.let(placementByLayer::get) ?: return@map tile
            val tp = LayerTexture.tilePlacement(ap, tile.width, tile.height)
            tile.copy(placement = tp)
        }.sortedBy { tile -> tile.source?.layerKey?.let(placementOrder::get) ?: Int.MAX_VALUE }
        val updatedPuppetSources = evaluated.puppet.sources.map { src ->
            src.copy(layers = src.layers.sortedBy { placementOrder[it.key] ?: Int.MAX_VALUE })
        }
        val unifiedPuppet = evaluated.puppet.copy(
            drawables = updatedDrawables,
            atlas = evaluated.puppet.atlas.copy(
                pages = atlasPages.map { io.github.psd2live.rig.model.AtlasPage(it.width, it.height) },
                tiles = updatedPuppetTiles,
            ),
            sources = updatedPuppetSources,
        )
        val updatedOutput = evaluated.modifierOutput?.let { ir ->
            val updatedIrMeshes = ir.meshes.map { m ->
                val newUvs = updatedUvsByMeshId[m.id]
                val newPage = updatedPageByDrawable[m.id]
                if (newUvs != null && newPage != null && m.geometry != null) {
                    m.copy(page = newPage, geometry = m.geometry!!.copy(uvs = io.github.psd2live.format.model.Floats.wrap(newUvs)))
                } else m
            }
            val updatedIrTiles = ir.textures.tiles.map { t ->
                val ap = t.source?.layer?.let(placementByLayer::get) ?: return@map t
                val tp = LayerTexture.tilePlacement(ap, t.width, t.height)
                t.copy(placement = io.github.psd2live.format.model.TilePlacement(tp.pageIndex, tp.positionX, tp.positionY, tp.scaleX, tp.scaleY, tp.rotationDegrees))
            }.sortedBy { t -> t.source?.layer?.let(placementOrder::get) ?: Int.MAX_VALUE }
            val updatedIrSources = ir.authoring.sources.map { src ->
                src.copy(layers = src.layers.sortedBy { placementOrder[it.key] ?: Int.MAX_VALUE })
            }
            ir.copy(
                meshes = updatedIrMeshes,
                textures = ir.textures.copy(
                    pages = emptyList(),
                    tilePages = atlasPages.map { io.github.psd2live.format.model.PageSize(it.width, it.height) },
                    tiles = updatedIrTiles,
                    bindings = ir.textures.bindings.mapValues { (mid, oldPage) -> updatedPageByDrawable[mid] ?: oldPage },
                ),
                authoring = ir.authoring.copy(sources = updatedIrSources),
            )
        }
        val unifiedRig = evaluated.copy(
            puppet = unifiedPuppet,
            pageByDrawableId = updatedPageByDrawable,
            modifierOutput = updatedOutput,
        )
        return UnifiedPackResult(unifiedPackedAtlas, unifiedRig, unifiedAssets, plan)
    }

    /**
     * Single canonical unprojection from a modifier-attached [io.github.psd2live.rig.model.TilePlacement]
     * page UV into asset pixel coordinates, shared by [repackUnified] and [io.github.psd2live.core.scene.SceneStateMapper].
     */
    fun unprojectTilePlacementUvs(
        uvs: FloatArray,
        tp: io.github.psd2live.rig.model.AtlasPlacement?,
        pageW: Int,
        pageH: Int,
        assetW: Int,
        assetH: Int,
    ): FloatArray {
        val assetUvs = FloatArray(uvs.size)
        if (tp != null && pageW > 0 && pageH > 0) {
            val invSx = if (tp.scaleX != 0f) 1f / tp.scaleX else 1f
            val invSy = if (tp.scaleY != 0f) 1f / tp.scaleY else 1f
            val rotRad = Math.toRadians(-tp.rotationDegrees.toDouble())
            val cosR = kotlin.math.cos(rotRad).toFloat()
            val sinR = kotlin.math.sin(rotRad).toFloat()
            var i = 0
            while (i + 1 < uvs.size) {
                val dx = uvs[i] * pageW.toFloat() - tp.positionX
                val dy = uvs[i + 1] * pageH.toFloat() - tp.positionY
                val rx = dx * cosR - dy * sinR
                val ry = dx * sinR + dy * cosR
                assetUvs[i] = (rx * invSx).coerceIn(0f, assetW.toFloat())
                assetUvs[i + 1] = (ry * invSy).coerceIn(0f, assetH.toFloat())
                i += 2
            }
        } else {
            var i = 0
            while (i + 1 < uvs.size) {
                assetUvs[i] = (uvs[i] * assetW.toFloat()).coerceIn(0f, assetW.toFloat())
                assetUvs[i + 1] = (uvs[i + 1] * assetH.toFloat()).coerceIn(0f, assetH.toFloat())
                i += 2
            }
        }
        return assetUvs
    }

    /** Appending dedicated pages keeps upstream UVs and page bindings unchanged. */
    fun append(base: PackedAtlas, assets: List<ClassifiedLayer>, config: PipelineConfig): PackedAtlas {
        if (assets.isEmpty()) return base
        require(assets.map { it.source.id.raw }.distinct().size == assets.size &&
            assets.none { it.source.id.raw in base.placementByLayerId }) { "Modifier raster collides with existing artwork" }
        val packConfig = config.atlas.config.copy(shrinkTailPage = true)
        var next = base
        for (asset in assets) {
            val src = asset.source
            val backed = src as? io.github.psd2live.document.asset.AssetBackedSourceLayer
            val pixelSha = backed?.pixels?.sha256 ?: run {
                val r = src.raster
                io.github.psd2live.document.asset.AssetPixelDigests.sha256Rgba(r.width, r.height, r.rgba)
            }
            val cacheKey = PackedAssetKey(src.id.raw, src.rasterWidth, src.rasterHeight, pixelSha, packConfig)
            val packed = packedAssetCache[cacheKey] ?: AtlasEngine.packClassifiedLayers(listOf(asset), packConfig).also {
                packedAssetCache[cacheKey] = it
            }
            val placements = packed.placementByLayerId.mapValues { (_, placement) -> placement.copy(page = placement.page + next.pages.size) }
            next = next.copy(pages = next.pages + packed.pages, placementByLayerId = next.placementByLayerId + placements)
        }
        return next
    }
}
