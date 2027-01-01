/**
 * Runtime compatibility targets, version-gated feature checks, and RigIR usage queries.
 */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.AlphaBlend
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ColorBlend
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR

/**
 * The document's runtime-compatibility target: gates editing controls and export lowering.
 * [cubismLevel] is `major * 10 + minor` (30, 33, 40, 42, 50, 53), or null for unrestricted.
 */
public enum class RuntimeTarget(
	public val displayName: String,
	public val cubismLevel: Int?,
) {
	NoTarget("No Target", null),
	Ayagami("Ayagami", 50),
	Cubism30("Cubism 3.0", 30),
	Cubism33("Cubism 3.3", 33),
	Cubism40("Cubism 4.0", 40),
	Cubism42("Cubism 4.2", 42),
	Cubism50("Cubism 5.0", 50),
	Cubism53("Cubism 5.3", 53),
	;

	public fun supports(feature: RuntimeFeature): Boolean {
		val level = cubismLevel ?: return true
		return when (feature) {
			RuntimeFeature.ParameterRepeat -> level >= 30
			RuntimeFeature.WarpQuadTransform -> level >= 33
			RuntimeFeature.ReversedMask -> level >= 40
			RuntimeFeature.MeshWarpBlendShapes,
			RuntimeFeature.BlendShapeParameters,
			RuntimeFeature.MultiplyColor,
			RuntimeFeature.ScreenColor,
			-> level >= 42
			RuntimeFeature.ExtendedBlendShapes,
			RuntimeFeature.MotionSync,
			-> level >= 50
			RuntimeFeature.ExtendedBlendModes,
			RuntimeFeature.PartComposite,
			-> level >= 53
			RuntimeFeature.ArtPath -> false
		}
	}

	public fun cubismLevelText(): String? {
		val level = cubismLevel ?: return null
		return "${level / 10}.${level % 10}"
	}

	public fun restrictedFeatures(): List<RuntimeFeature> =
		RuntimeFeature.entries.filterNot { supports(it) }
}

/** A version-gated authoring feature in ascending version-tier order. */
public enum class RuntimeFeature {
	WarpQuadTransform,
	ReversedMask,
	MeshWarpBlendShapes,
	BlendShapeParameters,
	MultiplyColor,
	ScreenColor,
	ExtendedBlendShapes,
	MotionSync,
	ExtendedBlendModes,
	PartComposite,
	ParameterRepeat,
	ArtPath,
}

/** True for the three pre-5.3 fixed-function color blend modes. */
public val ColorBlend.isLegacy: Boolean
	get() = this == ColorBlend.NORMAL || this == ColorBlend.ADD_PREMULTIPLIED || this == ColorBlend.MULTIPLY_PREMULTIPLIED

/** The restricted features under [target] that this [RigIR] actually uses. */
public fun RigIR.unsupportedFeaturesInUse(target: RuntimeTarget): Set<RuntimeFeature> {
	val unsupportedFeatures = RuntimeFeature.entries.filterNot { target.supports(it) }
	if (unsupportedFeatures.isEmpty()) return emptySet()
	val activeComposites = parts.mapNotNull { it.activeComposite }
	return unsupportedFeatures.filterTo(linkedSetOf()) { usesFeature(it, activeComposites) }
}

private fun RigIR.usesFeature(feature: RuntimeFeature, activeComposites: List<Composite>): Boolean =
	when (feature) {
		RuntimeFeature.WarpQuadTransform -> deformers.any { it is Deformer.Warp && it.bilinear }
		RuntimeFeature.ReversedMask -> meshes.any { it.invertMask } || activeComposites.any { it.invertMask }
		RuntimeFeature.MeshWarpBlendShapes ->
			meshes.any { it.shapes.isNotEmpty() } || deformers.any { it is Deformer.Warp && it.shapes.isNotEmpty() }
		RuntimeFeature.BlendShapeParameters -> parameters.any { it.blend }
		RuntimeFeature.MultiplyColor -> usesColorChannel(Channel.MULTIPLY_COLOR, Rgb.White)
		RuntimeFeature.ScreenColor -> usesColorChannel(Channel.SCREEN_COLOR, Rgb.Black)
		RuntimeFeature.ExtendedBlendShapes ->
			deformers.any { it is Deformer.Rotation && it.shapes.isNotEmpty() } || parts.any { it.shapes.isNotEmpty() }
		RuntimeFeature.ExtendedBlendModes ->
			meshes.any { !it.blend.isLegacy || it.alphaBlend != AlphaBlend.OVER } ||
				activeComposites.any { !it.blend.isLegacy || it.alphaBlend != AlphaBlend.OVER }
		RuntimeFeature.PartComposite -> parts.any { it.groupMode == GroupMode.ISOLATED }
		RuntimeFeature.ParameterRepeat -> parameters.any { it.repeat }
		RuntimeFeature.MotionSync,
		RuntimeFeature.ArtPath,
		-> false
	}

private fun RigIR.usesColorChannel(channel: Channel, identity: Rgb): Boolean {
	val isMultiply = channel == Channel.MULTIPLY_COLOR
	val identityValue = ChannelValue.Color(identity)
	val meshUses = meshes.any { mesh ->
		val staticColor = if (isMultiply) mesh.multiply else mesh.screen
		staticColor != identity || mesh.channels.varies(channel, identityValue)
	}
	val deformerUses = deformers.any { deformer ->
		val staticColor = if (isMultiply) deformer.multiply else deformer.screen
		staticColor != identity || deformer.channels.varies(channel, identityValue)
	}
	val compositeUses = parts.any { part ->
		val composite = part.activeComposite ?: return@any false
		val staticColor = if (isMultiply) composite.multiply else composite.screen
		staticColor != identity || part.channels.varies(channel, identityValue)
	}
	return meshUses || deformerUses || compositeUses
}
