/**
 * Normalized 0..1 RGB color triple with multiply and screen identity constants.
 */
package io.github.psd2live.rig.model

/**
 * A straight-alpha-free RGB color channel triple, 0..1 per channel.
 */
data class ColorRgb(
	val red: Float,
	val green: Float,
	val blue: Float,
) {
	companion object {
		val MultiplyIdentity: ColorRgb = ColorRgb(1f, 1f, 1f)
		val ScreenIdentity: ColorRgb = ColorRgb(0f, 0f, 0f)
	}

	fun coerceToUnit(): ColorRgb =
		ColorRgb(red.coerceIn(0f, 1f), green.coerceIn(0f, 1f), blue.coerceIn(0f, 1f))
}
