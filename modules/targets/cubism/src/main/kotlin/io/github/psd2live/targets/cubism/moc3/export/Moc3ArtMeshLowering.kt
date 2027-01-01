/**
 * Lowers IR meshes into MOC3 ArtMesh records with keyforms, blend flags,
 * clipping masks, and coordinate space conversion.
 */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.internal.MeshOffsetsInterpolator
import io.github.psd2live.targets.cubism.legacyBlendFlagOf
import io.github.psd2live.targets.cubism.moc3.convertPointsToMoc
import io.github.psd2live.targets.cubism.moc3.format.moc.ConstantFlag
import io.github.psd2live.targets.cubism.moc3.format.model.ArtMesh
import io.github.psd2live.targets.cubism.moc3.format.model.ArtMeshKeyform
import io.github.psd2live.targets.cubism.packedBlendOf

internal fun lowerArtMeshes(
	context: Moc3ExportContext,
	pool: Moc3KeyformPool,
	ids: Moc3ExportIds,
	noticeSink: Moc3ExportNotices,
): List<ArtMesh> {
	val plan = context.plan
	val canvasToParentSpace = context.canvasToParentSpace
	return plan.drawables.map { drawable ->
		val geometry = drawable.geometry!!
		val positions = geometry.positions.shared()
		val indices = geometry.indices.shared()
		val space = context.spaceOfParent(drawable.parent)
		val basePositions =
			if (drawable.offsets == null && drawable.parent != null) {
				canvasToParentSpace?.invoke(drawable.id, positions)?.also { converted ->
					if (converted.size != positions.size) {
						noticeSink.unsupported(
							ExportEntityCategory.Drawable,
							drawable.id,
							ExportNoticeReason.RestMeshConversionSizeMismatch(
								converted.size,
								positions.size,
							),
						)
					}
				}?.takeIf { converted -> converted.size == positions.size } ?: positions
			} else {
				positions
			}
		val keyforms =
			lowerObjectKeyforms(
				pool,
				drawable.offsets,
				MeshOffsetsInterpolator,
				drawable.channels.onlyChannels(
					*(renderChannels(context.colorsEnabled) + arrayOf(Channel.DRAW_ORDER)),
				),
				renderStatics(drawable.opacity, drawable.multiply, drawable.screen, context.colorsEnabled) +
					mapOf(Channel.DRAW_ORDER to ChannelValue.Scalar(drawable.drawOrder)),
				requireGeometry = false,
			)
		noticeSink.reportDemotions(ExportEntityCategory.Drawable, drawable.id, keyforms)
		val bundle = keyforms?.bundle
		val cellCount = maxOf(bundle?.cells?.size ?: 0, 1)
		val triangleIndices =
			ShortArray(indices.size) { index ->
				val vertexIndex = indices[index]
				require(vertexIndex in 0..0xFFFF) {
					"ArtMesh ${drawable.id} triangle vertex index $vertexIndex exceeds MOC3 16-bit limit (65535)"
				}
				vertexIndex.toShort()
			}
		val effectivePage = context.ir.textures.bindings[drawable.id] ?: drawable.page
		if (effectivePage < 0) {
			noticeSink.unsupported(
				ExportEntityCategory.Drawable,
				drawable.id,
				ExportNoticeReason.NoAtlasPageBound,
			)
		}
		val maskIndices = ArrayList<Int>(drawable.maskedBy.size)
		val unresolvedMasks = ArrayList<String>()
		for (maskId in drawable.maskedBy) {
			val maskIndex = plan.drawableIndex(maskId)
			if (maskIndex >= 0) {
				maskIndices.add(maskIndex)
			} else {
				unresolvedMasks.add(maskId)
			}
		}
		if (unresolvedMasks.isNotEmpty()) {
			noticeSink.unsupported(
				ExportEntityCategory.Drawable,
				drawable.id,
				ExportNoticeReason.ClippingMaskNotInExport(unresolvedMasks.toList()),
			)
		}
		ArtMesh(
			id = ids.drawableId(drawable.id),
			textureIndex = maxOf(effectivePage, 0),
			constantFlags = constantFlagsOf(drawable, context.extendedBlendEnabled),
			extendedBlend =
				if (context.extendedBlendEnabled) packedBlendOf(drawable.blend, drawable.alphaBlend) else 0,
			isVisible = drawable.visible,
			isEnabled = true,
			parentPartIndex = plan.partIndex(context.partByDrawable[drawable.id]),
			parentDeformerIndex = plan.deformerIndex(drawable.parent),
			vertexUvs = geometry.uvs.toArray(),
			triangleIndices = triangleIndices,
			maskDrawableIndices = maskIndices.toIntArray(),
			keyformBindingIndex = keyforms?.bindingIndex ?: 0,
			keyforms =
				(0 until cellCount).map { cellIndex ->
					val deltas =
						(bundle?.cells?.getOrNull(cellIndex)?.geometry as? MeshOffsets)
							?.deltas?.shared()
					val absolute =
						FloatArray(basePositions.size) { coordinate ->
							basePositions[coordinate] + (if (deltas != null && coordinate < deltas.size) deltas[coordinate] else 0f)
						}
					ArtMeshKeyform(
						vertexPositions = convertPointsToMoc(space, absolute, context.canvas),
						opacity =
							bundle?.let { scalarOf(it, cellIndex, Channel.OPACITY, drawable.opacity) }
								?: drawable.opacity,
						drawOrder =
							(bundle?.let { scalarOf(it, cellIndex, Channel.DRAW_ORDER, drawable.drawOrder) }
								?: drawable.drawOrder).coerceIn(0f, 1000f),
						multiplyColor =
							colorOf(bundle, cellIndex, Channel.MULTIPLY_COLOR, drawable.multiply, context.colorsEnabled),
						screenColor =
							colorOf(bundle, cellIndex, Channel.SCREEN_COLOR, drawable.screen, context.colorsEnabled),
					)
				},
		)
	}
}

private fun constantFlagsOf(drawable: Mesh, extendedBlendEnabled: Boolean): Int {
	var flags = if (extendedBlendEnabled) 0 else legacyBlendFlagOf(drawable.blend)
	if (!drawable.culling) {
		flags = flags or ConstantFlag.IS_DOUBLE_SIDED
	}
	if (drawable.invertMask) {
		flags = flags or ConstantFlag.IS_INVERTED_MASK
	}
	return flags
}
