/** Reconciles generation-time and current artwork layers and padding for legacy project migration. */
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
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import kotlin.math.ceil

/** The two sets of pictures of an old project: those its rig was generated from, and those it shows today. */
object LegacyArtwork {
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

	/** A picture of an imported model that its author changed: a [layer] of the project with its [raster]. */
	class ChangedPicture(val layer: SourceLayer, val raster: LayerRaster)

	/** [rig] with its changed [pictures] on texture pages of their own, which follow the pages of the model it came from. */
	class OwnPages(val rig: BuiltRig, val pictures: List<ChangedPicture>)

	/**
	 * [rig], a model imported as [imported], with the meshes of the [changed] layers on the pictures the project has of
	 * them, which [picturesOf] reads. A mesh that was rebuilt already shows a picture of the project, changed or not.
	 */
	fun withChangedPictures(rig: BuiltRig, imported: PuppetModel, pages: Int, changed: Set<String>, picturesOf: (Set<String>) -> SourceArt): OwnPages {
		val rebuilt = rig.puppet.drawables.filter { tileSource(rig.puppet, it) == PROJECT_PICTURES }.mapNotNull { rig.layerIdByDrawableId[it.id.raw] }
		val meshes = rig.puppet.drawables.filter { it.mesh != null }.groupBy { rig.layerIdByDrawableId[it.id.raw] }.filterKeys { it in changed || it in rebuilt }
		if (meshes.isEmpty()) return OwnPages(rig, emptyList())
		val today = picturesOf(meshes.keys.filterNotNullTo(HashSet()))
		val before = imported.drawables.associateBy { it.id.raw }
		val uvs = HashMap<String, FloatArray>()
		val pageOf = HashMap<String, Int>()
		val pictures = today.layers.filter { it.id.raw in meshes }.mapIndexed { index, layer ->
			val space = LayerSpace.of(layer)
			val shown = meshes.getValue(layer.id.raw).associate { drawable ->
				val at = onCanvas(rig.puppet, drawable, before[layer.id.raw] ?: before[drawable.id.raw])
				drawable.id.raw to FloatArray(at.size) { if (it % 2 == 0) space.canvasToRasterX(at[it]) else space.canvasToRasterY(at[it]) }
			}
			// At least one pixel, because a page repeats its edge.
			val (left, top, right, bottom) = past(shown.values.toList(), space, today).map { ceil(it).toInt().coerceAtLeast(0) + 1 }
			val raster = withBorder(layer.raster, left, top, right, bottom)
			for ((mesh, at) in shown) {
				uvs[mesh] = FloatArray(at.size) { if (it % 2 == 0) (at[it] + left) / raster.width else (at[it] + top) / raster.height }
				pageOf[mesh] = pages + index
			}
			ChangedPicture(layer, raster)
		}
		return OwnPages(rig.copy(
			puppet = rig.puppet.copy(drawables = rig.puppet.drawables.map { drawable ->
				val at = uvs[drawable.id.raw] ?: return@map drawable
				val mesh = requireNotNull(drawable.mesh)
				drawable.copy(mesh = DrawableMesh(mesh.positions, at, mesh.indices), texturePage = pageOf.getValue(drawable.id.raw), atlasTileId = null)
			}),
			pageByDrawableId = rig.pageByDrawableId + pageOf,
		), pictures)
	}

	/** Where on the canvas [drawable] shows each vertex's point of its picture. [imported] is the mesh as it came, resting on that picture. */
	private fun onCanvas(model: PuppetModel, drawable: Drawable, imported: Drawable?): FloatArray {
		val uvs = requireNotNull(drawable.mesh).uvs
		val original = imported?.mesh
		if (tileSource(model, drawable) == PROJECT_PICTURES || original == null) return LayerTexture.of(model, drawable).texture.toCanvas(uvs)
		return if (uvs.contentEquals(original.uvs)) original.positions.copyOf() else LegacyJournalReplay.onArtwork(original, original.uvs, uvs)
	}

	private fun tileSource(model: PuppetModel, drawable: Drawable): String? = drawable.atlasTileId?.let(model.atlas.tileById::get)?.source?.sourceId?.raw

	/** The source old releases gave the pictures of an imported model that they packed anew. */
	private const val PROJECT_PICTURES = "cmo3-painted-art"

	private const val ROUNDING = 0.01f
}
