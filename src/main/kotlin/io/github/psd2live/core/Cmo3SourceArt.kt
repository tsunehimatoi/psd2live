package io.github.psd2live.core

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.rig.model.ArtSourceId
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.WalkedCmo3Layer
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CImageResource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayeredImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.LayeredImageWrapper
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CRect
import io.github.psd2live.targets.cubism.cmo3.walkLayeredImage

private class Cmo3SourceLayer(
	private val walked: WalkedCmo3Layer,
	private val extractPng: (CImageResource) -> ByteArray?,
) : SourceLayer {
	private val resource: CImageResource? = walked.layer.imageResource as? CImageResource

	override val id: LayerId = LayerId(walked.key)
	override val name: String = walked.layer.name.orEmpty()
	override val groupPath: String = walked.groupPath
	override val kind: SourceLayerKind = if (resource?.imageFileBuf != null) SourceLayerKind.Raster else SourceLayerKind.Unknown
	override val visible: Boolean = walked.layer.isVisible
	override val idIsStable: Boolean = walked.stable
	override val order: Int = walked.order
	override val bounds: LayerBounds =
		(walked.layer.boundsOnImageDoc as? CRect).let { rect ->
			LayerBounds(rect?.x ?: 0, rect?.y ?: 0, rect?.width ?: (resource?.width ?: 0), rect?.height ?: (resource?.height ?: 0))
		}

	override val opacity: Float = walked.layer.opacity255 / 255f
	override val clipped: Boolean = walked.layer.isClipping
	override val blend: LayerBlend = layerBlendOf(walked.layer.blend)
	override val raster: LayerRaster by lazy {
		val decoded = resource?.let(extractPng)?.let { png -> runCatching { PngCodec.read(png) }.getOrNull() }
		if (decoded != null) {
			LayerRaster(decoded.width, decoded.height, decoded.rgba)
		} else {
			LayerRaster(bounds.width, bounds.height, ByteArray(bounds.width * bounds.height * 4))
		}
	}
}

private class Cmo3LayeredArt(
	override val layers: List<SourceLayer>,
	override val widthPx: Int,
	override val heightPx: Int,
) : SourceArt

private fun layerBlendOf(blend: Any?): LayerBlend =
	when (blend?.let { node -> node::class.simpleName }) {
		"CBlend_Multiply" -> LayerBlend.Multiply
		"CBlend_LinearDodge" -> LayerBlend.Add
		"CBlend_Color" -> LayerBlend.Color
		else -> LayerBlend.Normal
	}

/**
 * The artwork file [sourceId] names, as the CMO3 decomposed it at import: one source layer per image
 * layer of the matching layered image, keyed exactly as the atlas ingest keys the document's
 * bindings, with pixels read from the layer's own PNG. Null when the document lists no such image.
 */
internal fun cmo3SourceArtOf(
	modelSource: CModelSource,
	sourceId: ArtSourceId,
	extractPng: (CImageResource) -> ByteArray?,
): SourceArt? {
	val textureManager = modelSource.textureManager as? CTextureManager ?: return null
	val image =
		Cmo3Import.elementsOf(textureManager._rawImages)
			.mapNotNull { wrapper -> (wrapper as? LayeredImageWrapper)?.image as? CLayeredImage }
			.firstOrNull { candidate -> Cmo3Import.uuidOf(candidate.guid) == sourceId.raw }
			?: return null
	val layers = walkLayeredImage(image).map { walked -> Cmo3SourceLayer(walked, extractPng) }
	return Cmo3LayeredArt(layers, image.width, image.height)
}
