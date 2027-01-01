/** Indexes CMO3 texture atlas entries and model images by tile UUID. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CModelImageGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureAtlas
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ModelImageEntry
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine

internal class AtlasEntrySite(
	val entry: ModelImageEntry,
	val atlas: CTextureAtlas,
	val atlasIndex: Int,
)

internal class Cmo3AtlasWebIndex(
	val siteByTileId: Map<String, AtlasEntrySite>,
	val strayEntryAtlasIndices: List<Int>,
	val modelImageByTileId: Map<String, CModelImage>,
	val canvasAffineByTileId: Map<String, FloatArray>,
)

internal fun indexAtlasWeb(textureManager: CTextureManager): Cmo3AtlasWebIndex {
	val siteByTileId = HashMap<String, AtlasEntrySite>()
	val strayEntryAtlasIndices = ArrayList<Int>()
	for ((atlasIndex, member) in Cmo3Import.elementsOf(textureManager._textureAtlases).withIndex()) {
		val atlas = member as? CTextureAtlas ?: continue
		for (entry in Cmo3Import.elementsOf(atlas.modelImages).filterIsInstance<ModelImageEntry>()) {
			val uuid = Cmo3Import.uuidOf(entry.modelImageGuid)
			if (uuid == null || siteByTileId.containsKey(uuid)) {
				strayEntryAtlasIndices.add(atlasIndex)
			} else {
				siteByTileId[uuid] = AtlasEntrySite(entry, atlas, atlasIndex)
			}
		}
	}
	val modelImageByTileId = HashMap<String, CModelImage>()
	val canvasAffineByTileId = HashMap<String, FloatArray>()
	for (group in Cmo3Import.elementsOf(textureManager._modelImageGroups).filterIsInstance<CModelImageGroup>()) {
		for (modelImage in Cmo3Import.elementsOf(group._modelImages).filterIsInstance<CModelImage>()) {
			val uuid = Cmo3Import.uuidOf(modelImage.guid) ?: continue
			modelImageByTileId[uuid] = modelImage
			val canvas = modelImage._materialLocalToCanvasTransform as? CAffine ?: continue
			canvasAffineByTileId[uuid] = canvas.toAffineArray()
		}
	}
	return Cmo3AtlasWebIndex(siteByTileId, strayEntryAtlasIndices, modelImageByTileId, canvasAffineByTileId)
}

private const val TILE_REVISION_SEPARATOR = '~'

/**
 * The id this tile's lineage started from: the id before any `~<n>` revision suffix, or the id itself
 * for a tile born at import.
 */
internal fun String.tileLineageRoot(): String {
	val separator = lastIndexOf(TILE_REVISION_SEPARATOR)
	if (separator <= 0 || substring(separator + 1).toIntOrNull() == null) return this
	return substring(0, separator)
}
