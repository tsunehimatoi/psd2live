/** Cubism parameter kinds and validated per-keyform channel edit payloads. */
package io.github.psd2live.document

/**
 * The two parameter kinds Cubism distinguishes: a NORMAL parameter drives keyform-grid
 * interpolation (circle points on the slider); a BLEND_SHAPE parameter drives additive
 * blend-shape deltas (square points).
 */
enum class ParameterKind {
	NORMAL,
	BLEND_SHAPE,
}

/** Per-keyform channel values; null leaves the existing value in place. */
data class KeyformChannelsEdit(
	val opacity: Float? = null,
	val drawOrder: Float? = null,
	val multiplyColor: List<Float>? = null,
	val screenColor: List<Float>? = null,
	val glueIntensity: Float? = null,
	val flipX: Boolean? = null,
	val flipY: Boolean? = null,
) {
	init {
		opacity?.let { require(it.isFinite()) { "Opacity must be finite" } }
		drawOrder?.let { require(it.isFinite()) { "Draw order must be finite" } }
		multiplyColor?.let {
			require(it.size == 3 && it.all { c -> c.isFinite() }) { "multiplyColor must be 3 finite floats" }
		}
		screenColor?.let {
			require(it.size == 3 && it.all { c -> c.isFinite() }) { "screenColor must be 3 finite floats" }
		}
		glueIntensity?.let { require(it.isFinite()) { "glueIntensity must be finite" } }
	}
}
