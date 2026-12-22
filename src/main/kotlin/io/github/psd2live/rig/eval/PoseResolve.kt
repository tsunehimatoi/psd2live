package io.github.psd2live.rig.eval

import io.github.psd2live.rig.model.WeightedCell
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.RenderGroup

/**
 * One drawable's resolved per-pose deform state - what the backend must hand its shaders to draw it.
 *
 * @property DrawableId    drawableId  The drawable.
 * @property List          corners     The active keyform-grid corners and their blend weights.
 * @property DeformerWorld parentWorld The baked parent-deformer transform, or null for a direct mesh.
 * @property Float         opacity     The pose-blended opacity.
 */
internal class PosedDrawable(
	val drawableId: DrawableId,
	val corners: List<WeightedCell>,
	val parentWorld: DeformerWorld?,
	val opacity: Float,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
	val blend: MeshBlendState? = null,
	val influences: List<ResolvedInfluence> = emptyList(),
	val sliceHostId: DrawableId? = null,
)

/**
 * A pose resolved against what a backend actually has resident.
 *
 * @property Map        posed           Every drawable that produced geometry this pose, in
 *   [PoseDeformInputs.drawables] order.  This is a SUPERSET of what is drawn: it includes hidden mask
 *   sources that must still deform.
 * @property List       renderPlan      The drawn drawables in resolved back-to-front order WITH the
 *   isolated group boundaries preserved ([RenderPlanComposite] nodes) - what a compositing renderer
 *   walks.  Filtered like [drawOrder]; a composite node whose subtree filtered to empty is dropped.
 * @property List       drawOrder       The drawn drawables, back-to-front (last = front): posed AND
 *   renderable AND shown, in resolved render order.  Always equals the flattened [renderPlan].
 */
internal class ResolvedPose(
	val posed: Map<DrawableId, PosedDrawable>,
	val renderPlan: List<RenderPlanNode>,
	val drawOrder: List<DrawableId>,
)

/**
 * Resolves a prepared pose against a backend's residency: which drawables deform, and which are actually
 * drawn and in what order.
 *
 * Backend-neutral - it decides WHAT to draw, never how.  The one thing it needs from the backend is
 * [renderableById], because "posed" and "drawn" are genuinely different questions and only the backend
 * knows the answer to the second.
 *
 * @param PoseDeformInputs inputs         The prepared per-pose inputs.
 * @param Map              renderableById Resident drawable id → whether it carries triangles.  The KEYS
 *   are the residency set (a drawable the backend never uploaded cannot pose); the VALUE says whether it
 *   draws anything.
 * @param Set              shownIds       The resolved Parts-panel visibility cascade.
 * @param List             baseOrder      The model's flat drawable order, for a group-less model.
 * @param RenderGroup      renderRoot     The draw-order group tree.
 * @return ResolvedPose The pose, resolved.
 */
internal fun resolvePose(
	inputs: PoseDeformInputs,
	renderableById: Map<DrawableId, Boolean>,
	shownIds: Set<DrawableId>,
	baseOrder: List<DrawableId>,
	renderRoot: RenderGroup,
): ResolvedPose {
	// LinkedHashMap: iteration follows inputs.drawables order, which the backend's per-pose uploads walk.
	val posed = LinkedHashMap<DrawableId, PosedDrawable>(inputs.drawables.size + inputs.slices.size)
	val drawOrderById = HashMap<DrawableId, Float>(inputs.drawables.size + inputs.slices.size)
	val hostDeformById = if (inputs.slices.isNotEmpty()) HashMap<DrawableId, DrawableDeformInputs>(inputs.drawables.size) else null
	for (drawableInputs in inputs.drawables) {
		val corners = drawableInputs.corners ?: continue // hidden at this pose
		if (drawableInputs.isParented && drawableInputs.parentWorld == null) {
			continue // a hidden ancestor deformer produced no transform, so the mesh has no geometry
		}
		hostDeformById?.put(drawableInputs.drawableId, drawableInputs)
		if (drawableInputs.drawableId !in renderableById) {
			continue // not resident: the backend has nothing to draw it with
		}
		posed[drawableInputs.drawableId] =
			PosedDrawable(
				drawableInputs.drawableId,
				corners,
				drawableInputs.parentWorld,
				drawableInputs.opacity,
				drawableInputs.multiplyColor,
				drawableInputs.screenColor,
				drawableInputs.blend,
				drawableInputs.influences,
			)
		drawOrderById[drawableInputs.drawableId] = drawableInputs.drawOrder
	}
	for (sliceInputs in inputs.slices) {
		if (sliceInputs.sliceId !in renderableById) continue
		val host = hostDeformById?.get(sliceInputs.meshId) ?: continue
		val hostCorners = host.corners ?: continue
		posed[sliceInputs.sliceId] =
			PosedDrawable(
				drawableId = sliceInputs.sliceId,
				corners = hostCorners,
				parentWorld = host.parentWorld,
				opacity = sliceInputs.opacity,
				multiplyColor = sliceInputs.multiplyColor,
				screenColor = sliceInputs.screenColor,
				blend = host.blend,
				influences = host.influences,
				sliceHostId = sliceInputs.meshId,
			)
		drawOrderById[sliceInputs.sliceId] = sliceInputs.drawOrder
	}

	// Hierarchical render plan over the draw-order group tree (with per-pose animated part order); the
	// flat base order when the model carries no groups.  The drawn-filter applies to the PLAN (an
	// isolated subtree that filters to empty disappears with its composite), and the flat draw order
	// is its flattening - the two views can never disagree.
	val plan =
		if (renderRoot.children.isEmpty()) {
			paintOrder(baseOrder, drawOrderById).map(::RenderPlanDrawable)
		} else {
			renderPlan(renderRoot, drawOrderById, inputs.partDrawOrders)
		}
	val drawnPlan = filterPlan(plan) { it in posed && renderableById[it] == true && it in shownIds }
	return ResolvedPose(posed, drawnPlan, flattenRenderPlan(drawnPlan))
}

/**
 * Filters a render plan's drawable leaves by [isDrawn], dropping a composite node whose whole
 * subtree filtered away (compositing an empty layer would be a wasted pass, and the visibility
 * cascade lands here - a hidden part's drawables all fail the shown filter).
 *
 * @param List<RenderPlanNode> nodes   The plan nodes.
 * @param Function             isDrawn Whether a drawable is actually drawn this pose.
 * @return List<RenderPlanNode> The filtered plan.
 */
private fun filterPlan(nodes: List<RenderPlanNode>, isDrawn: (DrawableId) -> Boolean): List<RenderPlanNode> =
	nodes.mapNotNull { node ->
		when (node) {
			is RenderPlanDrawable -> node.takeIf { isDrawn(it.id) }
			is RenderPlanComposite -> {
				val children = filterPlan(node.children, isDrawn)
				if (children.isEmpty()) {
					null
				} else {
					RenderPlanComposite(node.partId, node.composite, children)
				}
			}
		}
	}