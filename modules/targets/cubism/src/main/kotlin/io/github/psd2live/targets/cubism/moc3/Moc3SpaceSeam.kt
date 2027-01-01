/**
 * Coordinate space conversion helpers between MOC3 stored representations and IR
 * canvas/local conventions, plus rotation ancestor queries.
 */
package io.github.psd2live.targets.cubism.moc3

import io.github.psd2live.format.model.Deformer

/** The coordinate space an object's stored positions live in, selected by its parent deformer. */
internal enum class PointSpace {
	/** MOC3 model space (a root object): canvas = CanvasInfo origin + ppu·model, Y-down like the canvas. */
	ModelRoot,

	/** A warp parent's normalized lattice (u, v) - identical in both conventions. */
	WarpLattice,

	/** A rotation parent's pixel-scale local frame - identical in both conventions. */
	RotationLocal,
}

/**
 * The canvas mapping a `.moc3` stores, as the two numbers every conversion here needs.
 */
internal class MocCanvasMapping(
	val pixelsPerUnit: Float,
	val originX: Float,
	val originY: Float,
)

private fun effectiveScale(canvas: MocCanvasMapping): Float =
	if (canvas.pixelsPerUnit != 0f) canvas.pixelsPerUnit else 1f

/** Converts interleaved x,y [points] from the moc's stored [space] to the IR convention. */
internal fun convertPointsToRuntime(space: PointSpace, points: FloatArray, canvas: MocCanvasMapping): FloatArray {
	val converted = FloatArray(points.size)
	val scale = effectiveScale(canvas)
	var coordIndex = 0
	while (coordIndex + 1 < points.size) {
		when (space) {
			PointSpace.ModelRoot -> {
				converted[coordIndex] = canvas.originX + scale * points[coordIndex]
				converted[coordIndex + 1] = canvas.originY + scale * points[coordIndex + 1]
			}
			PointSpace.WarpLattice, PointSpace.RotationLocal -> {
				converted[coordIndex] = points[coordIndex]
				converted[coordIndex + 1] = points[coordIndex + 1]
			}
		}
		coordIndex += 2
	}
	return converted
}

/** Exact inverse of [convertPointsToRuntime]: IR positions back to the moc's stored [space]. */
internal fun convertPointsToMoc(space: PointSpace, points: FloatArray, canvas: MocCanvasMapping): FloatArray {
	val converted = FloatArray(points.size)
	val scale = effectiveScale(canvas)
	var coordIndex = 0
	while (coordIndex + 1 < points.size) {
		when (space) {
			PointSpace.ModelRoot -> {
				converted[coordIndex] = (points[coordIndex] - canvas.originX) / scale
				converted[coordIndex + 1] = (points[coordIndex + 1] - canvas.originY) / scale
			}
			PointSpace.WarpLattice, PointSpace.RotationLocal -> {
				converted[coordIndex] = points[coordIndex]
				converted[coordIndex + 1] = points[coordIndex + 1]
			}
		}
		coordIndex += 2
	}
	return converted
}

/** Converts interleaved delta components from the moc's stored [space] to the IR convention. */
internal fun convertDeltasToRuntime(space: PointSpace, deltas: FloatArray, canvas: MocCanvasMapping): FloatArray =
	when (space) {
		PointSpace.ModelRoot -> {
			val scale = effectiveScale(canvas)
			FloatArray(deltas.size) { index -> scale * deltas[index] }
		}
		PointSpace.WarpLattice, PointSpace.RotationLocal -> deltas.copyOf()
	}

/** Exact inverse of [convertDeltasToRuntime]. */
internal fun convertDeltasToMoc(space: PointSpace, deltas: FloatArray, canvas: MocCanvasMapping): FloatArray {
	val scale = effectiveScale(canvas)
	return when (space) {
		PointSpace.ModelRoot -> FloatArray(deltas.size) { index -> deltas[index] / scale }
		PointSpace.WarpLattice, PointSpace.RotationLocal -> deltas.copyOf()
	}
}

/** The px→model unit factor a rotation deformer's stored scale carries. */
internal fun rotationScaleFactor(hasRotationAncestor: Boolean, canvas: MocCanvasMapping): Float =
	if (hasRotationAncestor) 1f else effectiveScale(canvas)

/** Whether a rotation deformer sits anywhere on each deformer's ancestor chain, by FILE index. */
internal fun rotationAncestorFlags(
	deformerCount: Int,
	parentIndexOf: (Int) -> Int,
	isRotationAt: (Int) -> Boolean,
): BooleanArray =
	BooleanArray(deformerCount) { deformerIndex ->
		var currentIndex = parentIndexOf(deformerIndex)
		var found = false
		var chainSteps = 0
		while (currentIndex in 0 until deformerCount && chainSteps <= deformerCount) {
			if (isRotationAt(currentIndex)) {
				found = true
				break
			}
			currentIndex = parentIndexOf(currentIndex)
			chainSteps++
		}
		found
	}

/** [rotationAncestorFlags] over an IR deformer list, keyed by deformer id. */
internal fun rotationAncestorsById(deformers: List<Deformer>): Map<String, Boolean> {
	val byId = deformers.associateBy { deformer -> deformer.id }
	return deformers.associate { deformer ->
		var current = deformer.parent?.let { byId[it] }
		var found = false
		var chainSteps = 0
		while (current != null && chainSteps <= deformers.size) {
			if (current is Deformer.Rotation) {
				found = true
				break
			}
			current = current.parent?.let { byId[it] }
			chainSteps++
		}
		deformer.id to found
	}
}
