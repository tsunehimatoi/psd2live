/** Resolves hierarchical back-to-front render plans and flattened draw orders over the render group tree. */
package io.github.psd2live.rig.eval

import io.github.psd2live.rig.model.DEFAULT_DRAW_ORDER
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.PartComposite
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.RenderDrawable
import io.github.psd2live.rig.model.RenderGroup
import io.github.psd2live.rig.model.RenderNode
import kotlin.math.floor

/**
 * A node of the resolved per-pose render plan: the back-to-front order WITH the isolated group
 * boundaries preserved.  A plain Grouped part needs no boundary (its children flatten into the
 * surrounding order, exactly one slot's worth) - only an ISOLATED group becomes a node, because
 * the renderer must know which span of drawables renders into a layer and composites back as one
 * unit.  Nesting is direct: a composite node's children may contain further composite nodes.
 */
sealed interface RenderPlanNode

/** A drawable drawn directly into the current render target. */
class RenderPlanDrawable(val id: DrawableId) : RenderPlanNode

/**
 * An isolated part's subtree: render [children] (back-to-front) into a layer, then composite that
 * layer back as one unit using [composite]'s blend modes/masks and the pose's blended channels
 * (PoseDeformInputs.partCompositeStates keyed by [partId]).
 */
class RenderPlanComposite(
	val partId: PartId,
	val composite: PartComposite,
	val children: List<RenderPlanNode>,
) : RenderPlanNode

/**
 * The per-pose render plan over the draw-order group tree: [renderOrder]'s hierarchical sort with
 * isolated group boundaries kept as [RenderPlanComposite] nodes.  Plain groups flatten away
 * exactly as before - `renderOrder` IS this plan flattened, so the two can never disagree.
 *
 * @param RenderGroup           root           The draw-order group tree root (`PuppetModel.renderRoot`).
 * @param Map<DrawableId,Float> drawOrder      Blended draw order per drawable (missing → the Cubism default).
 * @param Map<PartId,Float>     partDrawOrders Blended per-group part draw order (missing → the static value).
 * @return List<RenderPlanNode> The plan nodes, back-to-front.
 */
fun renderPlan(
	root: RenderGroup,
	drawOrder: Map<DrawableId, Float>,
	partDrawOrders: Map<PartId, Float> = emptyMap(),
): List<RenderPlanNode> {
	fun sortKey(node: RenderNode): Int =
		when (node) {
			is RenderDrawable -> floor(((drawOrder[node.id] ?: DEFAULT_DRAW_ORDER.toFloat()) + 0.001f).toDouble()).toInt()
			is RenderGroup -> node.partId?.let { partDrawOrders[it] }?.let { floor((it + 0.001f).toDouble()).toInt() } ?: node.drawOrder
		}

	fun emit(group: RenderGroup, into: ArrayList<RenderPlanNode>) {
		for (child in group.children.sortedBy(::sortKey)) {
			when (child) {
				is RenderDrawable -> into.add(RenderPlanDrawable(child.id))
				is RenderGroup -> {
					val composite = child.composite
					val partId = child.partId
					if (composite != null && partId != null) {
						val subtree = ArrayList<RenderPlanNode>()
						emit(child, subtree)
						into.add(RenderPlanComposite(partId, composite, subtree))
					} else {
						emit(child, into)
					}
				}
			}
		}
	}

	val nodes = ArrayList<RenderPlanNode>()
	emit(root, nodes)
	return nodes
}

/**
 * Flattens a render plan to its drawables in back-to-front order (composite boundaries dropped).
 *
 * @param List<RenderPlanNode> nodes The plan nodes.
 * @return List<DrawableId> The drawables, back-to-front.
 */
fun flattenRenderPlan(nodes: List<RenderPlanNode>): List<DrawableId> {
	val result = ArrayList<DrawableId>()

	fun walk(node: RenderPlanNode) {
		when (node) {
			is RenderPlanDrawable -> result.add(node.id)
			is RenderPlanComposite -> node.children.forEach(::walk)
		}
	}
	nodes.forEach(::walk)
	return result
}

/**
 * The back-to-front paint order for one pose, computed hierarchically over the draw-order group tree.
 * Within each [RenderGroup] the children are stably sorted by an int sort key (a [RenderDrawable] by
 * its own quantised draw order, a sub-[RenderGroup] by the part's draw order), then emitted depth-first.
 * So a drawable's draw order only sorts it among its group siblings, and a "Group by Draw Order" part
 * moves as a unit - a child can't escape the group's slot.
 *
 * A group-less model is one flat group of all drawables, so this reduces exactly to [paintOrder]'s global
 * sort.  Quantisation (`+0.001`→int) matches the Umamo C++ runtime and de-noises tied float draw orders
 * (see [paintOrder]).
 *
 * A sub-group's key is its part draw order, which can itself be parameter-driven ([partDrawOrders])
 * - blended per pose, quantised the same way; missing → the group's static [RenderGroup.drawOrder].
 * So whole groups swap front/back as their controlling parameters move.
 *
 * @param RenderGroup           root           The draw-order group tree root (`PuppetModel.renderRoot`).
 * @param Map<DrawableId,Float> drawOrder      Blended draw order per drawable (missing → the Cubism default).
 * @param Map<PartId,Float>     partDrawOrders Blended per-group part draw order (missing → the static value).
 * @return List<DrawableId> The drawables in back-to-front paint order.
 */
fun renderOrder(
	root: RenderGroup,
	drawOrder: Map<DrawableId, Float>,
	partDrawOrders: Map<PartId, Float> = emptyMap(),
): List<DrawableId> = flattenRenderPlan(renderPlan(root, drawOrder, partDrawOrders))