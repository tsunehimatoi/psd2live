/** Fast direct decoder for non-interlaced 8-bit RGBA/RGB PNGs into RGBA byte buffers with optional streaming digest. */
package io.github.psd2live.project

import java.nio.ByteBuffer
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Decodes the PNG files the working store writes - 8-bit RGBA or RGB, not interlaced - straight to RGBA bytes,
 * several times faster than `ImageIO.read` followed by a copy out of the image. Any other PNG (another bit depth
 * or colour type, a palette, transparency or colour-space chunks, an unknown critical chunk) gives null, and the
 * caller reads it through ImageIO; so does a stream that ends early. Callers check the result against its digest.
 */
object PngRgbaDecoder {
	private val SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
	/** Ancillary chunks that do not change the decoded pixels. */
	private val IGNORED = setOf("tEXt", "zTXt", "iTXt", "tIME", "pHYs", "bKGD", "sRGB", "sPLT", "hIST")

	fun decode(png: ByteArray, expectedWidth: Int, expectedHeight: Int): ByteArray? =
		decodeInternal(png, expectedWidth, expectedHeight, null)

	/**
	 * Decodes [png] straight to RGBA bytes while streaming each freshly-unfiltered scanline into [digest]
	 * while it is still hot in L1 cache, avoiding a second full-image DRAM pass for SHA-256 verification.
	 */
	fun decodeWithDigest(png: ByteArray, expectedWidth: Int, expectedHeight: Int, digest: java.security.MessageDigest): ByteArray? {
		digest.reset()
		return decodeInternal(png, expectedWidth, expectedHeight, digest)
	}

	private fun decodeInternal(png: ByteArray, expectedWidth: Int, expectedHeight: Int, digest: java.security.MessageDigest?): ByteArray? {
		if (png.size < 8 + 25) return null
		for (i in 0 until 8) if (png[i] != SIGNATURE[i]) return null
		val buffer = ByteBuffer.wrap(png)
		buffer.position(8)
		var width = 0; var height = 0; var channels = 0
		val idat = ArrayList<IntArray>()
		var first = true
		while (true) {
			if (buffer.remaining() < 12) return null
			val length = buffer.int
			if (length < 0 || length > buffer.remaining() - 8) return null
			val typePos = buffer.position()
			val data = typePos + 4
			buffer.position(data + length + 4)
			if (first) {
				if (length != 13 || png[typePos] != 'I'.code.toByte() || png[typePos + 1] != 'H'.code.toByte() ||
					png[typePos + 2] != 'D'.code.toByte() || png[typePos + 3] != 'R'.code.toByte()
				) return null
				first = false
				val header = ByteBuffer.wrap(png, data, 13)
				width = header.int; height = header.int
				val depth = png[data + 8].toInt(); val colour = png[data + 9].toInt()
				val compression = png[data + 10].toInt(); val filter = png[data + 11].toInt(); val interlace = png[data + 12].toInt()
				if (depth != 8 || compression != 0 || filter != 0 || interlace != 0) return null
				channels = when (colour) { 6 -> 4; 2 -> 3; else -> return null }
				if (width != expectedWidth || height != expectedHeight || width <= 0 || height <= 0) return null
				continue
			}
			val b0 = png[typePos]; val b1 = png[typePos + 1]; val b2 = png[typePos + 2]; val b3 = png[typePos + 3]
			when {
				b0 == 'I'.code.toByte() && b1 == 'D'.code.toByte() && b2 == 'A'.code.toByte() && b3 == 'T'.code.toByte() ->
					idat.add(intArrayOf(data, length))
				b0 == 'I'.code.toByte() && b1 == 'E'.code.toByte() && b2 == 'N'.code.toByte() && b3 == 'D'.code.toByte() ->
					break
				String(png, typePos, 4, Charsets.ISO_8859_1) in IGNORED -> {}
				else -> return null
			}
		}
		if (idat.isEmpty()) return null
		return if (channels == 4) inflateRgba(png, idat, width, height, digest) else inflateRgb(png, idat, width, height, digest)
	}

	/**
	 * Fast path for 8-bit RGBA PNGs: inflates in 64 KB chunks (minimizing JNI calls) and unfilters each
	 * scanline directly in-place inside the output buffer (zero intermediate row copies).
	 */
	private fun inflateRgba(png: ByteArray, idat: List<IntArray>, width: Int, height: Int, digest: java.security.MessageDigest?): ByteArray? {
		val stride = Math.multiplyExact(width, 4)
		val out = ByteArray(Math.multiplyExact(stride, height))
		val chunkBuf = ByteArray(65_536)
		var bufPos = 0
		var bufEnd = 0
		var idatIndex = 0
		val inflater = Inflater()
		try {
			fun refill(): Boolean {
				bufPos = 0
				bufEnd = 0
				while (bufEnd == 0) {
					val n = inflater.inflate(chunkBuf, 0, chunkBuf.size)
					if (n > 0) {
						bufEnd = n
						return true
					}
					if (inflater.finished() || inflater.needsDictionary()) return false
					if (inflater.needsInput()) {
						if (idatIndex == idat.size) return false
						val seg = idat[idatIndex++]
						inflater.setInput(png, seg[0], seg[1])
					}
				}
				return true
			}

			for (y in 0 until height) {
				if (bufPos >= bufEnd && !refill()) return null
				val filterType = chunkBuf[bufPos++].toInt() and 0xFF
				val rowStart = y * stride
				var filled = 0
				while (filled < stride) {
					if (bufPos >= bufEnd && !refill()) return null
					val take = minOf(stride - filled, bufEnd - bufPos)
					System.arraycopy(chunkBuf, bufPos, out, rowStart + filled, take)
					bufPos += take
					filled += take
				}
				if (!unfilterRgbaInPlace(out, rowStart, stride, filterType, hasPrev = y > 0)) return null
				digest?.update(out, rowStart, stride)
			}
			return out
		} catch (_: DataFormatException) {
			return null
		} finally {
			inflater.end()
		}
	}

	private fun unfilterRgbaInPlace(out: ByteArray, rowStart: Int, stride: Int, filterType: Int, hasPrev: Boolean): Boolean {
		val rowEnd = rowStart + stride
		when (filterType) {
			0 -> {}
			1 -> {
				for (i in rowStart + 4 until rowEnd) {
					out[i] = (out[i] + out[i - 4]).toByte()
				}
			}
			2 -> {
				if (hasPrev) {
					val prevStart = rowStart - stride
					for (i in 0 until stride) {
						out[rowStart + i] = (out[rowStart + i] + out[prevStart + i]).toByte()
					}
				}
			}
			3 -> {
				if (hasPrev) {
					val prevStart = rowStart - stride
					val firstEnd = minOf(4, stride)
					for (i in 0 until firstEnd) {
						out[rowStart + i] = (out[rowStart + i] + ((out[prevStart + i].toInt() and 0xFF) ushr 1)).toByte()
					}
					for (i in 4 until stride) {
						val a = out[rowStart + i - 4].toInt() and 0xFF
						val b = out[prevStart + i].toInt() and 0xFF
						out[rowStart + i] = (out[rowStart + i] + ((a + b) ushr 1)).toByte()
					}
				} else {
					for (i in rowStart + 4 until rowEnd) {
						out[i] = (out[i] + ((out[i - 4].toInt() and 0xFF) ushr 1)).toByte()
					}
				}
			}
			4 -> {
				if (hasPrev) {
					val prevStart = rowStart - stride
					val firstEnd = minOf(4, stride)
					for (i in 0 until firstEnd) {
						out[rowStart + i] = (out[rowStart + i] + out[prevStart + i]).toByte()
					}
					for (i in 4 until stride) {
						val a = out[rowStart + i - 4].toInt() and 0xFF
						val b = out[prevStart + i].toInt() and 0xFF
						val c = out[prevStart + i - 4].toInt() and 0xFF
						val p = a + b - c
						val pa = if (p >= a) p - a else a - p
						val pb = if (p >= b) p - b else b - p
						val pc = if (p >= c) p - c else c - p
						val pred = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
						out[rowStart + i] = (out[rowStart + i] + pred).toByte()
					}
				} else {
					for (i in rowStart + 4 until rowEnd) {
						out[i] = (out[i] + out[i - 4]).toByte()
					}
				}
			}
			else -> return false
		}
		return true
	}

	private fun inflateRgb(png: ByteArray, idat: List<IntArray>, width: Int, height: Int, digest: java.security.MessageDigest?): ByteArray? {
		val stride = Math.multiplyExact(width, 3)
		val out = ByteArray(Math.multiplyExact(Math.multiplyExact(width, height), 4))
		var row = ByteArray(stride + 1)
		var previous = ByteArray(stride + 1)
		val inflater = Inflater()
		try {
			var chunk = 0
			for (y in 0 until height) {
				var filled = 0
				while (filled < row.size) {
					val count = inflater.inflate(row, filled, row.size - filled)
					filled += count
					if (count == 0) {
						if (inflater.finished() || inflater.needsDictionary()) return null
						if (inflater.needsInput()) {
							if (chunk == idat.size) return null
							val seg = idat[chunk++]
							inflater.setInput(png, seg[0], seg[1])
						}
					}
				}
				if (!unfilter(row, previous, 3)) return null
				val rowStart = y * width * 4
				var o = rowStart
				var i = 1
				for (x in 0 until width) {
					out[o] = row[i]; out[o + 1] = row[i + 1]; out[o + 2] = row[i + 2]; out[o + 3] = -1
					o += 4; i += 3
				}
				digest?.update(out, rowStart, width * 4)
				val swap = previous; previous = row; row = swap
			}
			return out
		} catch (_: DataFormatException) {
			return null
		} finally {
			inflater.end()
		}
	}

	/** Reverses the row's filter in place; [previous] is the unfiltered row above (zeros for the first). */
	private fun unfilter(row: ByteArray, previous: ByteArray, bpp: Int): Boolean {
		val n = row.size
		when (row[0].toInt()) {
			0 -> {}
			1 -> for (i in 1 + bpp until n) row[i] = (row[i] + row[i - bpp]).toByte()
			2 -> for (i in 1 until n) row[i] = (row[i] + previous[i]).toByte()
			3 -> {
				for (i in 1 until minOf(1 + bpp, n)) row[i] = (row[i] + ((previous[i].toInt() and 255) ushr 1)).toByte()
				for (i in 1 + bpp until n) row[i] = (row[i] + (((row[i - bpp].toInt() and 255) + (previous[i].toInt() and 255)) ushr 1)).toByte()
			}
			4 -> {
				for (i in 1 until minOf(1 + bpp, n)) row[i] = (row[i] + previous[i]).toByte()
				for (i in 1 + bpp until n) {
					val a = row[i - bpp].toInt() and 255
					val b = previous[i].toInt() and 255
					val c = previous[i - bpp].toInt() and 255
					val p = a + b - c
					val pa = Math.abs(p - a); val pb = Math.abs(p - b); val pc = Math.abs(p - c)
					val predictor = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
					row[i] = (row[i] + predictor).toByte()
				}
			}
			else -> return false
		}
		return true
	}
}
