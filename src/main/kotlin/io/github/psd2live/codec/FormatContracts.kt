package io.github.psd2live.codec

import io.github.psd2live.codec.image.BmpCodec
import io.github.psd2live.codec.image.JpegReader
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.image.TiffReader
import io.github.psd2live.codec.image.WebPReader
import io.github.psd2live.codec.psd.PsdReader

/**
 * The file families PSD2Live understands, plus the art-source formats it ingests.
 */
sealed interface FileKind {
	/** Conventional file extension without the dot, e.g. `"cmo3"`. */
	val extension: String
	val readable: Boolean
	val writable: Boolean

	data object Uma : FileKind {
		override val extension = "uma"
		override val readable = true
		override val writable = true
	}

	data object Cmo3 : FileKind {
		override val extension = "cmo3"
		override val readable = true
		override val writable = true
	}

	data object Moc3 : FileKind {
		override val extension = "moc3"
		override val readable = true
		override val writable = true
	}

	data object Json : FileKind {
		override val extension = "json"
		override val readable = true
		override val writable = true
	}

	data object Psd : FileKind {
		override val extension = "psd"
		override val readable = true
		override val writable = false
	}

	data object Png : FileKind {
		override val extension = "png"
		override val readable = true
		override val writable = true
	}

	data object Bmp : FileKind {
		override val extension = "bmp"
		override val readable = true
		override val writable = true
	}

	data object Jpeg : FileKind {
		override val extension = "jpg"
		override val readable = true
		override val writable = false
	}

	data object WebP : FileKind {
		override val extension = "webp"
		override val readable = true
		override val writable = false
	}

	data object Tiff : FileKind {
		override val extension = "tiff"
		override val readable = true
		override val writable = false
	}
}

/**
 * A probed format version, the common face over each codec's own version type.
 */
interface FormatVersion {
	/** Short human-readable token naming the version. */
	val label: String

	/** A human-readable support summary for this version. */
	fun describe(): String
}

/**
 * The shared read/write contract for one binary container or raster format.
 */
interface FormatCodec<TModel> {
	/** Which [FileKind] this codec reads and writes. */
	val kind: FileKind

	/** Cheap magic-byte sniff: whether [candidateBytes] plausibly belongs to this format. */
	fun matches(candidateBytes: ByteArray): Boolean

	/** Cheap version probe: the format version carried by [bytes], without a full [read]. */
	fun getVersion(bytes: ByteArray): FormatVersion? = null

	/** Parses a complete file into this format's in-memory model. */
	fun read(bytes: ByteArray): TModel

	/** Serializes a model back to a complete file. */
	fun write(model: TModel): ByteArray
}

/**
 * A [FormatCodec] for a format PSD2Live reads but never emits.
 */
interface ReadOnlyCodec<TModel> : FormatCodec<TModel> {
	override fun write(model: TModel): ByteArray =
		throw UnsupportedOperationException("${kind.extension.uppercase()} is read-only")
}

/**
 * The registry of internalized artwork and raster codecs, and the entry point for dispatching
 * an unknown file to the right one.
 */
object FormatRegistry {
	private val codecs: List<FormatCodec<*>> =
		listOf(PsdReader, PngCodec, BmpCodec, JpegReader, WebPReader, TiffReader)

	/**
	 * Identifies the codec for [bytes], preferring a reliable magic-byte match and falling back to the
	 * file extension when no codec recognises the leading bytes.
	 */
	fun detect(bytes: ByteArray, fileName: String? = null): FormatCodec<*>? {
		codecs.firstOrNull { codec -> codec.matches(bytes) }?.let { return it }
		val extension = fileName?.substringAfterLast('.', "")?.lowercase()
		if (extension.isNullOrEmpty()) {
			return null
		}
		return codecs.firstOrNull { codec -> codec.kind.extension == extension }
	}

	/** Returns the registered codec for [kind], or null when no codec is wired for it. */
	fun forKind(kind: FileKind): FormatCodec<*>? = codecs.firstOrNull { codec -> codec.kind == kind }

	/** The file extensions supported by the internalized codecs. */
	fun readableExtensions(): List<String> =
		codecs.filter { codec -> codec.kind.readable }.map { codec -> codec.kind.extension }.distinct()
}
