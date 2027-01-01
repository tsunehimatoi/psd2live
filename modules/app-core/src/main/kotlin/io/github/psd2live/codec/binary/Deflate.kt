/** Thin delegate re-exporting zlib and raw DEFLATE wrappers from the shared MIT codec module. */
package io.github.psd2live.codec.binary

import io.github.psd2live.format.compile.codec.deflateRawDeflate as sharedDeflateRawDeflate
import io.github.psd2live.format.compile.codec.deflateZlib as sharedDeflateZlib
import io.github.psd2live.format.compile.codec.inflateRawDeflate as sharedInflateRawDeflate
import io.github.psd2live.format.compile.codec.inflateZlib as sharedInflateZlib

private const val DEFAULT_COMPRESSION_LEVEL = -1

fun inflateZlib(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	sharedInflateZlib(source, sourceOffset, sourceLength, maximumSize)

fun inflateRawDeflate(source: ByteArray, sourceOffset: Int, sourceLength: Int, maximumSize: Int): ByteArray =
	sharedInflateRawDeflate(source, sourceOffset, sourceLength, maximumSize)

fun deflateZlib(source: ByteArray, level: Int = DEFAULT_COMPRESSION_LEVEL): ByteArray =
	sharedDeflateZlib(source, level)

fun deflateRawDeflate(source: ByteArray, level: Int): ByteArray =
	sharedDeflateRawDeflate(source, level)
