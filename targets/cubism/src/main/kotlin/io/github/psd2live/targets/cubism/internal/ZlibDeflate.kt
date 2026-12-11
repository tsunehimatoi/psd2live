package io.github.psd2live.targets.cubism.internal

import okio.Buffer
import okio.Deflater
import okio.DeflaterSink
import okio.IOException
import okio.Inflater
import okio.InflaterSource
import okio.buffer

private const val DEFAULT_COMPRESSION_LEVEL = -1

internal fun inflateZlib(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	inflate(source, sourceOffset, sourceLength, maximumSize, rawDeflate = false)

internal fun inflateRawDeflate(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	inflate(source, sourceOffset, sourceLength, maximumSize, rawDeflate = true)

internal fun deflateZlib(source: ByteArray): ByteArray = deflate(source, DEFAULT_COMPRESSION_LEVEL, rawDeflate = false)

internal fun deflateRawDeflate(source: ByteArray, level: Int): ByteArray = deflate(source, level, rawDeflate = true)

private fun inflate(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int, rawDeflate: Boolean): ByteArray {
	if (sourceLength <= 0 || sourceOffset >= source.size || maximumSize <= 0) {
		return ByteArray(0)
	}
	val available = minOf(sourceLength, source.size - sourceOffset)
	val compressed = Buffer().write(source, sourceOffset, available)
	if (rawDeflate) {
		compressed.writeByte(0)
	}
	val inflated = Buffer()
	val inflaterSource = InflaterSource(compressed, Inflater(rawDeflate))
	try {
		while (inflated.size < maximumSize) {
			if (inflaterSource.read(inflated, maximumSize - inflated.size) == -1L) {
				break
			}
		}
	} catch (failure: IOException) {
		throw IllegalArgumentException("compressed stream is truncated or corrupt", failure)
	} finally {
		try {
			inflaterSource.close()
		} catch (_: IOException) {
		}
	}
	return inflated.readByteArray()
}

private fun deflate(source: ByteArray, level: Int, rawDeflate: Boolean): ByteArray {
	val deflated = Buffer()
	val sink = DeflaterSink(deflated, Deflater(level, rawDeflate)).buffer()
	sink.write(source)
	sink.close()
	return deflated.readByteArray()
}

private val CRC32_TABLE: IntArray =
	IntArray(256) { tableIndex ->
		var remainder = tableIndex
		repeat(8) {
			remainder =
				if ((remainder and 1) != 0) {
					(remainder ushr 1) xor 0xEDB88320.toInt()
				} else {
					remainder ushr 1
				}
		}
		remainder
	}

internal class Crc32 {
	private var remainder = -1

	fun update(bytes: ByteArray) {
		var running = remainder
		for (byteValue in bytes) {
			running = CRC32_TABLE[(running xor byteValue.toInt()) and 0xFF] xor (running ushr 8)
		}
		remainder = running
	}

	val value: Long
		get() = remainder.inv().toLong() and 0xFFFFFFFFL
}
