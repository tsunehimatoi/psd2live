package io.github.psd2live.rig.model

data class ArtSource(
	val id: ArtSourceId,
	val name: String,
	val path: String?,
	val format: String,
	val layers: List<ArtSourceLayer> = emptyList(),
	val contentHash: String? = null,
	val lastModified: Long? = null,
)

data class ArtSourceLayer(
	val key: String,
	val name: String,
	val groupPath: String,
	val left: Int,
	val top: Int,
	val width: Int,
	val height: Int,
	val visible: Boolean,
	val present: Boolean = true,
	val contentHash: String? = null,
	val empty: Boolean = false,
	val replaced: Boolean = false,
	val ignored: Boolean = false,
)

data class SourceLayerRef(
	val sourceId: ArtSourceId,
	val layerKey: String,
	val stableKey: Boolean,
)

sealed interface OrgSlot {
	data class After(val anchor: OrgChild) : OrgSlot
	data class Before(val anchor: OrgChild) : OrgSlot
	data object End : OrgSlot
}

data class OrgInsertion(
	val container: PartId?,
	val child: OrgChild,
	val slot: OrgSlot,
)

data class ArtworkAdditions(
	val source: ArtSource,
	val tiles: List<AtlasTile>,
	val drawables: List<Drawable>,
	val parts: List<Part>,
	val rootChildren: List<OrgChild>,
	val insertions: List<OrgInsertion> = emptyList(),
)

data class ReplacedTile(
	val oldId: AtlasTileId,
	val tile: AtlasTile,
)

data class ArtworkReload(
	val source: ArtSource,
	val replacedTiles: List<ReplacedTile>,
	val drawableMeshes: Map<DrawableId, DrawableMesh>,
	val additions: ArtworkAdditions?,
	val outgrown: List<DrawableId>,
	val retiredTiles: List<AtlasTileId> = emptyList(),
	val drawableVisibility: Map<DrawableId, Boolean> = emptyMap(),
)
