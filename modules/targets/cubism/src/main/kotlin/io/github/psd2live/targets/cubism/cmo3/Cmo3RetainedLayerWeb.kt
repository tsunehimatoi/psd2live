/**
 * Rewrites or mints layered-image, model-image, and icon entries inside a retained
 * CMO3 texture manager to match updated source layers and raster tiles.
 */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SourceFile
import io.github.psd2live.format.model.SourceLayer
import io.github.psd2live.format.model.TextureTile
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3GraphEditor
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3Model
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CImageResource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CLayer
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CWritableImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACLayerGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CImageIcon
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerSelectorMap
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayeredImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CModelImageGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.EnvValueSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.FilterEnv
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.LayerSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.LayeredImageWrapper
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ModelImageFilterSet
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CRect
import io.github.psd2live.targets.cubism.cmo3.format.type.CArrayList
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.internal.tileLineageRoot
import kotlin.math.roundToInt

internal class Cmo3RetainedLayerWeb(
	private val target: Cmo3Model,
	private val textureManager: CTextureManager,
	private val editor: Cmo3GraphEditor,
	private val edited: RigIR,
	private val tileRasters: (String) -> RasterImage?,
	private val nowMillis: Long,
) {
	internal open class Job(
		val tileId: String,
		val tile: TextureTile,
		val source: SourceFile,
		val row: SourceLayer,
		val raster: RasterImage,
	) {
		val canvasAffine: FloatArray = floatArrayOf(1f, 0f, row.left.toFloat(), 0f, 1f, row.top.toFloat())
	}

	internal class RewriteJob(
		tileId: String,
		tile: TextureTile,
		source: SourceFile,
		row: SourceLayer,
		raster: RasterImage,
		val modelImage: CModelImage,
		val sole: SoleLayerInput,
		val filtered: CImageResource,
	) : Job(tileId, tile, source, row, raster)

	internal class MintJob(
		tileId: String,
		tile: TextureTile,
		source: SourceFile,
		row: SourceLayer,
		raster: RasterImage,
	) : Job(tileId, tile, source, row, raster)

	internal class Applied(val modelImageByTileId: Map<String, CModelImage>)

	private val sourceById = edited.authoring.sources.associateBy { source -> source.id }

	private val canMintFiles: Boolean =
		mutableGraphListOf(textureManager._rawImages) != null && mutableGraphListOf(textureManager._modelImageGroups) != null

	private val names: Cmo3ImageChainBuilder.Cmo3FreshChainNames by lazy { namesFor() }

	private val pendingEntries = ArrayList<Cmo3FreshFile.PngEntry>()

	private fun embedPending() {
		for (entry in pendingEntries) {
			target.addPng(entry.path, entry.pngBytes)
		}
		pendingEntries.clear()
	}

	private fun artOf(tile: TextureTile): Job? {
		val ref = tile.source ?: return null
		val source = sourceById[ref.source] ?: return null
		val row = source.layers.firstOrNull { candidate -> candidate.key == ref.layer } ?: return null
		val raster = tileRasters(tile.id) ?: return null
		return Job(tile.id.tileLineageRoot(), tile, source, row, raster)
	}

	fun rewriteJobFor(tile: TextureTile, modelImage: CModelImage): RewriteJob? {
		val art = artOf(tile) ?: return null
		val sole = soleLayerInputOf(modelImage) ?: return null
		if (sole.input.layer !is CLayer) {
			return null
		}
		val filtered = modelImage._filteredImage as? CImageResource ?: return null
		if (filtered.imageFileBuf?.archivePath == null) {
			return null
		}
		if (art.source.id != sole.imageGuid && !canMintFiles) {
			return null
		}
		return RewriteJob(art.tileId, tile, art.source, art.row, art.raster, modelImage, sole, filtered)
	}

	fun mintJobFor(tile: TextureTile): MintJob? {
		val art = artOf(tile) ?: return null
		if (!canMintFiles) {
			return null
		}
		return MintJob(art.tileId, tile, art.source, art.row, art.raster)
	}

	private class ImageSite(
		val image: CLayeredImage,
		val group: CModelImageGroup,
		entryListOf: () -> MutableList<Any?>,
	) {
		val layerEntryList: MutableList<Any?> by lazy(entryListOf)
		val folderByPath = HashMap<String, CLayerGroup>()
		val mintedLayerByKey = HashMap<String, CLayer>()
	}

	fun apply(rewrites: List<RewriteJob>, mints: List<MintJob>): Applied {
		if (rewrites.isEmpty() && mints.isEmpty()) {
			return Applied(emptyMap())
		}
		val siteBySourceId = HashMap<String, ImageSite>()
		val modelImageByTileId = HashMap<String, CModelImage>()
		for (job in rewrites) {
			rewrite(job, siteBySourceId)
		}
		for (job in mints) {
			modelImageByTileId[job.tileId] = mint(job, siteBySourceId)
		}
		return Applied(modelImageByTileId)
	}

	fun drawableIcons(raster: RasterImage, artUvs: FloatArray?): Pair<CImageIcon, CImageIcon> {
		val patch = Cmo3Icons.patchOf(raster, artUvs)
		val icon32 = Cmo3Icons.iconOf(patch, 32, names.nextIconPath(), pendingEntries)
		val icon16 = Cmo3Icons.iconOf(patch, 16, names.nextIconPath(), pendingEntries)
		embedPending()
		return icon32 to icon16
	}

	fun replaceDrawableIcons(mesh: CArtMeshSource, raster: RasterImage, artUvs: FloatArray?) {
		val patch = Cmo3Icons.patchOf(raster, artUvs)
		refreshIcon(mesh.icon32, patch, 32) { icon ->
			mesh.icon32 = icon
			editor.ensureChildSlot(mesh, "ACDrawableSource", "icon32", "icon16")
		}
		refreshIcon(mesh.icon16, patch, 16) { icon ->
			mesh.icon16 = icon
			editor.ensureChildSlot(mesh, "ACDrawableSource", "icon16")
		}
	}

	fun replaceModelIcons(modelSource: CModelSource, thumbnail: RasterImage) {
		refreshIcon(modelSource._icon64, thumbnail, 64) { icon ->
			modelSource._icon64 = icon
			editor.ensureChildSlot(modelSource, "CModelSource", "_icon64", "_icon32")
		}
		refreshIcon(modelSource._icon32, thumbnail, 32) { icon ->
			modelSource._icon32 = icon
			editor.ensureChildSlot(modelSource, "CModelSource", "_icon32", "_icon16")
		}
		refreshIcon(modelSource._icon16, thumbnail, 16) { icon ->
			modelSource._icon16 = icon
			editor.ensureChildSlot(modelSource, "CModelSource", "_icon16", "gameMotionSet")
		}
	}

	private fun refreshIcon(current: Any?, raster: RasterImage, size: Int, assign: (CImageIcon) -> Unit) {
		val path = Cmo3Icons.archivePathOf(current)
		if (path != null && target.archive.byPath(path) != null) {
			target.replacePng(path, Cmo3Icons.iconPngOf(raster, size))
			(current as CImageIcon).image.let { image ->
				if (image is CWritableImage) {
					image.width = size
					image.height = size
				}
			}
			return
		}
		assign(Cmo3Icons.iconOf(raster, size, names.nextIconPath(), pendingEntries))
		embedPending()
	}

	private fun replaceLayerIcons(layer: CLayer, raster: RasterImage) {
		refreshIcon(layer.icon16, raster, 16) { icon ->
			layer.icon16 = icon
			editor.ensureChildSlot(layer, "CLayer", "icon16", "icon64")
		}
		refreshIcon(layer.icon64, raster, 64) { icon ->
			layer.icon64 = icon
			editor.ensureChildSlot(layer, "CLayer", "icon64", "layerInfo")
		}
	}

	private fun replaceModelImageIcon(modelImage: CModelImage, raster: RasterImage) {
		refreshIcon(modelImage.icon16, raster, 16) { icon ->
			modelImage.icon16 = icon
			editor.ensureChildSlot(modelImage, "CModelImage", "icon16", "_materialLocalToCanvasTransform")
		}
	}

	private fun namesFor(): Cmo3ImageChainBuilder.Cmo3FreshChainNames {
		val retainedFilterSet =
			Cmo3Import.elementsOf(textureManager._modelImageGroups)
				.filterIsInstance<CModelImageGroup>()
				.flatMap { group -> Cmo3Import.elementsOf(group._modelImages).filterIsInstance<CModelImage>() }
				.firstNotNullOfOrNull { modelImage -> modelImage.inputFilter as? ModelImageFilterSet }
		val filters =
			retainedFilterSet?.let { filterSet -> Cmo3ImageChainBuilder.FilterCommons.fromFilterSet(filterSet) }
				?: Cmo3ImageChainBuilder.FilterCommons.fresh()
		val bufferPaths = Cmo3ImageChainBuilder.FreshPathSequence.continuingFrom("imageFileBuf", target.nextImageFileBufPath())
		val iconPaths = Cmo3ImageChainBuilder.FreshPathSequence.continuingFrom("image", target.nextImagePath())
		return Cmo3ImageChainBuilder.Cmo3FreshChainNames(filters, bufferPaths::next, iconPaths::next)
	}

	private fun rewrite(job: RewriteJob, siteBySourceId: MutableMap<String, ImageSite>) {
		val modelImage = job.modelImage
		val compositedLayer = job.sole.input.layer as CLayer
		val sourceGuid = job.source.id
		val site = siteFor(job.source, siteBySourceId)
		val sameFile = sourceGuid == job.sole.imageGuid
		val compositedKey = walkLayeredImage(site.image).firstOrNull { walked -> walked.layer === compositedLayer }?.key
		val layer =
			if (sameFile && compositedKey == job.row.key) {
				compositedLayer
			} else {
				layerFor(site, job.row, job.raster)
			}
		val pngBytes = PngCodec.write(job.raster)
		writeLayer(layer, job.row, job.raster, pngBytes)
		replaceLayerIcons(layer, job.raster)
		val filtered = job.filtered
		if (filtered !== layer.imageResource) {
			if (filtered.imageFileBuf?.archivePath != null) {
				target.replaceLayerPng(filtered, pngBytes)
			}
			filtered.width = job.raster.width
			filtered.height = job.raster.height
		}
		if (layer !== compositedLayer) {
			job.sole.input.layer = layer
			if (!sameFile) {
				repointImage(modelImage, job.sole, site.image)
			}
		}
		modelImage.name = job.tile.name
		val placement = modelImage._materialLocalToCanvasTransform as? CAffine
		if (placement == null) {
			modelImage._materialLocalToCanvasTransform = Cmo3SourceLayerWeb.layerPlacement(job.row.left, job.row.top)
			editor.ensureChildSlot(modelImage, "CModelImage", "_materialLocalToCanvasTransform", "_group")
		} else {
			placement.setFromAffineArray(job.canvasAffine)
		}
		modelImage.cachedImageManager = Cmo3ImageChainBuilder.paddedCacheManager(filtered, job.raster.width, job.raster.height)
		replaceModelImageIcon(modelImage, job.raster)
		embedPending()
	}

	private fun repointImage(modelImage: CModelImage, sole: SoleLayerInput, image: CLayeredImage) {
		val filterEnv = modelImage.inputFilterEnv as? FilterEnv ?: return
		for (valueSet in Cmo3Import.elementsOf(filterEnv.envValues).filterIsInstance<EnvValueSet>()) {
			val selectorMap = valueSet.value as? CLayerSelectorMap
			if (selectorMap != null) {
				selectorMap._imageToLayerInput = LinkedHashMap<Any?, Any?>().apply { put(image.guid, ArrayList<Any?>(mutableListOf(sole.input))) }
				valueSet.updateTimeMs = nowMillis
			} else if (Cmo3Import.uuidOf(valueSet.value) == sole.imageGuid) {
				valueSet.value = image.guid
				valueSet.updateTimeMs = nowMillis
			}
		}
		modelImage.linkedRawImageGuids = CArrayList<Any?>(mutableListOf(image.guid))
	}

	private fun writeLayer(layer: CLayer, row: SourceLayer, raster: RasterImage, pngBytes: ByteArray) {
		val resource = layer.imageResource as? CImageResource
		if (resource != null && resource.imageFileBuf?.archivePath != null) {
			target.replaceLayerPng(resource, pngBytes)
			resource.width = raster.width
			resource.height = raster.height
		}
		val bounds = layer.boundsOnImageDoc as? CRect
		if (bounds == null) {
			layer.boundsOnImageDoc = Cmo3SourceLayerWeb.layerBounds(row.left, row.top, raster.width, raster.height)
			editor.ensureChildSlot(layer, "CLayer", "boundsOnImageDoc", "layerIdentifier")
		} else {
			bounds.x = row.left
			bounds.y = row.top
			bounds.width = raster.width
			bounds.height = raster.height
		}
		layer.name = row.name
		layer.isVisible = row.visible
	}

	private fun mint(job: MintJob, siteBySourceId: MutableMap<String, ImageSite>): CModelImage {
		val site = siteFor(job.source, siteBySourceId)
		val layer = layerFor(site, job.row, job.raster)
		val resource = layer.imageResource as CImageResource
		val modelImage =
			Cmo3ImageChainBuilder.modelImageOver(
				job.tile.name,
				site.image,
				layer,
				resource,
				job.raster,
				Cmo3SourceLayerWeb.layerPlacement(job.row.left, job.row.top),
				site.group,
				names,
				pendingEntries,
				nowMillis,
			)
		checkNotNull(mutableGraphListOf(site.group._modelImages)) { "a site's group has a model-image list" }.add(modelImage)
		embedPending()
		return modelImage
	}

	private fun siteFor(source: SourceFile, siteBySourceId: MutableMap<String, ImageSite>): ImageSite {
		siteBySourceId[source.id]?.let { existing -> return existing }
		val rawImages = checkNotNull(mutableGraphListOf(textureManager._rawImages)) { "validated: the raw-image list exists" }
		val groups = checkNotNull(mutableGraphListOf(textureManager._modelImageGroups)) { "validated: the group list exists" }
		val retainedImage =
			rawImages.firstNotNullOfOrNull { wrapper ->
				((wrapper as? LayeredImageWrapper)?.image as? CLayeredImage)?.takeIf { image -> Cmo3Import.uuidOf(image.guid) == source.id }
			}
		val site =
			if (retainedImage != null) {
				val retainedGroup =
					groups.filterIsInstance<CModelImageGroup>().firstOrNull { group ->
						Cmo3Import.elementsOf(group._linkedRawImageGuids).any { guid -> Cmo3Import.uuidOf(guid) == source.id } &&
							mutableGraphListOf(group._modelImages) != null
					}
				val group =
					retainedGroup
						?: Cmo3SourceLayerWeb.mintModelImageGroup(source.name, retainedImage).also { minted -> groups.add(minted) }
				ImageSite(retainedImage, group) { layerEntryListOf(retainedImage) }
			} else {
				val canvasWidth = edited.canvas.width.roundToInt()
				val canvasHeight = edited.canvas.height.roundToInt()
				val minted = Cmo3SourceLayerWeb.mintLayeredImage(source.name, source.path, source.lastModified, canvasWidth, canvasHeight, names, nowMillis)
				rawImages.add(minted.wrapper)
				val group = Cmo3SourceLayerWeb.mintModelImageGroup(source.name, minted.image)
				groups.add(group)
				ImageSite(minted.image, group) { minted.layerEntryList }.also { site -> site.folderByPath[""] = minted.rootGroup }
			}
		siteBySourceId[source.id] = site
		return site
	}

	private fun layerEntryListOf(image: CLayeredImage): MutableList<Any?> {
		val layerSet =
			image.layerSet as? LayerSet
				?: LayerSet().also { created ->
					created._layeredImage = image
					image.layerSet = created
					editor.ensureChildSlot(image, "CLayeredImage", "layerSet")
				}
		return mutableGraphListOf(layerSet._layerEntryList)
			?: CArrayList<Any?>().also { created ->
				layerSet._layerEntryList = created
				editor.ensureChildSlot(layerSet, "LayerSet", "_layerEntryList")
			}
	}

	private fun layerFor(site: ImageSite, row: SourceLayer, raster: RasterImage): CLayer {
		site.mintedLayerByKey[row.key]?.let { minted -> return minted }
		walkLayeredImage(site.image).firstOrNull { walked -> walked.key == row.key }?.let { walked -> return walked.layer }
		val folder = folderAt(site, row.groupPath)
		val pngBytes = PngCodec.write(raster)
		val path = names.nextImageFileBufPath()
		pendingEntries.add(Cmo3FreshFile.PngEntry(path, pngBytes))
		val resource = Cmo3SourceLayerWeb.layerResource(path, raster, pngBytes.size)
		val layer =
			Cmo3SourceLayerWeb.layerOver(
				name = row.name,
				layerKey = row.key,
				visible = row.visible,
				canvasLeft = row.left,
				canvasTop = row.top,
				resource = resource,
				raster = raster,
				layeredImage = site.image,
				folder = folder,
				names = names,
				pngEntries = pendingEntries,
			)
		childrenOf(folder).add(layer)
		site.layerEntryList.add(layer)
		site.mintedLayerByKey[row.key] = layer
		embedPending()
		return layer
	}

	private fun folderAt(site: ImageSite, path: String): CLayerGroup {
		site.folderByPath[path]?.let { known -> return known }
		if (path.isEmpty()) {
			val root =
				site.image._rootLayer as? CLayerGroup
					?: Cmo3SourceLayerWeb.layerGroup("root", site.image, CArrayList(), names).also { minted ->
						site.image._rootLayer = minted
						editor.ensureChildSlot(site.image, "CLayeredImage", "_rootLayer", "layerSet")
						site.layerEntryList.add(0, minted)
					}
			site.folderByPath[""] = root
			return root
		}
		val parent = folderAt(site, path.substringBeforeLast('/', ""))
		val name = path.substringAfterLast('/')
		val siblings = childrenOf(parent)
		val folder =
			siblings.filterIsInstance<CLayerGroup>().firstOrNull { group -> group.name == name }
				?: Cmo3SourceLayerWeb.layerGroup(name, site.image, CArrayList(), names).also { minted ->
					siblings.add(minted)
					site.layerEntryList.add(minted)
				}
		site.folderByPath[path] = folder
		return folder
	}

	private fun childrenOf(group: ACLayerGroup): MutableList<Any?> =
		mutableGraphListOf(group._children)
			?: CArrayList<Any?>().also { created ->
				group._children = created
				editor.ensureChildSlot(group, "ACLayerGroup", "_children")
			}
}
