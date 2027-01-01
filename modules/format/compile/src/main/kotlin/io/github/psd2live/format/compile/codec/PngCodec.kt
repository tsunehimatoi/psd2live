/** Pure-Kotlin MIT PNG reader and writer supporting all color types, bit depths, tRNS, Adam7 interlace, and fast 8-bit streaming decode. */
package io.github.psd2live.format.compile.codec

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Straight-alpha RGBA8888 decoded PNG pixel buffer, top row first. */
public class PngPixels(
	public val width: Int,
	public val height: Int,
	public val rgba: ByteArray,
)

/**
 * Pure-Kotlin PNG binary codec, read and write, with zero external dependencies beyond the JDK.
 * Decodes every PNG color type (grayscale, RGB, palette, grayscale+alpha, RGBA) at bit depths
 * 1/2/4/8/16 including tRNS transparency and Adam7 interlace. Encodes 8-bit non-interlaced RGBA.
 */
public object PngBinaryCodec {
	private const val COLOR_GRAYSCALE: Int = 0
	private const val COLOR_RGB: Int = 2
	private const val COLOR_PALETTE: Int = 3
	private const val COLOR_GRAYSCALE_ALPHA: Int = 4
	private const val COLOR_RGBA: Int = 6
	private const val OPAQUE: Byte = 0xFF.toByte()

	/** Fixed 8-byte PNG datastream signature (PNG spec §5.2). */
	public val PNG_SIGNATURE: ByteArray =
		byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

	private val IHDR_BYTES: ByteArray = byteArrayOf('I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte())
	private val IDAT_BYTES: ByteArray = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte())
	private val IEND_BYTES: ByteArray = byteArrayOf('I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte())
	private val EMPTY_BYTES: ByteArray = ByteArray(0)

	private val ADAM7_PASSES: Array<IntArray> =
		arrayOf(
			intArrayOf(0, 0, 8, 8),
			intArrayOf(4, 0, 8, 8),
			intArrayOf(0, 4, 4, 8),
			intArrayOf(2, 0, 4, 4),
			intArrayOf(0, 2, 2, 4),
			intArrayOf(1, 0, 2, 2),
			intArrayOf(0, 1, 1, 2),
		)

	/** True if [candidateBytes] opens with the 8-byte PNG signature. */
	public fun matches(candidateBytes: ByteArray): Boolean {
		if (candidateBytes.size < PNG_SIGNATURE.size) {
			return false
		}
		for (i in PNG_SIGNATURE.indices) {
			if (candidateBytes[i] != PNG_SIGNATURE[i]) {
				return false
			}
		}
		return true
	}

	/** Reads an unsigned big-endian 32-bit integer as a [Long]. */
	public fun readU32BE(bytes: ByteArray, at: Int): Long =
		((bytes[at].toLong() and 0xFF) shl 24) or
			((bytes[at + 1].toLong() and 0xFF) shl 16) or
			((bytes[at + 2].toLong() and 0xFF) shl 8) or
			(bytes[at + 3].toLong() and 0xFF)

	/** CRC-32 over a chunk's 4-byte type followed by its data bytes (PNG spec §5.3). */
	public fun crc32Of(type: ByteArray, data: ByteArray): Long {
		val crc = CRC32()
		crc.update(type)
		crc.update(data)
		return crc.value
	}

	/** Decodes a PNG into straight-alpha RGBA8888 [PngPixels], top row first. */
	public fun read(bytes: ByteArray): PngPixels {
		readFast8BitRgba(bytes)?.let { return it }
		val chunks = readChunks(bytes)
		val ihdrChunk = chunks.firstOrNull { it.type == "IHDR" } ?: throw IllegalArgumentException("PNG has no IHDR")
		val header = parseHeader(ihdrChunk.data)

		val palette = chunks.firstOrNull { it.type == "PLTE" }?.data
		val transparency = chunks.firstOrNull { it.type == "tRNS" }?.data

		val idatStream = ByteArrayOutputStream()
		for (chunk in chunks) {
			if (chunk.type == "IDAT") {
				idatStream.write(chunk.data)
			}
		}
		val idatBytes = idatStream.toByteArray()
		val channels = channelCount(header.colorType)
		val bitsPerPixel = channels * header.bitDepth
		val raw = inflateZlib(idatBytes, 0, idatBytes.size, expectedRawSize(header, bitsPerPixel))

		val rgba = ByteArray(header.width * header.height * 4)
		if (header.interlace == 1) {
			var cursor = 0
			for (pass in ADAM7_PASSES) {
				val passWidth = passExtent(header.width, pass[0], pass[2])
				val passHeight = passExtent(header.height, pass[1], pass[3])
				if (passWidth == 0 || passHeight == 0) {
					continue
				}
				cursor = decodePass(
					raw, cursor, rgba, header, palette, transparency,
					channels, bitsPerPixel, passWidth, passHeight,
					pass[0], pass[1], pass[2], pass[3],
				)
			}
		} else {
			decodePass(raw, 0, rgba, header, palette, transparency, channels, bitsPerPixel, header.width, header.height, 0, 0, 1, 1)
		}
		return PngPixels(header.width, header.height, rgba)
	}

	/**
	 * Streaming fast path for 8-bit non-interlaced RGB/RGBA PNGs without `tRNS`. Verifies every
	 * chunk CRC-32, inflates IDAT in 64 KB chunks, and unfilters directly into the destination RGBA
	 * buffer. Returns null to fall back to [read].
	 */
	public fun readFast8BitRgba(
		bytes: ByteArray,
		expectedWidth: Int = -1,
		expectedHeight: Int = -1,
	): PngPixels? {
		if (!matches(bytes)) return null
		var cursor = PNG_SIGNATURE.size
		var width = 0
		var height = 0
		var colorType = 0
		var hasIhdr = false
		val idatRanges = ArrayList<IntArray>(4)
		val crc = CRC32()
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
			val b0 = bytes[typeStart]
			val b1 = bytes[typeStart + 1]
			val b2 = bytes[typeStart + 2]
			val b3 = bytes[typeStart + 3]
			if (b0 == 'I'.code.toByte() && b1 == 'H'.code.toByte() && b2 == 'D'.code.toByte() && b3 == 'R'.code.toByte()) {
				if (length < 13) return null
				width = readU32BE(bytes, dataStart).toInt()
				height = readU32BE(bytes, dataStart + 4).toInt()
				val bitDepth = bytes[dataStart + 8].toInt() and 0xFF
				colorType = bytes[dataStart + 9].toInt() and 0xFF
				val compression = bytes[dataStart + 10].toInt() and 0xFF
				val filter = bytes[dataStart + 11].toInt() and 0xFF
				val interlace = bytes[dataStart + 12].toInt() and 0xFF
				if (width <= 0 || height <= 0 || width.toLong() * height * 4L > Int.MAX_VALUE) return null
				if (expectedWidth >= 0 && width != expectedWidth) return null
				if (expectedHeight >= 0 && height != expectedHeight) return null
				if (bitDepth != 8 || compression != 0 || filter != 0 || (colorType != COLOR_RGBA && colorType != COLOR_RGB) || interlace != 0) {
					return null
				}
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
					if (!unfilterInPlace(out, rowStart, stride, bpp = 4, filterType = filterType, hasPrev = y > 0)) return null
				}
				return PngPixels(width, height, out)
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
					if (!unfilterRow(row, prev, rgbStride, bpp = 3, filterType = filterType, hasPrev = y > 0)) return null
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
					val swap = prev
					prev = row
					row = swap
				}
				return PngPixels(width, height, out)
			}
		} catch (_: DataFormatException) {
			return null
		} finally {
			inflater.end()
		}
	}

	/** Encodes straight-alpha RGBA8888 pixels as an 8-bit non-interlaced RGBA PNG. */
	public fun write(
		width: Int,
		height: Int,
		rgba: ByteArray,
		compressionLevel: Int = Deflater.BEST_SPEED,
	): ByteArray {
		val rowBytes = width * 4
		val filtered = ByteArray(height * (1 + rowBytes))
		var destination = 0
		var source = 0
		for (rowIndex in 0 until height) {
			filtered[destination++] = FILTER_NONE.toByte()
			rgba.copyInto(filtered, destination, source, source + rowBytes)
			destination += rowBytes
			source += rowBytes
		}
		val idat = deflateZlib(filtered, compressionLevel)
		val ihdr = byteArrayOf(
			(width ushr 24).toByte(), (width ushr 16).toByte(), (width ushr 8).toByte(), width.toByte(),
			(height ushr 24).toByte(), (height ushr 16).toByte(), (height ushr 8).toByte(), height.toByte(),
			8, COLOR_RGBA.toByte(), 0, 0, 0,
		)
		val totalSize = PNG_SIGNATURE.size + (12 + ihdr.size) + (12 + idat.size) + 12
		val out = ByteArray(totalSize)
		var pos = 0
		PNG_SIGNATURE.copyInto(out, pos)
		pos += PNG_SIGNATURE.size
		pos = putChunk(out, pos, IHDR_BYTES, ihdr)
		pos = putChunk(out, pos, IDAT_BYTES, idat)
		putChunk(out, pos, IEND_BYTES, EMPTY_BYTES)
		return out
	}

	private fun putChunk(out: ByteArray, start: Int, typeBytes: ByteArray, data: ByteArray): Int {
		var p = start
		val len = data.size
		out[p++] = (len ushr 24).toByte()
		out[p++] = (len ushr 16).toByte()
		out[p++] = (len ushr 8).toByte()
		out[p++] = len.toByte()
		typeBytes.copyInto(out, p)
		p += 4
		if (len > 0) {
			data.copyInto(out, p)
			p += len
		}
		val crc = crc32Of(typeBytes, data).toInt()
		out[p++] = (crc ushr 24).toByte()
		out[p++] = (crc ushr 16).toByte()
		out[p++] = (crc ushr 8).toByte()
		out[p++] = crc.toByte()
		return p
	}

	private class PngChunk(val type: String, val data: ByteArray)

	private fun readChunks(bytes: ByteArray): List<PngChunk> {
		require(matches(bytes)) { "not a PNG (bad signature)" }
		val chunks = ArrayList<PngChunk>()
		var cursor = PNG_SIGNATURE.size
		while (cursor + 8 <= bytes.size) {
			val length = readU32BE(bytes, cursor).toInt()
			val typeStart = cursor + 4
			val dataStart = cursor + 8
			val dataEnd = dataStart + length
			require(length >= 0 && dataEnd + 4 <= bytes.size) { "truncated PNG chunk at offset $cursor" }

			val typeBytes = bytes.copyOfRange(typeStart, typeStart + 4)
			val data = bytes.copyOfRange(dataStart, dataEnd)
			val storedCrc = readU32BE(bytes, dataEnd)
			val computedCrc = crc32Of(typeBytes, data)
			require(storedCrc == computedCrc) {
				"PNG chunk '${typeBytes.decodeToString()}' CRC mismatch (stored $storedCrc, computed $computedCrc)"
			}

			val type = typeBytes.decodeToString()
			chunks += PngChunk(type, data)
			cursor = dataEnd + 4
			if (type == "IEND") {
				break
			}
		}
		return chunks
	}

	private class PngHeader(
		val width: Int,
		val height: Int,
		val bitDepth: Int,
		val colorType: Int,
		val interlace: Int,
	)

	private fun parseHeader(data: ByteArray): PngHeader {
		require(data.size >= 13) { "PNG IHDR too short" }
		val width = readU32BE(data, 0).toInt()
		val height = readU32BE(data, 4).toInt()
		val bitDepth = data[8].toInt() and 0xFF
		val colorType = data[9].toInt() and 0xFF
		val interlace = data[12].toInt() and 0xFF
		require(width > 0 && height > 0) { "PNG has non-positive dimensions ${width}x$height" }
		require(width.toLong() * height * 4 <= Int.MAX_VALUE) { "PNG is too large to decode: ${width}x$height" }
		require(
			colorType == COLOR_GRAYSCALE ||
				colorType == COLOR_RGB ||
				colorType == COLOR_PALETTE ||
				colorType == COLOR_GRAYSCALE_ALPHA ||
				colorType == COLOR_RGBA,
		) {
			"unsupported PNG color type $colorType"
		}
		require(interlace == 0 || interlace == 1) { "unsupported PNG interlace method $interlace" }
		return PngHeader(width, height, bitDepth, colorType, interlace)
	}

	private fun channelCount(colorType: Int): Int =
		when (colorType) {
			COLOR_GRAYSCALE, COLOR_PALETTE -> 1
			COLOR_GRAYSCALE_ALPHA -> 2
			COLOR_RGB -> 3
			COLOR_RGBA -> 4
			else -> throw IllegalArgumentException("unsupported PNG color type $colorType")
		}

	private fun passExtent(total: Int, start: Int, step: Int): Int =
		if (total <= start) 0 else (total - start + step - 1) / step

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

	private fun scanlinesSize(columns: Int, rows: Int, bitsPerPixel: Int): Int =
		(rows.toLong() * (1L + (columns.toLong() * bitsPerPixel + 7) / 8)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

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
				current.copyInto(rgba, (imageY * header.width + startColumn) * 4, 0, passWidth * 4)
			} else {
				for (columnIndex in 0 until passWidth) {
					val imageX = startColumn + columnIndex * columnStep
					val destination = (imageY * header.width + imageX) * 4
					writePixel(current, columnIndex, header, channels, palette, transparency, rgba, destination)
				}
			}

			val swap = previous
			previous = current
			current = swap
		}
		return cursor
	}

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

	private fun rawSample(scanline: ByteArray, pixelIndex: Int, channelIndex: Int, channels: Int, bitDepth: Int): Int =
		when (bitDepth) {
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
				val bitIndex = pixelIndex * bitDepth
				val byteIndex = bitIndex ushr 3
				if (byteIndex >= scanline.size) {
					0
				} else {
					val shift = 8 - bitDepth - (bitIndex and 7)
					val mask = (1 shl bitDepth) - 1
					(scanline[byteIndex].toInt() ushr shift) and mask
				}
			}
		}

	private fun scaleToByte(sample: Int, bitDepth: Int): Byte =
		when (bitDepth) {
			16 -> (sample ushr 8).toByte()
			8 -> sample.toByte()
			else -> {
				val maxValue = (1 shl bitDepth) - 1
				((sample * 255 + maxValue / 2) / maxValue).toByte()
			}
		}

	private fun readU16(bytes: ByteArray, at: Int): Int =
		((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
}
