/** Scans a PuppetModel for RuntimeFeatures in use that are unsupported by a target RuntimeTarget. */
package io.github.psd2live.rig.model

import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.RuntimeFeature
import io.github.psd2live.document.RuntimeTarget

fun PuppetModel.unsupportedFeaturesInUse(target: RuntimeTarget): Set<RuntimeFeature> {
	val unsupportedFeatures = RuntimeFeature.entries.filterNot { feature -> target.supports(feature) }
	if (unsupportedFeatures.isEmpty()) {
		return emptySet()
	}
	val activeComposites = parts.mapNotNull { part -> part.activeComposite }
	return unsupportedFeatures.filterTo(linkedSetOf()) { feature -> usesFeature(feature, activeComposites) }
}

private fun PuppetModel.usesFeature(feature: RuntimeFeature, activeComposites: List<PartComposite>): Boolean =
	when (feature) {
		RuntimeFeature.WarpQuadTransform ->
			deformers.any { deformer -> deformer is Deformer.Warp && deformer.isQuadTransform }

		RuntimeFeature.ReversedMask ->
			drawables.any { drawable -> drawable.invertMask } || activeComposites.any { composite -> composite.invertMask }

		RuntimeFeature.MeshWarpBlendShapes ->
			drawables.any { drawable -> drawable.blendShapes.isNotEmpty() } ||
				deformers.any { deformer -> deformer is Deformer.Warp && deformer.blendShapes.isNotEmpty() }

		RuntimeFeature.BlendShapeParameters ->
			parameters.any { parameter -> parameter.kind == ParameterKind.BLEND_SHAPE }

		RuntimeFeature.MultiplyColor -> usesColorChannel(FormChannel.MULTIPLY_COLOR, ColorRgb.MultiplyIdentity)

		RuntimeFeature.ScreenColor -> usesColorChannel(FormChannel.SCREEN_COLOR, ColorRgb.ScreenIdentity)

		RuntimeFeature.ExtendedBlendShapes ->
			deformers.any { deformer -> deformer is Deformer.Rotation && deformer.blendShapes.isNotEmpty() }

		RuntimeFeature.ExtendedBlendModes ->
			drawables.any { drawable -> !drawable.blendMode.isLegacy || drawable.alphaBlendMode != AlphaBlendMode.Over } ||
				activeComposites.any { composite -> !composite.blendMode.isLegacy || composite.alphaBlendMode != AlphaBlendMode.Over }

		RuntimeFeature.PartComposite -> parts.any { part -> part.isIsolated }

		RuntimeFeature.ParameterRepeat -> parameters.any { parameter -> parameter.repeat }

		RuntimeFeature.MotionSync,
		RuntimeFeature.ArtPath,
		-> false
	}

private fun PuppetModel.usesColorChannel(channel: FormChannel, identity: ColorRgb): Boolean {
	val isMultiply = channel == FormChannel.MULTIPLY_COLOR
	val identityValue = ChannelValue.Color(identity)
	val drawableUses =
		drawables.any { drawable ->
			val staticColor = if (isMultiply) drawable.multiplyColor else drawable.screenColor
			staticColor != identity || drawable.channelGrids.varies(channel, identityValue)
		}
	val deformerUses =
		deformers.any { deformer ->
			val staticColor = if (isMultiply) deformer.multiplyColor else deformer.screenColor
			staticColor != identity || deformer.channelGrids.varies(channel, identityValue)
		}
	val compositeUses =
		parts.any { part ->
			val composite = part.activeComposite ?: return@any false
			val staticColor = if (isMultiply) composite.multiplyColor else composite.screenColor
			staticColor != identity || part.channelGrids.varies(channel, identityValue)
		}
	return drawableUses || deformerUses || compositeUses
}
