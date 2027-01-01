/**
 * Verifies sparse layer canvas density checks, classifier bounds scaling, and PNG/Zstd round-trips.
 */
package io.github.psd2live.core

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.project.PackFrameCodec
import io.github.psd2live.project.ZstdFrameCodec
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CanvasDensitySparseLayerTest {

	private fun makeLayer(
		boundsWidth: Int,
		boundsHeight: Int,
		rasterWidth: Int,
		rasterHeight: Int,
		fillPixel: (x: Int, y: Int) -> Boolean = { _, _ -> true },
	): SourceLayer {
		val rgba = ByteArray(rasterWidth * rasterHeight * 4)
		for (y in 0 until rasterHeight) {
			for (x in 0 until rasterWidth) {
				if (fillPixel(x, y)) {
					val i = (y * rasterWidth + x) * 4
					rgba[i] = 200.toByte()
					rgba[i + 1] = 100.toByte()
					rgba[i + 2] = 50.toByte()
					rgba[i + 3] = 255.toByte()
				}
			}
		}
		return object : SourceLayer {
			override val id = LayerId("sparse-swatch")
			override val name = "Background"
			override val groupPath = ""
			override val order = 0
			override val visible = true
			override val bounds = LayerBounds(100, 200, boundsWidth, boundsHeight)
			override val opacity = 1f
			override val clipped = false
			override val blend = LayerBlend.Normal
			override val raster = LayerRaster(rasterWidth, rasterHeight, rgba)
		}
	}

	@Test
	fun sparseLayerWithHugeCanvasBoundsDoesNotUpsampleOrOverflow() {
		// 100_000 * 60_000 * 4 overflows 32-bit Int; must never attempt full-bounds resampling.
		val layer = makeLayer(boundsWidth = 100_000, boundsHeight = 60_000, rasterWidth = 16, rasterHeight = 16)
		assertFalse(CanvasDensity.dense(layer))
		assertSame(layer, CanvasDensity.canvasLayer(layer))
		assertSame(layer.raster, CanvasDensity.canvasRaster(layer))
	}

	@Test
	fun sparseLayerWithinPixelBudgetStillSkipsRedundantUpsampling() {
		val layer = makeLayer(boundsWidth = 2000, boundsHeight = 1500, rasterWidth = 32, rasterHeight = 24)
		assertFalse(CanvasDensity.dense(layer))
		assertSame(layer, CanvasDensity.canvasLayer(layer))
	}

	@Test
	fun highDensityLayerStillResamplesToCanvasResolution() {
		val layer = makeLayer(boundsWidth = 32, boundsHeight = 32, rasterWidth = 128, rasterHeight = 128)
		assertTrue(CanvasDensity.dense(layer))
		val canvas = CanvasDensity.canvasLayer(layer)
		assertEquals(32, canvas.raster.width)
		assertEquals(32, canvas.raster.height)
	}

	@Test
	fun layerClassifierScalesSparseRasterBoundsAndCentroidToCanvasSpace() {
		// Opaque region occupies the lower-right quadrant x in [8, 16), y in [8, 16) of a 16x16 raster
		// stretched across 10_000 x 8_000 canvas units starting at (100, 200).
		val layer = makeLayer(
			boundsWidth = 10_000,
			boundsHeight = 8_000,
			rasterWidth = 16,
			rasterHeight = 16,
		) { x, y -> x >= 8 && y >= 8 }

		val classified = LayerClassifier.classify(layer, alphaThreshold = 10)
		assertEquals(64, classified.opaquePixels)
		assertEquals(100f + 5_000f, classified.bounds.left, 1e-3f)
		assertEquals(200f + 4_000f, classified.bounds.top, 1e-3f)
		assertEquals(100f + 10_000f, classified.bounds.right, 1e-3f)
		assertEquals(200f + 8_000f, classified.bounds.bottom, 1e-3f)
		assertTrue(abs(classified.centroidX - (100f + 11.5f * (10_000f / 16f))) < 1e-2f)
		assertTrue(abs(classified.centroidY - (200f + 11.5f * (8_000f / 16f))) < 1e-2f)
	}

	@Test
	fun fastPngWriteAndLargeZstdFrameRoundTripLosslessly() {
		val w = 32
		val h = 24
		val rgba = ByteArray(w * h * 4) { idx -> ((idx * 37 + 13) and 0xFF).toByte() }
		val png = PngCodec.write(RasterImage(w, h, rgba), compressionLevel = Deflater.BEST_SPEED)
		val decoded = PngCodec.read(png)
		assertEquals(w, decoded.width)
		assertEquals(h, decoded.height)
		assertContentEquals(rgba, decoded.rgba)

		val large = ByteArray(700 * 1024) { idx -> ((idx / 16 + idx * 7) and 0x7F).toByte() }
		val (codec, compressed) = ZstdFrameCodec.compress(large, ZstdFrameCodec.LEVEL_INCREMENTAL)
		assertTrue(codec == PackFrameCodec.ZSTD || codec == PackFrameCodec.DEFLATE || codec == PackFrameCodec.RAW)
		assertContentEquals(large, ZstdFrameCodec.decompress(codec, compressed, large.size))
	}
}
