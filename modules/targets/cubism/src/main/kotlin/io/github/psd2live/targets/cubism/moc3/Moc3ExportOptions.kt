/**
 * Export-time configuration flags controlling what a MOC3 export includes.
 */
package io.github.psd2live.targets.cubism.moc3

/**
 * What a MOC3 export includes, chosen at export time rather than stored on the document.
 */
public data class Moc3ExportOptions(
	val exportHiddenParts: Boolean = true,
	val exportHiddenDrawables: Boolean = true,
	val exportGuideImageParts: Boolean = false,
	val includePhysics: Boolean = true,
	val includeUserData: Boolean = true,
	val includeDisplayInfo: Boolean = true,
	val pixelsPerUnitOverride: Float? = null,
	/** Whether to use the pluggable multi-source compatibility translator; false falls back to keyform baking. */
	val enableInfluenceCompat: Boolean = true,
) {
	public companion object {
		/** The options-less behavior: exactly what the lowering did before options existed. */
		public val Default: Moc3ExportOptions = Moc3ExportOptions()
	}
}
