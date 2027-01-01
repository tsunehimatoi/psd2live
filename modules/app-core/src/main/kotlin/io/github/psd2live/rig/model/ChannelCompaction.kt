/**
 * Compacts constant keyform channel tracks into static fields across PuppetModel elements.
 */
package io.github.psd2live.rig.model

private class CompactedChannels(
	val channelGrids: ChannelGrids,
	val constants: Map<FormChannel, ChannelValue>,
)

private fun ChannelGrids.compactedTracks(axisSpansRange: (KeyformAxis) -> Boolean): CompactedChannels {
	if (isEmpty) {
		return CompactedChannels(this, emptyMap())
	}
	val surviving = LinkedHashMap<FormChannel, KeyformGrid<ChannelValue>>(gridsByChannel.size)
	val constants = LinkedHashMap<FormChannel, ChannelValue>()
	for ((channel, grid) in gridsByChannel) {
		when (val result = grid.compacted(ChannelValueInterpolator, channel.valueKind, axisSpansRange)) {
			is CompactionResult.Constant -> constants[channel] = result.form
			is CompactionResult.Reduced -> surviving[channel] = result.grid
		}
	}
	val newGrids = if (surviving.isEmpty()) ChannelGrids.Empty else ChannelGrids(surviving)
	return CompactedChannels(newGrids, constants)
}

private class LiftedDrawOrder(
	val staticDrawOrder: Int?,
	val channelGrids: ChannelGrids,
)

private fun liftedDrawOrder(
	constants: Map<FormChannel, ChannelValue>,
	compactedGrids: ChannelGrids,
	originalGrids: ChannelGrids,
): LiftedDrawOrder {
	if (constants.hasFractionalDrawOrder()) {
		val restored = compactedGrids.gridsByChannel + (FormChannel.DRAW_ORDER to (originalGrids[FormChannel.DRAW_ORDER]!!))
		return LiftedDrawOrder(staticDrawOrder = null, channelGrids = ChannelGrids(restored))
	}
	return LiftedDrawOrder(constants.integralDrawOrderOrNull(), compactedGrids)
}

fun PuppetModel.withChannelsCompacted(): PuppetModel {
	val rangeByParameterId =
		parameters.associate { parameter ->
			parameter.id to (minOf(parameter.min, parameter.max) to maxOf(parameter.min, parameter.max))
		}
	val axisSpansRange: (KeyformAxis) -> Boolean = { axis ->
		val range = rangeByParameterId[axis.parameterId]
		range != null &&
			axis.keys.isNotEmpty() &&
			axis.keys.first() <= range.first + EPS_KEY &&
			axis.keys.last() >= range.second - EPS_KEY
	}
	return copy(
		drawables =
			drawables.map { drawable ->
				val compacted = drawable.channelGrids.compactedTracks(axisSpansRange)
				if (compacted.constants.isEmpty() && compacted.channelGrids === drawable.channelGrids) {
					drawable
				} else {
					drawable.copy(
						channelGrids = compacted.channelGrids,
						drawOrder = compacted.constants.scalarOr(FormChannel.DRAW_ORDER, drawable.drawOrder),
						opacity = compacted.constants.scalarOr(FormChannel.OPACITY, drawable.opacity),
						multiplyColor = compacted.constants.colorOr(FormChannel.MULTIPLY_COLOR, drawable.multiplyColor),
						screenColor = compacted.constants.colorOr(FormChannel.SCREEN_COLOR, drawable.screenColor),
					)
				}
			},
		deformers = deformers.map { deformer -> deformer.withChannelsCompacted(axisSpansRange) },
		parts = parts.map { part -> part.withChannelsCompacted(axisSpansRange) },
		glues =
			glues.map { glue ->
				val compacted = glue.channelGrids.compactedTracks(axisSpansRange)
				if (compacted.constants.isEmpty() && compacted.channelGrids === glue.channelGrids) {
					glue
				} else {
					glue.copy(
						channelGrids = compacted.channelGrids,
						intensity = compacted.constants.scalarOr(FormChannel.GLUE_INTENSITY, glue.intensity),
					)
				}
			},
		renderRoot = renderRoot.withChannelsCompacted(axisSpansRange),
	)
}

private fun Deformer.withChannelsCompacted(axisSpansRange: (KeyformAxis) -> Boolean): Deformer {
	val compacted = channelGrids.compactedTracks(axisSpansRange)
	if (compacted.constants.isEmpty() && compacted.channelGrids === channelGrids) {
		return this
	}
	return when (this) {
		is Deformer.Warp ->
			copy(
				channelGrids = compacted.channelGrids,
				opacity = compacted.constants.scalarOr(FormChannel.OPACITY, opacity),
				multiplyColor = compacted.constants.colorOr(FormChannel.MULTIPLY_COLOR, multiplyColor),
				screenColor = compacted.constants.colorOr(FormChannel.SCREEN_COLOR, screenColor),
			)

		is Deformer.Rotation ->
			copy(
				channelGrids = compacted.channelGrids,
				opacity = compacted.constants.scalarOr(FormChannel.OPACITY, opacity),
				multiplyColor = compacted.constants.colorOr(FormChannel.MULTIPLY_COLOR, multiplyColor),
				screenColor = compacted.constants.colorOr(FormChannel.SCREEN_COLOR, screenColor),
				flipX = compacted.constants.flagOr(FormChannel.FLIP_X, flipX),
				flipY = compacted.constants.flagOr(FormChannel.FLIP_Y, flipY),
			)
	}
}

private fun Part.withChannelsCompacted(axisSpansRange: (KeyformAxis) -> Boolean): Part {
	val compacted = channelGrids.compactedTracks(axisSpansRange)
	if (compacted.constants.isEmpty() && compacted.channelGrids === channelGrids) {
		return this
	}
	val lifted = liftedDrawOrder(compacted.constants, compacted.channelGrids, channelGrids)
	return copy(
		channelGrids = lifted.channelGrids,
		drawOrder = lifted.staticDrawOrder ?: drawOrder,
		composite =
			composite.copy(
				opacity = compacted.constants.scalarOr(FormChannel.OPACITY, composite.opacity),
				multiplyColor = compacted.constants.colorOr(FormChannel.MULTIPLY_COLOR, composite.multiplyColor),
				screenColor = compacted.constants.colorOr(FormChannel.SCREEN_COLOR, composite.screenColor),
			),
	)
}

private fun RenderGroup.withChannelsCompacted(axisSpansRange: (KeyformAxis) -> Boolean): RenderGroup {
	val compacted = channelGrids.compactedTracks(axisSpansRange)
	val lifted = liftedDrawOrder(compacted.constants, compacted.channelGrids, channelGrids)
	return copy(
		drawOrder = lifted.staticDrawOrder ?: drawOrder,
		children = children.map { child -> if (child is RenderGroup) child.withChannelsCompacted(axisSpansRange) else child },
		channelGrids = lifted.channelGrids,
		composite =
			composite?.copy(
				opacity = compacted.constants.scalarOr(FormChannel.OPACITY, composite.opacity),
				multiplyColor = compacted.constants.colorOr(FormChannel.MULTIPLY_COLOR, composite.multiplyColor),
				screenColor = compacted.constants.colorOr(FormChannel.SCREEN_COLOR, composite.screenColor),
			),
	)
}
