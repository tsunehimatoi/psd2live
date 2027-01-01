/** Flat decoded RGBA8888 image buffer model shared by raster codecs and renderers. */
package io.github.psd2live.document.art

/**
 * A whole decoded flat image: RGBA8888, straight (non-premultiplied) alpha, row-major from the top.
 *
 * The in-memory model of the flat-raster codec family (PNG, BMP, JPEG, WebP, TIFF). It is
 * field-compatible with [LayerRaster] and renderer images.
 *
 * A plain class, not a `data class`: it wraps a large [rgba] buffer for which a generated structural
 * equals/hashCode would be a footgun (a deep array compare on every call).
 */
class RasterImage(
	val width: Int,
	val height: Int,
	val rgba: ByteArray,
)
