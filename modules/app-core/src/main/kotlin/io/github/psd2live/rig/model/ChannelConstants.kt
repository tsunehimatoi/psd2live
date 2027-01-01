/**
 * Lookup helpers for extracting typed constant values from compacted FormChannel maps.
 */
package io.github.psd2live.rig.model

fun Map<FormChannel, ChannelValue>.scalarOr(channel: FormChannel, fallback: Float): Float =
	(this[channel] as? ChannelValue.Scalar)?.value ?: fallback

fun Map<FormChannel, ChannelValue>.colorOr(channel: FormChannel, fallback: ColorRgb): ColorRgb =
	(this[channel] as? ChannelValue.Color)?.color ?: fallback

fun Map<FormChannel, ChannelValue>.flagOr(channel: FormChannel, fallback: Boolean): Boolean =
	(this[channel] as? ChannelValue.Flag)?.flag ?: fallback

fun Map<FormChannel, ChannelValue>.integralDrawOrderOrNull(): Int? {
	val lifted = (this[FormChannel.DRAW_ORDER] as? ChannelValue.Scalar) ?: return null
	return lifted.value.toInt().takeIf { candidate -> candidate.toFloat() == lifted.value }
}

fun Map<FormChannel, ChannelValue>.hasFractionalDrawOrder(): Boolean =
	this[FormChannel.DRAW_ORDER] is ChannelValue.Scalar && integralDrawOrderOrNull() == null
