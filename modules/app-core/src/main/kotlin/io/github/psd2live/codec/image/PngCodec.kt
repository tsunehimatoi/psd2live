/** Thin app-core RasterCodec adapter delegating PNG read/write to the shared MIT PngBinaryCodec. */
package io.github.psd2live.codec.image

import io.github.psd2live.codec.FileKind
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.format.compile.codec.PngBinaryCodec

public object PngCodec : RasterCodec {
	override val kind: FileKind = FileKind.Png

	override fun matches(candidateBytes: ByteArray): Boolean = PngBinaryCodec.matches(candidateBytes)

	override fun read(bytes: ByteArray): RasterImage {
		val decoded = PngBinaryCodec.read(bytes)
		return RasterImage(decoded.width, decoded.height, decoded.rgba)
	}

	override fun write(model: RasterImage): ByteArray = write(model, compressionLevel = -1)

	public fun write(model: RasterImage, compressionLevel: Int): ByteArray =
		PngBinaryCodec.write(model.width, model.height, model.rgba, compressionLevel)
}
