/** Shared lookup tables, unique ID maps, and coordinate conversion context for MOC3 import. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.Rgb
import io.github.psd2live.targets.cubism.moc3.MocCanvasMapping
import io.github.psd2live.targets.cubism.moc3.PointSpace
import io.github.psd2live.targets.cubism.moc3.convertDeltasToRuntime
import io.github.psd2live.targets.cubism.moc3.convertPointsToRuntime
import io.github.psd2live.targets.cubism.moc3.format.MocDocument
import io.github.psd2live.targets.cubism.moc3.format.json.Cdi3Json
import io.github.psd2live.targets.cubism.moc3.format.moc.CanvasInfo
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeTarget
import io.github.psd2live.targets.cubism.moc3.format.model.KeyformBinding
import io.github.psd2live.targets.cubism.moc3.format.model.Offscreen
import io.github.psd2live.targets.cubism.moc3.format.model.RotationDeformer
import io.github.psd2live.targets.cubism.moc3.format.model.WarpDeformer
import io.github.psd2live.targets.cubism.moc3.rotationAncestorFlags
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShape as MocBlendShape
import io.github.psd2live.targets.cubism.moc3.format.model.Rgb as MocRgb

/** Everything the import producers derive from a document before any of them builds an IR object. */
internal class Moc3ImportContext(
	val mocDocument: MocDocument,
	val displayInfo: Cdi3Json?,
) {
	val canvas: CanvasInfo? = mocDocument.canvas

	val canvasOriginX: Float = canvas?.originX ?: 0f

	val canvasOriginY: Float = canvas?.originY ?: 0f

	val canvasMapping: MocCanvasMapping = MocCanvasMapping(canvas?.pixelsPerUnit ?: 1f, canvasOriginX, canvasOriginY)

	val parameterNameById: Map<String, String> = displayInfo?.parameters?.associate { it.id to it.name } ?: emptyMap()

	val partNameById: Map<String, String> = displayInfo?.parts?.associate { it.id to it.name } ?: emptyMap()

	val drawableNameById: Map<String, String> = displayInfo?.drawables?.associate { it.id to it.name } ?: emptyMap()

	val parameterIds: List<String> =
		distinctIdsOf(mocDocument.parameters.map { parameter -> parameter.id }, "Parameter")

	val partIds: List<String> =
		distinctIdsOf(mocDocument.parts.map { part -> part.id }, "Part")

	val drawableIdsByFileIndex: List<String> =
		distinctIdsOf(mocDocument.artMeshes.map { artMesh -> artMesh.id }, "ArtMesh")

	val deformerIds: List<String> =
		distinctIdsOf(mocDocument.deformers.map { deformer -> deformer.id }, "Deformer")

	val hasRotationAncestor: BooleanArray =
		rotationAncestorFlags(
			mocDocument.deformers.size,
			{ index -> mocDocument.deformers[index].parentDeformerIndex },
			{ index -> mocDocument.deformers[index] is RotationDeformer },
		)

	val blendRecordsByTarget: Map<Pair<BlendShapeTarget, Int>, List<MocBlendShape>> =
		mocDocument.blendShapes.groupBy { record -> record.target to record.targetIndex }

	private val defaultValueById: Map<String, Float> =
		parameterIds.withIndex().associate { (parameterIndex, parameterId) ->
			parameterId to mocDocument.parameters[parameterIndex].defaultValue
		}

	fun defaultValueAt(parameterIndex: Int): Float = mocDocument.parameters.getOrNull(parameterIndex)?.defaultValue ?: 0f

	fun defaultValueOf(parameterId: String): Float = defaultValueById[parameterId] ?: 0f

	val offscreenByPartIndex: Map<Int, Offscreen> =
		mocDocument.offscreens
			.filter { offscreen -> offscreen.ownerPartIndex in mocDocument.parts.indices }
			.associateBy { offscreen -> offscreen.ownerPartIndex }

	fun bindingOf(bindingIndex: Int): KeyformBinding? = mocDocument.keyformBinding(bindingIndex)

	fun pointSpaceOf(parentDeformerIndex: Int): PointSpace =
		when (mocDocument.deformers.getOrNull(parentDeformerIndex)) {
			is WarpDeformer -> PointSpace.WarpLattice
			is RotationDeformer -> PointSpace.RotationLocal
			null -> PointSpace.ModelRoot
		}

	fun convertPoints(
		space: PointSpace,
		points: FloatArray,
	): FloatArray = convertPointsToRuntime(space, points, canvasMapping)

	fun convertDeltas(
		space: PointSpace,
		deltas: FloatArray,
	): FloatArray = convertDeltasToRuntime(space, deltas, canvasMapping)
}

internal fun colorRgbOf(color: MocRgb?): Rgb? = color?.let { Rgb(it.r, it.g, it.b) }

private fun distinctIdsOf(
	fileIds: List<String>,
	fallbackPrefix: String,
): List<String> {
	val claimedIds = fileIds.filterTo(HashSet()) { fileId -> fileId.isNotEmpty() }
	val usedIds = HashSet<String>()
	return fileIds.mapIndexed { fileIndex, fileId ->
		if (fileId.isNotEmpty() && usedIds.add(fileId)) {
			fileId
		} else {
			synthesizedId(fallbackPrefix, fileIndex, claimedIds)
		}
	}
}

private fun synthesizedId(
	fallbackPrefix: String,
	fileIndex: Int,
	claimedIds: MutableSet<String>,
): String {
	var candidate = "$fallbackPrefix$fileIndex"
	var disambiguator = 2
	while (!claimedIds.add(candidate)) {
		candidate = "$fallbackPrefix$fileIndex-$disambiguator"
		disambiguator++
	}
	return candidate
}
