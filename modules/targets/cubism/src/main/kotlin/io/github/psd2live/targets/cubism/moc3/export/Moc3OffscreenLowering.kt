/** Lowers isolated RigIR parts into MOC3 offscreen composite records and mask index lists. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.exactLegacyBlendFlagOf
import io.github.psd2live.targets.cubism.internal.drawablesByPartSubtree
import io.github.psd2live.targets.cubism.internal.flattenedMasks
import io.github.psd2live.targets.cubism.internal.isIsolated
import io.github.psd2live.targets.cubism.moc3.format.moc.ConstantFlag
import io.github.psd2live.targets.cubism.moc3.format.model.Offscreen
import io.github.psd2live.targets.cubism.moc3.format.model.OffscreenKeyform
import io.github.psd2live.targets.cubism.packedBlendOf

internal fun lowerOffscreens(
	ir: RigIR,
	plan: Moc3IndexPlan,
	keyformsByPartId: Map<String, Moc3ObjectKeyforms?>,
	colorsEnabled: Boolean,
	noticeSink: Moc3ExportNotices,
): List<Offscreen> {
	val isolated = plan.parts.filter { part -> part.isIsolated }
	if (isolated.isEmpty()) {
		return emptyList()
	}

	val subtrees = ir.drawablesByPartSubtree()
	return isolated
		.map { part ->
			val composite = part.composite
			val maskDrawables = flattenedMasks(composite, subtrees)
			val maskIndices =
				maskDrawables
					.map { drawableId -> plan.drawableIndex(drawableId) }
					.filter { index -> index >= 0 }
			if (maskIndices.size < maskDrawables.size) {
				noticeSink.unsupported(
					ExportEntityCategory.Part,
					part.id,
					ExportNoticeReason.OffscreenMaskNotInExport,
				)
			}
			val bundle = keyformsByPartId[part.id]?.bundle
			val cellCount = maxOf(bundle?.cells?.size ?: 0, 1)
			Offscreen(
				ownerPartIndex = plan.partIndex(part.id),
				constantFlags =
					ConstantFlag.IS_DOUBLE_SIDED or
						exactLegacyBlendFlagOf(composite.blend) or
						(if (composite.invertMask) ConstantFlag.IS_INVERTED_MASK else 0),
				blendMode = packedBlendOf(composite.blend, composite.alphaBlend),
				maskCount = maskIndices.size,
				keyforms =
					List(cellCount) { cellIndex ->
						OffscreenKeyform(
							opacity =
								bundle?.let { scalarOf(it, cellIndex, Channel.OPACITY, composite.opacity) }
									?: composite.opacity,
							multiplyColor =
								colorOf(bundle, cellIndex, Channel.MULTIPLY_COLOR, composite.multiply, colorsEnabled),
							screenColor =
								colorOf(bundle, cellIndex, Channel.SCREEN_COLOR, composite.screen, colorsEnabled),
						)
					},
				maskIndices = maskIndices.toIntArray(),
			)
		}
		.sortedBy { offscreen -> offscreen.ownerPartIndex }
}
