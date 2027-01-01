/** Lowers RigIR parts into MOC3 part records while retaining keyform bundles for offscreen lowering. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.internal.isIsolated
import io.github.psd2live.targets.cubism.moc3.format.model.Part as MocPart

/** The lowered parts, plus the keyform bundles the offscreen lowering has to reuse. */
internal class Moc3LoweredParts(
	val records: List<MocPart>,
	val keyformsByPartId: Map<String, Moc3ObjectKeyforms?>,
)

internal fun lowerParts(
	context: Moc3ExportContext,
	pool: Moc3KeyformPool,
	ids: Moc3ExportIds,
	noticeSink: Moc3ExportNotices,
): Moc3LoweredParts {
	val plan = context.plan
	val partKeyformsById = HashMap<String, Moc3ObjectKeyforms?>()
	val records =
		plan.parts.map { part ->
			val compositeChannels =
				if (context.offscreensEnabled && part.isIsolated) {
					renderChannels(context.colorsEnabled)
				} else {
					emptyArray()
				}
			val compositeStatics =
				if (context.offscreensEnabled && part.isIsolated) {
					renderStatics(
						part.composite.opacity,
						part.composite.multiply,
						part.composite.screen,
						context.colorsEnabled,
					)
				} else {
					emptyMap()
				}
			val keyforms =
				lowerObjectKeyforms(
					pool,
					null as KeyGrid<Unit>?,
					UnitInterpolator,
					part.channels.onlyChannels(*(compositeChannels + arrayOf(Channel.DRAW_ORDER))),
					compositeStatics + mapOf(Channel.DRAW_ORDER to ChannelValue.Scalar(part.drawOrder.toFloat())),
					requireGeometry = false,
				)
			noticeSink.reportDemotions(ExportEntityCategory.Part, part.id, keyforms)
			partKeyformsById[part.id] = keyforms
			val bundle = keyforms?.bundle
			val cellCount = bundle?.cells?.size ?: 0
			MocPart(
				id = ids.partId(part.id),
				parentPartIndex = plan.partIndex(context.partParentById[part.id]),
				keyformBindingIndex = if (cellCount > 1) keyforms!!.bindingIndex else 0,
				drawOrderKeyforms =
					FloatArray(maxOf(cellCount, 1)) { cellIndex ->
						bundle?.let { scalarOf(it, cellIndex, Channel.DRAW_ORDER, part.drawOrder.toFloat()) }
							?: part.drawOrder.toFloat()
					},
				isVisible = part.visible,
			)
		}
	return Moc3LoweredParts(records, partKeyformsById)
}
