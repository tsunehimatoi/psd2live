/** Imports MOC3 glue seam-weld records with intensity tracks and blend shapes. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.targets.cubism.internal.asChannelTrack
import io.github.psd2live.targets.cubism.internal.channelsOf
import io.github.psd2live.targets.cubism.lowering.CubismSeamPair
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeTarget

internal fun importSeamRecords(context: Moc3ImportContext): List<CubismSeamRecord> {
	val mocDocument = context.mocDocument
	return mocDocument.glues.mapIndexedNotNull { glueIndex, source ->
		val meshA = context.drawableIdsByFileIndex.getOrNull(source.meshAIndex) ?: return@mapIndexedNotNull null
		val meshB = context.drawableIdsByFileIndex.getOrNull(source.meshBIndex) ?: return@mapIndexedNotNull null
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
		val staticIntensity = if (intensityTrack == null) (source.intensityKeyforms.firstOrNull() ?: 1f) else 1f
		val channels = channelsOf(Channel.GLUE_INTENSITY to intensityTrack)
		val glueRecords = context.blendRecordsByTarget[BlendShapeTarget.GLUE to glueIndex].orEmpty()
		CubismSeamRecord(
			id = source.id.takeIf { it.isNotEmpty() },
			meshA = meshA,
			meshB = meshB,
			pairs = pairs,
			channels = channels,
			intensity = staticIntensity,
			shapes = glueBlendShapesOf(context, staticIntensity, channels, glueRecords),
		)
	}
}
