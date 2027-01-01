/** Builds CMO3 texture atlases, filter graphs, cropped patch layers, and drawable texture bindings. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.TilePlacement
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CImageResource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CLayer
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CSize
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.FilterInstance
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.Anisotropy
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.AutoLayoutLock
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CBlend_Normal
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CCachedImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CCachedImageManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CImageIcon
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerIdentifier
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerInputData
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayerSelectorMap
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayeredImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CModelImageGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureAtlas
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CachedImageType
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.EnvConnection
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.EnvValueConnector
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.EnvValueSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.FilterMode
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.FilterOutputValueConnector
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.FilterValue
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTexture2D
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTransform2
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.LayerSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.LayeredImageWrapper
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.MagFilter
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.MinFilter
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ModelImageEntry
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ModelImageFilterEnv
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ModelImageFilterSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.WrapMode
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Guid
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Id
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CRect
import io.github.psd2live.targets.cubism.cmo3.format.model.type.FileRef
import io.github.psd2live.targets.cubism.cmo3.format.model.type.GVector2
import io.github.psd2live.targets.cubism.cmo3.format.type.CArrayList
import io.github.psd2live.targets.cubism.cmo3.format.type.CHashMap
import io.github.psd2live.targets.cubism.internal.LayerBounds
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal object Cmo3ImageChainBuilder {
	internal class DrawableRegion(
		val drawableIdStr: String,
		val uvs: FloatArray,
		val positions: FloatArray,
		val indices: IntArray,
	)

	internal class BuiltImageChain(
		val pngEntries: List<Cmo3FreshFile.PngEntry>,
		val bindingByDrawableId: Map<String, Cmo3DrawableTextureBinding>,
		val pageFallbackBindings: List<Cmo3DrawableTextureBinding>,
		val cropDrawableCount: Int = 0,
	)

	internal class Cmo3FreshChainNames(
		val filters: FilterCommons = FilterCommons.fresh(),
		private val mintImageFileBufPath: () -> String = FreshPathSequence("imageFileBuf", firstSuffix = -1)::next,
		private val mintIconPath: () -> String = FreshPathSequence("image", firstSuffix = 2)::next,
		val includeAutoLayoutLock: Boolean = true,
	) {
		val sharedBlend: CBlend_Normal = CBlend_Normal()
		val sharedOptions: CHashMap<String, Any?> = CHashMap()

		fun nextImageFileBufPath(): String = mintImageFileBufPath()
		fun nextIconPath(): String = mintIconPath()
	}

	internal class FreshPathSequence(private val stem: String, firstSuffix: Int) {
		private var nextSuffix = firstSuffix

		fun next(): String {
			val suffix = nextSuffix
			nextSuffix += 1
			return if (suffix < 0) "$stem.png" else "${stem}_$suffix.png"
		}

		companion object {
			fun continuingFrom(stem: String, firstPath: String): FreshPathSequence {
				val firstSuffix =
					if (firstPath == "$stem.png") {
						-1
					} else {
						checkNotNull(firstPath.removePrefix("${stem}_").removeSuffix(".png").toIntOrNull()) { "'$firstPath' is not in the $stem sequence" }
					}
				return FreshPathSequence(stem, firstSuffix)
			}
		}
	}

	private class PatchWebKey(
		private val patchRect: IntArray,
		private val uvs: FloatArray,
		private val indices: IntArray,
	) {
		override fun equals(other: Any?): Boolean =
			other is PatchWebKey &&
				patchRect.contentEquals(other.patchRect) &&
				uvs.contentEquals(other.uvs) &&
				indices.contentEquals(other.indices)

		override fun hashCode(): Int {
			var result = patchRect.contentHashCode()
			result = 31 * result + uvs.contentHashCode()
			result = 31 * result + indices.contentHashCode()
			return result
		}
	}

	private const val LAYER_SELECTOR_DEF_UUID = "5e9fe1ea-0ec3-4d68-a5fa-018fc7abe301"
	private const val LAYER_FILTER_DEF_UUID = "4083cd1f-40ba-4eda-8400-379019d55ed8"

	internal class FilterCommons private constructor(
		private val idByIdStr: Map<String, Id>,
		private val valueByIdStr: Map<String, FilterValue>,
		val selectorDefGuid: Guid,
		val layerFilterDefGuid: Guid,
	) {
		val inputLayerData: Id get() = idByIdStr.getValue(INPUT_LAYER_DATA)
		val currentImageGuid: Id get() = idByIdStr.getValue(CURRENT_IMAGE_GUID)
		val outputImage: Id get() = idByIdStr.getValue(OUTPUT_IMAGE)
		val outputTransform: Id get() = idByIdStr.getValue(OUTPUT_TRANSFORM)
		val selectorInputLayerData: Id get() = idByIdStr.getValue(SELECTOR_INPUT_LAYER_DATA)
		val selectorCurrentImageGuid: Id get() = idByIdStr.getValue(SELECTOR_CURRENT_IMAGE_GUID)
		val selectorOutputLayerData: Id get() = idByIdStr.getValue(SELECTOR_OUTPUT_LAYER_DATA)
		val filterInputLayer: Id get() = idByIdStr.getValue(FILTER_INPUT_LAYER)

		val selectLayer: FilterValue get() = valueByIdStr.getValue(SELECTOR_OUTPUT_LAYER_DATA)
		val importLayer: FilterValue get() = valueByIdStr.getValue(INPUT_LAYER_DATA)
		val importLayerSelection: FilterValue get() = valueByIdStr.getValue(SELECTOR_INPUT_LAYER_DATA)
		val currentGuid: FilterValue get() = valueByIdStr.getValue(CURRENT_IMAGE_GUID)
		val selectedSourceGuid: FilterValue get() = valueByIdStr.getValue(SELECTOR_CURRENT_IMAGE_GUID)
		val outputImageValue: FilterValue get() = valueByIdStr.getValue(OUTPUT_IMAGE)
		val outputImageResource: FilterValue get() = valueByIdStr.getValue(SELECTOR_OUTPUT_IMAGE_RESOURCE)
		val layerToCanvasEnv: FilterValue get() = valueByIdStr.getValue(OUTPUT_TRANSFORM)
		val layerToCanvasFilter: FilterValue get() = valueByIdStr.getValue(SELECTOR_OUTPUT_TRANSFORM)

		companion object {
			private const val INPUT_LAYER_DATA = "mi_input_layerInputData"
			private const val CURRENT_IMAGE_GUID = "mi_currentImageGuid"
			private const val OUTPUT_IMAGE = "mi_output_image"
			private const val OUTPUT_TRANSFORM = "mi_output_transform"
			private const val SELECTOR_INPUT_LAYER_DATA = "ilf_inputLayerData"
			private const val SELECTOR_CURRENT_IMAGE_GUID = "ilf_currentImageGuid"
			private const val SELECTOR_OUTPUT_LAYER_DATA = "ilf_outputLayerData"
			private const val FILTER_INPUT_LAYER = "ilf_inputLayer"
			private const val SELECTOR_OUTPUT_IMAGE_RESOURCE = "ilf_outputImageRes"
			private const val SELECTOR_OUTPUT_TRANSFORM = "ilf_outputTransform"

			private val KEY_ID_STRS =
				listOf(
					INPUT_LAYER_DATA,
					CURRENT_IMAGE_GUID,
					OUTPUT_IMAGE,
					OUTPUT_TRANSFORM,
					SELECTOR_INPUT_LAYER_DATA,
					SELECTOR_CURRENT_IMAGE_GUID,
					SELECTOR_OUTPUT_LAYER_DATA,
					FILTER_INPUT_LAYER,
				)

			private val VALUE_ID_STRS =
				listOf(
					SELECTOR_OUTPUT_LAYER_DATA,
					INPUT_LAYER_DATA,
					SELECTOR_INPUT_LAYER_DATA,
					CURRENT_IMAGE_GUID,
					SELECTOR_CURRENT_IMAGE_GUID,
					OUTPUT_IMAGE,
					SELECTOR_OUTPUT_IMAGE_RESOURCE,
					OUTPUT_TRANSFORM,
					SELECTOR_OUTPUT_TRANSFORM,
				)

			fun fresh(): FilterCommons {
				val idByIdStr = HashMap<String, Id>()
				fun valueId(idStr: String): Id = idByIdStr.getOrPut(idStr) { Id("FilterValueId").apply { idstr = idStr } }
				fun value(displayName: String, idStr: String): FilterValue =
					FilterValue().apply {
						name = displayName
						id = valueId(idStr)
					}
				val values =
					listOf(
						value("Select Layer", SELECTOR_OUTPUT_LAYER_DATA),
						value("Import Layer", INPUT_LAYER_DATA),
						value("Import Layer selection", SELECTOR_INPUT_LAYER_DATA),
						value("Current GUID", CURRENT_IMAGE_GUID),
						value("GUID of Selected Source Image", SELECTOR_CURRENT_IMAGE_GUID),
						value("Output image", OUTPUT_IMAGE),
						value("Output Image (Resource Format)", SELECTOR_OUTPUT_IMAGE_RESOURCE),
						value("LayerToCanvas変換", OUTPUT_TRANSFORM),
						value("LayerToCanvas変換", SELECTOR_OUTPUT_TRANSFORM),
					)
				for (idStr in KEY_ID_STRS) {
					valueId(idStr)
				}
				return FilterCommons(
					idByIdStr,
					values.associateBy { value -> (value.id as Id).idstr },
					Guid("StaticFilterDefGuid").apply {
						uuid = LAYER_SELECTOR_DEF_UUID
						note = "(no debug info)"
					},
					Guid("StaticFilterDefGuid").apply {
						uuid = LAYER_FILTER_DEF_UUID
						note = "(no debug info)"
					},
				)
			}

			fun fromFilterSet(filterSet: ModelImageFilterSet): FilterCommons? {
				val idByIdStr = HashMap<String, Id>()
				val valueByIdStr = HashMap<String, FilterValue>()
				var selectorDefGuid: Guid? = null
				var layerFilterDefGuid: Guid? = null

				fun noteId(candidate: Any?) {
					val id = candidate as? Id ?: return
					idByIdStr.putIfAbsent(id.idstr, id)
				}

				fun noteValue(candidate: Any?) {
					val value = candidate as? FilterValue ?: return
					val id = value.id as? Id ?: return
					noteId(id)
					valueByIdStr.putIfAbsent(id.idstr, value)
				}
				for (instance in (filterSet.filterMap as? Map<*, *>)?.values.orEmpty().filterIsInstance<FilterInstance>()) {
					when (instance.filterName) {
						"CLayerSelector" -> selectorDefGuid = instance.filterDefGuid as? Guid
						"CLayerFilter" -> layerFilterDefGuid = instance.filterDefGuid as? Guid
					}
					for ((key, connector) in (instance.inputConnectors as? Map<*, *>).orEmpty()) {
						noteId(key)
						noteId((connector as? EnvValueConnector)?.envValueId)
					}
					for ((key, connector) in (instance.outputConnectors as? Map<*, *>).orEmpty()) {
						noteId(key)
						val output = connector as? FilterOutputValueConnector ?: continue
						noteId(output.id)
						noteValue(output.valueDef)
					}
				}
				for (external in listOf(filterSet._externalInputs, filterSet._externalOutputs)) {
					for ((key, connection) in (external as? Map<*, *>).orEmpty()) {
						noteId(key)
						val envConnection = connection as? EnvConnection ?: continue
						noteValue(envConnection._envValueDef)
						noteValue(envConnection.filterValueDef)
					}
				}
				val selector = selectorDefGuid ?: return null
				val layerFilter = layerFilterDefGuid ?: return null
				if (KEY_ID_STRS.any { idStr -> idStr !in idByIdStr } || VALUE_ID_STRS.any { idStr -> idStr !in valueByIdStr }) {
					return null
				}
				return FilterCommons(idByIdStr, valueByIdStr, selector, layerFilter)
			}
		}
	}

	internal fun buildFilterSet(commons: FilterCommons): ModelImageFilterSet {
		val filterSet = ModelImageFilterSet()
		val selectorId = Id("FilterInstanceId").apply { idstr = "filter0" }
		val layerFilterId = Id("FilterInstanceId").apply { idstr = "filter1" }
		val selector =
			FilterInstance().apply {
				filterName = "CLayerSelector"
				filterDefGuid = commons.selectorDefGuid
				filterId = selectorId
				ownerFilterSet = filterSet
			}
		val selectorOutput =
			FilterOutputValueConnector().apply {
				instance = selector
				id = commons.selectorOutputLayerData
				valueDef = commons.selectLayer
			}
		selector.inputConnectors =
			CHashMap<Any?, Any?>().apply {
				put(commons.selectorInputLayerData, EnvValueConnector().apply { envValueId = commons.inputLayerData })
				put(commons.selectorCurrentImageGuid, EnvValueConnector().apply { envValueId = commons.currentImageGuid })
			}
		selector.outputConnectors = CHashMap<Any?, Any?>().apply { put(commons.selectorOutputLayerData, selectorOutput) }
		val layerFilter =
			FilterInstance().apply {
				filterName = "CLayerFilter"
				filterDefGuid = commons.layerFilterDefGuid
				filterId = layerFilterId
				inputConnectors = CHashMap<Any?, Any?>().apply { put(commons.filterInputLayer, selectorOutput) }
				outputConnectors = CHashMap<Any?, Any?>()
				ownerFilterSet = filterSet
			}
		filterSet.filterMap =
			LinkedHashMap<Any?, Any?>().apply {
				put(selectorId, selector)
				put(layerFilterId, layerFilter)
			}
		filterSet._externalInputs =
			LinkedHashMap<Any?, Any?>().apply {
				put(
					commons.inputLayerData,
					EnvConnection().apply {
						_envValueDef = commons.importLayer
						filter = selector
						filterValueDef = commons.importLayerSelection
					},
				)
				put(
					commons.currentImageGuid,
					EnvConnection().apply {
						_envValueDef = commons.currentGuid
						filter = selector
						filterValueDef = commons.selectedSourceGuid
					},
				)
			}
		filterSet._externalOutputs =
			LinkedHashMap<Any?, Any?>().apply {
				put(
					commons.outputImage,
					EnvConnection().apply {
						_envValueDef = commons.outputImageValue
						filter = layerFilter
						filterValueDef = commons.outputImageResource
					},
				)
				put(
					commons.outputTransform,
					EnvConnection().apply {
						_envValueDef = commons.layerToCanvasEnv
						filter = layerFilter
						filterValueDef = commons.layerToCanvasFilter
					},
				)
			}
		return filterSet
	}

	internal fun pageImageResource(path: String, width: Int, height: Int, pngSize: Int): CImageResource =
		CImageResource().apply {
			this.width = width
			this.height = height
			type = "INT_ARGB"
			imageFileBuf = FileRef().apply { archivePath = path }
			imageFileBuf_size = pngSize
		}

	internal fun pageAtlas(pageOrdinal: Int, width: Int, height: Int, resource: CImageResource): CTextureAtlas =
		CTextureAtlas().apply {
			name = "TextureAtlas${pageOrdinal + 1}"
			this.width = width
			this.height = height
			cachedAtlasImage = resource
			guid = Cmo3SkeletonBuilder.freshGuid("CTextureAtlasGuid")
			modelImages = CArrayList<Any?>()
			cachedImageManager = paddedCacheManager(resource, width, height)
		}

	internal fun pageTexture(atlasName: String?, resource: CImageResource): GTexture2D {
		val texture =
			GTexture2D().apply {
				name = atlasName
				wrapMode = WrapMode.CLAMP_TO_BORDER
				guid = Cmo3SkeletonBuilder.freshGuid("GTextureGuid")
				anisotropy = Anisotropy.ON
				srcImageResource = resource
				transformImageResource01toLogical01 = CAffine()
				mipmapLevel = 64
				isPremultiplied = true
			}
		texture.filterMode =
			FilterMode().apply {
				minFilter = MinFilter.LINEAR_MIPMAP_LINEAR
				magFilter = MagFilter.LINEAR
				owner = texture
			}
		return texture
	}

	internal fun paddedCacheManager(pageResource: CImageResource, width: Int, height: Int): CCachedImageManager =
		CCachedImageManager().apply {
			defaultCacheType = CachedImageType.SCALE_1
			rawImage = pageResource
			cachedImages =
				ArrayList<Any?>(
					mutableListOf(
						CCachedImage().apply {
							_cachedImageResource = pageResource
							isSharedImage = true
							rawImageSize =
								CSize().apply {
									this.width = width
									this.height = height
								}
							reductionRatio = 1
							mipmapLevel = 64
							hasMargin = false
							isCleaned = false
							transformRawImageToCachedImage =
								CAffine().apply {
									m00 = width.toFloat() / ((width + 63) / 64 * 64)
									m11 = height.toFloat() / ((height + 63) / 64 * 64)
								}
						},
					),
				)
			requiredMipmapLevel = 64
		}

	internal fun patchRectOf(uvs: FloatArray, pageWidth: Int, pageHeight: Int): IntArray? {
		if (uvs.size < 2) {
			return null
		}
		var minU = Float.POSITIVE_INFINITY
		var minV = Float.POSITIVE_INFINITY
		var maxU = Float.NEGATIVE_INFINITY
		var maxV = Float.NEGATIVE_INFINITY
		var componentIndex = 0
		while (componentIndex + 1 < uvs.size) {
			minU = minOf(minU, uvs[componentIndex])
			maxU = maxOf(maxU, uvs[componentIndex])
			minV = minOf(minV, uvs[componentIndex + 1])
			maxV = maxOf(maxV, uvs[componentIndex + 1])
			componentIndex += 2
		}
		if (!minU.isFinite() || !minV.isFinite() || !maxU.isFinite() || !maxV.isFinite()) {
			return null
		}
		val x0 = kotlin.math.floor(minU * pageWidth).toInt().coerceIn(0, pageWidth - 1)
		val y0 = kotlin.math.floor(minV * pageHeight).toInt().coerceIn(0, pageHeight - 1)
		val x1 = kotlin.math.ceil(maxU * pageWidth).toInt().coerceIn(x0 + 1, pageWidth)
		val y1 = kotlin.math.ceil(maxV * pageHeight).toInt().coerceIn(y0 + 1, pageHeight)
		return intArrayOf(x0, y0, x1, y1)
	}

	private fun solvePageFitFor(pageFit: CAffine, canvasX: Float, canvasY: Float): FloatArray? {
		val determinant = pageFit.m00.toDouble() * pageFit.m11 - pageFit.m01.toDouble() * pageFit.m10
		if (determinant == 0.0) {
			return null
		}
		val deltaX = canvasX.toDouble() - pageFit.m02
		val deltaY = canvasY.toDouble() - pageFit.m12
		return floatArrayOf(
			((pageFit.m11 * deltaX - pageFit.m01 * deltaY) / determinant).toFloat(),
			((pageFit.m00 * deltaY - pageFit.m10 * deltaX) / determinant).toFloat(),
		)
	}

	internal fun writePacking(
		transform: GTransform2,
		positionX: Float,
		positionY: Float,
		scaleX: Float,
		scaleY: Float,
		rotationDegrees: Float,
	): GTransform2 {
		transform.position =
			GVector2().apply {
				x = positionX
				y = positionY
			}
		transform.scale =
			GVector2().apply {
				x = scaleX
				y = scaleY
			}
		transform.eulerAngle = rotationDegrees
		return transform
	}

	internal fun writePacking(transform: GTransform2, placement: TilePlacement): GTransform2 =
		writePacking(
			transform,
			placement.x,
			placement.y,
			placement.scaleX,
			placement.scaleY,
			placement.rotation,
		)

	internal fun packedEntry(
		atlas: CTextureAtlas,
		modelImageGuid: Any?,
		atlasLocalToCanvas: CAffine,
		packing: GTransform2,
		includeAutoLayoutLock: Boolean = true,
	): ModelImageEntry =
		ModelImageEntry().apply {
			this.atlas = atlas
			this.modelImageGuid = modelImageGuid
			if (includeAutoLayoutLock) autoLayoutLock = AutoLayoutLock.NONE
			atlasLocalToCanvasTransform = atlasLocalToCanvas
			materialLocalToAtlasTransform = packing
		}

	private fun materialLocalToCanvas(pageFit: CAffine, x0: Int, y0: Int): CAffine =
		pageFit.copyAffine().apply {
			m02 = pageFit.m00 * x0 + pageFit.m01 * y0 + pageFit.m02
			m12 = pageFit.m10 * x0 + pageFit.m11 * y0 + pageFit.m12
		}

	private const val COVERAGE_BLEED_MARGIN = 2
	private val activeCropWebs = AtomicInteger(0)

	private fun coverageMaskOf(
		uvs: FloatArray,
		indices: IntArray,
		pageWidth: Int,
		pageHeight: Int,
		patchX0: Int,
		patchY0: Int,
		cropWidth: Int,
		cropHeight: Int,
	): BooleanArray? {
		if (indices.size < 3) {
			return null
		}
		val vertexCount = uvs.size / 2
		val covered = BooleanArray(cropWidth * cropHeight)
		var triangleStart = 0
		while (triangleStart + 2 < indices.size) {
			val indexA = indices[triangleStart]
			val indexB = indices[triangleStart + 1]
			val indexC = indices[triangleStart + 2]
			triangleStart += 3
			if (indexA !in 0 until vertexCount || indexB !in 0 until vertexCount || indexC !in 0 until vertexCount) {
				continue
			}
			val cornerAx = uvs[2 * indexA].toDouble() * pageWidth - patchX0
			val cornerAy = uvs[2 * indexA + 1].toDouble() * pageHeight - patchY0
			val cornerBx = uvs[2 * indexB].toDouble() * pageWidth - patchX0
			val cornerBy = uvs[2 * indexB + 1].toDouble() * pageHeight - patchY0
			val cornerCx = uvs[2 * indexC].toDouble() * pageWidth - patchX0
			val cornerCy = uvs[2 * indexC + 1].toDouble() * pageHeight - patchY0
			val doubledArea = (cornerBx - cornerAx) * (cornerCy - cornerAy) - (cornerCx - cornerAx) * (cornerBy - cornerAy)
			if (!doubledArea.isFinite() || doubledArea == 0.0) {
				continue
			}
			val winding = if (doubledArea > 0.0) 1.0 else -1.0
			val firstColumn = maxOf(0, floor(minOf(cornerAx, cornerBx, cornerCx)).toInt().coerceIn(0, cropWidth - 1) - 1)
			val lastColumn = minOf(cropWidth - 1, ceil(maxOf(cornerAx, cornerBx, cornerCx)).toInt().coerceIn(0, cropWidth - 1) + 1)
			val firstRow = maxOf(0, floor(minOf(cornerAy, cornerBy, cornerCy)).toInt().coerceIn(0, cropHeight - 1) - 1)
			val lastRow = minOf(cropHeight - 1, ceil(maxOf(cornerAy, cornerBy, cornerCy)).toInt().coerceIn(0, cropHeight - 1) + 1)
			// Precompute linear edge equations e(x, y) = dxStep * x + dyStep * y + c >= 0 once per triangle.
			val ex0 = cornerBx - cornerAx; val ey0 = cornerBy - cornerAy
			val dx0 = -winding * ey0; val dy0 = winding * ex0
			val c0 = winding * (ey0 * cornerAx - ex0 * cornerAy) + 0.5 * (kotlin.math.abs(ex0) + kotlin.math.abs(ey0))
			val ex1 = cornerCx - cornerBx; val ey1 = cornerCy - cornerBy
			val dx1 = -winding * ey1; val dy1 = winding * ex1
			val c1 = winding * (ey1 * cornerBx - ex1 * cornerBy) + 0.5 * (kotlin.math.abs(ex1) + kotlin.math.abs(ey1))
			val ex2 = cornerAx - cornerCx; val ey2 = cornerAy - cornerCy
			val dx2 = -winding * ey2; val dy2 = winding * ex2
			val c2 = winding * (ey2 * cornerCx - ex2 * cornerCy) + 0.5 * (kotlin.math.abs(ex2) + kotlin.math.abs(ey2))
			val invDx0 = if (dx0 != 0.0) 1.0 / dx0 else 0.0
			val invDx1 = if (dx1 != 0.0) 1.0 / dx1 else 0.0
			val invDx2 = if (dx2 != 0.0) 1.0 / dx2 else 0.0
			val startX = firstColumn + 0.5
			var rowE0 = dx0 * startX + dy0 * (firstRow + 0.5) + c0
			var rowE1 = dx1 * startX + dy1 * (firstRow + 0.5) + c1
			var rowE2 = dx2 * startX + dy2 * (firstRow + 0.5) + c2
			for (rowIndex in firstRow..lastRow) {
				// Solve the 3 half-spaces e_k(c) = rowE_k + dx_k * (c - firstColumn) >= 0 on this scanline.
				var lo = firstColumn
				var hi = lastColumn
				if (dx0 == 0.0) {
					if (rowE0 < 0.0) hi = -1
				} else if (dx0 > 0.0) {
					if (rowE0 < 0.0) {
						val req = -rowE0 * invDx0
						if (req > (hi - firstColumn).toDouble()) {
							hi = -1
						} else {
							val cut = firstColumn + ceil(req).toInt()
							if (cut > lo) lo = cut
						}
					}
				} else {
					if (rowE0 < 0.0) {
						hi = -1
					} else {
						val lim = -rowE0 * invDx0
						if (lim < (hi - firstColumn).toDouble()) {
							val cut = firstColumn + floor(lim).toInt()
							if (cut < hi) hi = cut
						}
					}
				}
				if (lo <= hi) {
					if (dx1 == 0.0) {
						if (rowE1 < 0.0) hi = -1
					} else if (dx1 > 0.0) {
						if (rowE1 < 0.0) {
							val req = -rowE1 * invDx1
							if (req > (hi - firstColumn).toDouble()) {
								hi = -1
							} else {
								val cut = firstColumn + ceil(req).toInt()
								if (cut > lo) lo = cut
							}
						}
					} else {
						if (rowE1 < 0.0) {
							hi = -1
						} else {
							val lim = -rowE1 * invDx1
							if (lim < (hi - firstColumn).toDouble()) {
								val cut = firstColumn + floor(lim).toInt()
								if (cut < hi) hi = cut
							}
						}
					}
				}
				if (lo <= hi) {
					if (dx2 == 0.0) {
						if (rowE2 < 0.0) hi = -1
					} else if (dx2 > 0.0) {
						if (rowE2 < 0.0) {
							val req = -rowE2 * invDx2
							if (req > (hi - firstColumn).toDouble()) {
								hi = -1
							} else {
								val cut = firstColumn + ceil(req).toInt()
								if (cut > lo) lo = cut
							}
						}
					} else {
						if (rowE2 < 0.0) {
							hi = -1
						} else {
							val lim = -rowE2 * invDx2
							if (lim < (hi - firstColumn).toDouble()) {
								val cut = firstColumn + floor(lim).toInt()
								if (cut < hi) hi = cut
							}
						}
					}
				}
				if (lo <= hi) {
					val rowBase = rowIndex * cropWidth
					covered.fill(true, rowBase + lo, rowBase + hi + 1)
				}
				rowE0 += dy0; rowE1 += dy1; rowE2 += dy2
			}
		}
		return dilate(covered, cropWidth, cropHeight, COVERAGE_BLEED_MARGIN)
	}

	private fun dilate(covered: BooleanArray, width: Int, height: Int, margin: Int): BooleanArray {
		if (margin <= 0) {
			return covered
		}
		val grownAcross = BooleanArray(covered.size)
		for (rowIndex in 0 until height) {
			val rowStart = rowIndex * width
			var windowCount = 0
			val initEnd = minOf(margin, width - 1)
			for (columnIndex in 0..initEnd) {
				if (covered[rowStart + columnIndex]) {
					windowCount += 1
				}
			}
			for (columnIndex in 0 until width) {
				if (windowCount > 0) grownAcross[rowStart + columnIndex] = true
				val leavingColumn = columnIndex - margin
				val enteringColumn = columnIndex + margin + 1
				if (leavingColumn >= 0 && covered[rowStart + leavingColumn]) {
					windowCount -= 1
				}
				if (enteringColumn < width && covered[rowStart + enteringColumn]) {
					windowCount += 1
				}
			}
		}
		// Row-major vertical dilation avoids column-stride cache thrashing on large crops.
		val grown = BooleanArray(covered.size)
		val colCount = IntArray(width)
		val initRows = minOf(margin, height - 1)
		for (rowIndex in 0..initRows) {
			val srcBase = rowIndex * width
			for (x in 0 until width) {
				if (grownAcross[srcBase + x]) colCount[x]++
			}
		}
		for (rowIndex in 0 until height) {
			val dstBase = rowIndex * width
			for (x in 0 until width) {
				if (colCount[x] > 0) grown[dstBase + x] = true
			}
			val leavingRow = rowIndex - margin
			if (leavingRow >= 0) {
				val leaveBase = leavingRow * width
				for (x in 0 until width) {
					if (grownAcross[leaveBase + x]) colCount[x]--
				}
			}
			val enteringRow = rowIndex + margin + 1
			if (enteringRow < height) {
				val enterBase = enteringRow * width
				for (x in 0 until width) {
					if (grownAcross[enterBase + x]) colCount[x]++
				}
			}
		}
		return grown
	}

	private fun maskedCropOf(
		decodedPage: RasterImage,
		x0: Int,
		y0: Int,
		cropWidth: Int,
		cropHeight: Int,
		coverage: BooleanArray?,
	): RasterImage {
		val cropRgba = ByteArray(cropWidth * cropHeight * 4)
		val pageRgba = decodedPage.rgba
		val pageWidth = decodedPage.width
		for (rowIndex in 0 until cropHeight) {
			val sourceOffset = ((y0 + rowIndex) * pageWidth + x0) * 4
			val targetOffset = rowIndex * cropWidth * 4
			if (coverage == null) {
				System.arraycopy(pageRgba, sourceOffset, cropRgba, targetOffset, cropWidth * 4)
			} else {
				val covBase = rowIndex * cropWidth
				var col = 0
				while (col < cropWidth) {
					while (col < cropWidth && !coverage[covBase + col]) col++
					val runStart = col
					while (col < cropWidth && coverage[covBase + col]) col++
					if (col > runStart) {
						System.arraycopy(pageRgba, sourceOffset + runStart * 4, cropRgba, targetOffset + runStart * 4, (col - runStart) * 4)
					}
				}
			}
		}
		return RasterImage(cropWidth, cropHeight, cropRgba)
	}

	/**
	 * Fused opaque-bounds scan + masked crop extraction: avoids allocating an intermediate full-size
	 * masked buffer when the opaque region is smaller than the UV bounding box, while staying bit-identical.
	 */
	private fun trimmedMaskedCropOf(
		decodedPage: RasterImage,
		x0: Int,
		y0: Int,
		cropWidth: Int,
		cropHeight: Int,
		coverage: BooleanArray?,
	): Pair<RasterImage, LayerBounds?> {
		val pageRgba = decodedPage.rgba
		val pageWidth = decodedPage.width
		var left = cropWidth
		var right = -1
		var top = -1
		var bottom = -1
		for (row in 0 until cropHeight) {
			var first = -1
			var last = -1
			val covBase = row * cropWidth
			var alphaOffset = ((y0 + row) * pageWidth + x0) * 4 + 3
			if (coverage == null) {
				for (col in 0 until cropWidth) {
					if (pageRgba[alphaOffset].toInt() != 0) {
						if (first < 0) first = col
						last = col
					}
					alphaOffset += 4
				}
			} else {
				for (col in 0 until cropWidth) {
					if (coverage[covBase + col] && pageRgba[alphaOffset].toInt() != 0) {
						if (first < 0) first = col
						last = col
					}
					alphaOffset += 4
				}
			}
			if (first < 0) continue
			if (top < 0) top = row
			bottom = row
			if (first < left) left = first
			if (last > right) right = last
		}
		if (right < 0) {
			return maskedCropOf(decodedPage, x0, y0, cropWidth, cropHeight, coverage) to null
		}
		val tw = right - left + 1
		val th = bottom - top + 1
		val bounds = LayerBounds(left, top, tw, th)
		val trimmedRgba = ByteArray(tw * th * 4)
		for (tr in 0 until th) {
			val srcRow = y0 + top + tr
			val srcBase = (srcRow * pageWidth + x0 + left) * 4
			val dstBase = tr * tw * 4
			if (coverage == null) {
				System.arraycopy(pageRgba, srcBase, trimmedRgba, dstBase, tw * 4)
			} else {
				val covBase = (top + tr) * cropWidth + left
				var col = 0
				while (col < tw) {
					while (col < tw && !coverage[covBase + col]) col++
					val runStart = col
					while (col < tw && coverage[covBase + col]) col++
					if (col > runStart) {
						System.arraycopy(pageRgba, srcBase + runStart * 4, trimmedRgba, dstBase + runStart * 4, (col - runStart) * 4)
					}
				}
			}
		}
		return RasterImage(tw, th, trimmedRgba) to bounds
	}

	/**
	 * Fast integer premultiplied-alpha thumbnail into a square [size]x[size] canvas.
	 * Stride-caps per-cell taps to 4x4 so large patches stay O(size^2) instead of O(width*height).
	 */
	private fun fastFitIcon(raster: RasterImage, size: Int): RasterImage {
		val square = ByteArray(size * size * 4)
		val w = raster.width
		val h = raster.height
		if (w <= 0 || h <= 0) return RasterImage(size, size, square)
		val src = raster.rgba
		val scale = size.toDouble() / maxOf(w, h)
		val fw = (w * scale).roundToInt().coerceIn(1, size)
		val fh = (h * scale).roundToInt().coerceIn(1, size)
		val ox = (size - fw) / 2
		val oy = (size - fh) / 2
		if (w <= fw && h <= fh) {
			for (dy in 0 until fh) {
				val sy = (dy * h) / fh
				val srcRow = sy * w * 4
				val dstRow = ((oy + dy) * size + ox) * 4
				for (dx in 0 until fw) {
					val sx = (dx * w) / fw
					val s = srcRow + sx * 4
					val d = dstRow + dx * 4
					square[d] = src[s]
					square[d + 1] = src[s + 1]
					square[d + 2] = src[s + 2]
					square[d + 3] = src[s + 3]
				}
			}
			return RasterImage(size, size, square)
		}
		for (dy in 0 until fh) {
			val sy0 = (dy * h) / fh
			val sy1 = maxOf(sy0 + 1, ((dy + 1) * h) / fh)
			val yStep = maxOf(1, (sy1 - sy0) / 4)
			val dstRow = ((oy + dy) * size + ox) * 4
			for (dx in 0 until fw) {
				val sx0 = (dx * w) / fw
				val sx1 = maxOf(sx0 + 1, ((dx + 1) * w) / fw)
				val xStep = maxOf(1, (sx1 - sx0) / 4)
				var rSum = 0L
				var gSum = 0L
				var bSum = 0L
				var aSum = 0L
				var count = 0L
				var sy = sy0
				while (sy < sy1) {
					val rowBase = sy * w * 4
					var sx = sx0
					while (sx < sx1) {
						val off = rowBase + sx * 4
						val a = src[off + 3].toInt() and 0xFF
						if (a != 0) {
							rSum += (src[off].toInt() and 0xFF) * a
							gSum += (src[off + 1].toInt() and 0xFF) * a
							bSum += (src[off + 2].toInt() and 0xFF) * a
							aSum += a
						}
						count++
						sx += xStep
					}
					sy += yStep
				}
				if (aSum > 0L) {
					val d = dstRow + dx * 4
					square[d] = ((rSum + (aSum ushr 1)) / aSum).toInt().coerceIn(0, 255).toByte()
					square[d + 1] = ((gSum + (aSum ushr 1)) / aSum).toInt().coerceIn(0, 255).toByte()
					square[d + 2] = ((bSum + (aSum ushr 1)) / aSum).toInt().coerceIn(0, 255).toByte()
					square[d + 3] = ((aSum + (count ushr 1)) / count).toInt().coerceIn(0, 255).toByte()
				}
			}
		}
		return RasterImage(size, size, square)
	}

	/** 2x2 premultiplied-alpha mipmap downsample for square power-of-two icons (64 -> 32 -> 16). */
	private fun downsampleHalf(src: RasterImage): RasterImage {
		val sw = src.width
		val dw = sw ushr 1
		val dh = src.height ushr 1
		val rgba = src.rgba
		val out = ByteArray(dw * dh * 4)
		for (y in 0 until dh) {
			val r0 = (y shl 1) * sw * 4
			val r1 = r0 + sw * 4
			val dstRow = y * dw * 4
			for (x in 0 until dw) {
				val c0 = x shl 3
				val c1 = c0 + 4
				val a00 = rgba[r0 + c0 + 3].toInt() and 0xFF
				val a01 = rgba[r0 + c1 + 3].toInt() and 0xFF
				val a10 = rgba[r1 + c0 + 3].toInt() and 0xFF
				val a11 = rgba[r1 + c1 + 3].toInt() and 0xFF
				val aSum = a00 + a01 + a10 + a11
				if (aSum == 0) continue
				val rSum = (rgba[r0 + c0].toInt() and 0xFF) * a00 +
					(rgba[r0 + c1].toInt() and 0xFF) * a01 +
					(rgba[r1 + c0].toInt() and 0xFF) * a10 +
					(rgba[r1 + c1].toInt() and 0xFF) * a11
				val gSum = (rgba[r0 + c0 + 1].toInt() and 0xFF) * a00 +
					(rgba[r0 + c1 + 1].toInt() and 0xFF) * a01 +
					(rgba[r1 + c0 + 1].toInt() and 0xFF) * a10 +
					(rgba[r1 + c1 + 1].toInt() and 0xFF) * a11
				val bSum = (rgba[r0 + c0 + 2].toInt() and 0xFF) * a00 +
					(rgba[r0 + c1 + 2].toInt() and 0xFF) * a01 +
					(rgba[r1 + c0 + 2].toInt() and 0xFF) * a10 +
					(rgba[r1 + c1 + 2].toInt() and 0xFF) * a11
				val d = dstRow + x * 4
				out[d] = ((rSum + (aSum ushr 1)) / aSum).coerceIn(0, 255).toByte()
				out[d + 1] = ((gSum + (aSum ushr 1)) / aSum).coerceIn(0, 255).toByte()
				out[d + 2] = ((bSum + (aSum ushr 1)) / aSum).coerceIn(0, 255).toByte()
				out[d + 3] = ((aSum + 2) ushr 2).toByte()
			}
		}
		return RasterImage(dw, dh, out)
	}

	private class CropGroup(
		val group: CModelImageGroup,
		val linkedRawImageGuids: CArrayList<Any?>,
		val modelImages: CArrayList<Any?>,
	)

	internal fun populate(
		root: CModelSource,
		pages: List<Cmo3Conversion.AtlasPage>,
		regionsByPage: List<List<DrawableRegion>>,
		nowMillis: Long,
		fromSourceLayers: Boolean = false,
		sourceImages: List<Cmo3SourceLayerWeb.SourceImageInput> = emptyList(),
	): BuiltImageChain {
		val textureManager = root.textureManager as? CTextureManager ?: error("skeleton has no texture manager")
		val names = Cmo3FreshChainNames(includeAutoLayoutLock = (root.targetVersionNo as? Int)?.supportsCmo3V54Classes == true)
		val rawImages =
			mutableGraphListOf(textureManager._rawImages) ?: error("skeleton texture manager has no raw-image list")
		val textureAtlases =
			mutableGraphListOf(textureManager._textureAtlases) ?: error("skeleton texture manager has no texture-atlas list")
		val modelImageGroups =
			mutableGraphListOf(textureManager._modelImageGroups) ?: error("skeleton texture manager has no model-image-group list")
		val pngEntries = ArrayList<Cmo3FreshFile.PngEntry>()
		val bindingByDrawableId = HashMap<String, Cmo3DrawableTextureBinding>()
		val pageFallbackBindings = ArrayList<Cmo3DrawableTextureBinding>(pages.size)
		val atlases = ArrayList<CTextureAtlas>(pages.size)
		val textures = ArrayList<GTexture2D>(pages.size)
		var cropGroup: CropGroup? = null
		var cropDrawableCount = 0
		for ((pageIndex, page) in pages.withIndex()) {
			val pagePath = names.nextImageFileBufPath()
			pngEntries.add(Cmo3FreshFile.PngEntry(pagePath, page.pngBytes))
			val pageResource = pageImageResource(pagePath, page.width, page.height, page.pngBytes.size)
			val atlas = pageAtlas(pageIndex, page.width, page.height, pageResource)
			val texture = pageTexture(atlas.name, pageResource)
			atlases.add(atlas)
			textures.add(texture)
			val regions = regionsByPage.getOrNull(pageIndex).orEmpty()
			if (regions.isNotEmpty()) {
				val group =
					cropGroup ?: run {
						val linkedRawImageGuids = CArrayList<Any?>()
						val modelImages = CArrayList<Any?>()
						val minted =
							CModelImageGroup().apply {
								memo = ""
								groupName = "Textures"
								_linkedRawImageGuids = linkedRawImageGuids
								_modelImages = modelImages
							}
						CropGroup(minted, linkedRawImageGuids, modelImages).also { cropGroup = it }
					}
				cropDrawableCount += regions.size
				rawImages.add(cropWeb(page, pageIndex, regions, atlas, texture, group, names, pngEntries, bindingByDrawableId, nowMillis))
			}
			pageFallbackBindings.add(Cmo3DrawableTextureBinding(texture, atlas.guid as Guid, null, CAffine()))
			textureAtlases.add(atlas)
		}
		cropGroup?.let { group -> modelImageGroups.add(group.group) }
		for (image in sourceImages) {
			val written = Cmo3SourceLayerWeb.write(image, atlases, textures, names, pngEntries, nowMillis)
			rawImages.add(written.wrapper)
			modelImageGroups.add(written.group)
			bindingByDrawableId.putAll(written.bindingByDrawableId)
		}
		textureManager.isTextureInputModelImageMode = fromSourceLayers
		return BuiltImageChain(pngEntries, bindingByDrawableId, pageFallbackBindings, cropDrawableCount)
	}

	internal fun modelImageOver(
		name: String,
		layeredImage: CLayeredImage,
		layer: CLayer,
		resource: CImageResource,
		raster: RasterImage,
		placement: CAffine,
		group: CModelImageGroup,
		names: Cmo3FreshChainNames,
		pngEntries: MutableList<Cmo3FreshFile.PngEntry>,
		nowMillis: Long,
		icon16Png: ByteArray? = null,
	): CModelImage =
		CModelImage().apply {
			guid = Cmo3SkeletonBuilder.freshGuid("CModelImageGuid")
			this.name = name
			inputFilter = buildFilterSet(names.filters)
			inputFilterEnv =
				ModelImageFilterEnv().apply {
					envValues =
						CHashMap<Any?, Any?>().apply {
							put(
								names.filters.currentImageGuid,
								EnvValueSet().apply {
									id = names.filters.currentImageGuid
									value = layeredImage.guid
									updateTimeMs = nowMillis
								},
							)
							put(
								names.filters.inputLayerData,
								EnvValueSet().apply {
									id = names.filters.inputLayerData
									value =
										CLayerSelectorMap().apply {
											_imageToLayerInput =
												LinkedHashMap<Any?, Any?>().apply {
													put(
														layeredImage.guid,
														ArrayList<Any?>(
															mutableListOf(
																CLayerInputData().apply {
																	this.layer = layer
																	affine = CAffine()
																},
															),
														),
													)
												}
										}
									updateTimeMs = nowMillis
								},
							)
						}
				}
			_filteredImage = resource
			icon16 = names.nextIconPath().let { path ->
				if (icon16Png != null) Cmo3Icons.iconOf(icon16Png, 16, path, pngEntries) else Cmo3Icons.iconOf(raster, 16, path, pngEntries)
			}
			_materialLocalToCanvasTransform = placement
			_group = group
			linkedRawImageGuids = CArrayList<Any?>(mutableListOf(layeredImage.guid))
			cachedImageManager = paddedCacheManager(resource, resource.width, resource.height)
			memo = ""
		}

	private fun cropWeb(
		page: Cmo3Conversion.AtlasPage,
		pageIndex: Int,
		regions: List<DrawableRegion>,
		atlas: CTextureAtlas,
		texture: GTexture2D,
		group: CropGroup,
		names: Cmo3FreshChainNames,
		pngEntries: MutableList<Cmo3FreshFile.PngEntry>,
		bindingByDrawableId: MutableMap<String, Cmo3DrawableTextureBinding>,
		nowMillis: Long,
	): LayeredImageWrapper {
		val pageName = "Texture_$pageIndex.png"
		val layeredImage = CLayeredImage()
		val patchLayers = CArrayList<Any?>()
		val rootLayerGroup =
			CLayerGroup().apply {
				name = "root"
				memo = ""
				isVisible = true
				blend = names.sharedBlend
				guid = Cmo3SkeletonBuilder.freshGuid("CLayerGuid")
				opacity255 = 255
				_optionOfIOption = names.sharedOptions
				_layeredImage = layeredImage
				_children = patchLayers
			}
		val layerEntryList = CArrayList<Any?>(mutableListOf<Any?>(rootLayerGroup))
		layeredImage.apply {
			name = pageName
			memo = ""
			width = page.width
			height = page.height
			psdFile = FileRef().apply { textPath = pageName }
			description = ""
			guid = Cmo3SkeletonBuilder.freshGuid("CLayeredImageGuid")
			psdFileLastModified = nowMillis
			_rootLayer = rootLayerGroup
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
				lastModifiedTimeMSec = nowMillis
			}
		val atlasEntries = checkNotNull(mutableGraphListOf(atlas.modelImages)) { "pageAtlas builds a list" }
		val decodedPage = PngCodec.read(page.pngBytes)
		val patchWebByKey = HashMap<PatchWebKey, PatchWeb>()

		fun iconEntry(png: ByteArray, size: Int): CImageIcon {
			val path = names.nextIconPath()
			pngEntries.add(Cmo3FreshFile.PngEntry(path, png))
			return Cmo3Icons.iconReferencing(size, path)
		}

		val patchJobs = LinkedHashMap<PatchWebKey, () -> PatchPixels>()
		for (region in regions) {
			val patch = patchRectOf(region.uvs, page.width, page.height) ?: continue
			val key = PatchWebKey(patch, region.uvs, region.indices)
			if (key !in patchJobs) {
				patchJobs[key] = {
					val cropWidth = patch[2] - patch[0]
					val cropHeight = patch[3] - patch[1]
					val coverage = coverageMaskOf(region.uvs, region.indices, page.width, page.height, patch[0], patch[1], cropWidth, cropHeight)
					val (trimmedCrop, opaqueBounds) = trimmedMaskedCropOf(decodedPage, patch[0], patch[1], cropWidth, cropHeight, coverage)
					val icon64Raster = fastFitIcon(trimmedCrop, 64)
					val icon32Raster = downsampleHalf(icon64Raster)
					val icon16Raster = downsampleHalf(icon32Raster)
					PatchPixels(
						trimmedCrop,
						opaqueBounds,
						PngCodec.write(trimmedCrop),
						PngCodec.write(icon16Raster),
						PngCodec.write(icon32Raster),
						PngCodec.write(icon64Raster),
					)
				}
			}
		}
		val concurrent = activeCropWebs.incrementAndGet()
		val patchPixels = try {
			if (concurrent == 1 && patchJobs.size > 4) {
				patchJobs.entries.toList().parallelStream().map { (key, job) -> key to job() }.toList().toMap()
			} else {
				patchJobs.mapValues { (_, job) -> job() }
			}
		} finally {
			activeCropWebs.decrementAndGet()
		}
		for (region in regions) {
			val pageFit = fitAtlasPageToCanvasTransform(region.uvs, region.positions, page.width, page.height)
			val patch = patchRectOf(region.uvs, page.width, page.height)
			if (patch == null) {
				bindingByDrawableId[region.drawableIdStr] =
					Cmo3DrawableTextureBinding(texture, atlas.guid as Guid, null, pageFit)
				continue
			}
			val patchX0 = patch[0]
			val patchY0 = patch[1]
			val webKey = PatchWebKey(patch, region.uvs, region.indices)
			val patchWeb =
				patchWebByKey.getOrPut(webKey) {
					val pixels = patchPixels.getValue(webKey)
					val opaqueBounds = pixels.opaqueBounds
					val trimmedCrop = pixels.trimmedCrop
					val trimmedX0 = patchX0 + (opaqueBounds?.left ?: 0)
					val trimmedY0 = patchY0 + (opaqueBounds?.top ?: 0)
					val patchPlacement = materialLocalToCanvas(pageFit, trimmedX0, trimmedY0)
					patchPlacement.m02 = kotlin.math.round(patchPlacement.m02)
					patchPlacement.m12 = kotlin.math.round(patchPlacement.m12)
					val packingOrigin = solvePageFitFor(pageFit, patchPlacement.m02, patchPlacement.m12)
					val cropBytes = pixels.png
					val cropPath = names.nextImageFileBufPath()
					pngEntries.add(Cmo3FreshFile.PngEntry(cropPath, cropBytes))
					val cropResource =
						CImageResource().apply {
							width = trimmedCrop.width
							height = trimmedCrop.height
							type = "INT_ARGB"
							imageFileBuf = FileRef().apply { archivePath = cropPath }
							imageFileBuf_size = cropBytes.size
						}
					val patchLayer =
						CLayer().apply {
							name = region.drawableIdStr
							memo = ""
							isVisible = true
							blend = names.sharedBlend
							guid = Cmo3SkeletonBuilder.freshGuid("CLayerGuid")
							opacity255 = 255
							_optionOfIOption = names.sharedOptions
							_layeredImage = layeredImage
							imageResource = cropResource
							boundsOnImageDoc =
								CRect().apply {
									x = patchPlacement.m02.toInt()
									y = patchPlacement.m12.toInt()
									width = trimmedCrop.width
									height = trimmedCrop.height
								}
							layerIdentifier =
								CLayerIdentifier().apply {
									layerName = region.drawableIdStr
									layerIdValue_testImpl = -1
								}
							icon16 = Cmo3Icons.iconOf(pixels.icon16, 16, names.nextIconPath(), pngEntries)
							icon64 = Cmo3Icons.iconOf(pixels.icon64, 64, names.nextIconPath(), pngEntries)
							layerInfo = LinkedHashMap<String, Any?>()
							this.group = rootLayerGroup
						}
					patchLayers.add(patchLayer)
					layerEntryList.add(patchLayer)
					val patchImage =
						modelImageOver(region.drawableIdStr, layeredImage, patchLayer, cropResource, trimmedCrop, patchPlacement.copyAffine(), group.group, names, pngEntries, nowMillis, pixels.icon16)
					group.modelImages.add(patchImage)
					atlasEntries.add(
						packedEntry(
							atlas = atlas,
							modelImageGuid = patchImage.guid,
							atlasLocalToCanvas = pageFit.copyAffine(),
							includeAutoLayoutLock = names.includeAutoLayoutLock,
							packing =
								writePacking(
									GTransform2(),
									positionX = packingOrigin?.get(0) ?: trimmedX0.toFloat(),
									positionY = packingOrigin?.get(1) ?: trimmedY0.toFloat(),
									scaleX = 1f,
									scaleY = 1f,
									rotationDegrees = 0f,
								),
						),
					)
					PatchWeb(patchImage.guid as Guid, pixels.icon32, pixels.icon16)
				}
			bindingByDrawableId[region.drawableIdStr] =
				Cmo3DrawableTextureBinding(
					texture,
					atlas.guid as Guid,
					patchWeb.imageGuid,
					pageFit.copyAffine(),
					icon32 = iconEntry(patchWeb.icon32Png, 32),
					icon16 = iconEntry(patchWeb.icon16Png, 16),
				)
		}
		group.linkedRawImageGuids.add(layeredImage.guid)
		return wrapper
	}

	private class PatchWeb(val imageGuid: Guid, val icon32Png: ByteArray, val icon16Png: ByteArray)

	private class PatchPixels(
		val trimmedCrop: RasterImage,
		val opaqueBounds: LayerBounds?,
		val png: ByteArray,
		val icon16: ByteArray,
		val icon32: ByteArray,
		val icon64: ByteArray,
	)
}
