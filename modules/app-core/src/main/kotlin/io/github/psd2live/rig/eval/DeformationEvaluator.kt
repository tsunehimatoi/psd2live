/** Defines the [DeformationEvaluator] contract and [DeformedGeometry] per-pose render output. */
package io.github.psd2live.rig.eval

import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel

/**
 * Computed render state for one parameter pose. [worldPositions] are interleaved (x,y) world vertices
 * per drawable (in the CMO3/MOC3 reverse-coordinate / Y-down model space). [drawOrder] and
 * [opacity] are the per-drawable scalars blended from the same keyform grid with the same weights -
 * [drawOrder] is the primary render-order sort key (the parts-tree order breaks ties), [opacity] is
 * multiplied into the drawable's alpha. All three maps share the same visible-drawable keys; hidden
 * drawables are absent from every map. [multiplyColor] and [screenColor] are the blended tints, already
 * folded over the parent deformers; a drawable missing from them draws untinted.
 *
 * Masks are looked up with [maskPositions] or [masksInEffect], not in [worldPositions]: a hidden drawable still masks, and
 * one out of effect ([inactive]) does not. [hiddenMasks] are the positions of hidden masks missing from [worldPositions].
 */
class DeformedGeometry(
	val worldPositions: Map<DrawableId, FloatArray>,
	val drawOrder: Map<DrawableId, Float>,
	val opacity: Map<DrawableId, Float>,
	val multiplyColor: Map<DrawableId, ColorRgb> = emptyMap(),
	val screenColor: Map<DrawableId, ColorRgb> = emptyMap(),
	val partDrawOrders: Map<PartId, Float> = emptyMap(),
	val partCompositeStates: Map<PartId, PartRenderState> = emptyMap(),
	val hiddenMasks: Map<DrawableId, FloatArray> = emptyMap(),
	/**
	 * Drawables out of effect at this pose, which neither draw nor mask: outside the key range of their shape, of a deformer
	 * above them or of their part, or under a disabled bone. An evaluator may leave them out of every map instead.
	 */
	val inactive: Set<DrawableId> = emptySet(),
	/** What guide parts hold: the export leaves it out of every list of masks, so it clips nothing here either. */
	val guides: Set<DrawableId> = emptySet(),
) {
	fun withWorldPositions(
		positions: Map<DrawableId, FloatArray>,
		hiddenMasks: Map<DrawableId, FloatArray> = this.hiddenMasks,
	): DeformedGeometry =
		DeformedGeometry(positions, drawOrder, opacity, multiplyColor, screenColor, partDrawOrders, partCompositeStates, hiddenMasks, inactive, guides)

	/** This pose with the vertices [moved] has, as a simulation gives them, in place of its own for what it poses. */
	fun withMoved(moved: Map<DrawableId, FloatArray>): DeformedGeometry = withWorldPositions(
		worldPositions + moved.filterKeys { it in worldPositions },
		hiddenMasks + moved.filterKeys { it in hiddenMasks },
	)

	/** Where [id] covers what it masks, shown or hidden; null while it is out of effect and covers nothing. */
	fun maskPositions(id: DrawableId): FloatArray? =
		if (id in inactive) null else worldPositions[id] ?: hiddenMasks[id]

	/**
	 * What artwork masked by [masks] is drawn through at this pose: the masks that cover something, none when it shows
	 * whole, or null when it does not show at all. Masks in guide parts or not among [drawables] are left out of account.
	 */
	fun masksInEffect(masks: List<DrawableId>, inverted: Boolean, drawables: Map<DrawableId, Drawable>): List<DrawableId>? {
		val known = masks.filter { it in drawables && it !in guides }
		val covering = known.filter { drawables.getValue(it).mesh != null && maskPositions(it) != null }
		return covering.takeUnless { known.isNotEmpty() && it.isEmpty() && !inverted }
	}
}

/**
 * Evaluates a [PuppetModel] at a set of parameter values into drawable geometry.
 *
 * The core math is parameter-driven morph blending (`p = base + Σ wᵢ·Δᵢ`, multilinear across the
 * N-D keyform grid) composed through the deformer hierarchy. The weights are cheap and computed
 * CPU-side; the per-vertex delta-sum runs in a vertex shader in `:gpu`.
 *
 * パラメータ値からドロウアブルのジオメトリを評価する契約。
 */
interface DeformationEvaluator {
	/**
	 * Evaluates [model] at [parameters]; unspecified parameters fall back to their defaults.
	 *
	 * @param PuppetModel model      The rig.
	 * @param Map         parameters Parameter id → value (partial; the rest default).
	 * @return DeformedGeometry World positions per visible drawable.
	 */
	fun evaluate(model: PuppetModel, parameters: Map<ParameterId, Float>): DeformedGeometry
}
