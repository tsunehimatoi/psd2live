/**
 * Lowers IR warp and rotation deformers into MOC3 deformer records with
 * keyform bindings and space conversions.
 */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.internal.LatticePointsInterpolator
import io.github.psd2live.targets.cubism.internal.PivotInterpolator
import io.github.psd2live.targets.cubism.moc3.convertPointsToMoc
import io.github.psd2live.targets.cubism.moc3.format.model.RotationDeformer
import io.github.psd2live.targets.cubism.moc3.format.model.RotationKeyform
import io.github.psd2live.targets.cubism.moc3.format.model.WarpDeformer
import io.github.psd2live.targets.cubism.moc3.format.model.WarpKeyform
import io.github.psd2live.targets.cubism.moc3.format.model.Deformer as MocDeformer

internal fun lowerDeformers(
	context: Moc3ExportContext,
	pool: Moc3KeyformPool,
	ids: Moc3ExportIds,
	noticeSink: Moc3ExportNotices,
): List<MocDeformer> {
	val plan = context.plan
	return plan.deformers.map { deformer ->
		val parentPartIndex = plan.partIndex(deformer.part)
		val parentDeformerIndex = plan.deformerIndex(deformer.parent)
		val space = context.spaceOfParent(deformer.parent)
		when (deformer) {
			is Deformer.Warp -> {
				val keyforms =
					lowerObjectKeyforms(
						pool,
						deformer.lattice,
						LatticePointsInterpolator,
						deformer.channels.onlyChannels(*renderChannels(context.colorsEnabled)),
						renderStatics(
							deformer.opacity,
							deformer.multiply,
							deformer.screen,
							context.colorsEnabled,
						),
						requireGeometry = true,
					)
				noticeSink.reportDemotions(ExportEntityCategory.Deformer, deformer.id, keyforms)
				if (keyforms == null) {
					noticeSink.unsupported(
						ExportEntityCategory.Deformer,
						deformer.id,
						ExportNoticeReason.WarpDeformerHasNoLattice,
					)
				}
				val bundle = keyforms?.bundle
				val cellCount = maxOf(bundle?.cells?.size ?: 0, 1)
				val controlPointFloats = (deformer.rows + 1) * (deformer.columns + 1) * 2
				WarpDeformer(
					id = ids.deformerId(deformer.id),
					keyformBindingIndex = keyforms?.bindingIndex ?: 0,
					isVisible = deformer.visible,
					isEnabled = deformer.enabled,
					parentPartIndex = parentPartIndex,
					parentDeformerIndex = parentDeformerIndex,
					rows = deformer.rows,
					columns = deformer.columns,
					mode = if (deformer.bilinear) 1 else 0,
					keyforms =
						(0 until cellCount).map { cellIndex ->
							val lattice =
								bundle?.cells?.getOrNull(cellIndex)?.geometry
									as? LatticePoints
							WarpKeyform(
								convertPointsToMoc(
									space,
									lattice?.points?.shared() ?: FloatArray(controlPointFloats),
									context.canvas,
								),
								bundle?.let { scalarOf(it, cellIndex, Channel.OPACITY, deformer.opacity) }
									?: deformer.opacity,
								colorOf(bundle, cellIndex, Channel.MULTIPLY_COLOR, deformer.multiply, context.colorsEnabled),
								colorOf(bundle, cellIndex, Channel.SCREEN_COLOR, deformer.screen, context.colorsEnabled),
							)
						},
				)
			}
			is Deformer.Rotation -> {
				val keyforms =
					lowerObjectKeyforms(
						pool,
						deformer.pivot,
						PivotInterpolator,
						deformer.channels.onlyChannels(
							*(renderChannels(context.colorsEnabled) + arrayOf(Channel.FLIP_X, Channel.FLIP_Y)),
						),
						renderStatics(deformer.opacity, deformer.multiply, deformer.screen, context.colorsEnabled) +
							mapOf(
								Channel.FLIP_X to ChannelValue.Flag(deformer.flipX),
								Channel.FLIP_Y to ChannelValue.Flag(deformer.flipY),
							),
						requireGeometry = true,
					)
				noticeSink.reportDemotions(ExportEntityCategory.Deformer, deformer.id, keyforms)
				if (keyforms == null) {
					noticeSink.unsupported(
						ExportEntityCategory.Deformer,
						deformer.id,
						ExportNoticeReason.RotationDeformerHasNoPivot,
					)
				}
				val bundle = keyforms?.bundle
				val cellCount = maxOf(bundle?.cells?.size ?: 0, 1)
				val scaleFactor = context.rotationScaleFactorFor(deformer)
				RotationDeformer(
					id = ids.deformerId(deformer.id),
					keyformBindingIndex = keyforms?.bindingIndex ?: 0,
					isVisible = deformer.visible,
					isEnabled = deformer.enabled,
					parentPartIndex = parentPartIndex,
					parentDeformerIndex = parentDeformerIndex,
					baseAngle = deformer.baseAngle,
					keyforms =
						(0 until cellCount).map { cellIndex ->
							val pivot =
								bundle?.cells?.getOrNull(cellIndex)?.geometry
									as? Pivot
							val origin =
								convertPointsToMoc(
									space,
									floatArrayOf(pivot?.x ?: 0f, pivot?.y ?: 0f),
									context.canvas,
								)
							RotationKeyform(
								originX = origin[0],
								originY = origin[1],
								angle = pivot?.angle ?: 0f,
								scale = (pivot?.scale ?: 1f) / (if (scaleFactor != 0f) scaleFactor else 1f),
								reflectX =
									bundle?.let { flagOf(it, cellIndex, Channel.FLIP_X, deformer.flipX) }
										?: deformer.flipX,
								reflectY =
									bundle?.let { flagOf(it, cellIndex, Channel.FLIP_Y, deformer.flipY) }
										?: deformer.flipY,
								opacity =
									bundle?.let { scalarOf(it, cellIndex, Channel.OPACITY, deformer.opacity) }
										?: deformer.opacity,
								multiplyColor =
									colorOf(bundle, cellIndex, Channel.MULTIPLY_COLOR, deformer.multiply, context.colorsEnabled),
								screenColor =
									colorOf(bundle, cellIndex, Channel.SCREEN_COLOR, deformer.screen, context.colorsEnabled),
							)
						},
				)
			}
		}
	}
}
