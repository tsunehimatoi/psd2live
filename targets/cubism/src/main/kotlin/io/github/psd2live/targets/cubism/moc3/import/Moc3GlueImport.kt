package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.targets.cubism.internal.asChannelTrack
import io.github.psd2live.targets.cubism.internal.channelsOf
import io.github.psd2live.targets.cubism.lowering.CubismSeamPair
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord

internal fun importSeamRecords(context: Moc3ImportContext): List<CubismSeamRecord> {
	val mocDocument = context.mocDocument
	return mocDocument.glues.mapNotNull { source ->
		val meshA = context.drawableIdsByFileIndex.getOrNull(source.meshAIndex) ?: return@mapNotNull null
		val meshB = context.drawableIdsByFileIndex.getOrNull(source.meshBIndex) ?: return@mapNotNull null
		val vertexCountA = mocDocument.artMeshes.getOrNull(source.meshAIndex)?.vertexCount ?: 0
		val vertexCountB = mocDocument.artMeshes.getOrNull(source.meshBIndex)?.vertexCount ?: 0
		val pairs =
			source.pairs.mapNotNull { pair ->
				if (pair.vertexA in 0 until vertexCountA && pair.vertexB in 0 until vertexCountB) {
					CubismSeamPair(pair.vertexA, pair.vertexB, pair.weightA, pair.weightB)
				} else {
					null
				}
			}
		val intensityTrack =
			gridOf(context, context.bindingOf(source.keyformBindingIndex)) { gridIndex ->
				source.intensityKeyforms.getOrElse(gridIndex) {
					source.intensityKeyforms.lastOrNull() ?: 1f
				}
			}?.asChannelTrack { intensity -> ChannelValue.Scalar(intensity) }
		CubismSeamRecord(
			id = source.id.takeIf { it.isNotEmpty() },
			meshA = meshA,
			meshB = meshB,
			pairs = pairs,
			channels = channelsOf(Channel.GLUE_INTENSITY to intensityTrack),
			intensity = 1f,
		)
	}
}
