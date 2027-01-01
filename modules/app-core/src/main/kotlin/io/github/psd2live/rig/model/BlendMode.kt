/**
 * Color and alpha blend mode enums for drawables and layer composites.
 */
package io.github.psd2live.rig.model

/**
 * How a drawable or a layer composite blends its color against what's already drawn.
 */
enum class BlendMode {
	Normal,
	AdditivePremultiplied,
	MultiplyPremultiplied,
	Additive,
	AdditiveGlow,
	Darken,
	Multiply,
	ColorBurn,
	LinearBurn,
	Lighten,
	Screen,
	ColorDodge,
	Overlay,
	SoftLight,
	HardLight,
	LinearLight,
	Hue,
	Color,
	;

	val isLegacy: Boolean get() = this == Normal || this == AdditivePremultiplied || this == MultiplyPremultiplied
	val ignoresAlphaBlend: Boolean get() = this == AdditivePremultiplied || this == MultiplyPremultiplied
}

/**
 * How a drawable or a layer composite combines its alpha with the destination.
 */
enum class AlphaBlendMode {
	Over,
	Atop,
	Out,
	Conjoint,
	Disjoint,
}
