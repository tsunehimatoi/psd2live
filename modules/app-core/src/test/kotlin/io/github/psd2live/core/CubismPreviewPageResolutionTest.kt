/**
 * Verifies Cubism preview texture page resolution, lazy PNG matching, and deterministic stored ZIP encoding.
 */
package io.github.psd2live.core

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.RasterImages
import io.github.psd2live.document.art.RasterImage
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CubismPreviewPageResolutionTest {
	@Test
	fun atlasPageMatchesEncodedPngWithoutForcingLazyEncodings() {
		val image = BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)
		val page = AtlasPage(image)
		assertFalse(page.hasCanonicalPng)
		assertFalse(page.matchesEncodedPng(ByteArray(0)))
		assertFalse(page.hasCanonicalPng, "matchesEncodedPng must not trigger lazy canonical PNG encoding")

		val previewBytes = page.previewPng
		assertTrue(page.matchesEncodedPng(previewBytes))
		assertFalse(page.hasCanonicalPng, "matching previewPng must not trigger canonical PNG encoding")

		val canonicalBytes = page.png
		assertTrue(page.matchesEncodedPng(canonicalBytes))
		assertTrue(page.matchesEncodedPng(previewBytes))
	}

	@Test
	fun cubismPreviewPagesReuseMatchingAtlasImagesAndDecodeExternalPngsAsIntArgb() {
		val atlasImage = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB).apply {
			setRGB(3, 4, 0xCC4488CC.toInt())
		}
		val atlasPage = AtlasPage(atlasImage)
		val previewPng = atlasPage.previewPng

		val manifest = """
			{
			  "Version": 3,
			  "FileReferences": {
			    "Moc": "model.moc3",
			    "Textures": ["tex/texture_00.png"]
			  }
			}
		""".trimIndent().encodeToByteArray()

		// 1. Bundle texture shares previewPng reference with atlasPage -> reuses atlasImage directly (zero decode).
		val bundleMatching = CubismRuntimeBundle(
			manifestPath = "model.model3.json",
			assets = listOf(
				CubismRuntimeAsset("model.model3.json", manifest),
				CubismRuntimeAsset("tex/texture_00.png", previewPng),
			),
		)
		val fp1 = CubismBundleFingerprint.of(bundleMatching)
		val pages1 = P2lrtPreviewSession.resolveCubismPreviewPages(
			texturePaths = fp1.texturePaths,
			assetsByPath = bundleMatching.assets.associateBy { it.path },
			atlasPages = listOf(atlasPage),
			fingerprint = fp1,
			previousFingerprint = null,
			previousPages = null,
		)
		assertEquals(1, pages1.size)
		assertSame(atlasImage, pages1[0])

		// 2. Subsequent load with identical hash reuses previous list by identity.
		val fp2 = CubismBundleFingerprint.of(bundleMatching, fp1)
		val pages2 = P2lrtPreviewSession.resolveCubismPreviewPages(
			texturePaths = fp2.texturePaths,
			assetsByPath = bundleMatching.assets.associateBy { it.path },
			atlasPages = listOf(atlasPage),
			fingerprint = fp2,
			previousFingerprint = fp1,
			previousPages = pages1,
		)
		assertSame(pages1, pages2)

		// 3. External/modified PNG bytes (distinct from atlasPage) decode directly to TYPE_INT_ARGB (never TYPE_4BYTE_ABGR).
		val customRgba = ByteArray(4 * 4 * 4)
		customRgba[0] = 0x12
		customRgba[1] = 0x34
		customRgba[2] = 0x56
		customRgba[3] = 0x78
		val customPng = PngCodec.write(RasterImage(4, 4, customRgba))
		val bundleExternal = CubismRuntimeBundle(
			manifestPath = "model.model3.json",
			assets = listOf(
				CubismRuntimeAsset("model.model3.json", manifest),
				CubismRuntimeAsset("tex/texture_00.png", customPng),
			),
		)
		val fp3 = CubismBundleFingerprint.of(bundleExternal, fp2)
		val pages3 = P2lrtPreviewSession.resolveCubismPreviewPages(
			texturePaths = fp3.texturePaths,
			assetsByPath = bundleExternal.assets.associateBy { it.path },
			atlasPages = listOf(atlasPage),
			fingerprint = fp3,
			previousFingerprint = fp2,
			previousPages = pages2,
		)
		assertEquals(1, pages3.size)
		assertNotSame(atlasImage, pages3[0])
		assertEquals(BufferedImage.TYPE_INT_ARGB, pages3[0].type)
		assertEquals(0x78123456, pages3[0].getRGB(0, 0))

		// 4. 1x1 stub texture falls back to atlasImage.
		val bundleStub = CubismRuntimeBundle(
			manifestPath = "model.model3.json",
			assets = listOf(
				CubismRuntimeAsset("model.model3.json", manifest),
				CubismRuntimeAsset("tex/texture_00.png", CUBISM_STUB_TEXTURE_PNG),
			),
		)
		val fp4 = CubismBundleFingerprint.of(bundleStub, fp3)
		val pages4 = P2lrtPreviewSession.resolveCubismPreviewPages(
			texturePaths = fp4.texturePaths,
			assetsByPath = bundleStub.assets.associateBy { it.path },
			atlasPages = listOf(atlasPage),
			fingerprint = fp4,
			previousFingerprint = fp3,
			previousPages = pages3,
		)
		assertEquals(1, pages4.size)
		assertSame(atlasImage, pages4[0])
	}

	@Test
	fun rasterImageWritesDirectIntArgbBuffer() {
		val rgba = byteArrayOf(
			0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(),
			0x10, 0x20, 0x30, 0xFF.toByte(),
		)
		val image = RasterImages.rasterImage(2, 1, rgba)
		assertEquals(BufferedImage.TYPE_INT_ARGB, image.type)
		assertEquals(0xDDAABBCC.toInt(), image.getRGB(0, 0))
		assertEquals(0xFF102030.toInt(), image.getRGB(1, 0))
	}

	@Test
	fun encodeCubismStoredZipBundleWritesDeterministicUncompressedZipWithStubTextures() {
		val manifest = """{"Version":3,"FileReferences":{"Moc":"model.moc3","Textures":["tex/page_00.png","tex/page_01.png"]}}"""
			.encodeToByteArray()
		val mocBytes = byteArrayOf('M'.code.toByte(), 'O'.code.toByte(), 'C'.code.toByte(), '3'.code.toByte(), 1, 2, 3, 4)
		val tex0 = ByteArray(256) { (it * 7).toByte() }
		val tex1 = ByteArray(128) { (it * 13).toByte() }
		val bundle = CubismRuntimeBundle(
			manifestPath = "model.model3.json",
			assets = listOf(
				CubismRuntimeAsset("model.model3.json", manifest),
				CubismRuntimeAsset("./model.moc3", mocBytes),
				CubismRuntimeAsset("tex\\page_00.png", tex0),
				CubismRuntimeAsset("tex/page_01.png", tex1),
			),
		)

		val zip1 = encodeCubismStoredZipBundle(bundle, stubTextures = setOf("tex/page_00.png"))
		val zip2 = encodeCubismStoredZipBundle(bundle, stubTextures = setOf("tex/page_00.png"))
		assertContentEquals(zip1, zip2, "Stored ZIP bytes must be deterministic across identical bundles")
		assertTrue(zip1.size >= 22)
		assertEquals('P'.code.toByte(), zip1[0])
		assertEquals('K'.code.toByte(), zip1[1])
		assertEquals(3.toByte(), zip1[2])
		assertEquals(4.toByte(), zip1[3])

		val decoded = LinkedHashMap<String, ByteArray>()
		val crc = CRC32()
		ZipInputStream(ByteArrayInputStream(zip1), Charsets.UTF_8).use { zis ->
			while (true) {
				val entry = zis.nextEntry ?: break
				val payload = zis.readBytes()
				assertEquals(ZipEntry.STORED, entry.method, "Entry ${entry.name} must use STORED method (0)")
				assertEquals(payload.size.toLong(), entry.size)
				assertEquals(payload.size.toLong(), entry.compressedSize)
				crc.reset()
				crc.update(payload)
				assertEquals(crc.value, entry.crc, "Entry ${entry.name} CRC32 mismatch")
				decoded[entry.name] = payload
				zis.closeEntry()
			}
		}

		assertEquals(setOf("model.model3.json", "model.moc3", "tex/page_00.png", "tex/page_01.png"), decoded.keys)
		assertContentEquals(manifest, decoded.getValue("model.model3.json"))
		assertContentEquals(mocBytes, decoded.getValue("model.moc3"))
		assertContentEquals(CUBISM_STUB_TEXTURE_PNG, decoded.getValue("tex/page_00.png"))
		assertContentEquals(tex1, decoded.getValue("tex/page_01.png"))
	}
}
