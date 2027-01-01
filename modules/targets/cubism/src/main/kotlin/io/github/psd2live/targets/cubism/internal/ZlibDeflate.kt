/** Zlib/raw-DEFLATE inflate and deflate helpers plus a thin CRC-32 wrapper over java.util.zip. */
package io.github.psd2live.targets.cubism.internal

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

private const val DEFAULT_COMPRESSION_LEVEL = -1
private val DUMMY_ZERO = byteArrayOf(0)

internal fun inflateZlib(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	inflate(source, sourceOffset, sourceLength, maximumSize, rawDeflate = false)

internal fun inflateRawDeflate(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	inflate(source, sourceOffset, sourceLength, maximumSize, rawDeflate = true)

internal fun deflateZlib(source: ByteArray, level: Int = DEFAULT_COMPRESSION_LEVEL): ByteArray =
	deflate(source, level, rawDeflate = false)

internal fun deflateRawDeflate(source: ByteArray, level: Int): ByteArray = deflate(source, level, rawDeflate = true)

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

internal class Crc32 {
	private val crc = CRC32()

	fun update(bytes: ByteArray) {
		crc.update(bytes)
	}

	fun update(bytes: ByteArray, offset: Int, length: Int) {
		crc.update(bytes, offset, length)
	}

	val value: Long
		get() = crc.value
}
