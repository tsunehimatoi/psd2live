/** Thin delegate re-exporting zlib/raw-DEFLATE and CRC-32 helpers from the shared MIT codec module. */
package io.github.psd2live.targets.cubism.internal

import io.github.psd2live.format.compile.codec.Crc32 as SharedCrc32
import io.github.psd2live.format.compile.codec.deflateRawDeflate as sharedDeflateRawDeflate
import io.github.psd2live.format.compile.codec.deflateZlib as sharedDeflateZlib
import io.github.psd2live.format.compile.codec.inflateRawDeflate as sharedInflateRawDeflate
import io.github.psd2live.format.compile.codec.inflateZlib as sharedInflateZlib

private const val DEFAULT_COMPRESSION_LEVEL = -1

internal fun inflateZlib(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	sharedInflateZlib(source, sourceOffset, sourceLength, maximumSize)

internal fun inflateRawDeflate(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	sharedInflateRawDeflate(source, sourceOffset, sourceLength, maximumSize)

internal fun deflateZlib(source: ByteArray, level: Int = DEFAULT_COMPRESSION_LEVEL): ByteArray =
	sharedDeflateZlib(source, level)

internal fun deflateRawDeflate(source: ByteArray, level: Int): ByteArray =
	sharedDeflateRawDeflate(source, level)

internal typealias Crc32 = SharedCrc32
