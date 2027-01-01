/** Straight-alpha RGBA8888 raster image model delegating alpha analysis, cropping, and fitting to the shared MIT codec module. */
package io.github.psd2live.targets.cubism.internal

import io.github.psd2live.format.compile.codec.DEFAULT_ALPHA_THRESHOLD as SHARED_DEFAULT_ALPHA_THRESHOLD
import io.github.psd2live.format.compile.codec.analyzeRgbaAlpha
import io.github.psd2live.format.compile.codec.cropRgba
import io.github.psd2live.format.compile.codec.fitRgbaIntoSquare

public const val DEFAULT_ALPHA_THRESHOLD: Int = SHARED_DEFAULT_ALPHA_THRESHOLD

public data class LayerBounds(
	val left: Int,
	val top: Int,
	val width: Int,
	val height: Int,
)

public class AlphaAnalysis(
	public val opaqueBounds: LayerBounds,
	public val opaquePixelCount: Int,
)

public class RasterImage(
	public val width: Int,
	public val height: Int,
	public val rgba: ByteArray,
)

internal fun analyzeAlpha(
	width: Int,
	height: Int,
	rgba: ByteArray,
	alphaThreshold: Int = DEFAULT_ALPHA_THRESHOLD,
): AlphaAnalysis? {
	val stats = analyzeRgbaAlpha(width, height, rgba, alphaThreshold) ?: return null
	val b = stats.opaqueBounds
	return AlphaAnalysis(LayerBounds(b.left, b.top, b.width, b.height), stats.opaquePixelCount)
}

internal fun RasterImage.analyzeAlpha(alphaThreshold: Int = DEFAULT_ALPHA_THRESHOLD): AlphaAnalysis? =
	analyzeAlpha(width, height, rgba, alphaThreshold)

internal fun RasterImage.fittedInto(size: Int): RasterImage =
	RasterImage(size, size, fitRgbaIntoSquare(width, height, rgba, size))

internal fun RasterImage.cropped(bounds: LayerBounds): RasterImage {
	val out = cropRgba(width, height, rgba, bounds.left, bounds.top, bounds.width, bounds.height)
	return if (out === rgba) this else RasterImage(bounds.width, bounds.height, out)
}
