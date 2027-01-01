/** Maps between IR color/alpha blend modes, CMO3 tokens/enums, and packed MOC3 flags. */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.model.AlphaBlend
import io.github.psd2live.format.model.ColorBlend
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.AlphaComposition
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ColorComposition
import io.github.psd2live.targets.cubism.moc3.format.moc.ConstantFlag

internal fun colorBlendOfToken(name: String?): ColorBlend =
	when (name) {
		"NORMAL" -> ColorBlend.NORMAL
		"ADD" -> ColorBlend.ADD_PREMULTIPLIED
		"MULTIPLY" -> ColorBlend.MULTIPLY_PREMULTIPLIED
		"ADD_R2_TSL" -> ColorBlend.ADD
		"ADD_R2" -> ColorBlend.ADD_GLOW
		"DARKEN" -> ColorBlend.DARKEN
		"MULTIPLY_R2" -> ColorBlend.MULTIPLY
		"COLORBURN_TSL" -> ColorBlend.COLOR_BURN
		"LINEARBURN_TSL" -> ColorBlend.LINEAR_BURN
		"LIGHTEN" -> ColorBlend.LIGHTEN
		"SCREEN" -> ColorBlend.SCREEN
		"COLORDODGE_TSL" -> ColorBlend.COLOR_DODGE
		"OVERLAY" -> ColorBlend.OVERLAY
		"SOFTLIGHT" -> ColorBlend.SOFT_LIGHT
		"HARDLIGHT" -> ColorBlend.HARD_LIGHT
		"LINEARLIGHT_TSL" -> ColorBlend.LINEAR_LIGHT
		"HSL_HUE" -> ColorBlend.HUE
		"HSL_COLOR" -> ColorBlend.COLOR
		else -> ColorBlend.NORMAL
	}

internal fun colorCompositionOf(mode: ColorBlend): ColorComposition =
	when (mode) {
		ColorBlend.NORMAL -> ColorComposition.NORMAL
		ColorBlend.ADD_PREMULTIPLIED -> ColorComposition.ADD
		ColorBlend.MULTIPLY_PREMULTIPLIED -> ColorComposition.MULTIPLY
		ColorBlend.ADD -> ColorComposition.ADD_R2_TSL
		ColorBlend.ADD_GLOW -> ColorComposition.ADD_R2
		ColorBlend.DARKEN -> ColorComposition.DARKEN
		ColorBlend.MULTIPLY -> ColorComposition.MULTIPLY_R2
		ColorBlend.COLOR_BURN -> ColorComposition.COLORBURN_TSL
		ColorBlend.LINEAR_BURN -> ColorComposition.LINEARBURN_TSL
		ColorBlend.LIGHTEN -> ColorComposition.LIGHTEN
		ColorBlend.SCREEN -> ColorComposition.SCREEN
		ColorBlend.COLOR_DODGE -> ColorComposition.COLORDODGE_TSL
		ColorBlend.OVERLAY -> ColorComposition.OVERLAY
		ColorBlend.SOFT_LIGHT -> ColorComposition.SOFTLIGHT
		ColorBlend.HARD_LIGHT -> ColorComposition.HARDLIGHT
		ColorBlend.LINEAR_LIGHT -> ColorComposition.LINEARLIGHT_TSL
		ColorBlend.HUE -> ColorComposition.HSL_HUE
		ColorBlend.COLOR -> ColorComposition.HSL_COLOR
	}

internal fun alphaBlendOfToken(name: String?): AlphaBlend =
	when (name) {
		"OVER" -> AlphaBlend.OVER
		"ATOP" -> AlphaBlend.ATOP
		"OUT" -> AlphaBlend.OUT
		"CONJOINT" -> AlphaBlend.CONJOINT
		"DISJOINT" -> AlphaBlend.DISJOINT
		else -> AlphaBlend.OVER
	}

internal fun alphaCompositionOf(mode: AlphaBlend): AlphaComposition =
	when (mode) {
		AlphaBlend.OVER -> AlphaComposition.OVER
		AlphaBlend.ATOP -> AlphaComposition.ATOP
		AlphaBlend.OUT -> AlphaComposition.OUT
		AlphaBlend.CONJOINT -> AlphaComposition.CONJOINT
		AlphaBlend.DISJOINT -> AlphaComposition.DISJOINT
	}

internal fun colorBlendOfPacked(packed: Int): ColorBlend =
	when (packed and 0xFF) {
		0 -> ColorBlend.NORMAL
		1 -> ColorBlend.ADD_PREMULTIPLIED
		2 -> ColorBlend.MULTIPLY_PREMULTIPLIED
		3 -> ColorBlend.ADD
		4 -> ColorBlend.ADD_GLOW
		5 -> ColorBlend.DARKEN
		6 -> ColorBlend.MULTIPLY
		7 -> ColorBlend.COLOR_BURN
		8 -> ColorBlend.LINEAR_BURN
		9 -> ColorBlend.LIGHTEN
		10 -> ColorBlend.SCREEN
		11 -> ColorBlend.COLOR_DODGE
		12 -> ColorBlend.OVERLAY
		13 -> ColorBlend.SOFT_LIGHT
		14 -> ColorBlend.HARD_LIGHT
		15 -> ColorBlend.LINEAR_LIGHT
		16 -> ColorBlend.HUE
		17 -> ColorBlend.COLOR
		else -> ColorBlend.NORMAL
	}

internal fun alphaBlendOfPacked(packed: Int): AlphaBlend =
	when ((packed shr 8) and 0xFF) {
		0 -> AlphaBlend.OVER
		1 -> AlphaBlend.ATOP
		2 -> AlphaBlend.OUT
		3 -> AlphaBlend.CONJOINT
		4 -> AlphaBlend.DISJOINT
		else -> AlphaBlend.OVER
	}

internal fun legacyBlendFlagOf(mode: ColorBlend): Int =
	when (nearestLegacyBlendMode(mode)) {
		ColorBlend.ADD_PREMULTIPLIED -> ConstantFlag.BLEND_ADDITIVE
		ColorBlend.MULTIPLY_PREMULTIPLIED -> ConstantFlag.BLEND_MULTIPLICATIVE
		else -> 0
	}

internal fun nearestLegacyBlendMode(mode: ColorBlend): ColorBlend =
	when (mode) {
		ColorBlend.ADD_PREMULTIPLIED, ColorBlend.ADD, ColorBlend.ADD_GLOW, ColorBlend.SCREEN ->
			ColorBlend.ADD_PREMULTIPLIED
		ColorBlend.MULTIPLY_PREMULTIPLIED, ColorBlend.MULTIPLY -> ColorBlend.MULTIPLY_PREMULTIPLIED
		else -> ColorBlend.NORMAL
	}

internal fun exactLegacyBlendFlagOf(mode: ColorBlend): Int =
	when (mode) {
		ColorBlend.ADD_PREMULTIPLIED -> ConstantFlag.BLEND_ADDITIVE
		ColorBlend.MULTIPLY_PREMULTIPLIED -> ConstantFlag.BLEND_MULTIPLICATIVE
		else -> 0
	}

internal fun packedBlendOf(color: ColorBlend, alpha: AlphaBlend): Int {
	val colorMode =
		when (color) {
			ColorBlend.NORMAL -> 0
			ColorBlend.ADD_PREMULTIPLIED -> 1
			ColorBlend.MULTIPLY_PREMULTIPLIED -> 2
			ColorBlend.ADD -> 3
			ColorBlend.ADD_GLOW -> 4
			ColorBlend.DARKEN -> 5
			ColorBlend.MULTIPLY -> 6
			ColorBlend.COLOR_BURN -> 7
			ColorBlend.LINEAR_BURN -> 8
			ColorBlend.LIGHTEN -> 9
			ColorBlend.SCREEN -> 10
			ColorBlend.COLOR_DODGE -> 11
			ColorBlend.OVERLAY -> 12
			ColorBlend.SOFT_LIGHT -> 13
			ColorBlend.HARD_LIGHT -> 14
			ColorBlend.LINEAR_LIGHT -> 15
			ColorBlend.HUE -> 16
			ColorBlend.COLOR -> 17
		}
	val alphaMode =
		when (alpha) {
			AlphaBlend.OVER -> 0
			AlphaBlend.ATOP -> 1
			AlphaBlend.OUT -> 2
			AlphaBlend.CONJOINT -> 3
			AlphaBlend.DISJOINT -> 4
		}
	return colorMode or (alphaMode shl 8)
}
