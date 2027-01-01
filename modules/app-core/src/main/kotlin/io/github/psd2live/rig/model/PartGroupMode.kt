/** Part grouping mode and compositing settings (blend, mask, opacity, color). */
package io.github.psd2live.rig.model

sealed interface PartGroupMode {
	data object PassThrough : PartGroupMode
	data object Grouped : PartGroupMode
	data object Isolated : PartGroupMode
}

data class PartComposite(
	val blendMode: BlendMode = BlendMode.Normal,
	val alphaBlendMode: AlphaBlendMode = AlphaBlendMode.Over,
	val maskedBy: List<DrawableId> = emptyList(),
	val maskedByParts: List<PartId> = emptyList(),
	val invertMask: Boolean = false,
	val opacity: Float = 1f,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
)
