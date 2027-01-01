/** Imports MOC3 warp and rotation deformers into RigIR and infers missing part ownership. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.targets.cubism.internal.BundledRotationForm
import io.github.psd2live.targets.cubism.internal.BundledWarpForm
import io.github.psd2live.targets.cubism.internal.fanOutRotation
import io.github.psd2live.targets.cubism.internal.fanOutWarp
import io.github.psd2live.targets.cubism.moc3.format.MocDocument
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeTarget
import io.github.psd2live.targets.cubism.moc3.format.model.RotationDeformer
import io.github.psd2live.targets.cubism.moc3.format.model.WarpDeformer
import io.github.psd2live.targets.cubism.moc3.rotationScaleFactor

internal fun importDeformers(context: Moc3ImportContext): List<Deformer> {
	val mocDocument = context.mocDocument
	val soleDrawable = soleDrawableByDeformer(mocDocument)

	fun deformerNameOf(
		deformerIndex: Int,
		id: String,
	): String {
		val anchorIndex = soleDrawable[deformerIndex] ?: return id
		val anchorName = mocDocument.artMeshes.getOrNull(anchorIndex)?.id ?: return id
		return "$id ($anchorName)"
	}

	return mocDocument.deformers.mapIndexed { deformerIndex, source ->
		val id = context.deformerIds[deformerIndex]
		val parent = context.deformerIds.getOrNull(source.parentDeformerIndex)
		val keyformSpace = context.pointSpaceOf(source.parentDeformerIndex)
		val binding = context.bindingOf(source.keyformBindingIndex)
		when (source) {
			is WarpDeformer -> {
				val fannedWarp =
					gridOf(context, binding) { gridIndex ->
						source.keyforms.getOrNull(gridIndex)?.let { keyform ->
							BundledWarpForm(
								points = Floats.wrap(context.convertPoints(keyformSpace, keyform.controlPoints)),
								opacity = keyform.opacity,
								multiply = colorRgbOf(keyform.multiplyColor) ?: Rgb.White,
								screen = colorRgbOf(keyform.screenColor) ?: Rgb.Black,
							)
						}
					}?.fanOutWarp()
				val warp =
					Deformer.Warp(
						id = id,
						name = deformerNameOf(deformerIndex, id),
						parent = parent,
						part = context.partIds.getOrNull(source.parentPartIndex),
						visible = source.isVisible,
						enabled = source.isEnabled,
						rows = source.rows,
						columns = source.columns,
						bilinear = source.mode != 0,
						lattice = fannedWarp?.geometry,
						channels = fannedWarp?.channels ?: emptyMap(),
					)
				val warpRecords = context.blendRecordsByTarget[BlendShapeTarget.WARP to deformerIndex].orEmpty()
				if (warpRecords.isEmpty()) {
					warp
				} else {
					warp.copy(shapes = warpBlendShapesOf(context, warp, keyformSpace, warpRecords))
				}
			}

			is RotationDeformer -> {
				val scaleFactor = rotationScaleFactor(context.hasRotationAncestor[deformerIndex], context.canvasMapping)
				val fannedRotation =
					gridOf(context, binding) { gridIndex ->
						source.keyforms.getOrNull(gridIndex)?.let { keyform ->
							val origin =
								context.convertPoints(keyformSpace, floatArrayOf(keyform.originX, keyform.originY))
							BundledRotationForm(
								x = origin[0],
								y = origin[1],
								angle = keyform.angle,
								scale = keyform.scale * scaleFactor,
								flipX = keyform.reflectX,
								flipY = keyform.reflectY,
								opacity = keyform.opacity,
								multiply = colorRgbOf(keyform.multiplyColor) ?: Rgb.White,
								screen = colorRgbOf(keyform.screenColor) ?: Rgb.Black,
							)
						}
					}?.fanOutRotation()
				val rotation =
					Deformer.Rotation(
						id = id,
						name = deformerNameOf(deformerIndex, id),
						parent = parent,
						part = context.partIds.getOrNull(source.parentPartIndex),
						visible = source.isVisible,
						enabled = source.isEnabled,
						baseAngle = source.baseAngle,
						pivot = fannedRotation?.geometry,
						channels = fannedRotation?.channels ?: emptyMap(),
					)
				val rotationRecords = context.blendRecordsByTarget[BlendShapeTarget.ROTATION to deformerIndex].orEmpty()
				if (rotationRecords.isEmpty()) {
					rotation
				} else {
					rotation.copy(
						shapes =
							rotationBlendShapesOf(
								context,
								rotation,
								keyformSpace,
								scaleFactor,
								rotationRecords,
							),
					)
				}
			}
		}
	}
}

internal fun inferDeformerParts(
	deformers: List<Deformer>,
	drawables: List<Mesh>,
	partByDrawable: Map<String, String?>,
): List<Deformer> {
	val parentById = deformers.associate { deformer -> deformer.id to deformer.parent }
	val directParts = HashMap<String, MutableList<String>>()
	val subtreeParts = HashMap<String, MutableList<String>>()
	for (drawable in drawables) {
		val partId = partByDrawable[drawable.id] ?: continue
		val ownerId = drawable.parent ?: continue
		directParts.getOrPut(ownerId) { ArrayList() }.add(partId)
		var ancestorId: String? = ownerId
		val visited = HashSet<String>()
		while (ancestorId != null && visited.add(ancestorId)) {
			subtreeParts.getOrPut(ancestorId) { ArrayList() }.add(partId)
			ancestorId = parentById[ancestorId]
		}
	}

	fun plurality(candidates: List<String>?): String? =
		candidates?.groupingBy { partId -> partId }?.eachCount()?.maxByOrNull { entry -> entry.value }?.key

	return deformers.map { deformer ->
		val inferred = plurality(directParts[deformer.id]) ?: plurality(subtreeParts[deformer.id])
		if (inferred == null) {
			deformer
		} else {
			when (deformer) {
				is Deformer.Warp -> deformer.copy(part = inferred)
				is Deformer.Rotation -> deformer.copy(part = inferred)
			}
		}
	}
}

private fun soleDrawableByDeformer(mocDocument: MocDocument): Map<Int, Int> {
	val deformerCount = mocDocument.deformers.size
	if (deformerCount == 0) {
		return emptyMap()
	}
	val ambiguous = -1
	val direct = HashMap<Int, Int>()
	val subtree = HashMap<Int, Int>()

	fun record(
		into: HashMap<Int, Int>,
		deformerIndex: Int,
		drawableIndex: Int,
	) {
		into[deformerIndex] = if (deformerIndex in into) ambiguous else drawableIndex
	}
	for ((drawableIndex, artMesh) in mocDocument.artMeshes.withIndex()) {
		var ancestorIndex = artMesh.parentDeformerIndex
		if (ancestorIndex !in 0 until deformerCount) {
			continue
		}
		record(direct, ancestorIndex, drawableIndex)
		val visited = HashSet<Int>()
		while (ancestorIndex in 0 until deformerCount && visited.add(ancestorIndex)) {
			record(subtree, ancestorIndex, drawableIndex)
			ancestorIndex = mocDocument.deformers[ancestorIndex].parentDeformerIndex
		}
	}
	val resolved = HashMap<Int, Int>(deformerCount)
	for (deformerIndex in 0 until deformerCount) {
		val drawableIndex = direct[deformerIndex] ?: subtree[deformerIndex] ?: continue
		if (drawableIndex != ambiguous) {
			resolved[deformerIndex] = drawableIndex
		}
	}
	return resolved
}
