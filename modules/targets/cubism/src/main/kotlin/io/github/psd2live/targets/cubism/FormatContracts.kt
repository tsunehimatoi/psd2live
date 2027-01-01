/** Format version, file kind, and codec interfaces for Cubism formats. */
package io.github.psd2live.targets.cubism

public interface FormatVersion {
	public val label: String
	public fun describe(): String
}

public sealed interface FileKind {
	public val extension: String
	public val readable: Boolean
	public val writable: Boolean

	public data object Cmo3 : FileKind {
		override val extension: String = "cmo3"
		override val readable: Boolean = true
		override val writable: Boolean = true
	}

	public data object Moc3 : FileKind {
		override val extension: String = "moc3"
		override val readable: Boolean = true
		override val writable: Boolean = true
	}
}

public interface FormatCodec<TModel> {
	public val kind: FileKind
	public fun matches(candidateBytes: ByteArray): Boolean
	public fun getVersion(bytes: ByteArray): FormatVersion? = null
	public fun read(bytes: ByteArray): TModel
	public fun write(model: TModel): ByteArray
}
