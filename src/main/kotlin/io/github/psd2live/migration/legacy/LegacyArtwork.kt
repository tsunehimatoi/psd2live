package io.github.psd2live.migration.legacy

import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.LayerTexture
import io.github.psd2live.core.paint.AssetPaintEngine
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.scene.SceneState
import kotlin.math.ceil

/** The two sets of pictures of an old project: those its rig was generated from, and those it shows today. */
internal object LegacyArtwork {
	/**
	 * What the rig is generated from: the layers of [today], with the pictures the project froze when a layer was first
	 * painted or replaced. A layer whose mesh a record of the journal makes keeps its place in the drawing order, and is
	 * otherwise empty: [added] has the canvas its mesh covers, by layer.
	 */
	fun generationSource(today: SourceArt, frozen: SourceArt?, added: Map<String, LayerBounds>): SourceArt {
		val earlier = frozen?.layers.orEmpty().associateBy { it.id.raw }
		if (earlier.isEmpty() && added.isEmpty()) return today
		return WorkspaceSourceArt(today.widthPx, today.heightPx, today.layers.map { layer ->
			val before = earlier[layer.id.raw]
			val covered = added[layer.id.raw]?.let { union(it, before?.bounds ?: layer.bounds) }
			val bounds = covered ?: before?.bounds ?: return@map layer
			val raster = if (covered == null) before!!.raster else LayerRaster(bounds.width, bounds.height, ByteArray(bounds.width * bounds.height * 4))
			WorkspaceSourceLayer.of(layer).copy(bounds = bounds, raster = raster, rect = null, layerTransform = null)
		}, today.groups)
	}

	private fun union(a: LayerBounds, b: LayerBounds): LayerBounds {
		val left = minOf(a.left, b.left)
		val top = minOf(a.top, b.top)
		return LayerBounds(left, top, maxOf(a.left + a.width, b.left + b.width) - left, maxOf(a.top + a.height, b.top + b.height) - top)
	}

	/**
	 * [scene], made from [rig], with its meshes on the pictures of [source]. A mesh shows the same place of the canvas as
	 * in [rig], also where the layer's picture has grown, shrunk or ends short of the mesh.
	 */
	fun onPictures(scene: SceneState, rig: BuiltRig, source: SourceArt): SceneState {
		val drawables = rig.puppet.drawables.associateBy { it.id.raw }
		val layers = source.layers.associateBy { it.id.raw }
		return scene.copy(meshes = scene.meshes.map { mesh ->
			val layer = layers[mesh.layerId] ?: return@map mesh
			val drawable = drawables[mesh.id] ?: return@map mesh
			val tile = drawable.atlasTileId?.let(rig.puppet.atlas.tileById::get)
			if (tile?.source?.layerKey != layer.id.raw) return@map mesh
			val space = LayerSpace.of(layer)
			val uvs = LayerTexture.of(rig.puppet, drawable).texture.toCanvas(requireNotNull(drawable.mesh).uvs)
			for (i in uvs.indices) uvs[i] = if (i % 2 == 0) space.canvasToRasterX(uvs[i]) else space.canvasToRasterY(uvs[i])
			mesh.copy(assetUvs = uvs)
		})
	}

	/** A document's pictures, layers and meshes. */
	class Artwork(val assets: AssetPool, val source: AssetBackedSourceArt, val scene: SceneState)

	/**
	 * [artwork] with transparent room around each picture a mesh reaches past by more than [margin] pixels. There such a
	 * mesh would show what lies beside its picture on the atlas page, which is another mesh's picture. A picture of one
	 * colour gets room for any mesh that reaches past it, because the atlas would stretch that colour over the whole mesh.
	 * The room ends with the canvas: a vertex dragged far away must not fill the atlas with an empty picture.
	 */
	fun withRoom(artwork: Artwork, margin: Int): Artwork =
		artwork.scene.meshes.groupBy { it.assetId }.entries.fold(artwork) { done, (id, meshes) ->
			val asset = done.assets.asset(id)?.takeUnless { it.isReadOnly } ?: return@fold done
			val layer = done.source.layers.firstOrNull { done.source.assetIdOf(it.id.raw) == id } ?: return@fold done
			val past = past(meshes.map { it.assetUvs }, LayerSpace.of(layer), done.source)
			if (past.max() <= (if (AssetPaintEngine.isUniformSolidColor(asset.raster)) ROUNDING else margin.toFloat())) return@fold done
			val (left, top, right, bottom) = past.map { ceil(it - ROUNDING).toInt().coerceAtLeast(0) }
			val room = withBorder(asset.raster, left, top, right, bottom)
			val grown = AssetPaintEngine.replaceAssetPixels(done.assets, done.source, done.scene, id, room, padLeft = left, padTop = top)
			// The picture itself is as it was, so it stays what it was: a layer of the PSD, say.
			val assets = grown.assets.updateAsset(id) { it.copy(origin = asset.origin) }
			Artwork(assets, grown.source.withAssets(assets), grown.scene)
		}

	/**
	 * How far the vertices at [uvs], in pixels of the picture that [space] places on [canvas], lie past its left, top,
	 * right and bottom edge. Counts no farther than the canvas reaches.
	 */
	private fun past(uvs: List<FloatArray>, space: LayerSpace, canvas: SourceArt): List<Float> {
		fun extent(axis: Int, from: Float, to: Float, size: Int): Pair<Float, Float> {
			val at = uvs.flatMap { mesh -> (axis until mesh.size step 2).map { mesh[it] } }
			return if (at.isEmpty()) 0f to 0f else -maxOf(at.min(), from) to minOf(at.max(), to) - size
		}
		val (left, right) = extent(0, space.canvasToRasterX(0f), space.canvasToRasterX(canvas.widthPx.toFloat()), space.rasterWidth)
		val (top, bottom) = extent(1, space.canvasToRasterY(0f), space.canvasToRasterY(canvas.heightPx.toFloat()), space.rasterHeight)
		return listOf(left, top, right, bottom)
	}

	/** [raster] with that many transparent pixels beside each of its edges. */
	private fun withBorder(raster: LayerRaster, left: Int, top: Int, right: Int, bottom: Int): LayerRaster {
		val width = left + raster.width + right
		val rgba = ByteArray(width * (top + raster.height + bottom) * 4)
		for (y in 0 until raster.height) System.arraycopy(raster.rgba, y * raster.width * 4, rgba, ((y + top) * width + left) * 4, raster.width * 4)
		return LayerRaster(width, top + raster.height + bottom, rgba)
	}

	private const val ROUNDING = 0.01f
}
