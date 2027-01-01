/** Lowers Cubism seam records into MOC3 glue records and their intensity keyforms. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.moc3.format.model.GlueVertexPair
import io.github.psd2live.targets.cubism.moc3.format.model.Glue as MocGlue

internal class LoweredGlues(
	val glues: List<MocGlue>,
	val keptSeams: List<CubismSeamRecord>,
)

internal fun lowerGlues(
	seams: List<CubismSeamRecord>,
	context: Moc3ExportContext,
	pool: Moc3KeyformPool,
	ids: Moc3ExportIds,
	noticeSink: Moc3ExportNotices,
): LoweredGlues {
	val plan = context.plan
	val glues = ArrayList<MocGlue>(seams.size)
	val keptSeams = ArrayList<CubismSeamRecord>(seams.size)
	seams.forEachIndexed { seamIndex, seam ->
		val meshA = plan.drawableIndex(seam.meshA)
		val meshB = plan.drawableIndex(seam.meshB)
		if (meshA < 0 || meshB < 0) {
			noticeSink.unsupported(
				ExportEntityCategory.Glue,
				seam.id ?: "Glue$seamIndex",
				ExportNoticeReason.GlueNamesAnUnknownDrawable,
			)
			return@forEachIndexed
		}
		val keyforms =
			lowerObjectKeyforms(
				pool,
				null as KeyGrid<Unit>?,
				UnitInterpolator,
				seam.channels.onlyChannels(Channel.GLUE_INTENSITY),
				mapOf(Channel.GLUE_INTENSITY to ChannelValue.Scalar(seam.intensity)),
				requireGeometry = false,
			)
		val glueId = seam.id ?: "Glue_${meshA}_${meshB}_"
		noticeSink.reportDemotions(ExportEntityCategory.Glue, glueId, keyforms)
		val bundle = keyforms?.bundle
		val cellCount = maxOf(bundle?.cells?.size ?: 0, 1)
		glues.add(
			MocGlue(
				id = ids.glueId(glueId),
				meshAIndex = meshA,
				meshBIndex = meshB,
				keyformBindingIndex = keyforms?.bindingIndex ?: 0,
				pairs =
					seam.pairs.map { pair ->
						GlueVertexPair(pair.vertexA, pair.vertexB, pair.weightA, pair.weightB)
					},
				intensityKeyforms =
					FloatArray(cellCount) { cellIndex ->
						bundle?.let { scalarOf(it, cellIndex, Channel.GLUE_INTENSITY, seam.intensity) }
							?: seam.intensity
					},
			),
		)
		keptSeams.add(seam)
	}
	return LoweredGlues(glues, keptSeams)
}
