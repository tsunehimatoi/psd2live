/** Projects live modifier-derived textures into the read-only Generated folder of AssetPool. */
package io.github.psd2live.application.asset

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset

/**
 * Projects live runtime-synthesized modifier textures (e.g. generated mouth lip ribbons) transparently into
 * the read-only `Generated` folder of [AssetPool] for queries and UI inspection without duplicating derived bytes
 * into saved project documents.
 */
object AssetPoolProjection {
	fun withModifierDerived(pool: AssetPool, model: RigPreviewModel?): AssetPool {
		val rig = model?.rig ?: return pool.withoutEphemeralPreviewAssets()
		val modifierAssets = rig.modifierRasterAssets
		if (modifierAssets.isEmpty()) return pool.withoutEphemeralPreviewAssets()
		val sourcesById = rig.puppet.sources.associateBy { it.id }
		val tilesById = rig.puppet.atlas.tileById
		val derived = modifierAssets.mapNotNull { art ->
			if (art.width <= 0 || art.height <= 0) return@mapNotNull null
			val tile = tilesById[io.github.psd2live.rig.model.AtlasTileId(art.tile)]
			val srcRef = tile?.source
			val srcLayer = srcRef?.let { sourcesById[it.sourceId]?.layers?.firstOrNull { l -> l.key == it.layerKey } }
			val name = srcLayer?.name?.takeIf { it.isNotBlank() } ?: art.tile
			val placement = srcLayer?.let {
				LayerCanvasRect(it.left.toFloat(), it.top.toFloat(), it.width.toFloat().coerceAtLeast(1f), it.height.toFloat().coerceAtLeast(1f))
			}
			ImageAsset(
				id = AssetId("generated:${art.tile}"),
				name = name,
				folderId = AssetPool.GENERATED_FOLDER_ID,
				kind = AssetKind.BITMAP,
				origin = AssetOrigin.MODIFIER_DERIVED,
				pixels = DirectRasterPixelData(LayerRaster(art.width, art.height, art.rgba.shared())),
				defaultPlacement = placement,
				sourceUri = "modifier:${art.tile}",
				ephemeralPreview = true,
			)
		}
		return pool.withModifierDerivedAssets(derived)
	}
}
