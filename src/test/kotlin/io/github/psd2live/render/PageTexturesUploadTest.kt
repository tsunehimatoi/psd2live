/**
 * Verifies premultiplied ARGB pixel extraction across BufferedImage types, parallel byte-interleaved
 * extraction for large and ImageIO-decoded pages, and native texture uploads.
 */
package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
import java.awt.Color
import java.awt.Transparency
import java.awt.color.ColorSpace
import java.awt.image.BufferedImage
import java.awt.image.ComponentColorModel
import java.awt.image.DataBuffer
import java.awt.image.DataBufferInt
import java.awt.image.PixelInterleavedSampleModel
import java.awt.image.Raster
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.IntBuffer
import javax.imageio.ImageIO
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PageTexturesUploadTest {
	private fun referencePremultiplied(image: BufferedImage): IntArray {
		val w = image.width
		val h = image.height
		val straight = image.getRGB(0, 0, w, h, null, 0, w)
		return PageTextures.premultiplyArgb(straight, w * h)
	}

	private fun populatePattern(image: BufferedImage) {
		val w = image.width
		val h = image.height
		val hasAlpha = image.colorModel.hasAlpha()
		for (y in 0 until h) {
			for (x in 0 until w) {
				val a = if (!hasAlpha) 255 else when ((x + y) % 5) {
					0 -> 0
					1 -> 64
					2 -> 128
					3 -> 201
					else -> 255
				}
				val r = (x * 17 + y * 5) and 0xff
				val g = (x * 7 + y * 23) and 0xff
				val b = (x * 13 + y * 11) and 0xff
				image.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
			}
		}
	}

	private fun assertExtractionMatchesReference(label: String, image: BufferedImage) {
		val expected = referencePremultiplied(image)
		val actualArray = PageTextures.toPremultipliedArgb(image)
		assertContentEquals(expected, actualArray, "$label toPremultipliedArgb mismatch")

		val pixelCount = image.width * image.height
		val actualBuf = IntArray(pixelCount)
		PageTextures.writePremultipliedArgbInto(
			image = image,
			intData = PageTextures.wholeIntRaster(image, pixelCount),
			pixelCount = pixelCount,
			out = IntBuffer.wrap(actualBuf),
		)
		assertContentEquals(expected, actualBuf, "$label writePremultipliedArgbInto mismatch")
	}

	@Test
	fun premultipliedArgbExtractionMatchesGetRgbAcrossStandardAndExoticBufferedImageTypes() {
		val types = listOf(
			BufferedImage.TYPE_INT_ARGB,
			BufferedImage.TYPE_INT_RGB,
			BufferedImage.TYPE_INT_BGR,
			BufferedImage.TYPE_4BYTE_ABGR,
			BufferedImage.TYPE_3BYTE_BGR,
			BufferedImage.TYPE_BYTE_INDEXED,
			BufferedImage.TYPE_BYTE_GRAY,
		)
		for (type in types) {
			val img = BufferedImage(37, 29, type)
			populatePattern(img)
			assertExtractionMatchesReference("type=$type", img)
		}

		// Premultiplied integer raster returns its backing array directly (zero copy).
		val premulInt = BufferedImage(32, 24, BufferedImage.TYPE_INT_ARGB_PRE)
		populatePattern(premulInt)
		val premulIntBacking = (premulInt.raster.dataBuffer as DataBufferInt).data
		assertSame(premulIntBacking, PageTextures.toPremultipliedArgb(premulInt))
		val premulIntBuf = IntArray(32 * 24)
		PageTextures.writePremultipliedArgbInto(premulInt, premulIntBacking, 32 * 24, IntBuffer.wrap(premulIntBuf))
		assertContentEquals(premulIntBacking, premulIntBuf)

		// Premultiplied 4-byte ABGR raster preserves premultiplied channels directly.
		val premulByte = BufferedImage(24, 19, BufferedImage.TYPE_4BYTE_ABGR_PRE)
		val g = premulByte.createGraphics()
		try {
			g.color = Color(210, 120, 60, 180)
			g.fillRect(0, 0, 12, 19)
			g.color = Color(30, 200, 250, 255)
			g.fillRect(12, 0, 12, 19)
		} finally {
			g.dispose()
		}
		val premulByteDirect = PageTextures.toPremultipliedArgb(premulByte)
		val premulByteExpected = IntArray(24 * 19)
		val rawBytes = (premulByte.raster.dataBuffer as java.awt.image.DataBufferByte).data
		for (i in premulByteExpected.indices) {
			val o = i * 4
			val a = rawBytes[o].toInt() and 0xff
			val b = rawBytes[o + 1].toInt() and 0xff
			val gr = rawBytes[o + 2].toInt() and 0xff
			val r = rawBytes[o + 3].toInt() and 0xff
			premulByteExpected[i] = (a shl 24) or (r shl 16) or (gr shl 8) or b
		}
		assertContentEquals(premulByteExpected, premulByteDirect)

		// Custom 8-bit sRGB RGBA interleaved image (band offsets [0, 1, 2, 3]).
		val colorModel = ComponentColorModel(
			ColorSpace.getInstance(ColorSpace.CS_sRGB),
			true,
			false,
			Transparency.TRANSLUCENT,
			DataBuffer.TYPE_BYTE,
		)
		val sampleModel = PixelInterleavedSampleModel(DataBuffer.TYPE_BYTE, 23, 17, 4, 23 * 4, intArrayOf(0, 1, 2, 3))
		val customRaster = Raster.createWritableRaster(sampleModel, null)
		val customRgba = BufferedImage(colorModel, customRaster, false, null)
		populatePattern(customRgba)
		assertExtractionMatchesReference("custom RGBA", customRgba)

		// Sub-image view (non-zero parent/translate falls back safely and accurately).
		val big = BufferedImage(40, 30, BufferedImage.TYPE_4BYTE_ABGR)
		populatePattern(big)
		val sub = big.getSubimage(7, 5, 19, 13)
		assertExtractionMatchesReference("subimage 4BYTE_ABGR", sub)
	}

	@Test
	fun parallelByteInterleavedExtractionHandlesImageIoPngAndLargePages() {
		// Verify ImageIO-decoded PNG (TYPE_4BYTE_ABGR) on a compact fixture.
		val small = BufferedImage(32, 24, BufferedImage.TYPE_INT_ARGB)
		populatePattern(small)
		val pngOut = ByteArrayOutputStream()
		assertTrue(ImageIO.write(small, "png", pngOut))
		val decodedByImageIo = ImageIO.read(ByteArrayInputStream(pngOut.toByteArray()))
		assertEquals(BufferedImage.TYPE_4BYTE_ABGR, decodedByImageIo.type)
		assertExtractionMatchesReference("ImageIO 32x24 4BYTE_ABGR", decodedByImageIo)

		// 520x510 = 265,200 pixels exceeds PARALLEL_PIXEL_THRESHOLD (262,144) without ImageIO PNG overhead.
		val largeAbgr = BufferedImage(520, 510, BufferedImage.TYPE_4BYTE_ABGR)
		populatePattern(largeAbgr)
		assertExtractionMatchesReference("520x510 4BYTE_ABGR", largeAbgr)

		val largeRgb = BufferedImage(520, 510, BufferedImage.TYPE_3BYTE_BGR)
		populatePattern(largeRgb)
		assertExtractionMatchesReference("520x510 3BYTE_BGR", largeRgb)
	}

	@Test
	fun nativePageTexturesUploadHandlesByteInterleavedAndPremultipliedImages() {
		val runtime = P2lRuntime.load()
		assumeTrue(runtime != null && runtime.gpuSupported, "Native p2l_runtime with GPU support unavailable")
		checkNotNull(runtime).createSoftwareGpu().use { gpu ->
			for (type in listOf(
				BufferedImage.TYPE_INT_ARGB,
				BufferedImage.TYPE_INT_ARGB_PRE,
				BufferedImage.TYPE_4BYTE_ABGR,
				BufferedImage.TYPE_3BYTE_BGR,
			)) {
				val img = BufferedImage(16, 16, type)
				populatePattern(img)
				val texId = NativePageTextures.upload(gpu, img, mipmaps = true, filtering = TextureFiltering.TRILINEAR)
				assertTrue(texId != 0, "Expected non-zero texture id for type=$type")
				gpu.freeTexture(texId)
			}
		}
	}
}
