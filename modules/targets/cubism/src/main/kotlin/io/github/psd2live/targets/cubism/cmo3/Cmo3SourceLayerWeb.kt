/** Builds CMO3 layered source image webs, layer trees, and drawable texture bindings from RigIR authoring sources. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TilePlacement
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CImageResource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CLayer
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerIdentifier
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayeredImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CModelImageGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureAtlas
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTexture2D
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTransform2
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.LayerSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.LayeredImageWrapper
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Guid
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CRect
import io.github.psd2live.targets.cubism.cmo3.format.model.type.FileRef
import io.github.psd2live.targets.cubism.cmo3.format.type.CArrayList
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import kotlin.math.roundToInt

internal object Cmo3SourceLayerWeb {
	internal class SourceLayerInput(
		val tileId: String,
		val name: String,
		val layerKey: String,
		val groupPath: String,
		val visible: Boolean,
		val canvasLeft: Int,
		val canvasTop: Int,
		val raster: RasterImage,
		val placement: TilePlacement?,
		val drawableIds: List<String>,
		val artUvsByDrawableId: Map<String, FloatArray> = emptyMap(),
	)

	internal class SourceImageInput(
		val name: String,
		val path: String?,
		val lastModified: Long?,
		val width: Int,
		val height: Int,
		val layers: List<SourceLayerInput>,
	)

	internal class Written(
		val wrapper: LayeredImageWrapper,
		val group: CModelImageGroup,
		val bindingByDrawableId: Map<String, Cmo3DrawableTextureBinding>,
	)

	internal fun inputsOf(ir: RigIR, tileRasters: (String) -> RasterImage?): List<SourceImageInput> {
		val drawableIdsByTile = HashMap<String, MutableList<String>>()
		val artUvsByTile = HashMap<String, MutableMap<String, FloatArray>>()
		for (mesh in ir.meshes) {
			val tileId = mesh.tile ?: continue
			drawableIdsByTile.getOrPut(tileId) { ArrayList() }.add(mesh.id)
			Cmo3Icons.artUvsOf(ir, mesh)?.let { artUvs -> artUvsByTile.getOrPut(tileId) { HashMap() }[mesh.id] = artUvs }
		}
		val canvasWidth = ir.canvas.width.roundToInt()
		val canvasHeight = ir.canvas.height.roundToInt()
		val images = ArrayList<SourceImageInput>()
		for (source in ir.authoring.sources) {
			val rowIndexByKey = HashMap<String, Int>()
			for ((rowIndex, row) in source.layers.withIndex()) {
				rowIndexByKey.putIfAbsent(row.key, rowIndex)
			}
			val ordered = ArrayList<Pair<Int, SourceLayerInput>>()
			for (tile in ir.textures.tiles) {
				val ref = tile.source ?: continue
				if (ref.source != source.id) {
					continue
				}
				val rowIndex = rowIndexByKey[ref.layer] ?: continue
				val row = source.layers[rowIndex]
				val raster = tileRasters(tile.id) ?: continue
				ordered.add(
					rowIndex to
						SourceLayerInput(
							tileId = tile.id,
							name = tile.name,
							layerKey = ref.layer,
							groupPath = row.groupPath,
							visible = row.visible,
							canvasLeft = row.left,
							canvasTop = row.top,
							raster = raster,
							placement = tile.placement,
							drawableIds = drawableIdsByTile[tile.id].orEmpty(),
							artUvsByDrawableId = artUvsByTile[tile.id].orEmpty(),
						),
				)
			}
			if (ordered.isEmpty()) {
				continue
			}
			images.add(SourceImageInput(source.name, source.path, source.lastModified, canvasWidth, canvasHeight, ordered.sortedBy { (rowIndex, _) -> rowIndex }.map { (_, layer) -> layer }))
		}
		return images
	}

	internal fun write(
		image: SourceImageInput,
		atlases: List<CTextureAtlas>,
		textures: List<GTexture2D>,
		names: Cmo3ImageChainBuilder.Cmo3FreshChainNames,
		pngEntries: MutableList<Cmo3FreshFile.PngEntry>,
		nowMillis: Long,
	): Written {
		val minted = mintLayeredImage(image.name, image.path, image.lastModified, image.width, image.height, names, nowMillis)
		val layeredImage = minted.image
		val rootChildren = minted.rootChildren
		val rootGroup = minted.rootGroup
		val layerEntryList = minted.layerEntryList
		val group = mintModelImageGroup(image.name, layeredImage)
		val groupModelImages = checkNotNull(mutableGraphListOf(group._modelImages)) { "mintModelImageGroup builds a list" }
		val childrenByPath = HashMap<String, CArrayList<Any?>>()
		val groupByPath = HashMap<String, CLayerGroup>()
		childrenByPath[""] = rootChildren
		groupByPath[""] = rootGroup

		fun folderAt(path: String): CLayerGroup {
			groupByPath[path]?.let { existing -> return existing }
			val parentPath = path.substringBeforeLast('/', "")
			folderAt(parentPath)
			val children = CArrayList<Any?>()
			val folder = layerGroup(path.substringAfterLast('/'), layeredImage, children, names)
			childrenByPath.getValue(parentPath).add(folder)
			layerEntryList.add(folder)
			childrenByPath[path] = children
			groupByPath[path] = folder
			return folder
		}
		val bindings = HashMap<String, Cmo3DrawableTextureBinding>()
		val encoded = image.layers.parallelStream().map { layerInput ->
			val raster = layerInput.raster
			val placed = layerInput.placement?.let { atlases.getOrNull(it.page) } != null
			LayerPixels(
				PngCodec.write(raster), Cmo3Icons.iconPngOf(raster, 16), Cmo3Icons.iconPngOf(raster, 64),
				if (!placed) emptyMap() else layerInput.drawableIds.associateWith { drawableId ->
					val patch = Cmo3Icons.patchOf(raster, layerInput.artUvsByDrawableId[drawableId])
					Cmo3Icons.iconPngOf(patch, 32) to Cmo3Icons.iconPngOf(patch, 16)
				},
			)
		}.toList()
		for ((layerIndex, layerInput) in image.layers.withIndex()) {
			val raster = layerInput.raster
			val pixels = encoded[layerIndex]
			val pngBytes = pixels.png
			val path = names.nextImageFileBufPath()
			pngEntries.add(Cmo3FreshFile.PngEntry(path, pngBytes))
			val resource = layerResource(path, raster, pngBytes.size)
			val folder = folderAt(layerInput.groupPath)
			val layer =
				layerOver(
					name = layerInput.name,
					layerKey = layerInput.layerKey,
					visible = layerInput.visible,
					canvasLeft = layerInput.canvasLeft,
					canvasTop = layerInput.canvasTop,
					resource = resource,
					raster = raster,
					layeredImage = layeredImage,
					folder = folder,
					names = names,
					pngEntries = pngEntries,
					icons = pixels.icon16 to pixels.icon64,
				)
			childrenByPath.getValue(layerInput.groupPath).add(layer)
			layerEntryList.add(layer)
			val modelImage = Cmo3ImageChainBuilder.modelImageOver(layerInput.name, layeredImage, layer, resource, raster, layerPlacement(layerInput.canvasLeft, layerInput.canvasTop), group, names, pngEntries, nowMillis, pixels.icon16)
			groupModelImages.add(modelImage)
			val tilePlacement = layerInput.placement ?: continue
			val atlas = atlases.getOrNull(tilePlacement.page) ?: continue
			val texture = textures[tilePlacement.page]
			val canvasAffine = floatArrayOf(1f, 0f, layerInput.canvasLeft.toFloat(), 0f, 1f, layerInput.canvasTop.toFloat())
			val entryHalf = atlasLocalToCanvasFor(canvasAffine, tilePlacement) ?: continue
			checkNotNull(mutableGraphListOf(atlas.modelImages)) { "pageAtlas builds a list" }.add(
				Cmo3ImageChainBuilder.packedEntry(
					atlas = atlas,
					modelImageGuid = modelImage.guid,
					atlasLocalToCanvas = affineOf(entryHalf),
					packing = Cmo3ImageChainBuilder.writePacking(GTransform2(), tilePlacement),
					includeAutoLayoutLock = names.includeAutoLayoutLock,
				),
			)
			for (drawableId in layerInput.drawableIds) {
				val (patch32, patch16) = pixels.patchIcons.getValue(drawableId)
				bindings[drawableId] =
					Cmo3DrawableTextureBinding(
						texture,
						atlas.guid as Guid,
						modelImage.guid as Guid,
						affineOf(entryHalf),
						icon32 = Cmo3Icons.iconOf(patch32, 32, names.nextIconPath(), pngEntries),
						icon16 = Cmo3Icons.iconOf(patch16, 16, names.nextIconPath(), pngEntries),
					)
			}
		}
		return Written(minted.wrapper, group, bindings)
	}

	private class LayerPixels(val png: ByteArray, val icon16: ByteArray, val icon64: ByteArray, val patchIcons: Map<String, Pair<ByteArray, ByteArray>>)

	internal class MintedLayeredImage(
		val wrapper: LayeredImageWrapper,
		val image: CLayeredImage,
		val rootGroup: CLayerGroup,
		val rootChildren: CArrayList<Any?>,
		val layerEntryList: CArrayList<Any?>,
	)

	internal fun mintLayeredImage(
		name: String,
		path: String?,
		lastModified: Long?,
		width: Int,
		height: Int,
		names: Cmo3ImageChainBuilder.Cmo3FreshChainNames,
		nowMillis: Long,
	): MintedLayeredImage {
		val layeredImage = CLayeredImage()
		val rootChildren = CArrayList<Any?>()
		val rootGroup = layerGroup("root", layeredImage, rootChildren, names)
		val layerEntryList = CArrayList<Any?>(mutableListOf<Any?>(rootGroup))
		layeredImage.apply {
			this.name = name
			memo = ""
			this.width = width
			this.height = height
			psdFile = FileRef().apply { textPath = path ?: name }
			description = ""
			guid = Cmo3SkeletonBuilder.freshGuid("CLayeredImageGuid")
			psdFileLastModified = lastModified ?: nowMillis
			_rootLayer = rootGroup
			layerSet =
				LayerSet().apply {
					_layeredImage = layeredImage
					_layerEntryList = layerEntryList
				}
		}
		val wrapper =
			LayeredImageWrapper().apply {
				image = layeredImage
				importedTimeMSec = nowMillis
				lastModifiedTimeMSec = lastModified ?: nowMillis
			}
		return MintedLayeredImage(wrapper, layeredImage, rootGroup, rootChildren, layerEntryList)
	}

	internal fun mintModelImageGroup(name: String, layeredImage: CLayeredImage): CModelImageGroup =
		CModelImageGroup().apply {
			memo = ""
			groupName = name
			_linkedRawImageGuids = CArrayList<Any?>(mutableListOf(layeredImage.guid))
			_modelImages = CArrayList<Any?>()
		}

	internal fun layerResource(path: String, raster: RasterImage, pngSize: Int): CImageResource =
		CImageResource().apply {
			width = raster.width
			height = raster.height
			type = "INT_ARGB"
			imageFileBuf = FileRef().apply { archivePath = path }
			imageFileBuf_size = pngSize
		}

	internal fun layerOver(
		name: String,
		layerKey: String,
		visible: Boolean,
		canvasLeft: Int,
		canvasTop: Int,
		resource: CImageResource,
		raster: RasterImage,
		layeredImage: CLayeredImage,
		folder: CLayerGroup,
		names: Cmo3ImageChainBuilder.Cmo3FreshChainNames,
		pngEntries: MutableList<Cmo3FreshFile.PngEntry>,
		icons: Pair<ByteArray, ByteArray>? = null,
	): CLayer =
		CLayer().apply {
			this.name = name
			memo = ""
			isVisible = visible
			blend = names.sharedBlend
			guid = Cmo3SkeletonBuilder.freshGuid("CLayerGuid")
			opacity255 = 255
			_optionOfIOption = names.sharedOptions
			_layeredImage = layeredImage
			imageResource = resource
			boundsOnImageDoc = layerBounds(canvasLeft, canvasTop, resource.width, resource.height)
			layerIdentifier = identifierOf(name, layerKey)
			icon16 = Cmo3Icons.iconOf(icons?.first ?: Cmo3Icons.iconPngOf(raster, 16), 16, names.nextIconPath(), pngEntries)
			icon64 = Cmo3Icons.iconOf(icons?.second ?: Cmo3Icons.iconPngOf(raster, 64), 64, names.nextIconPath(), pngEntries)
			layerInfo = LinkedHashMap<String, Any?>()
			this.group = folder
		}

	internal fun layerBounds(left: Int, top: Int, width: Int, height: Int): CRect =
		CRect().apply {
			x = left
			y = top
			this.width = width
			this.height = height
		}

	internal fun layerPlacement(canvasLeft: Int, canvasTop: Int): io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine =
		io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine().apply {
			m02 = canvasLeft.toFloat()
			m12 = canvasTop.toFloat()
		}

	internal fun layerGroup(name: String, layeredImage: CLayeredImage, children: CArrayList<Any?>, names: Cmo3ImageChainBuilder.Cmo3FreshChainNames): CLayerGroup =
		CLayerGroup().apply {
			this.name = name
			memo = ""
			isVisible = true
			blend = names.sharedBlend
			guid = Cmo3SkeletonBuilder.freshGuid("CLayerGuid")
			opacity255 = 255
			_optionOfIOption = names.sharedOptions
			_layeredImage = layeredImage
			_children = children
		}

	internal fun identifierOf(name: String, layerKey: String): CLayerIdentifier =
		CLayerIdentifier().apply {
			layerName = name
			val photoshopId = layerKey.takeIf { key -> key.startsWith("lyid:") }?.removePrefix("lyid:")?.toIntOrNull()
			if (photoshopId == null) {
				layerIdValue_testImpl = -1
			} else {
				layerId = (3 downTo 0).joinToString("-") { shift -> ((photoshopId ushr (shift * 8)) and 0xFF).toString(16).padStart(2, '0') }
				layerIdValue_testImpl = photoshopId
			}
		}
}
