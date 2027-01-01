/** Shared zlib and raw DEFLATE inflate/deflate wrappers for raster and container codecs. */
package io.github.psd2live.codec.binary

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/*
 * DEFLATE for the raster codecs and the CMO3 CAFF container.
 *
 * Two framings, because the callers need both:
 *   - zlib (RFC 1950: 2-byte header + deflate + Adler-32) — PNG IDAT, TIFF Deflate, PSD ZIP
 *     channels, CLIP tiles.
 *   - raw deflate (no wrapper; zlib's windowBits = -15) — the payload of a ZIP entry, which is what
 *     the CAFF codec frames for CMO3's compressed blobs.
 */

/** Asks zlib for its default (level 6), matching java.util.zip's DEFAULT_COMPRESSION. */
private const val DEFAULT_COMPRESSION_LEVEL = -1

/**
 * Inflates the zlib stream at [sourceOffset] into its decompressed bytes.
 *
 * A stream that ends cleanly may be shorter than [maximumSize]. A corrupt stream throws rather than
 * returning a prefix that later decoders would treat as a finished image.
 *
 * @param ByteArray source  The buffer holding the zlib stream.
 * @param Int sourceOffset  Offset of the stream's first byte.
 * @param Int sourceLength  Compressed byte count.
 * @param Int maximumSize   An upper bound on the output, so a malformed stream cannot inflate without
 *                          limit; pass the decompressed size the container states.
 * @return ByteArray The inflated bytes.
 */
fun inflateZlib(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	inflate(source, sourceOffset, sourceLength, maximumSize, rawDeflate = false)

/**
 * Inflates a raw (unwrapped) deflate stream — the payload of a ZIP entry.
 *
 * @param ByteArray source  The buffer holding the deflate stream.
 * @param Int sourceOffset  Offset of the stream's first byte.
 * @param Int sourceLength  Compressed byte count.
 * @param Int maximumSize   An upper bound on the output.
 * @return ByteArray The inflated bytes.
 */
fun inflateRawDeflate(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	inflate(source, sourceOffset, sourceLength, maximumSize, rawDeflate = true)

/**
 * Compresses [source] to a zlib stream at the default compression level.
 *
 * @param ByteArray source The raw bytes to compress.
 * @return ByteArray The zlib-wrapped deflate stream.
 */
fun deflateZlib(source: ByteArray, level: Int = DEFAULT_COMPRESSION_LEVEL): ByteArray =
	deflate(source, level, rawDeflate = false)

/**
 * Compresses [source] to a raw (unwrapped) deflate stream, for embedding as a ZIP entry's payload.
 *
 * @param ByteArray source The raw bytes to compress.
 * @param Int level        The DEFLATE level (0..9).
 * @return ByteArray The raw deflate stream.
 */
fun deflateRawDeflate(source: ByteArray, level: Int): ByteArray = deflate(source, level, rawDeflate = true)

/**
 * The shared inflate path.
 *
 * @param ByteArray source   The buffer holding the stream.
 * @param Int sourceOffset   Offset of the stream's first byte.
 * @param Int sourceLength   Compressed byte count.
 * @param Int maximumSize    Upper bound on the output.
 * @param Boolean rawDeflate True for an unwrapped stream (windowBits -15), false for zlib framing.
 * @return ByteArray The inflated bytes, up to [maximumSize].
 */
private fun inflate(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int, rawDeflate: Boolean): ByteArray {
	if (sourceLength <= 0 || sourceOffset >= source.size || maximumSize <= 0) {
		return ByteArray(0)
	}
	val available = minOf(sourceLength, source.size - sourceOffset)
	val inflater = Inflater(rawDeflate)
	try {
		inflater.setInput(source, sourceOffset, available)
		var dummyFed = false
		val chunk = ByteArray(minOf(maximumSize, 65_536))
		val out = ByteArrayOutputStream(minOf(maximumSize, maxOf(available * 2, 4096)))
		var total = 0
		while (total < maximumSize && !inflater.finished()) {
			val n = inflater.inflate(chunk, 0, minOf(chunk.size, maximumSize - total))
			if (n > 0) {
				out.write(chunk, 0, n)
				total += n
			} else if (inflater.finished()) {
				break
			} else if (inflater.needsDictionary()) {
				throw IllegalArgumentException("compressed stream requires preset dictionary")
			} else if (inflater.needsInput()) {
				if (rawDeflate && !dummyFed) {
					dummyFed = true
					inflater.setInput(DUMMY_ZERO)
				} else {
					throw IllegalArgumentException("compressed stream is truncated or corrupt")
				}
			}
		}
		return out.toByteArray()
	} catch (failure: DataFormatException) {
		throw IllegalArgumentException("compressed stream is truncated or corrupt", failure)
	} finally {
		inflater.end()
	}
}

private val DUMMY_ZERO = byteArrayOf(0)

/**
 * The shared deflate path.
 *
 * @param ByteArray source   The raw bytes to compress.
 * @param Int level          The DEFLATE level.
 * @param Boolean rawDeflate True to omit the zlib wrapper.
 * @return ByteArray The compressed stream.
 */
private fun deflate(source: ByteArray, level: Int, rawDeflate: Boolean): ByteArray {
	val deflater = Deflater(level, rawDeflate)
	try {
		deflater.setInput(source)
		deflater.finish()
		val out = ByteArrayOutputStream(maxOf(source.size / 3, 256))
		val buf = ByteArray(65_536)
		while (!deflater.finished()) {
			val n = deflater.deflate(buf)
			if (n > 0) out.write(buf, 0, n)
		}
		return out.toByteArray()
	} finally {
		deflater.end()
	}
}