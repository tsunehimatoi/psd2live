/** Thin app-core wrapper delegating square thumbnail fitting and cropping to the shared MIT codec module. */
package io.github.psd2live.codec.image

import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.format.compile.codec.cropRgba
import io.github.psd2live.format.compile.codec.fitRgbaIntoSquare

public fun RasterImage.fittedInto(size: Int): RasterImage =
	RasterImage(size, size, fitRgbaIntoSquare(width, height, rgba, size))

public fun RasterImage.cropped(bounds: LayerBounds): RasterImage {
	val out = cropRgba(width, height, rgba, bounds.left, bounds.top, bounds.width, bounds.height)
	return if (out === rgba) this else RasterImage(bounds.width, bounds.height, out)
}
