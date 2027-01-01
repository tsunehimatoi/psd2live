/**
 * Pools generated modifier tile rasters into the durable asset pool and appends
 * corresponding `SceneLayerRecord` entries for asset-backed source documents.
 */
package io.github.psd2live.application

import io.github.psd2live.core.modifier.RigModifierRasterAssets
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.model.PuppetModel

/** Durable asset-pool ingestion output shared by modifier apply and rig freeze paths. */
internal data class GeneratedTileAssets(
    val assets: AssetPool,
    val source: SourceArt,
    val assetByTileId: Map<String, AssetId>,
    val assetIdByLayerOrTile: Map<String, AssetId>,
)

internal object WorkspaceModifierGeneratedAssets {
    fun ingest(
        ingested: WorkspaceDocument,
        puppet: PuppetModel,
        tileArt: List<TileArt>,
    ): GeneratedTileAssets {
        val tileSourcesById = puppet.sources.associateBy { it.id }
        val tileNameById = LinkedHashMap<String, String>()
        for (tile in puppet.atlas.tiles) {
            val ref = tile.source ?: continue
            val srcName = tileSourcesById[ref.sourceId]?.layers?.firstOrNull { it.key == ref.layerKey }?.name
            if (!srcName.isNullOrBlank()) tileNameById[tile.id.raw] = srcName
        }
        val durableBaseAssets = ingested.assets.withoutEphemeralPreviewAssets()
        val (enrichedAssets, generatedAssetByTile) = if (tileArt.isEmpty()) {
            durableBaseAssets to emptyMap()
        } else {
            RigModifierRasterAssets.ingestIntoAssetPool(
                assets = durableBaseAssets,
                tileArt = tileArt,
                nameByTileId = tileNameById,
                ephemeralPreview = false,
            )
        }
        val assetIdByLayerOrTile = LinkedHashMap<String, AssetId>(generatedAssetByTile.size * 2)
        assetIdByLayerOrTile.putAll(generatedAssetByTile)
        val backedBase = ingested.source as? AssetBackedSourceArt
        val extraRecords = ArrayList<SceneLayerRecord>()
        if (generatedAssetByTile.isNotEmpty() && backedBase != null) {
            val existingRecordIds = backedBase.records.mapTo(HashSet()) { it.id.raw }
            var nextOrder = (backedBase.records.maxOfOrNull { it.order } ?: 0) + 1
            for (tile in puppet.atlas.tiles) {
                val aid = generatedAssetByTile[tile.id.raw] ?: continue
                val ref = tile.source ?: continue
                val srcLayer = tileSourcesById[ref.sourceId]?.layers?.firstOrNull { it.key == ref.layerKey } ?: continue
                assetIdByLayerOrTile[srcLayer.key] = aid
                if (existingRecordIds.add(srcLayer.key)) {
                    extraRecords += SceneLayerRecord(
                        id = LayerId(srcLayer.key),
                        name = srcLayer.name,
                        groupPath = srcLayer.groupPath,
                        assetId = aid,
                        order = nextOrder++,
                        bounds = LayerBounds(srcLayer.left, srcLayer.top, srcLayer.width, srcLayer.height),
                        visible = srcLayer.visible,
                    )
                }
            }
        }
        val updatedSource = if (backedBase != null) {
            backedBase.withAssets(enrichedAssets).withRecords(backedBase.records + extraRecords)
        } else ingested.source
        return GeneratedTileAssets(
            assets = enrichedAssets,
            source = updatedSource,
            assetByTileId = generatedAssetByTile,
            assetIdByLayerOrTile = assetIdByLayerOrTile,
        )
    }
}
