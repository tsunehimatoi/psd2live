/** Samples and blends mesh keyform grids and blend-shape contributions from multilinear corners. */
package io.github.psd2live.rig.eval

import io.github.psd2live.format.eval.OffsetSum
import io.github.psd2live.rig.model.WeightedCell
import io.github.psd2live.rig.model.cellsByLinearIndex
import io.github.psd2live.rig.model.gridCorners
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.ParameterId

/*
 * Grid sampling over the runtime's shared multilinear corner selection. The corner selection,
 * bracket, and pose-sampling primitives (bindBracket / gridCorners / cellsByLinearIndex /
 * plus the blend-shape default-pose reference helpers) live in
 * io.github.psd2live.rig.model (KeyformGridSampling.kt) so Moc3Import shares them - see the note there.
 * This file keeps the render-side blends built on top of them.
 */

/**
 * Samples an art-mesh keyform grid into local (parent-deformer-space) vertex positions:
 * `base + Σ wᵢ·Δᵢ` (interleaved x,y). Because the corner weights sum to 1, this equals the
 * Umamo C++ Runtime's absolute-keyform blend. Returns null when the mesh is hidden at
 * these parameters.
 *
 * @param KeyformGrid grid       The mesh's keyform grid.
 * @param FloatArray  base       The mesh's rest-pose positions.
 * @param Function    paramValue Current value for a given parameter id.
 * @return FloatArray? The local vertex positions, or null when hidden.
 */
fun sampleMeshLocal(
	grid: KeyformGrid<MeshDeltaForm>,
	base: FloatArray,
	paramValue: (ParameterId) -> Float,
): FloatArray? {
	val corners = gridCorners(grid, paramValue) ?: return null
	return blendLocalFromCorners(grid, base, corners)
}

/**
 * Blends a mesh's local positions from precomputed corners: `base + Σ wᵢ·Δᵢ`, summed by [OffsetSum]. Splitting
 * corner selection out of [sampleMeshLocal] lets `preparePose` compute the weights once - backend-neutrally - and
 * feed both the CPU apply path and (later) the GPU shader the same corner set.
 *
 * A null [grid] is an UNKEYED drawable, not an error: it contributes no deltas, so the result is the rest
 * mesh.  An unkeyed drawable is a normal state - a freshly created one, or one whose last keyform axis was
 * just removed - and it has to render, or the rigger cannot see the thing they are about to key.
 *
 * Blend shapes add to the grid blend before the parent transform. Their deltas are targets, so each takes back the
 * ones the grid has at the default pose.
 *
 * @param KeyformGrid?        grid             The mesh's keyform grid, or null when the drawable is unkeyed.
 * @param FloatArray          base             The mesh's rest-pose positions (interleaved x,y).
 * @param List<WeightedCell>? corners          The active keyform corners + weights (from [gridCorners]), null for the rest mesh.
 * @param List                contributions    The active blend shapes.
 * @param List<WeightedCell>? referenceCorners The grid's corners at the default pose, null when it has none there.
 * @return FloatArray The blended local positions (interleaved x,y).
 */
fun blendLocalFromCorners(
	grid: KeyformGrid<MeshDeltaForm>?,
	base: FloatArray,
	corners: List<WeightedCell>?,
	contributions: List<MeshBlendContribution> = emptyList(),
	referenceCorners: List<WeightedCell>? = null,
): FloatArray {
	val cells = grid?.let(::cellsByLinearIndex)
	val out = base.copyOf()
	val sum = OffsetSum().start(out)
	fun addCorners(at: List<WeightedCell>?, share: Float) {
		if (cells == null || at == null) sum.add(null, share)
		else for (corner in at) sum.add(cells[corner.linearIndex]?.form?.positionDeltas, corner.weight * share)
	}
	addCorners(corners, 1f)
	var shaped = 0f
	for (contribution in contributions) {
		sum.add(contribution.form.positionDeltas, contribution.weight)
		shaped += contribution.weight
	}
	if (shaped != 0f) addCorners(referenceCorners, -shaped)
	sum.finish()
	return out
}

/**
 * An isolated part's pose-blended composite channels - what the renderer applies when it
 * composites the part's subtree layer back into the scene.
 *
 * @property Float    opacity       The composite opacity (0..1).
 * @property ColorRgb multiplyColor The composite multiply color.
 * @property ColorRgb screenColor   The composite screen color.
 */
class PartRenderState(
	val opacity: Float,
	val multiplyColor: ColorRgb,
	val screenColor: ColorRgb,
)
