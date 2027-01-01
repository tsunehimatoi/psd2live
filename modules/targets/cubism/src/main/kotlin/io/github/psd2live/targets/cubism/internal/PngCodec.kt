/** Pure-Kotlin PNG reader and writer supporting all color types, bit depths, tRNS, Adam7 interlace, and fast 8-bit streaming decode. */
package io.github.psd2live.targets.cubism.internal

import okio.Buffer

/**
 * Pure-Kotlin PNG codec, read and write.
 *
 * Decodes every PNG color type (grayscale, RGB, palette, grayscale+alpha, RGBA) at bit depths
 * 1/2/4/8/16, including tRNS transparency and Adam7 interlace, to the neutral straight-alpha
 * RGBA8888 top-first [RasterImage] (16-bit channels are down-converted to 8-bit, roadmap
 * invariant #6).  Encodes 8-bit RGBA (color type 6, non-interlaced) - the form the atlas /
 * thumbnail pipeline needs.  DEFLATE is the codec's only platform dependency, reached through the
 * [ZlibDeflate], so it decodes byte-identically on every target (no
 * javax.imageio / BitmapFactory, which is exactly what this replaces).
 */
internal object PngCodec {

	// PNG spec §11.2.2 IHDR color types.
	private const val COLOR_GRAYSCALE = 0
	private const val COLOR_RGB = 2
	private const val COLOR_PALETTE = 3
	private const val COLOR_GRAYSCALE_ALPHA = 4
	private const val COLOR_RGBA = 6

	private const val OPAQUE = 0xFF.toByte()

	/** Adam7 per-pass origin and step (PNG spec §8.2): {startColumn, startRow, columnStep, rowStep}. */
	private val ADAM7_PASSES =
		arrayOf(
			intArrayOf(0, 0, 8, 8),
			intArrayOf(4, 0, 8, 8),
			intArrayOf(0, 4, 4, 8),
			intArrayOf(2, 0, 4, 4),
			intArrayOf(0, 2, 2, 4),
			intArrayOf(1, 0, 2, 2),
			intArrayOf(0, 1, 1, 2),
		)

	/**
	 * True if [candidateBytes] opens with the PNG signature.
	 *
	 * @param ByteArray candidateBytes Candidate file contents.
	 * @return Boolean Whether the leading bytes are the PNG magic.
	 */
	fun matches(candidateBytes: ByteArray): Boolean = matchesPngSignature(candidateBytes)

	/**
	 * Decodes a `.png` into a straight-alpha RGBA8888 [RasterImage], top row first.
	 *
	 * @param ByteArray bytes The complete `.png` file.
	 * @return RasterImage The decoded image.
	 */
	fun read(bytes: ByteArray): RasterImage {
		tryReadFast8Bit(bytes)?.let { return it }
		val chunks = readChunks(bytes)
		val ihdrChunk = chunks.firstOrNull { it.type == "IHDR" } ?: throw IllegalArgumentException("PNG has no IHDR")
		val header = parseHeader(ihdrChunk.data)

		val palette = chunks.firstOrNull { it.type == "PLTE" }?.data
		val transparency = chunks.firstOrNull { it.type == "tRNS" }?.data

		// PNG spec §5.4 IDAT: the image data may be split across multiple IDAT chunks; concatenate then inflate once.
		val idat = Buffer()
		for (chunk in chunks) {
			if (chunk.type == "IDAT") {
				idat.write(chunk.data)
			}
		}
		val idatBytes = idat.readByteArray()
		val channels = channelCount(header.colorType)
		val bitsPerPixel = channels * header.bitDepth
		val raw = inflateIdat(idatBytes, 0, idatBytes.size, expectedRawSize(header, bitsPerPixel))

		val rgba = ByteArray(header.width * header.height * 4)
		if (header.interlace == 1) {
			var cursor = 0
			for (pass in ADAM7_PASSES) {
				val passWidth = passExtent(header.width, pass[0], pass[2])
				val passHeight = passExtent(header.height, pass[1], pass[3])
				if (passWidth == 0 || passHeight == 0) {
					continue
				}
				cursor = decodePass(raw, cursor, rgba, header, palette, transparency, channels, bitsPerPixel, passWidth, passHeight, pass[0], pass[1], pass[2], pass[3])
			}
		} else {
			decodePass(raw, 0, rgba, header, palette, transparency, channels, bitsPerPixel, header.width, header.height, 0, 0, 1, 1)
		}
		return RasterImage(header.width, header.height, rgba)
	}

	/**
	 * Encodes a [RasterImage] as an 8-bit RGBA (color type 6), non-interlaced PNG.
	 *
	 * Every scanline uses filter type 0 (None) - the simplest valid choice; DEFLATE still compresses
	 * it well.  Round-trip is not byte-identical (zlib output varies), but decoding the result
	 * reproduces the input pixels exactly.
	 *
	 * @param RasterImage model The image to encode.
	 * @return ByteArray The complete `.png` file.
	 */
	fun write(model: RasterImage, compressionLevel: Int = java.util.zip.Deflater.BEST_SPEED): ByteArray {
		val rowBytes = model.width * 4
		val filtered = ByteArray(model.height * (1 + rowBytes))
		var destination = 0
		var source = 0
		for (rowIndex in 0 until model.height) {
			filtered[destination++] = FILTER_NONE.toByte()
			model.rgba.copyInto(filtered, destination, source, source + rowBytes)
			destination += rowBytes
			source += rowBytes
		}
		val idat = deflateIdat(filtered, compressionLevel)
		val ihdr = byteArrayOf(
			(model.width ushr 24).toByte(), (model.width ushr 16).toByte(), (model.width ushr 8).toByte(), model.width.toByte(),
			(model.height ushr 24).toByte(), (model.height ushr 16).toByte(), (model.height ushr 8).toByte(), model.height.toByte(),
			8, COLOR_RGBA.toByte(), 0, 0, 0,
		)
		val totalSize = PNG_SIGNATURE.size + (12 + ihdr.size) + (12 + idat.size) + 12
		val out = ByteArray(totalSize)
		var pos = 0
		PNG_SIGNATURE.copyInto(out, pos); pos += PNG_SIGNATURE.size
		pos = putChunk(out, pos, IHDR_BYTES, ihdr)
		pos = putChunk(out, pos, IDAT_BYTES, idat)
		putChunk(out, pos, IEND_BYTES, EMPTY_BYTES)
		return out
	}

	private val IHDR_BYTES = byteArrayOf('I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte())
	private val IDAT_BYTES = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte())
	private val IEND_BYTES = byteArrayOf('I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte())
	private val EMPTY_BYTES = ByteArray(0)

	private fun putChunk(out: ByteArray, start: Int, typeBytes: ByteArray, data: ByteArray): Int {
		var p = start
		val len = data.size
		out[p++] = (len ushr 24).toByte(); out[p++] = (len ushr 16).toByte(); out[p++] = (len ushr 8).toByte(); out[p++] = len.toByte()
		typeBytes.copyInto(out, p); p += 4
		if (len > 0) { data.copyInto(out, p); p += len }
		val crc = crc32Of(typeBytes, data).toInt()
		out[p++] = (crc ushr 24).toByte(); out[p++] = (crc ushr 16).toByte(); out[p++] = (crc ushr 8).toByte(); out[p++] = crc.toByte()
		return p
	}

	/**
	 * Streaming fast path for 8-bit non-interlaced RGBA (color type 6) without tRNS: verifies every
	 * chunk CRC with hardware CRC32, inflates IDAT in 64 KB chunks, and unfilters directly in-place
	 * into the destination RGBA buffer (zero chunk copies, zero intermediate raw scanline buffer).
	 */
	private fun tryReadFast8Bit(bytes: ByteArray): RasterImage? {
		if (!matchesPngSignature(bytes)) return null
		var cursor = PNG_SIGNATURE.size
		var width = 0
		var height = 0
		var colorType = 0
		var hasIhdr = false
		val idatRanges = ArrayList<IntArray>(4)
		val crc = java.util.zip.CRC32()
		while (cursor + 8 <= bytes.size) {
			val length = readU32BE(bytes, cursor).toInt()
			val typeStart = cursor + 4
			val dataStart = cursor + 8
			val dataEnd = dataStart + length
			if (length < 0 || dataEnd + 4 > bytes.size) return null
			val storedCrc = readU32BE(bytes, dataEnd)
			crc.reset()
			crc.update(bytes, typeStart, 4 + length)
			if (crc.value != storedCrc) return null
			val b0 = bytes[typeStart]; val b1 = bytes[typeStart + 1]; val b2 = bytes[typeStart + 2]; val b3 = bytes[typeStart + 3]
			if (b0 == 'I'.code.toByte() && b1 == 'H'.code.toByte() && b2 == 'D'.code.toByte() && b3 == 'R'.code.toByte()) {
				if (length < 13) return null
				width = readU32BE(bytes, dataStart).toInt()
				height = readU32BE(bytes, dataStart + 4).toInt()
				val bitDepth = bytes[dataStart + 8].toInt() and 0xFF
				colorType = bytes[dataStart + 9].toInt() and 0xFF
				val interlace = bytes[dataStart + 12].toInt() and 0xFF
				if (width <= 0 || height <= 0 || width.toLong() * height * 4 > Int.MAX_VALUE) return null
				if (bitDepth != 8 || (colorType != COLOR_RGBA && colorType != COLOR_RGB) || interlace != 0) return null
				hasIhdr = true
			} else if (b0 == 'I'.code.toByte() && b1 == 'D'.code.toByte() && b2 == 'A'.code.toByte() && b3 == 'T'.code.toByte()) {
				idatRanges.add(intArrayOf(dataStart, length))
			} else if (b0 == 't'.code.toByte() && b1 == 'R'.code.toByte() && b2 == 'N'.code.toByte() && b3 == 'S'.code.toByte()) {
				return null
			} else if (b0 == 'I'.code.toByte() && b1 == 'E'.code.toByte() && b2 == 'N'.code.toByte() && b3 == 'D'.code.toByte()) {
				break
			}
			cursor = dataEnd + 4
		}
		if (!hasIhdr || idatRanges.isEmpty()) return null
		val chunkBuf = ByteArray(65_536)
		var bufPos = 0
		var bufEnd = 0
		var idatIdx = 0
		val inflater = java.util.zip.Inflater()
		try {
			fun refill(): Boolean {
				bufPos = 0; bufEnd = 0
				while (bufEnd == 0) {
					val n = inflater.inflate(chunkBuf, 0, chunkBuf.size)
					if (n > 0) { bufEnd = n; return true }
					if (inflater.finished() || inflater.needsDictionary()) return false
					if (inflater.needsInput()) {
						if (idatIdx == idatRanges.size) return false
						val seg = idatRanges[idatIdx++]
						inflater.setInput(bytes, seg[0], seg[1])
					}
				}
				return true
			}
			if (colorType == COLOR_RGBA) {
				val stride = width * 4
				val out = ByteArray(stride * height)
				for (y in 0 until height) {
					if (bufPos == bufEnd && !refill()) return null
					val filterType = chunkBuf[bufPos++].toInt() and 0xFF
					val rowStart = y * stride
					var copied = 0
					while (copied < stride) {
						if (bufPos == bufEnd && !refill()) return null
						val take = minOf(stride - copied, bufEnd - bufPos)
						System.arraycopy(chunkBuf, bufPos, out, rowStart + copied, take)
						bufPos += take
						copied += take
					}
					if (!unfilterRgbaInPlace(out, rowStart, stride, filterType, y > 0)) return null
				}
				return RasterImage(width, height, out)
			} else {
				val rgbStride = width * 3
				val out = ByteArray(width * height * 4)
				var row = ByteArray(rgbStride)
				var prev = ByteArray(rgbStride)
				for (y in 0 until height) {
					if (bufPos == bufEnd && !refill()) return null
					val filterType = chunkBuf[bufPos++].toInt() and 0xFF
					var copied = 0
					while (copied < rgbStride) {
						if (bufPos == bufEnd && !refill()) return null
						val take = minOf(rgbStride - copied, bufEnd - bufPos)
						System.arraycopy(chunkBuf, bufPos, row, copied, take)
						bufPos += take
						copied += take
					}
					if (!unfilterRgbRow(row, prev, rgbStride, filterType, y > 0)) return null
					var o = y * width * 4
					var s = 0
					for (x in 0 until width) {
						out[o] = row[s]
						out[o + 1] = row[s + 1]
						out[o + 2] = row[s + 2]
						out[o + 3] = OPAQUE
						o += 4
						s += 3
					}
					val swap = prev; prev = row; row = swap
				}
				return RasterImage(width, height, out)
			}
		} catch (_: java.util.zip.DataFormatException) {
			return null
		} finally {
			inflater.end()
		}
	}

	@Suppress("NOTHING_TO_INLINE")
	private inline fun paethPredictor(a: Int, b: Int, c: Int): Int {
		val da = b - c
		val db = a - c
		val dc = da + db
		val ma = da shr 31; val pa = (da xor ma) - ma
		val mb = db shr 31; val pb = (db xor mb) - mb
		val mc = dc shr 31; val pc = (dc xor mc) - mc
		val mA = ((pa - pb - 1) and (pa - pc - 1)) shr 31
		val mB = (pb - pc - 1) shr 31
		val bc = (b and mB) or (c and mB.inv())
		return (a and mA) or (bc and mA.inv())
	}

	private fun unfilterRgbaInPlace(out: ByteArray, rowStart: Int, stride: Int, filterType: Int, hasPrev: Boolean): Boolean {
		val rowEnd = rowStart + stride
		when (filterType) {
			FILTER_NONE -> return true
			FILTER_SUB -> {
				var a0 = out[rowStart].toInt()
				var a1 = out[rowStart + 1].toInt()
				var a2 = out[rowStart + 2].toInt()
				var a3 = out[rowStart + 3].toInt()
				var pos = rowStart + 4
				while (pos < rowEnd) {
					a0 += out[pos].toInt(); out[pos] = a0.toByte()
					a1 += out[pos + 1].toInt(); out[pos + 1] = a1.toByte()
					a2 += out[pos + 2].toInt(); out[pos + 2] = a2.toByte()
					a3 += out[pos + 3].toInt(); out[pos + 3] = a3.toByte()
					pos += 4
				}
			}
			FILTER_UP -> {
				if (hasPrev) {
					val prevStart = rowStart - stride
					for (i in 0 until stride) {
						out[rowStart + i] = (out[rowStart + i] + out[prevStart + i]).toByte()
					}
				}
			}
			FILTER_AVERAGE -> {
				if (hasPrev) {
					var prev = rowStart - stride
					var a0 = (out[rowStart].toInt() + ((out[prev].toInt() and 0xFF) ushr 1)) and 0xFF; out[rowStart] = a0.toByte()
					var a1 = (out[rowStart + 1].toInt() + ((out[prev + 1].toInt() and 0xFF) ushr 1)) and 0xFF; out[rowStart + 1] = a1.toByte()
					var a2 = (out[rowStart + 2].toInt() + ((out[prev + 2].toInt() and 0xFF) ushr 1)) and 0xFF; out[rowStart + 2] = a2.toByte()
					var a3 = (out[rowStart + 3].toInt() + ((out[prev + 3].toInt() and 0xFF) ushr 1)) and 0xFF; out[rowStart + 3] = a3.toByte()
					var pos = rowStart + 4
					prev += 4
					while (pos < rowEnd) {
						a0 = (out[pos].toInt() + ((a0 + (out[prev].toInt() and 0xFF)) ushr 1)) and 0xFF; out[pos] = a0.toByte()
						a1 = (out[pos + 1].toInt() + ((a1 + (out[prev + 1].toInt() and 0xFF)) ushr 1)) and 0xFF; out[pos + 1] = a1.toByte()
						a2 = (out[pos + 2].toInt() + ((a2 + (out[prev + 2].toInt() and 0xFF)) ushr 1)) and 0xFF; out[pos + 2] = a2.toByte()
						a3 = (out[pos + 3].toInt() + ((a3 + (out[prev + 3].toInt() and 0xFF)) ushr 1)) and 0xFF; out[pos + 3] = a3.toByte()
						pos += 4
						prev += 4
					}
				} else {
					var a0 = out[rowStart].toInt() and 0xFF
					var a1 = out[rowStart + 1].toInt() and 0xFF
					var a2 = out[rowStart + 2].toInt() and 0xFF
					var a3 = out[rowStart + 3].toInt() and 0xFF
					var pos = rowStart + 4
					while (pos < rowEnd) {
						a0 = (out[pos].toInt() + (a0 ushr 1)) and 0xFF; out[pos] = a0.toByte()
						a1 = (out[pos + 1].toInt() + (a1 ushr 1)) and 0xFF; out[pos + 1] = a1.toByte()
						a2 = (out[pos + 2].toInt() + (a2 ushr 1)) and 0xFF; out[pos + 2] = a2.toByte()
						a3 = (out[pos + 3].toInt() + (a3 ushr 1)) and 0xFF; out[pos + 3] = a3.toByte()
						pos += 4
					}
				}
			}
			FILTER_PAETH -> {
				if (hasPrev) {
					var prev = rowStart - stride
					var c0 = out[prev].toInt() and 0xFF
					var c1 = out[prev + 1].toInt() and 0xFF
					var c2 = out[prev + 2].toInt() and 0xFF
					var c3 = out[prev + 3].toInt() and 0xFF
					var a0 = (out[rowStart].toInt() + c0) and 0xFF; out[rowStart] = a0.toByte()
					var a1 = (out[rowStart + 1].toInt() + c1) and 0xFF; out[rowStart + 1] = a1.toByte()
					var a2 = (out[rowStart + 2].toInt() + c2) and 0xFF; out[rowStart + 2] = a2.toByte()
					var a3 = (out[rowStart + 3].toInt() + c3) and 0xFF; out[rowStart + 3] = a3.toByte()
					var pos = rowStart + 4
					prev += 4
					while (pos < rowEnd) {
						val b0 = out[prev].toInt() and 0xFF
						val b1 = out[prev + 1].toInt() and 0xFF
						val b2 = out[prev + 2].toInt() and 0xFF
						val b3 = out[prev + 3].toInt() and 0xFF
						a0 = (out[pos].toInt() + paethPredictor(a0, b0, c0)) and 0xFF; out[pos] = a0.toByte(); c0 = b0
						a1 = (out[pos + 1].toInt() + paethPredictor(a1, b1, c1)) and 0xFF; out[pos + 1] = a1.toByte(); c1 = b1
						a2 = (out[pos + 2].toInt() + paethPredictor(a2, b2, c2)) and 0xFF; out[pos + 2] = a2.toByte(); c2 = b2
						a3 = (out[pos + 3].toInt() + paethPredictor(a3, b3, c3)) and 0xFF; out[pos + 3] = a3.toByte(); c3 = b3
						pos += 4
						prev += 4
					}
				} else {
					var a0 = out[rowStart].toInt()
					var a1 = out[rowStart + 1].toInt()
					var a2 = out[rowStart + 2].toInt()
					var a3 = out[rowStart + 3].toInt()
					var pos = rowStart + 4
					while (pos < rowEnd) {
						a0 += out[pos].toInt(); out[pos] = a0.toByte()
						a1 += out[pos + 1].toInt(); out[pos + 1] = a1.toByte()
						a2 += out[pos + 2].toInt(); out[pos + 2] = a2.toByte()
						a3 += out[pos + 3].toInt(); out[pos + 3] = a3.toByte()
						pos += 4
					}
				}
			}
			else -> return false
		}
		return true
	}

	private fun unfilterRgbRow(row: ByteArray, prev: ByteArray, stride: Int, filterType: Int, hasPrev: Boolean): Boolean {
		when (filterType) {
			FILTER_NONE -> return true
			FILTER_SUB -> {
				var a0 = row[0].toInt()
				var a1 = row[1].toInt()
				var a2 = row[2].toInt()
				var i = 3
				while (i < stride) {
					a0 += row[i].toInt(); row[i] = a0.toByte()
					a1 += row[i + 1].toInt(); row[i + 1] = a1.toByte()
					a2 += row[i + 2].toInt(); row[i + 2] = a2.toByte()
					i += 3
				}
			}
			FILTER_UP -> {
				if (hasPrev) {
					for (i in 0 until stride) row[i] = (row[i] + prev[i]).toByte()
				}
			}
			FILTER_AVERAGE -> {
				if (hasPrev) {
					var a0 = (row[0].toInt() + ((prev[0].toInt() and 0xFF) ushr 1)) and 0xFF; row[0] = a0.toByte()
					var a1 = (row[1].toInt() + ((prev[1].toInt() and 0xFF) ushr 1)) and 0xFF; row[1] = a1.toByte()
					var a2 = (row[2].toInt() + ((prev[2].toInt() and 0xFF) ushr 1)) and 0xFF; row[2] = a2.toByte()
					var i = 3
					while (i < stride) {
						a0 = (row[i].toInt() + ((a0 + (prev[i].toInt() and 0xFF)) ushr 1)) and 0xFF; row[i] = a0.toByte()
						a1 = (row[i + 1].toInt() + ((a1 + (prev[i + 1].toInt() and 0xFF)) ushr 1)) and 0xFF; row[i + 1] = a1.toByte()
						a2 = (row[i + 2].toInt() + ((a2 + (prev[i + 2].toInt() and 0xFF)) ushr 1)) and 0xFF; row[i + 2] = a2.toByte()
						i += 3
					}
				} else {
					var a0 = row[0].toInt() and 0xFF
					var a1 = row[1].toInt() and 0xFF
					var a2 = row[2].toInt() and 0xFF
					var i = 3
					while (i < stride) {
						a0 = (row[i].toInt() + (a0 ushr 1)) and 0xFF; row[i] = a0.toByte()
						a1 = (row[i + 1].toInt() + (a1 ushr 1)) and 0xFF; row[i + 1] = a1.toByte()
						a2 = (row[i + 2].toInt() + (a2 ushr 1)) and 0xFF; row[i + 2] = a2.toByte()
						i += 3
					}
				}
			}
			FILTER_PAETH -> {
				if (hasPrev) {
					var c0 = prev[0].toInt() and 0xFF
					var c1 = prev[1].toInt() and 0xFF
					var c2 = prev[2].toInt() and 0xFF
					var a0 = (row[0].toInt() + c0) and 0xFF; row[0] = a0.toByte()
					var a1 = (row[1].toInt() + c1) and 0xFF; row[1] = a1.toByte()
					var a2 = (row[2].toInt() + c2) and 0xFF; row[2] = a2.toByte()
					var i = 3
					while (i < stride) {
						val b0 = prev[i].toInt() and 0xFF
						val b1 = prev[i + 1].toInt() and 0xFF
						val b2 = prev[i + 2].toInt() and 0xFF
						a0 = (row[i].toInt() + paethPredictor(a0, b0, c0)) and 0xFF; row[i] = a0.toByte(); c0 = b0
						a1 = (row[i + 1].toInt() + paethPredictor(a1, b1, c1)) and 0xFF; row[i + 1] = a1.toByte(); c1 = b1
						a2 = (row[i + 2].toInt() + paethPredictor(a2, b2, c2)) and 0xFF; row[i + 2] = a2.toByte(); c2 = b2
						i += 3
					}
				} else {
					var a0 = row[0].toInt()
					var a1 = row[1].toInt()
					var a2 = row[2].toInt()
					var i = 3
					while (i < stride) {
						a0 += row[i].toInt(); row[i] = a0.toByte()
						a1 += row[i + 1].toInt(); row[i + 1] = a1.toByte()
						a2 += row[i + 2].toInt(); row[i + 2] = a2.toByte()
						i += 3
					}
				}
			}
			else -> return false
		}
		return true
	}

	/** The IHDR fields the decoder needs. */
	private class PngHeader(
		val width: Int,
		val height: Int,
		val bitDepth: Int,
		val colorType: Int,
		val interlace: Int,
	)

	/**
	 * Parses the 13-byte IHDR data (PNG spec §11.2.2).
	 *
	 * @param ByteArray data The IHDR chunk data.
	 * @return PngHeader The parsed header, validated for a supported color-type/bit-depth pairing.
	 */
	private fun parseHeader(data: ByteArray): PngHeader {
		require(data.size >= 13) { "PNG IHDR too short" }
		val width = readU32BE(data, 0).toInt()
		val height = readU32BE(data, 4).toInt()
		val bitDepth = data[8].toInt() and 0xFF
		val colorType = data[9].toInt() and 0xFF
		val interlace = data[12].toInt() and 0xFF
		require(width > 0 && height > 0) { "PNG has non-positive dimensions ${width}x$height" }
		// IHDR allows dimensions up to 2^31-1 each, whose product overflows the Int sizing the RGBA
		// buffer; reject rather than wrap to a negative (or plausible-but-wrong) allocation.
		require(width.toLong() * height * 4 <= Int.MAX_VALUE) { "PNG is too large to decode: ${width}x$height" }
		require(colorType == COLOR_GRAYSCALE || colorType == COLOR_RGB || colorType == COLOR_PALETTE || colorType == COLOR_GRAYSCALE_ALPHA || colorType == COLOR_RGBA) {
			"unsupported PNG color type $colorType"
		}
		require(interlace == 0 || interlace == 1) { "unsupported PNG interlace method $interlace" }
		return PngHeader(width, height, bitDepth, colorType, interlace)
	}

	/** Channels stored per pixel for a color type (palette and grayscale store one sample). */
	private fun channelCount(colorType: Int): Int =
		when (colorType) {
			COLOR_GRAYSCALE, COLOR_PALETTE -> 1
			COLOR_GRAYSCALE_ALPHA -> 2
			COLOR_RGB -> 3
			COLOR_RGBA -> 4
			else -> throw IllegalArgumentException("unsupported PNG color type $colorType")
		}

	/**
	 * The number of pixels a reduced Adam7 pass spans along one axis (PNG spec §8.2).
	 *
	 * @param Int total The full image extent (width or height).
	 * @param Int start The pass origin on this axis.
	 * @param Int step  The pass step on this axis.
	 * @return Int The count of samples this pass contributes on this axis (0 if the pass is empty).
	 */
	private fun passExtent(total: Int, start: Int, step: Int): Int =
		if (total <= start) {
			0
		} else {
			(total - start + step - 1) / step
		}

	/**
	 * The exact size of the decompressed IDAT stream, derived from IHDR alone.
	 *
	 * PNG does not record this anywhere, but it is fully determined: every scanline is one filter-type
	 * byte plus its packed samples, summed over the seven Adam7 passes when interlaced.  Computing it
	 * gives the inflate a real bound, so a corrupt or deliberately-bomb IDAT stops at the size the
	 * header promised instead of expanding until the process dies.
	 *
	 * @param PngHeader header  The parsed IHDR.
	 * @param Int bitsPerPixel  Channels times bit depth.
	 * @return Int The decompressed byte count.
	 */
	private fun expectedRawSize(header: PngHeader, bitsPerPixel: Int): Int {
		if (header.interlace != 1) {
			return scanlinesSize(header.width, header.height, bitsPerPixel)
		}
		var total = 0L
		for (pass in ADAM7_PASSES) {
			val passWidth = passExtent(header.width, pass[0], pass[2])
			val passHeight = passExtent(header.height, pass[1], pass[3])
			if (passWidth == 0 || passHeight == 0) {
				continue
			}
			total += scanlinesSize(passWidth, passHeight, bitsPerPixel).toLong()
		}
		return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
	}

	/**
	 * The decompressed size of [rows] scanlines of [columns] pixels: a filter-type byte plus the row's
	 * packed samples, each.
	 *
	 * @param Int columns      Pixels per row.
	 * @param Int rows         Number of rows.
	 * @param Int bitsPerPixel Channels times bit depth.
	 * @return Int The byte count.
	 */
	private fun scanlinesSize(columns: Int, rows: Int, bitsPerPixel: Int): Int =
		(rows.toLong() * (1L + (columns.toLong() * bitsPerPixel + 7) / 8)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

	/**
	 * Decodes one filtered sub-image (the whole image when non-interlaced, one Adam7 pass otherwise)
	 * from [raw] starting at [startOffset], scattering its pixels into [rgba] at their interlaced
	 * positions.
	 *
	 * @param ByteArray raw       The inflated, still-filtered scanline bytes.
	 * @param Int startOffset      Offset in [raw] of this sub-image's first filter byte.
	 * @param ByteArray rgba       The destination full-image RGBA buffer.
	 * @param PngHeader header      The IHDR parameters.
	 * @param ByteArray? palette    The PLTE bytes (3 per entry), or null.
	 * @param ByteArray? transparency The tRNS bytes, or null.
	 * @param Int channels          Samples per pixel.
	 * @param Int bitsPerPixel      channels * bitDepth.
	 * @param Int passWidth         Pixels per row in this sub-image.
	 * @param Int passHeight        Rows in this sub-image.
	 * @param Int startColumn       Adam7 column origin (0 for the full image).
	 * @param Int startRow          Adam7 row origin (0 for the full image).
	 * @param Int columnStep        Adam7 column step (1 for the full image).
	 * @param Int rowStep           Adam7 row step (1 for the full image).
	 * @return Int The offset in [raw] just past this sub-image.
	 */
	private fun decodePass(
		raw: ByteArray,
		startOffset: Int,
		rgba: ByteArray,
		header: PngHeader,
		palette: ByteArray?,
		transparency: ByteArray?,
		channels: Int,
		bitsPerPixel: Int,
		passWidth: Int,
		passHeight: Int,
		startColumn: Int,
		startRow: Int,
		columnStep: Int,
		rowStep: Int,
	): Int {
		val bytesPerPixel = maxOf(1, (bitsPerPixel + 7) / 8)
		val rowBytes = (bitsPerPixel * passWidth + 7) / 8
		var cursor = startOffset
		var previous = ByteArray(rowBytes)
		var current = ByteArray(rowBytes)
		for (rowIndex in 0 until passHeight) {
			val filterType = if (cursor < raw.size) raw[cursor].toInt() and 0xFF else FILTER_NONE
			cursor++
			val available = maxOf(0, minOf(rowBytes, raw.size - cursor))
			if (available > 0) {
				raw.copyInto(current, 0, cursor, cursor + available)
			}
			if (available < rowBytes) {
				current.fill(0, available, rowBytes)
			}
			cursor += rowBytes

			unfilterScanline(filterType, current, previous, bytesPerPixel)

			val imageY = startRow + rowIndex * rowStep
			if (columnStep == 1 && header.bitDepth == 8 && header.colorType == COLOR_RGBA) {
				// 8-bit RGBA rows are already the output's layout (the common case, and every atlas page).
				current.copyInto(rgba, (imageY * header.width + startColumn) * 4, 0, passWidth * 4)
			} else for (columnIndex in 0 until passWidth) {
				val imageX = startColumn + columnIndex * columnStep
				val destination = (imageY * header.width + imageX) * 4
				writePixel(current, columnIndex, header, channels, palette, transparency, rgba, destination)
			}

			val swap = previous
			previous = current
			current = swap
		}
		return cursor
	}

	/**
	 * Extracts pixel [pixelIndex] from a reconstructed scanline and writes its straight-alpha RGBA8888
	 * to [rgba] at [destination], normalising bit depth, expanding palette, and applying tRNS.
	 *
	 * @param ByteArray scanline    The reconstructed row bytes.
	 * @param Int pixelIndex        The pixel within the row.
	 * @param PngHeader header       The IHDR parameters.
	 * @param Int channels           Samples per pixel.
	 * @param ByteArray? palette      The PLTE bytes, or null.
	 * @param ByteArray? transparency The tRNS bytes, or null.
	 * @param ByteArray rgba          The destination RGBA buffer.
	 * @param Int destination         The byte offset in [rgba] for this pixel.
	 */
	private fun writePixel(
		scanline: ByteArray,
		pixelIndex: Int,
		header: PngHeader,
		channels: Int,
		palette: ByteArray?,
		transparency: ByteArray?,
		rgba: ByteArray,
		destination: Int,
	) {
		when (header.colorType) {
			COLOR_GRAYSCALE -> {
				val rawGray = rawSample(scanline, pixelIndex, 0, channels, header.bitDepth)
				val gray = scaleToByte(rawGray, header.bitDepth)
				rgba[destination] = gray
				rgba[destination + 1] = gray
				rgba[destination + 2] = gray
				rgba[destination + 3] = if (transparency != null && transparency.size >= 2 && rawGray == readU16(transparency, 0)) 0 else OPAQUE
			}

			COLOR_RGB -> {
				val rawRed = rawSample(scanline, pixelIndex, 0, channels, header.bitDepth)
				val rawGreen = rawSample(scanline, pixelIndex, 1, channels, header.bitDepth)
				val rawBlue = rawSample(scanline, pixelIndex, 2, channels, header.bitDepth)
				rgba[destination] = scaleToByte(rawRed, header.bitDepth)
				rgba[destination + 1] = scaleToByte(rawGreen, header.bitDepth)
				rgba[destination + 2] = scaleToByte(rawBlue, header.bitDepth)
				val transparent =
					transparency != null &&
						transparency.size >= 6 &&
						rawRed == readU16(transparency, 0) &&
						rawGreen == readU16(transparency, 2) &&
						rawBlue == readU16(transparency, 4)
				rgba[destination + 3] = if (transparent) 0 else OPAQUE
			}

			COLOR_PALETTE -> {
				val index = rawSample(scanline, pixelIndex, 0, channels, header.bitDepth)
				val paletteOffset = index * 3
				if (palette != null && paletteOffset + 2 < palette.size) {
					rgba[destination] = palette[paletteOffset]
					rgba[destination + 1] = palette[paletteOffset + 1]
					rgba[destination + 2] = palette[paletteOffset + 2]
				}
				// PNG spec §11.3.2.1 tRNS for palette: one alpha byte per entry; unlisted entries are opaque.
				rgba[destination + 3] = if (transparency != null && index < transparency.size) transparency[index] else OPAQUE
			}

			COLOR_GRAYSCALE_ALPHA -> {
				val gray = scaleToByte(rawSample(scanline, pixelIndex, 0, channels, header.bitDepth), header.bitDepth)
				val alpha = scaleToByte(rawSample(scanline, pixelIndex, 1, channels, header.bitDepth), header.bitDepth)
				rgba[destination] = gray
				rgba[destination + 1] = gray
				rgba[destination + 2] = gray
				rgba[destination + 3] = alpha
			}

			COLOR_RGBA -> {
				rgba[destination] = scaleToByte(rawSample(scanline, pixelIndex, 0, channels, header.bitDepth), header.bitDepth)
				rgba[destination + 1] = scaleToByte(rawSample(scanline, pixelIndex, 1, channels, header.bitDepth), header.bitDepth)
				rgba[destination + 2] = scaleToByte(rawSample(scanline, pixelIndex, 2, channels, header.bitDepth), header.bitDepth)
				rgba[destination + 3] = scaleToByte(rawSample(scanline, pixelIndex, 3, channels, header.bitDepth), header.bitDepth)
			}
		}
	}

	/**
	 * Reads one raw channel sample from a reconstructed scanline, in the native bit-depth range.
	 *
	 * @param ByteArray scanline The reconstructed row bytes.
	 * @param Int pixelIndex     The pixel within the row.
	 * @param Int channelIndex   The channel within the pixel.
	 * @param Int channels       Samples per pixel.
	 * @param Int bitDepth       Bits per sample (1/2/4/8/16).
	 * @return Int The raw sample value (0..2^bitDepth - 1).
	 */
	private fun rawSample(scanline: ByteArray, pixelIndex: Int, channelIndex: Int, channels: Int, bitDepth: Int): Int {
		return when (bitDepth) {
			8 -> {
				val offset = pixelIndex * channels + channelIndex
				if (offset < scanline.size) scanline[offset].toInt() and 0xFF else 0
			}

			16 -> {
				val offset = (pixelIndex * channels + channelIndex) * 2
				if (offset + 1 < scanline.size) {
					((scanline[offset].toInt() and 0xFF) shl 8) or (scanline[offset + 1].toInt() and 0xFF)
				} else {
					0
				}
			}

			else -> {
				// Sub-byte samples (1/2/4 bit) occur only for grayscale/palette (one channel), MSB first.
				val bitIndex = pixelIndex * bitDepth
				val byteIndex = bitIndex ushr 3
				if (byteIndex >= scanline.size) {
					return 0
				}
				val shift = 8 - bitDepth - (bitIndex and 7)
				val mask = (1 shl bitDepth) - 1
				(scanline[byteIndex].toInt() ushr shift) and mask
			}
		}
	}

	/**
	 * Scales a raw sample in [0, 2^bitDepth - 1] to an 8-bit byte.  16-bit keeps the high byte
	 * (roadmap invariant #6 down-conversion); sub-8-bit scales up to fill 0..255; 8-bit passes through.
	 *
	 * @param Int sample   The raw sample value.
	 * @param Int bitDepth Bits per sample.
	 * @return Byte The 8-bit value.
	 */
	private fun scaleToByte(sample: Int, bitDepth: Int): Byte =
		when (bitDepth) {
			16 -> (sample ushr 8).toByte()
			8 -> sample.toByte()
			else -> {
				val maxValue = (1 shl bitDepth) - 1
				((sample * 255 + maxValue / 2) / maxValue).toByte()
			}
		}

	/**
	 * Reads a big-endian unsigned 16-bit value (tRNS stores each key sample this way).
	 *
	 * @param ByteArray bytes The buffer.
	 * @param Int at          Offset of the most-significant byte.
	 * @return Int The value in 0..65535.
	 */
	private fun readU16(bytes: ByteArray, at: Int): Int =
		((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
}