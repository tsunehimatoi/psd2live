/** Thin Cubism wrapper delegating PNG read/write to the shared MIT PngBinaryCodec. */
package io.github.psd2live.targets.cubism.internal

import io.github.psd2live.format.compile.codec.PngBinaryCodec
import java.util.zip.Deflater

internal object PngCodec {
	fun matches(candidateBytes: ByteArray): Boolean = PngBinaryCodec.matches(candidateBytes)

	fun read(bytes: ByteArray): RasterImage {
		val decoded = PngBinaryCodec.read(bytes)
		return RasterImage(decoded.width, decoded.height, decoded.rgba)
	}

	fun write(model: RasterImage, compressionLevel: Int = Deflater.BEST_SPEED): ByteArray =
		PngBinaryCodec.write(model.width, model.height, model.rgba, compressionLevel)
}
