package io.github.psd2live.targets.cubism.internal

import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PngCodecFastPathTest {

	@Test
	fun writeBestSpeedAndFastReadRoundTripBitExact() {
		val w = 37
		val h = 29
		val rgba = ByteArray(w * h * 4) { idx ->
			((idx * 53 + (idx / 4) * 19 + 7) and 0xFF).toByte()
		}
		val pngFast = PngCodec.write(RasterImage(w, h, rgba), compressionLevel = Deflater.BEST_SPEED)
		val decodedFast = PngCodec.read(pngFast)
		assertEquals(w, decodedFast.width)
		assertEquals(h, decodedFast.height)
		assertContentEquals(rgba, decodedFast.rgba)

		val pngDefault = PngCodec.write(RasterImage(w, h, rgba), compressionLevel = Deflater.DEFAULT_COMPRESSION)
		val decodedDefault = PngCodec.read(pngDefault)
		assertContentEquals(rgba, decodedDefault.rgba)
	}

	@Test
	fun fastReadMatchesAllFivePngScanlineFilters() {
		val w = 19
		val h = 13
		val rgba = ByteArray(w * h * 4) { idx -> ((idx * 29 + 11) and 0xFF).toByte() }
		val stride = w * 4
		val filtered = ByteArray(h * (1 + stride))
		for (y in 0 until h) {
			val filter = y % 5
			val dstRow = y * (1 + stride)
			filtered[dstRow] = filter.toByte()
			val srcRow = y * stride
			val prevRow = (y - 1) * stride
			for (x in 0 until stride) {
				val cur = rgba[srcRow + x].toInt() and 0xFF
				val a = if (x >= 4) rgba[srcRow + x - 4].toInt() and 0xFF else 0
				val b = if (y > 0) rgba[prevRow + x].toInt() and 0xFF else 0
				val c = if (y > 0 && x >= 4) rgba[prevRow + x - 4].toInt() and 0xFF else 0
				val pred = when (filter) {
					0 -> 0
					1 -> a
					2 -> b
					3 -> (a + b) ushr 1
					else -> {
						val p = a + b - c
						val pa = kotlin.math.abs(p - a)
						val pb = kotlin.math.abs(p - b)
						val pc = kotlin.math.abs(p - c)
						if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
					}
				}
				filtered[dstRow + 1 + x] = ((cur - pred) and 0xFF).toByte()
			}
		}
		val idat = deflateIdat(filtered, Deflater.BEST_SPEED)
		val ihdr = byteArrayOf(
			(w ushr 24).toByte(), (w ushr 16).toByte(), (w ushr 8).toByte(), w.toByte(),
			(h ushr 24).toByte(), (h ushr 16).toByte(), (h ushr 8).toByte(), h.toByte(),
			8, 6, 0, 0, 0,
		)
		val buf = okio.Buffer()
		buf.write(PNG_SIGNATURE)
		writeChunk(buf, "IHDR", ihdr)
		writeChunk(buf, "IDAT", idat)
		writeChunk(buf, "IEND", ByteArray(0))
		val decoded = PngCodec.read(buf.readByteArray())
		assertEquals(w, decoded.width)
		assertEquals(h, decoded.height)
		assertContentEquals(rgba, decoded.rgba)
	}
}
