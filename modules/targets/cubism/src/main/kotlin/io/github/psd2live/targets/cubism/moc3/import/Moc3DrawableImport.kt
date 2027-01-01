/** Imports MOC3 art meshes into RigIR meshes with base geometry, keyform deltas, and blend shapes. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.ColorBlend
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.targets.cubism.alphaBlendOfPacked
import io.github.psd2live.targets.cubism.colorBlendOfPacked
import io.github.psd2live.targets.cubism.internal.BundledMeshForm
import io.github.psd2live.targets.cubism.internal.fanOutMesh
import io.github.psd2live.targets.cubism.moc3.format.moc.ConstantFlag
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeTarget

internal fun importDrawables(context: Moc3ImportContext): List<Mesh> =
	context.mocDocument.artMeshes.mapIndexed { drawableIndex, source ->
		val space = context.pointSpaceOf(source.parentDeformerIndex)
		val binding = context.bindingOf(source.keyformBindingIndex)
		val basePositions =
			source.keyforms.getOrNull(defaultCellIndexOf(context, binding))?.let { keyform ->
				context.convertPoints(space, keyform.vertexPositions)
			}
		val geometry =
			basePositions?.let { positions ->
				MeshGeometry(
					positions = Floats.wrap(positions),
					uvs = Floats.wrap(source.vertexUvs.copyOf()),
					indices = Ints.wrap(IntArray(source.triangleIndices.size) { indexIndex -> source.triangleIndices[indexIndex].toInt() and 0xFFFF }),
				)
			}
		val fannedMesh =
			gridOf(context, binding) { gridIndex ->
				source.keyforms.getOrNull(gridIndex)?.let { keyform ->
					BundledMeshForm(
						deltas =
							Floats.wrap(
								deltaVsBase(
									basePositions,
									context.convertPoints(space, keyform.vertexPositions),
								),
							),
						drawOrder = keyform.drawOrder,
						opacity = keyform.opacity,
						multiply = colorRgbOf(keyform.multiplyColor) ?: Rgb.White,
						screen = colorRgbOf(keyform.screenColor) ?: Rgb.Black,
					)
				}
			}?.fanOutMesh()
		val drawable =
			Mesh(
				id = context.drawableIdsByFileIndex[drawableIndex],
				name = context.drawableNameById[source.id] ?: source.id,
				parent = context.deformerIds.getOrNull(source.parentDeformerIndex),
				blend =
					if (source.extendedBlend != 0) {
						colorBlendOfPacked(source.extendedBlend)
					} else {
						blendModeOf(source.constantFlags)
					},
				alphaBlend = alphaBlendOfPacked(source.extendedBlend),
				maskedBy =
					source.maskDrawableIndices.toList()
						.mapNotNull { maskIndex -> context.drawableIdsByFileIndex.getOrNull(maskIndex) },
				invertMask = source.constantFlags and ConstantFlag.IS_INVERTED_MASK != 0,
				culling = source.constantFlags and ConstantFlag.IS_DOUBLE_SIDED == 0,
				visible = source.isVisible,
				selectable = true,
				page = source.textureIndex,
				geometry = geometry,
				offsets = fannedMesh?.geometry,
				channels = fannedMesh?.channels ?: emptyMap(),
			)
		val meshRecords = context.blendRecordsByTarget[BlendShapeTarget.ART_MESH to drawableIndex].orEmpty()
		if (meshRecords.isEmpty()) {
			drawable
		} else {
			drawable.copy(shapes = meshBlendShapesOf(context, drawable, space, meshRecords))
		}
	}

private fun blendModeOf(constantFlags: Int): ColorBlend =
	when {
		constantFlags and ConstantFlag.BLEND_ADDITIVE != 0 -> ColorBlend.ADD_PREMULTIPLIED
		constantFlags and ConstantFlag.BLEND_MULTIPLICATIVE != 0 -> ColorBlend.MULTIPLY_PREMULTIPLIED
		else -> ColorBlend.NORMAL
	}

private fun deltaVsBase(
	base: FloatArray?,
	positions: FloatArray,
): FloatArray {
	if (base == null || base.size != positions.size) {
		return positions.copyOf()
	}
	return FloatArray(positions.size) { coordIndex -> positions[coordIndex] - base[coordIndex] }
}
