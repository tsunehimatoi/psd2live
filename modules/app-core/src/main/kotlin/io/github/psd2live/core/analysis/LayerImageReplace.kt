/** Replaces a source layer's raster while preserving its canvas rectangle and bounds. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.canvasRect
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import kotlin.math.roundToInt

/**
 * Replaces one layer's pixels with a raster of any size while the layer keeps its place on the canvas.
 *
 * The layer's canvas rectangle and integer bounds do not change; only its raster does, so its density
 * ([LayerSpace]) becomes `raster / rectangle`. The atlas holds the new raster at its own resolution.
 *
 * The result is a candidate document; callers rebuild and commit it as any other edit.
 */
object LayerImageReplace {
	/** How a raster of another aspect ratio is laid onto the rectangle. */
	enum class Fit {
		/** The raster is stretched over the whole rectangle. */
		STRETCH,
		/** The raster keeps its aspect ratio, centred in the rectangle, with transparent pixels around it. */
		CONTAIN,
	}

	/** Rasters above this many pixels are refused, as any single layer is. */
	const val MAX_PIXELS: Long = 16L * 1024 * 1024

	/** Result of replacing one layer's raster on its unchanged canvas rectangle. */
	data class Result(val source: SourceArt)

	fun replace(
		documentSource: SourceArt,
		rigEdits: io.github.psd2live.document.RigEditOverlay,
		meshTrace: io.github.psd2live.document.MeshTrace,
		layerId: String,
		raster: LayerRaster,
		fit: Fit,
	): Result {
		require(raster.width > 0 && raster.height > 0) { "Replacement raster is empty" }
		require(raster.rgba.size.toLong() == raster.width.toLong() * raster.height * 4) { "Replacement raster does not match its size" }
		require(raster.width.toLong() * raster.height <= MAX_PIXELS) { "Replacement raster exceeds ${MAX_PIXELS / (1024 * 1024)} megapixels" }
		val layers = documentSource.layers
		val index = layers.indexOfFirst { it.id.raw == layerId }
		require(index >= 0) { "Unknown source layer: $layerId" }
		val layer = layers[index]
		val rect = layer.canvasRect()
		require(rect.width > 0f && rect.height > 0f) { "Layer $layerId has an empty canvas rectangle" }
		val laid = when (fit) {
			Fit.STRETCH -> raster
			Fit.CONTAIN -> contained(raster, rect.width / rect.height)
		}
		val replaced = (WorkspaceSourceLayer.copyOf(layer, layer.order) as WorkspaceSourceLayer).copy(raster = laid)
		val source = WorkspaceSourceArt(documentSource.widthPx, documentSource.heightPx,
			layers.mapIndexed { i, old -> if (i == index) replaced else old }, documentSource.groups)
		return Result(source = source)
	}

	/** [raster] centred on transparent pixels so its aspect ratio becomes [aspect] (width over height). */
	fun contained(raster: LayerRaster, aspect: Float): LayerRaster {
		val own = raster.width.toFloat() / raster.height
		val width: Int; val height: Int
		if (own > aspect) { width = raster.width; height = maxOf(raster.height, (raster.width / aspect).roundToInt()) }
		else { height = raster.height; width = maxOf(raster.width, (raster.height * aspect).roundToInt()) }
		if (width == raster.width && height == raster.height) return raster
		require(width.toLong() * height <= MAX_PIXELS) { "Contained raster exceeds ${MAX_PIXELS / (1024 * 1024)} megapixels" }
		val rgba = ByteArray(width * height * 4)
		val left = (width - raster.width) / 2; val top = (height - raster.height) / 2
		for (y in 0 until raster.height) System.arraycopy(raster.rgba, y * raster.width * 4, rgba, ((top + y) * width + left) * 4, raster.width * 4)
		return LayerRaster(width, height, rgba)
	}
}
