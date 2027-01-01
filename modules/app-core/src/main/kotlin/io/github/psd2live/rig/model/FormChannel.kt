/** Keyable form channel definitions, typed channel values, and per-channel grid container. */
package io.github.psd2live.rig.model

enum class ChannelValueKind {
	SCALAR,
	COLOR,
	FLAG,
}

enum class FormChannel(val valueKind: ChannelValueKind) {
	DRAW_ORDER(ChannelValueKind.SCALAR),
	OPACITY(ChannelValueKind.SCALAR),
	MULTIPLY_COLOR(ChannelValueKind.COLOR),
	SCREEN_COLOR(ChannelValueKind.COLOR),
	FLIP_X(ChannelValueKind.FLAG),
	FLIP_Y(ChannelValueKind.FLAG),
	GLUE_INTENSITY(ChannelValueKind.SCALAR),
}

sealed interface ChannelValue {
	val valueKind: ChannelValueKind

	data class Scalar(val value: Float) : ChannelValue {
		override val valueKind: ChannelValueKind get() = ChannelValueKind.SCALAR
	}

	data class Color(val color: ColorRgb) : ChannelValue {
		override val valueKind: ChannelValueKind get() = ChannelValueKind.COLOR
	}

	data class Flag(val flag: Boolean) : ChannelValue {
		override val valueKind: ChannelValueKind get() = ChannelValueKind.FLAG
	}
}

class ChannelGrids(val gridsByChannel: Map<FormChannel, KeyformGrid<ChannelValue>>) {
	val isEmpty: Boolean get() = gridsByChannel.isEmpty()

	operator fun get(channel: FormChannel): KeyformGrid<ChannelValue>? = gridsByChannel[channel]

	fun varies(channel: FormChannel, identity: ChannelValue): Boolean =
		this[channel]?.cells?.any { cell -> cell.form != identity } ?: false

	companion object {
		val Empty: ChannelGrids = ChannelGrids(emptyMap())
	}
}
