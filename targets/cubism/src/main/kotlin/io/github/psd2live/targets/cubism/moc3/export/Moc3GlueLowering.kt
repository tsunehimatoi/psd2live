package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.moc3.format.model.GlueVertexPair
import io.github.psd2live.targets.cubism.moc3.format.model.Glue as MocGlue

internal fun lowerGlues(
	ir: RigIR,
	context: Moc3ExportContext,
	pool: Moc3KeyformPool,
	ids: Moc3ExportIds,
	noticeSink: Moc3ExportNotices,
): List<MocGlue> {
	val plan = context.plan
	return ir.glues.mapIndexedNotNull { glueIndex, glue ->
		val meshA = plan.drawableIndex(glue.meshA)
		val meshB = plan.drawableIndex(glue.meshB)
		if (meshA < 0 || meshB < 0) {
			noticeSink.unsupported(
				ExportEntityCategory.Glue,
				glue.id ?: "Glue$glueIndex",
				ExportNoticeReason.GlueNamesAnUnknownDrawable,
			)
			return@mapIndexedNotNull null
		}
		val keyforms =
			lowerObjectKeyforms(
				pool,
				null as KeyGrid<Unit>?,
				UnitInterpolator,
				glue.channels.onlyChannels(Channel.GLUE_INTENSITY),
				mapOf(Channel.GLUE_INTENSITY to ChannelValue.Scalar(glue.intensity)),
				requireGeometry = false,
			)
		val glueId = glue.id ?: "Glue_${meshA}_${meshB}_"
		noticeSink.reportDemotions(ExportEntityCategory.Glue, glueId, keyforms)
		val bundle = keyforms?.bundle
		val cellCount = maxOf(bundle?.cells?.size ?: 0, 1)
		MocGlue(
			id = ids.glueId(glueId),
			meshAIndex = meshA,
			meshBIndex = meshB,
			keyformBindingIndex = keyforms?.bindingIndex ?: 0,
			pairs =
				glue.pairs.map { pair ->
					GlueVertexPair(pair.a, pair.b, pair.weightA, pair.weightB)
				},
			intensityKeyforms =
				FloatArray(cellCount) { cellIndex ->
					bundle?.let { scalarOf(it, cellIndex, Channel.GLUE_INTENSITY, glue.intensity) }
						?: glue.intensity
				},
		)
	}
}
