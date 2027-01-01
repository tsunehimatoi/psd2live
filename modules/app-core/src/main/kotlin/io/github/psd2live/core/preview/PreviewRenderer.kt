/** Software AWT layer flattener and cached source-art compositor for preview thumbnails and generation inputs. */
package io.github.psd2live.core

import io.github.psd2live.document.Bounds
import io.github.psd2live.document.storedCanvasRect
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.art.isEffectivelyVisible
import java.awt.AlphaComposite
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import kotlin.math.ceil
import kotlin.math.floor

object PreviewRenderer {
	/** What a composite reads of one layer; the raster array counts by identity (arrays compare by reference). */
	/**
	 * One drawn layer. Rasters keep their identity across rebuilds, so the pixels count by identity: a data class
	 * would hash every array's contents on each lookup, megabytes per rebuild.
	 */
	private data class LayerKey(val rgba: ByteArray, val width: Int, val left: Int, val top: Int, val opacity: Float,
	                            val rect: io.github.psd2live.document.LayerCanvasRect? = null, val height: Int = 0) {
		override fun equals(other: Any?) = other is LayerKey && rgba === other.rgba && width == other.width && left == other.left &&
			top == other.top && opacity == other.opacity && rect == other.rect && height == other.height
		override fun hashCode() = java.util.Objects.hash(System.identityHashCode(rgba), width, left, top, opacity, rect, height)
	}
	private data class CompositeKey(val width: Int, val height: Int, val layers: List<LayerKey>)

	private val composites = object : LinkedHashMap<CompositeKey, java.lang.ref.SoftReference<BufferedImage>>(4, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CompositeKey, java.lang.ref.SoftReference<BufferedImage>>?) = size > 3
	}

	/**
	 * The flattened artwork. A rebuild composites the generation input and the current source more than once,
	 * so recent results are shared: the returned image must not be modified.
	 */
	fun composite(source: SourceArt): BufferedImage {
		val key = CompositeKey(source.widthPx, source.heightPx, source.layers.filter { source.isEffectivelyVisible(it) && it.opacity > 0f }
			.map { LayerKey(it.raster.rgba, it.raster.width, it.bounds.left, it.bounds.top, it.opacity.coerceIn(0f, 1f),
				it.storedCanvasRect, it.raster.height) })
		synchronized(composites) { composites[key]?.get()?.let { return it } }
		return compositeOf(source).also { image -> synchronized(composites) { composites[key] = java.lang.ref.SoftReference(image) } }
	}

	private fun compositeOf(source: SourceArt): BufferedImage {
		val canvas = BufferedImage(source.widthPx, source.heightPx, BufferedImage.TYPE_INT_ARGB)
		val graphics = canvas.createGraphics()
		try {
			drawLayers(graphics, source.layers.filter(source::isEffectivelyVisible))
		} finally {
			graphics.dispose()
		}
		return canvas
	}

	/** Some layers flattened on their own: [image]'s top-left pixel lies at ([left], [top]) on the source canvas. */
	class Flattened(val left: Int, val top: Int, val image: BufferedImage)

	/**
	 * [layers] of [source], in that order, stacked as [composite] stacks them but without the rest of the artwork, over
	 * the part of the canvas they reach; null when they reach none. The result is not shared. [checkCancelled] runs
	 * before each layer.
	 */
	fun flatten(source: SourceArt, layers: List<SourceLayer>, checkCancelled: () -> Unit = {}): Flattened? {
		val reach = layers.map { LayerSpace.of(it.textureLayer).canvasBounds() }.reduceOrNull(Bounds::union) ?: return null
		val left = floor(reach.left).toInt().coerceAtLeast(0)
		val top = floor(reach.top).toInt().coerceAtLeast(0)
		val right = ceil(reach.right).toInt().coerceAtMost(source.widthPx)
		val bottom = ceil(reach.bottom).toInt().coerceAtMost(source.heightPx)
		if (left >= right || top >= bottom) return null
		val image = BufferedImage(right - left, bottom - top, BufferedImage.TYPE_INT_ARGB)
		val graphics = image.createGraphics()
		try {
			graphics.translate(-left, -top)
			drawLayers(graphics, layers, checkCancelled)
		} finally {
			graphics.dispose()
		}
		return Flattened(left, top, image)
	}

	private fun drawLayers(graphics: Graphics2D, layers: List<SourceLayer>, checkCancelled: () -> Unit = {}) {
		graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
		for (layer in layers) {
			checkCancelled()
			if (layer.opacity <= 0f) continue
			graphics.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, layer.opacity.coerceIn(0f, 1f))
			drawLayer(graphics, layer)
		}
	}

	/**
	 * Draws [layer]'s raster onto canvas-space [graphics]: at its integer bounds when it covers them one to one,
	 * as always, else stretched over its canvas rectangle ([LayerSpace]). A canvas-resolution view
	 * ([CanvasDensityLayer]) draws the texture raster behind it.
	 */
	fun drawLayer(graphics: java.awt.Graphics2D, layer: io.github.psd2live.document.art.SourceLayer) {
		val texture = layer.textureLayer
		val raster = texture.raster
		if (raster.width <= 0 || raster.height <= 0) return
		val image = rasterImage(raster.width, raster.height, raster.rgba)
		if (texture === layer && !CanvasDensity.dense(layer)) {
			graphics.drawImage(image, layer.bounds.left, layer.bounds.top, null)
			return
		}
		val space = LayerSpace.of(texture)
		graphics.drawImage(image, java.awt.geom.AffineTransform(
			(space.width / raster.width).toDouble(), 0.0, 0.0, (space.height / raster.height).toDouble(),
			space.left.toDouble(), space.top.toDouble()), null)
	}

	fun rasterImage(width: Int, height: Int, rgba: ByteArray): BufferedImage =
		io.github.psd2live.document.RasterImages.rasterImage(width, height, rgba)
}
