/**
 * Shared channel filtering, static value mapping, and unit interpolation helpers
 * for MOC3 export lowering.
 */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.targets.cubism.internal.FormInterpolator

internal fun renderChannels(colorsEnabled: Boolean): Array<Channel> =
	if (colorsEnabled) {
		arrayOf(Channel.OPACITY, Channel.MULTIPLY_COLOR, Channel.SCREEN_COLOR)
	} else {
		arrayOf(Channel.OPACITY)
	}

internal fun renderStatics(
	opacity: Float,
	multiplyColor: Rgb,
	screenColor: Rgb,
	colorsEnabled: Boolean,
): Map<Channel, ChannelValue> =
	if (colorsEnabled) {
		mapOf(
			Channel.OPACITY to ChannelValue.Scalar(opacity),
			Channel.MULTIPLY_COLOR to ChannelValue.Color(multiplyColor),
			Channel.SCREEN_COLOR to ChannelValue.Color(screenColor),
		)
	} else {
		mapOf(Channel.OPACITY to ChannelValue.Scalar(opacity))
	}

internal object UnitInterpolator : FormInterpolator<Unit> {
	override fun interpolate(lower: Unit, upper: Unit, fraction: Float) = Unit

	override fun isExactlyEqual(left: Unit, right: Unit): Boolean = true
}

internal fun Channels.onlyChannels(vararg channels: Channel): Channels {
	if (isEmpty()) return this
	val keep = channels.toSet()
	return filterKeys { channel -> channel in keep }
}
