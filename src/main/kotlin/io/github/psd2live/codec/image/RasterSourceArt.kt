package io.github.psd2live.codec.image

import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer

/**
 * Wraps a single decoded [RasterImage] as a one-layer [SourceArt], so a flat raster (PNG, BMP, …)
 * rides the same source-art ingest path as the layered readers (PSD, CLIP, KRA) without a second
 * import mechanism.
 *
 * The result is a root-level document with one raster layer covering the whole canvas: no groups,
 * normal blend, full opacity, unclipped.  A flat image carries no per-layer stable identity (the
 * whole file is the layer), so [id] defaults to the file [name] and is marked unstable - a re-import
 * can only ever match it by content.  The pixels are handed through by reference - the caller must
 * not mutate [RasterImage.rgba] afterwards.
 *
 * @param RasterImage image The decoded flat image (RGBA8888, straight alpha, top-first).
 * @param String name        A display name / provisional layer id for the single layer (e.g. the file name).
 * @return SourceArt A one-layer document sized to the image.
 */
public fun rasterToSourceArt(image: RasterImage, name: String): SourceArt =
	RasterSourceArtImpl(
		widthPx = image.width,
		heightPx = image.height,
		layers =
			listOf(
				RasterSourceLayer(
					id = LayerId(name),
					idIsStable = false,
					name = name,
					groupPath = "",
					order = 0,
					bounds = LayerBounds(left = 0, top = 0, width = image.width, height = image.height),
					opacity = 1f,
					clipped = false,
					blend = LayerBlend.Normal,
					raster = LayerRaster(width = image.width, height = image.height, rgba = image.rgba),
				),
			),
	)

/** Concrete [SourceLayer] backing a flat raster imported as a single layer. */
private data class RasterSourceLayer(
	override val id: LayerId,
	override val idIsStable: Boolean,
	override val name: String,
	override val groupPath: String,
	override val order: Int,
	override val bounds: LayerBounds,
	override val opacity: Float,
	override val clipped: Boolean,
	override val blend: LayerBlend,
	override val raster: LayerRaster,
) : SourceLayer

/** Concrete [SourceArt] backing a flat raster (one layer, no folders). */
private data class RasterSourceArtImpl(
	override val widthPx: Int,
	override val heightPx: Int,
	override val layers: List<SourceLayer>,
) : SourceArt