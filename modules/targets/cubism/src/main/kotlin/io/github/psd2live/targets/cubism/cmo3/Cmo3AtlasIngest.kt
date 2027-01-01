/** Ingests a CMO3 texture manager and layered-art web into RigIR Textures. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.SourceFile
import io.github.psd2live.format.model.SourceLayer
import io.github.psd2live.format.model.SourceRef
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.TextureTile
import io.github.psd2live.format.model.Textures
import io.github.psd2live.format.model.TilePlacement
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CImageResource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CLayer
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACLayerEntry
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACLayerGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDrawableSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerIdentifier
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerInputData
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerSelectorMap
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayeredImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CModelImageGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureAtlas
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInputExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInput_ModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.EnvValueSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.FilterEnv
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTexture2D
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTransform2
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.LayeredImageWrapper
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ModelImageEntry
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Id
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CRect
import io.github.psd2live.targets.cubism.cmo3.format.model.type.FileRef
import io.github.psd2live.targets.cubism.cmo3.format.model.type.GVector2

/** A CMO3's layered-art web read as model state. */
public class Cmo3AtlasIngest(
	public val textures: Textures,
	public val tileIdByDrawableId: Map<String, String>,
	public val imageResourceByTile: Map<String, CImageResource>,
	public val sources: List<SourceFile> = emptyList(),
	public val canvasTransformByTile: Map<String, FloatArray> = emptyMap(),
) {
	public fun canvasUnitsPerTilePixel(tileId: String): Pair<Float, Float>? {
		val m = canvasTransformByTile[tileId] ?: return null
		if (m[1] != 0f || m[3] != 0f || !(m[0] > 0f) || !(m[4] > 0f) || !m[0].isFinite() || !m[4].isFinite()) return null
		return m[0] to m[4]
	}

	public companion object {
		public val EMPTY: Cmo3AtlasIngest = Cmo3AtlasIngest(Textures(), emptyMap(), emptyMap())
	}
}

/** Reads a CMO3's layered-art web into [RigIR] textures. */
public fun cmo3AtlasIngest(modelSource: CModelSource): Cmo3AtlasIngest {
	val textureManager = modelSource.textureManager as? CTextureManager ?: return Cmo3AtlasIngest.EMPTY

	val atlases = Cmo3Import.elementsOf(textureManager._textureAtlases).filterIsInstance<CTextureAtlas>()
	val pages = atlases.map { atlas -> TexturePage(atlas.width, atlas.height) }
	val atlasPageResources = atlases.mapNotNull { atlas -> atlas.cachedAtlasImage as? CImageResource }.toHashSet()
	val placementByModelImageGuid = HashMap<String, TilePlacement>()
	for ((pageIndex, atlas) in atlases.withIndex()) {
		for (entry in Cmo3Import.elementsOf(atlas.modelImages).filterIsInstance<ModelImageEntry>()) {
			val modelImageGuid = Cmo3Import.uuidOf(entry.modelImageGuid) ?: continue
			val transform = entry.materialLocalToAtlasTransform as? GTransform2 ?: continue
			val position = transform.position as? GVector2
			val scale = transform.scale as? GVector2
			placementByModelImageGuid[modelImageGuid] =
				TilePlacement(
					page = pageIndex,
					x = position?.x ?: 0f,
					y = position?.y ?: 0f,
					scaleX = scale?.x ?: 1f,
					scaleY = scale?.y ?: 1f,
					rotation = transform.eulerAngle,
				)
		}
	}

	val layeredImages =
		Cmo3Import.elementsOf(textureManager._rawImages).mapNotNull { wrapper -> (wrapper as? LayeredImageWrapper)?.image as? CLayeredImage }
	val sources = ArrayList<SourceFile>(layeredImages.size)
	val refByLayerGuidBySource = HashMap<String, Map<String, SourceRef>>()
	for (image in layeredImages) {
		val guid = Cmo3Import.uuidOf(image.guid) ?: continue
		if (guid in refByLayerGuidBySource) {
			continue
		}
		val name = image.name?.takeIf { candidate -> candidate.isNotEmpty() } ?: guid
		val inventory = layeredImageInventory(image, guid)
		refByLayerGuidBySource[guid] = inventory.refByLayerGuid
		sources.add(
			SourceFile(
				id = guid,
				name = name,
				path = (image.psdFile as? FileRef)?.textPath?.takeIf { path -> path.isNotEmpty() },
				format = name.substringAfterLast('.', missingDelimiterValue = "psd").lowercase(),
				layers = inventory.rows,
				lastModified = image.psdFileLastModified.takeIf { millis -> millis > 0L },
			),
		)
	}

	val modelImages =
		Cmo3Import.elementsOf(textureManager._modelImageGroups)
			.filterIsInstance<CModelImageGroup>()
			.flatMap { group -> Cmo3Import.elementsOf(group._modelImages).filterIsInstance<CModelImage>() }
	val tiles = ArrayList<TextureTile>(modelImages.size)
	val imageResourceByTile = HashMap<String, CImageResource>()
	val canvasTransformByTile = HashMap<String, FloatArray>()
	val knownTileIds = HashSet<String>()
	for (modelImage in modelImages) {
		val key = Cmo3Import.uuidOf(modelImage.guid) ?: continue
		val resource = modelImage._filteredImage as? CImageResource ?: continue
		knownTileIds.add(key)
		imageResourceByTile[key] = resource
		(modelImage._materialLocalToCanvasTransform as? CAffine)?.let { affine ->
			canvasTransformByTile[key] = floatArrayOf(affine.m00, affine.m01, affine.m02, affine.m10, affine.m11, affine.m12)
		}
		tiles.add(
			TextureTile(
				id = key,
				name = displayNameOf(modelImage.name) ?: key,
				width = resource.width,
				height = resource.height,
				placement = placementByModelImageGuid[key],
				source = soleSourceLayerRefOf(modelImage, refByLayerGuidBySource),
			),
		)
	}

	val artMeshes =
		Cmo3Import.elementsOf((modelSource.drawableSourceSet as? CDrawableSourceSet)?._sources)
			.filterIsInstance<CArtMeshSource>()
	val tileIdByDrawableId = HashMap<String, String>()
	var anyDrawableSamplesAPage = false
	for (mesh in artMeshes) {
		val drawableId = Cmo3Import.idStrOf(mesh.id) ?: continue
		val extension =
			Cmo3Import.elementsOf(mesh._extensions).filterIsInstance<CTextureInputExtension>().firstOrNull() ?: continue
		val modelImageInput =
			Cmo3Import.elementsOf(extension._textureInputs).filterIsInstance<CTextureInput_ModelImage>().firstOrNull()
				?: continue
		val key = Cmo3Import.uuidOf(modelImageInput._modelImageGuid) ?: continue
		if (key !in knownTileIds) {
			continue
		}
		val sampledResource = (mesh.texture as? GTexture2D)?.srcImageResource as? CImageResource
		if (sampledResource != null && sampledResource in atlasPageResources) {
			anyDrawableSamplesAPage = true
		}
		tileIdByDrawableId[drawableId] = key
	}

	return Cmo3AtlasIngest(
		Textures(pages = pages, tiles = tiles, uvsAddressPages = anyDrawableSamplesAPage),
		tileIdByDrawableId,
		imageResourceByTile,
		sources,
		canvasTransformByTile,
	)
}

private class LayeredImageInventory(val rows: List<SourceLayer>, val refByLayerGuid: Map<String, SourceRef>)

public class WalkedCmo3Layer(
	public val layer: CLayer,
	public val key: String,
	public val stable: Boolean,
	public val groupPath: String,
	public val order: Int,
)

public fun walkLayeredImage(image: CLayeredImage): List<WalkedCmo3Layer> {
	val root = image._rootLayer as? ACLayerGroup ?: return emptyList()
	val walked = ArrayList<WalkedCmo3Layer>()
	val duplicateCountByKey = HashMap<String, Int>()

	fun walk(group: ACLayerGroup, path: String) {
		for (entry in Cmo3Import.elementsOf(group._children)) {
			when (entry) {
				is ACLayerGroup -> {
					val name = entry.name.orEmpty()
					walk(entry, if (path.isEmpty()) name else "$path/$name")
				}
				is CLayer -> {
					val name = entry.name.orEmpty()
					val photoshopLayerId = photoshopLayerIdOf(entry.layerIdentifier)
					val baseKey = if (photoshopLayerId != null) "lyid:$photoshopLayerId" else "name:$name"
					val duplicateOrdinal = (duplicateCountByKey[baseKey] ?: 0) + 1
					duplicateCountByKey[baseKey] = duplicateOrdinal
					val key = if (duplicateOrdinal == 1) baseKey else "$baseKey#$duplicateOrdinal"
					walked.add(WalkedCmo3Layer(entry, key, stable = photoshopLayerId != null && duplicateOrdinal == 1, groupPath = path, order = walked.size))
				}
			}
		}
	}
	walk(root, "")
	return walked
}

private fun layeredImageInventory(image: CLayeredImage, sourceId: String): LayeredImageInventory {
	val rows = ArrayList<SourceLayer>()
	val refByLayerGuid = HashMap<String, SourceRef>()
	for (walked in walkLayeredImage(image)) {
		val entry = walked.layer
		val bounds = entry.boundsOnImageDoc as? CRect
		Cmo3Import.uuidOf(entry.guid)?.let { layerGuid ->
			refByLayerGuid[layerGuid] = SourceRef(sourceId, layer = walked.key, stableKey = walked.stable)
		}
		rows.add(
			SourceLayer(
				key = walked.key,
				name = entry.name.orEmpty(),
				groupPath = walked.groupPath,
				left = bounds?.x ?: 0,
				top = bounds?.y ?: 0,
				width = bounds?.width ?: 0,
				height = bounds?.height ?: 0,
				visible = entry.isVisible,
			),
		)
	}
	return LayeredImageInventory(rows, refByLayerGuid)
}

private fun photoshopLayerIdOf(identifier: Any?): Int? {
	val text = (identifier as? CLayerIdentifier)?.layerId?.takeIf { candidate -> candidate.isNotEmpty() } ?: return null
	val byteTexts = text.split('-')
	if (byteTexts.size > 4) {
		return null
	}
	var value = 0L
	for (byteText in byteTexts) {
		val byteValue = byteText.toIntOrNull(16) ?: return null
		if (byteValue !in 0..255) {
			return null
		}
		value = (value shl 8) or byteValue.toLong()
	}
	return value.toInt()
}

internal class SoleLayerInput(val imageGuid: String, val input: CLayerInputData)

internal fun soleLayerInputOf(modelImage: CModelImage): SoleLayerInput? {
	val filterEnv = modelImage.inputFilterEnv as? FilterEnv ?: return null
	val selectorMap =
		Cmo3Import.elementsOf(filterEnv.envValues).filterIsInstance<EnvValueSet>()
			.firstNotNullOfOrNull { valueSet -> valueSet.value as? CLayerSelectorMap } ?: return null
	val imageToInputs = selectorMap._imageToLayerInput as? Map<*, *> ?: return null
	var soleImageGuid: String? = null
	var soleInput: CLayerInputData? = null
	var inputCount = 0
	for ((imageGuid, inputs) in imageToInputs) {
		for (input in Cmo3Import.elementsOf(inputs).filterIsInstance<CLayerInputData>()) {
			inputCount++
			soleImageGuid = Cmo3Import.uuidOf(imageGuid)
			soleInput = input
		}
	}
	if (inputCount != 1) {
		return null
	}
	val imageGuid = soleImageGuid ?: return null
	val input = soleInput ?: return null
	return SoleLayerInput(imageGuid, input)
}

private fun soleSourceLayerRefOf(modelImage: CModelImage, refByLayerGuidBySource: Map<String, Map<String, SourceRef>>): SourceRef? {
	val sole = soleLayerInputOf(modelImage) ?: return null
	val refByLayerGuid = refByLayerGuidBySource[sole.imageGuid] ?: return null
	val layer = sole.input.layer as? ACLayerEntry ?: return null
	Cmo3Import.uuidOf(layer.guid)?.let { layerGuid -> refByLayerGuid[layerGuid] }?.let { ref -> return ref }
	val layerName = layer.name?.takeIf { name -> name.isNotEmpty() } ?: return null
	return SourceRef(sole.imageGuid, layer = "name:$layerName", stableKey = false)
}

private fun displayNameOf(name: Any?): String? =
	when (name) {
		is String -> name.takeIf { candidate -> candidate.isNotEmpty() }
		is Id -> name.idstr.takeIf { candidate -> candidate.isNotEmpty() }
		else -> null
	}
