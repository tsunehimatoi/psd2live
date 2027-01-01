/**
 * Verifies CMO3 raster size budgets, UV span clamping, and lazy PNG decoding on AtlasPage.
 */
package io.github.psd2live.core

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.art.RasterImage
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.import.LayerSizeBudget

class Cmo3LayerBudgetAndAtlasPageTest {
	@Test
	fun stretchedSwatchBoundsRasterToAtlasUvExtent() {
		// 16x16 UV swatch on a 2048x2048 atlas stretched across an oversized canvas area.
		val uvs = floatArrayOf(
			0f, 0f,
			16f / 2048f, 0f,
			16f / 2048f, 16f / 2048f,
			0f, 16f / 2048f,
		)
		val maxSpan = Cmo3ModelImport.uvMaxTexelSpan(uvs, 2048, 2048)
		assertEquals(16, maxSpan)
		val (w, h) = Cmo3ModelImport.rasterSize(80_000, 50_000, density = null, maxUvSpan = maxSpan)
		assertEquals(16, w)
		assertEquals(10, h)
		assertTrue(w.toLong() * h <= LayerSizeBudget.MAX_PIXELS)
	}

	@Test
	fun rotatedAtlasTilePreservesFullResolution() {
		// 100x400 canvas mesh packed rotated 90 degrees as 400x100 on a 2048x2048 atlas.
		val uvs = floatArrayOf(
			0f, 0f,
			400f / 2048f, 0f,
			400f / 2048f, 100f / 2048f,
			0f, 100f / 2048f,
		)
		val maxSpan = Cmo3ModelImport.uvMaxTexelSpan(uvs, 2048, 2048)
		assertEquals(400, maxSpan)
		val (w, h) = Cmo3ModelImport.rasterSize(100, 400, density = null, maxUvSpan = maxSpan)
		assertEquals(100, w)
		assertEquals(400, h)
	}

	@Test
	fun nullDensityAndNullUvStillEnforceLayerSizeBudget() {
		val (w, h) = Cmo3ModelImport.rasterSize(100_000, 60_000, density = null, maxUvSpan = null)
		assertTrue(w > 0 && h > 0)
		assertTrue(w.toLong() * h <= LayerSizeBudget.MAX_PIXELS)
		assertTrue(w.toLong() * h * 4L <= Int.MAX_VALUE)
	}

	@Test
	fun denserArtPreservesRequestedDensityUpToBudget() {
		assertEquals(200 to 400, Cmo3ModelImport.rasterSize(100, 200, density = 2f to 2f, maxUvSpan = 400))
		val (w, h) = Cmo3ModelImport.rasterSize(6000, 6000, density = 2f to 2f, maxUvSpan = 8192)
		assertTrue(w.toLong() * h <= LayerSizeBudget.MAX_PIXELS)
	}

	@Test
	fun atlasPageFromEncodedPngReadsHeaderLazilyAndDecodesIdentically() {
		val rgba = byteArrayOf(
			10, 20, 30, 40,
			50, 60, 70, 255.toByte(),
			0, 0, 0, 0,
			255.toByte(), 128.toByte(), 64, 200.toByte(),
			1, 2, 3, 4,
			5, 6, 7, 8,
		)
		val png = PngCodec.write(RasterImage(3, 2, rgba))
		val page = AtlasPage.fromEncodedPng(png)
		assertEquals(3, page.width)
		assertEquals(2, page.height)
		assertFalse(page.hasDecodedImage, "Reading header dimensions must not decode PNG pixels")
		assertContentEquals(png, page.png)
		assertContentEquals(png, page.previewPng)
		assertFalse(page.hasDecodedImage, "Accessing raw encoded PNG bytes must not decode pixels")

		val image = page.image
		assertTrue(page.hasDecodedImage)
		assertEquals(3, image.width)
		assertEquals(2, image.height)
		// Verify top-left pixel (R=10, G=20, B=30, A=40) and transparent pixel (0,0,0,0)
		val p0 = image.getRGB(0, 0)
		assertEquals(40, (p0 ushr 24) and 0xFF)
		assertEquals(10, (p0 ushr 16) and 0xFF)
		assertEquals(20, (p0 ushr 8) and 0xFF)
		assertEquals(30, p0 and 0xFF)
		assertEquals(0, image.getRGB(2, 0))
	}
}
