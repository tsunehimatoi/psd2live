/**
 * Verifies folder import nesting/filtering/sorting and multi-format image
 * decoding (PNG, BMP, progressive JPEG, lossy WebP, TIFF, SVG, and stb fallback).
 */
package io.github.psd2live.application

import io.github.psd2live.codec.image.BmpCodec
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.image.WebPReader
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.scenario.Characters
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class WorkspaceMaterialFilesTest {
	@TempDir lateinit var temp: Path

	@Test fun aNestedFolderKeepsItsStructure() {
		val root = Files.createDirectories(temp.resolve("parts"))
		val arm = Files.createDirectories(root.resolve("arm"))
		Characters.disc(arm, "arm10.png"); Characters.disc(arm, "arm2.png")
		Characters.disc(Files.createDirectories(arm.resolve("hand").resolve("finger")), "tip.png")
		Characters.disc(Files.createDirectories(root.resolve(".git")), "ignored.png")
		Files.writeString(root.resolve("notes.txt"), "not an image")

		val entries = WorkspaceMaterialFiles.read(listOf(root))
		assertEquals(listOf("arm2" to listOf("parts", "arm"), "arm10" to listOf("parts", "arm"), "tip" to listOf("parts", "arm", "hand", "finger")),
			entries.map { it.name to it.folder })

		val library = WorkspaceMaterialEdits.add(Characters.figure(), entries, null).assets
		val tip = library.assets.single { it.name == "tip" }
		assertEquals(listOf("finger", "hand", "arm", "parts"), library.ancestry(tip.folderId).map { it.name })
	}

	@Test fun decodesPngBmpProgressiveJpegLossyWebpTiffAndSvg() {
		val dir = Files.createDirectories(temp.resolve("formats"))

		// 1. PNG (straight-alpha RGBA)
		val pngRgba = solidRgba(4, 4, 200, 64, 128, 128)
		val pngPath = dir.resolve("sample.png").also { Files.write(it, PngCodec.write(RasterImage(4, 4, pngRgba))) }
		val pngEntry = WorkspaceMaterialFiles.read(listOf(pngPath)).single()
		assertEquals(AssetKind.BITMAP, pngEntry.kind)
		assertEquals(4, pngEntry.raster.width)
		assertEquals(4, pngEntry.raster.height)
		assertContentEquals(pngRgba, pngEntry.raster.rgba)

		// 2. BMP (32-bit RGBA)
		val bmpRgba = solidRgba(4, 4, 40, 120, 220, 200)
		val bmpPath = dir.resolve("sample.bmp").also { Files.write(it, BmpCodec.write(RasterImage(4, 4, bmpRgba))) }
		val bmpEntry = WorkspaceMaterialFiles.read(listOf(bmpPath)).single()
		assertEquals(4, bmpEntry.raster.width)
		assertEquals(4, bmpEntry.raster.height)
		assertContentEquals(bmpRgba, bmpEntry.raster.rgba)

		// 3. Progressive JPEG (SOF2)
		val jpgBytes = progressiveJpegBytes(8, 8, Color(210, 40, 60))
		assertTrue(containsSof2Marker(jpgBytes), "Generated test JPEG must be progressive (SOF2)")
		val jpgPath = dir.resolve("prog.jpg").also { Files.write(it, jpgBytes) }
		val jpgEntry = WorkspaceMaterialFiles.read(listOf(jpgPath)).single()
		assertEquals(8, jpgEntry.raster.width)
		assertEquals(8, jpgEntry.raster.height)
		assertEquals(255, jpgEntry.raster.rgba[3].toInt() and 0xFF)
		assertTrue((jpgEntry.raster.rgba[0].toInt() and 0xFF) > 170, "Expected red channel > 170")

		// 4. Lossy WebP (VP8 opaque & VP8X+ALPH+VP8 alpha), rejected by lossless WebPReader and handled by fallback
		val lossyOpaqueWebp = Base64.getDecoder().decode(
			"UklGRjoAAABXRUJQVlA4IC4AAACQAQCdASoEAAQAAMASJaACdLoAA5gA/u52f4uQ+oYv/57R/89o/+e0f+eEAAAA",
		)
		assertFailsWith<IllegalArgumentException> { WebPReader.read(lossyOpaqueWebp) }
		val webpOpaquePath = dir.resolve("lossy.webp").also { Files.write(it, lossyOpaqueWebp) }
		val webpOpaqueEntry = WorkspaceMaterialFiles.read(listOf(webpOpaquePath)).single()
		assertEquals(4, webpOpaqueEntry.raster.width)
		assertEquals(4, webpOpaqueEntry.raster.height)
		assertEquals(255, webpOpaqueEntry.raster.rgba[3].toInt() and 0xFF)
		assertTrue((webpOpaqueEntry.raster.rgba[0].toInt() and 0xFF) > 150)

		val lossyAlphaWebp = Base64.getDecoder().decode(
			"UklGRl4AAABXRUJQVlA4WAoAAAAQAAAAAwAAAwAAQUxQSAoAAAABB1DAiAhERP8DVlA4IC4AAACQAQCdASoEAAQAAMASJaACdLoAA5gA/u52f4uQ+oYv/57R/89o/+e0f+eEAAAA",
		)
		assertFailsWith<IllegalArgumentException> { WebPReader.read(lossyAlphaWebp) }
		val webpAlphaPath = dir.resolve("lossy-alpha.webp").also { Files.write(it, lossyAlphaWebp) }
		val webpAlphaEntry = WorkspaceMaterialFiles.read(listOf(webpAlphaPath)).single()
		assertEquals(4, webpAlphaEntry.raster.width)
		assertEquals(4, webpAlphaEntry.raster.height)
		assertTrue((webpAlphaEntry.raster.rgba[3].toInt() and 0xFF) in 120..136, "Expected ~128 alpha in lossy alpha WebP")

		// 5. TIFF (uncompressed 8-bit RGBA little-endian)
		val tiffRgba = solidRgba(4, 4, 30, 180, 90, 210)
		val tiffPath = dir.resolve("sample.tiff").also { Files.write(it, uncompressedRgbaTiff(4, 4, tiffRgba)) }
		val tiffEntry = WorkspaceMaterialFiles.read(listOf(tiffPath)).single()
		assertEquals(4, tiffEntry.raster.width)
		assertEquals(4, tiffEntry.raster.height)
		assertContentEquals(tiffRgba, tiffEntry.raster.rgba)

		// 6. SVG (JSVG + normalized viewBox + tapered stroke + ellipse)
		val svg = """
			<svg xmlns="http://www.w3.org/2000/svg" width="60" height="40" viewBox="0 0 60 40">
			  <ellipse cx="30" cy="12" rx="14" ry="6" fill="#2288cc"/>
			  <path d="M10 30 Q30 22 50 30" fill="none" stroke="#ee3355" stroke-width="8" data-taper="0.1 1.0 0.1"/>
			</svg>
		""".trimIndent()
		val svgPath = dir.resolve("sample.svg").also { Files.writeString(it, svg) }
		val svgEntry = WorkspaceMaterialFiles.read(listOf(svgPath)).single()
		assertEquals(AssetKind.VECTOR, svgEntry.kind)
		assertEquals(60, svgEntry.raster.width)
		assertEquals(40, svgEntry.raster.height)
		val rendered = WorkspaceVectorDrawing.render(requireNotNull(svgEntry.svg), kit = null, width = 60, height = 40)
		assertEquals(0, rendered.rgba[3].toInt() and 0xFF, "Corner pixel should stay transparent")
		val ellipseAlpha = rendered.rgba[(12 * 60 + 30) * 4 + 3].toInt() and 0xFF
		assertTrue(ellipseAlpha > 200, "Ellipse center should be opaque, got $ellipseAlpha")
		val taperMidAlpha = rendered.rgba[(26 * 60 + 30) * 4 + 3].toInt() and 0xFF
		assertTrue(taperMidAlpha > 200, "Tapered stroke midpoint should be opaque, got $taperMidAlpha")
	}

	@Test fun fallbackDecodeUsesStbForNonCodecFormats() {
		// Uncompressed 24-bit TGA (not in FormatRegistry, decoded via lwjgl-stb)
		val tga = ByteArray(18 + 2 * 2 * 3)
		tga[2] = 2 // uncompressed true-color
		tga[12] = 2; tga[14] = 2; tga[16] = 24
		for (i in 0 until 4) {
			tga[18 + i * 3] = 50.toByte()     // B
			tga[18 + i * 3 + 1] = 160.toByte() // G
			tga[18 + i * 3 + 2] = 210.toByte() // R
		}
		val raster = WorkspaceMaterialFiles.bitmap(tga, "sample.tga")
		assertEquals(2, raster.width)
		assertEquals(2, raster.height)
		assertEquals(210, raster.rgba[0].toInt() and 0xFF)
		assertEquals(160, raster.rgba[1].toInt() and 0xFF)
		assertEquals(50, raster.rgba[2].toInt() and 0xFF)
		assertEquals(255, raster.rgba[3].toInt() and 0xFF)
	}

	private fun solidRgba(width: Int, height: Int, r: Int, g: Int, b: Int, a: Int): ByteArray =
		ByteArray(width * height * 4).apply {
			for (i in 0 until width * height) {
				this[i * 4] = r.toByte()
				this[i * 4 + 1] = g.toByte()
				this[i * 4 + 2] = b.toByte()
				this[i * 4 + 3] = a.toByte()
			}
		}

	private fun progressiveJpegBytes(width: Int, height: Int, color: Color): ByteArray {
		val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
			val g = createGraphics()
			g.color = color
			g.fillRect(0, 0, width, height)
			g.dispose()
		}
		val out = ByteArrayOutputStream()
		val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
		try {
			ImageIO.createImageOutputStream(out).use { ios ->
				writer.output = ios
				val param = writer.defaultWriteParam.apply {
					progressiveMode = ImageWriteParam.MODE_DEFAULT
				}
				writer.write(null, IIOImage(image, null, null), param)
			}
		} finally {
			writer.dispose()
		}
		return out.toByteArray()
	}

	private fun containsSof2Marker(bytes: ByteArray): Boolean {
		var i = 0
		while (i + 1 < bytes.size) {
			if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xC2.toByte()) return true
			i++
		}
		return false
	}

	private fun uncompressedRgbaTiff(width: Int, height: Int, rgba: ByteArray): ByteArray {
		val ifdOffset = 8
		val entries = 8
		val ifdSize = 2 + entries * 12 + 4
		val bitsOffset = ifdOffset + ifdSize
		val dataOffset = bitsOffset + 8
		val buf = ByteBuffer.allocate(dataOffset + rgba.size).order(ByteOrder.LITTLE_ENDIAN)
		buf.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(ifdOffset)
		buf.putShort(entries.toShort())
		fun entry(tag: Int, type: Int, count: Int, value: Int) {
			buf.putShort(tag.toShort()).putShort(type.toShort()).putInt(count).putInt(value)
		}
		entry(256, 4, 1, width)
		entry(257, 4, 1, height)
		entry(258, 3, 4, bitsOffset)
		entry(259, 3, 1, 1) // uncompressed
		entry(262, 3, 1, 2) // RGB
		entry(273, 4, 1, dataOffset)
		entry(277, 3, 1, 4) // samples per pixel
		entry(279, 4, 1, rgba.size)
		buf.putInt(0) // next IFD
		repeat(4) { buf.putShort(8) }
		buf.put(rgba)
		return buf.array()
	}
}
