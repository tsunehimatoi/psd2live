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
     * deduplicating identical rasters by canonical RGBA SHA-256.
     *
     * Returns the updated [io.github.psd2live.document.asset.AssetPool] and a `tileId -> AssetId` map.
     */
    fun ingestIntoAssetPool(
        assets: io.github.psd2live.document.asset.AssetPool,
        tileArt: List<TileArt>,
        nameByTileId: Map<String, String> = emptyMap(),
    ): Pair<io.github.psd2live.document.asset.AssetPool, Map<String, io.github.psd2live.document.asset.AssetId>> {
        if (tileArt.isEmpty()) return assets to emptyMap()
        val existingByHash = LinkedHashMap<String, io.github.psd2live.document.asset.ImageAsset>()
        for (existing in assets.assets) {
            if (existing.kind == io.github.psd2live.document.asset.AssetKind.BITMAP && existing.pixels.hasCanonicalSha256) {
                existingByHash.putIfAbsent(existing.pixels.sha256, existing)
            }
        }
        val derivedAssets = ArrayList<io.github.psd2live.document.asset.ImageAsset>(assets.modifierDerivedAssets())
        val usedIds = assets.assets.mapTo(HashSet()) { it.id.raw }
        val tileToAsset = LinkedHashMap<String, io.github.psd2live.document.asset.AssetId>(tileArt.size)
        for (art in tileArt) {
            if (art.width <= 0 || art.height <= 0) continue
            val pixels = io.github.psd2live.document.asset.DirectRasterPixelData(
                LayerRaster(art.width, art.height, art.rgba.shared()),
            )
            val sha = pixels.sha256
            val matched = existingByHash[sha]
                ?: assets.findByContentHash(sha, io.github.psd2live.document.asset.AssetKind.BITMAP, art.width, art.height, includeReadOnly = true)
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
            )
            existingByHash[sha] = asset
            derivedAssets += asset
            tileToAsset[art.tile] = asset.id
        }
        return assets.withModifierDerivedAssets(derivedAssets) to tileToAsset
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
