/** Structured notices, entity categories, format enums, and reports emitted by Cubism exports. */
package io.github.psd2live.targets.cubism

public sealed interface ExportNotice {
	public data class UnsupportedChange(
		val category: ExportEntityCategory,
		val subject: String?,
		val reason: ExportNoticeReason,
	) : ExportNotice

	public data class WeldDivergence(val drawableNames: List<String>) : ExportNotice

	public data class HitAreaDropped(val name: String, val drawableId: String) : ExportNotice

	public data class FeatureStripped(
		val feature: RuntimeFeature,
		val subjects: List<String>,
	) : ExportNotice

	public data class MissingSourceArt(val pageCount: Int) : ExportNotice

	public data class SharedAtlasSlotKept(val drawableNames: List<String>) : ExportNotice

	public data class DrawOrdersRenumbered(val subjects: List<String>) : ExportNotice
}

public enum class ExportEntityCategory {
	Parameter,
	ParameterGroup,
	Part,
	Deformer,
	Drawable,
	Glue,
	Document,
	Keyform,
}

public enum class ExportFormat {
	Cmo3,
	Moc3,
}

public data class ExportReport(val format: ExportFormat, val notices: List<ExportNotice>) {
	public val isEmpty: Boolean get() = notices.isEmpty()
}
