/** Bridges packed atlas placements into document-side PuppetAtlas and ArtSource models. */
package io.github.psd2live.core

import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.rig.model.ArtSource
import io.github.psd2live.rig.model.ArtSourceId
import io.github.psd2live.rig.model.ArtSourceLayer
import io.github.psd2live.rig.model.AtlasPage
import io.github.psd2live.rig.model.AtlasTile
import io.github.psd2live.rig.model.AtlasTileId
import io.github.psd2live.rig.model.PuppetAtlas
import io.github.psd2live.rig.model.SourceLayerRef

/**
 * Bridges PSD2Live's packed atlas into the document-side [PuppetAtlas] / [ArtSource] model so
 * [io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion.freshCmo3] can write real source layers instead of crop stand-ins.
 */
object PuppetSourceAtlas {
	const val SOURCE_ID_RAW = "art-0"

	fun tileIdFor(layerId: String, sourceIdRaw: String = SOURCE_ID_RAW): AtlasTileId = AtlasTileId("$sourceIdRaw/$layerId")

	fun build(
		analysis: PipelineAnalysis,
		atlas: PackedAtlas,
		sourceName: String = "artwork.psd",
		sourceIdRaw: String = SOURCE_ID_RAW,
	): Pair<PuppetAtlas, List<ArtSource>> {
		val (puppetAtlas, sources) = build(analysis, atlas.placementByLayerId, sourceName, sourceIdRaw)
		return puppetAtlas.copy(pages = atlas.pages.map { page -> AtlasPage(page.width, page.height) }) to sources
	}

	/**
	 * The tiles and source inventory of [placements]' layers, in its order. A null placement leaves the
	 * tile unplaced, which is how an unbound rig ([UvBinding]) lists its art without any packing. The
	 * atlas has no pages; the packed-atlas overload adds them.
	 */
	fun build(
		analysis: PipelineAnalysis,
		placements: Map<String, AtlasPlacement?>,
		sourceName: String = "artwork.psd",
		sourceIdRaw: String = SOURCE_ID_RAW,
	): Pair<PuppetAtlas, List<ArtSource>> {
		val sourceId = ArtSourceId(sourceIdRaw)
		val layersById = analysis.layers.associateBy { it.source.id.raw }
		val inventory = ArrayList<ArtSourceLayer>()
		val tiles = ArrayList<AtlasTile>()
		val seen = LinkedHashSet<String>()
		for ((layerId, placement) in placements) {
			if (!seen.add(layerId)) continue
			val layer = layersById[layerId] ?: continue
			val source = layer.source
			inventory += ArtSourceLayer(
				key = source.id.raw,
				name = source.name,
				groupPath = source.groupPath,
				left = source.bounds.left,
				top = source.bounds.top,
				width = source.bounds.width,
				height = source.bounds.height,
				visible = source.visible,
			)
			val texLayer = source.textureLayer
			val texW = texLayer.rasterWidth
			val texH = texLayer.rasterHeight
			tiles += AtlasTile(
				id = tileIdFor(layerId, sourceIdRaw),
				name = source.name,
				width = texW,
				height = texH,
				placement = placement?.let {
					LayerTexture.tilePlacement(it, texW, texH)
				},
				source = SourceLayerRef(
					sourceId = sourceId,
					layerKey = source.id.raw,
					stableKey = source.idIsStable,
				),
			)
		}
		val puppetAtlas = PuppetAtlas(pages = emptyList(), tiles = tiles, storedUvsAddressPages = true)
		val artSource = ArtSource(
			id = sourceId,
			name = sourceName,
			path = null,
			format = "psd",
			layers = inventory,
		)
		return puppetAtlas to listOf(artSource)
	}

	fun rastersByTile(analysis: PipelineAnalysis, sourceIdRaw: String = SOURCE_ID_RAW): Map<AtlasTileId, RasterImage> =
		analysis.layers.associate { layer ->
			val raster = layer.source.textureLayer.raster
			tileIdFor(layer.source.id.raw, sourceIdRaw) to RasterImage(raster.width, raster.height, raster.rgba)
		}
}
