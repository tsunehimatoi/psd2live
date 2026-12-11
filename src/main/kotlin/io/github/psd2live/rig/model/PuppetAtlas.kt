package io.github.psd2live.rig.model

data class AtlasPage(
	val width: Int,
	val height: Int,
)

data class AtlasTile(
	val id: AtlasTileId,
	val name: String,
	val width: Int,
	val height: Int,
	val placement: AtlasPlacement? = null,
	val source: SourceLayerRef? = null,
	val pinned: Boolean = false,
	val replaces: AtlasTileId? = null,
)

private const val TILE_REVISION_SEPARATOR = '~'

val AtlasTileId.lineageRoot: AtlasTileId
	get() {
		val separator = raw.lastIndexOf(TILE_REVISION_SEPARATOR)
		if (separator <= 0 || raw.substring(separator + 1).toIntOrNull() == null) {
			return this
		}
		return AtlasTileId(raw.substring(0, separator))
	}

val AtlasTileId.revision: Int
	get() {
		val separator = raw.lastIndexOf(TILE_REVISION_SEPARATOR)
		if (separator <= 0) {
			return 0
		}
		return raw.substring(separator + 1).toIntOrNull() ?: 0
	}

fun reloadTileId(previous: AtlasTileId, taken: Set<AtlasTileId>): AtlasTileId {
	val root = previous.lineageRoot
	var revision = previous.revision + 1
	while (true) {
		val candidate = AtlasTileId("${root.raw}$TILE_REVISION_SEPARATOR$revision")
		if (candidate !in taken) {
			return candidate
		}
		revision++
	}
}

data class AtlasComposition(
	val alphaThreshold: Int = 1,
	val extrude: Int = 2,
) {
	init {
		require(alphaThreshold in 1..255) { "alphaThreshold must be in 1..255: $alphaThreshold" }
		require(extrude >= 0) { "extrude must be non-negative: $extrude" }
	}

	companion object {
		val Default: AtlasComposition = AtlasComposition()
	}
}

data class PuppetAtlas(
	val pages: List<AtlasPage> = emptyList(),
	val tiles: List<AtlasTile> = emptyList(),
	val storedUvsAddressPages: Boolean = true,
	val composition: AtlasComposition = AtlasComposition.Default,
) {
	val isEmpty: Boolean
		get() = pages.isEmpty() && tiles.isEmpty()

	val tileById: Map<AtlasTileId, AtlasTile> by lazy { tiles.associateBy { tile -> tile.id } }

	companion object {
		val Empty: PuppetAtlas = PuppetAtlas()
	}
}
