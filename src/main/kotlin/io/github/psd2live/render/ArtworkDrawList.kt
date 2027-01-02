/** Builds artwork draw lists and hierarchical composite render trees for both Skia and GPU painters. */
package io.github.psd2live.render

import io.github.psd2live.rig.model.AlphaBlendMode
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.RigRenderPlanComposite
import io.github.psd2live.rig.model.RigRenderPlanDrawable
import io.github.psd2live.rig.model.RigRenderPlanNode

/**
 * One textured mesh of the artwork pass, as both painters draw it.
 *
 * @property page        Atlas page the mesh samples.
 * @property opacity     Final opacity, the drawable's own times the pass alpha and any dimming.
 * @property tintColor   ARGB colour washed over the mesh's triangles after it is drawn, 0 for none.
 * @property tintAlpha   Strength of that wash.
 * @property maskIds     Meshes whose alpha clips this one, shown or hidden; an empty list draws it unclipped.
 * @property maskPages   The atlas page of each of [maskIds].
 * @property invertMask  The part shows only outside its masks instead of inside them.
 * @property blendMode   Colour blend with what is under the mesh.
 * @property alphaBlend  Alpha blend with what is under the mesh.
 * @property multiply    Multiply colour, applied to the texels' straight colour before [screen].
 * @property screen      Screen colour.
 * @property unmasked    Shown whole at the user's wish, so the groups around it drop their masks too.
 */
internal class ArtworkDraw(
	val drawableId: DrawableId,
	val page: Int,
	val opacity: Float,
	val tintColor: Int,
	val tintAlpha: Float,
	val maskIds: List<DrawableId>,
	val maskPages: IntArray = IntArray(0),
	val invertMask: Boolean = false,
	val blendMode: BlendMode = BlendMode.Normal,
	val alphaBlend: AlphaBlendMode = AlphaBlendMode.Over,
	val multiply: ColorRgb = ColorRgb.MultiplyIdentity,
	val screen: ColorRgb = ColorRgb.ScreenIdentity,
	val unmasked: Boolean = false,
) {
	/**
	 * Whether premultiplied fixed-function blending draws the mesh exactly: normal over, and the pre-5.3 add and
	 * multiply under any alpha blend. Every other pair composites against a copy of what is under it.
	 */
	val fixedFunction: Boolean get() = (alphaBlend == AlphaBlendMode.Over && blendMode.isLegacy) || blendMode.ignoresAlphaBlend

	val tinted: Boolean get() = multiply != ColorRgb.MultiplyIdentity || screen != ColorRgb.ScreenIdentity
}

/** Subtle hover tint strength over hovered triangles; paired with a crisp silhouette highlight. */
const val HOVER_TINT_STRENGTH = 0.06f

/** Default opacity multiplier for unselected parts in Dim focus mode. */
const val DEFAULT_DIM_UNSELECTED_OPACITY = 0.55f

/** What the artwork pass shows, decided once for both the Skia painter and the GPU renderer. */
data class ArtworkOptions(
	val alpha: Float = 1f,
	val visibleLayerIds: Set<String>? = null,
	val drawOrderOverrides: Map<String, Float> = emptyMap(),
	val dimUnselected: Boolean = false,
	val highlightedLayerIds: Set<String>? = null,
	val dimmedAlphaMultiplier: Float = DEFAULT_DIM_UNSELECTED_OPACITY,
	val tintLayerIds: Set<String>? = null,
	val tintColor: Int = 0,
	val tintAlpha: Float = HOVER_TINT_STRENGTH,
	/** The [highlightedLayerIds], or everything without them, draw whole: no mask clips them or the groups they are in. */
	val showUnmasked: Boolean = false,
)

internal object ArtworkDrawList {
	private val EMPTY_INT_ARRAY = IntArray(0)

	/** The meshes of [drawables] at [geometry] to draw, back to front. [modelShows] decides for one without a layer. */
	fun build(
		allDrawables: List<Drawable>,
		layerIdByDrawableId: Map<String, String>,
		pageByDrawableId: Map<String, Int>,
		referenceLayerIds: Set<String>,
		displayOrder: (Drawable) -> Float,
		geometry: RigDeformedGeometry,
		options: ArtworkOptions,
		modelShows: (Drawable) -> Boolean = { it.isVisible },
	): List<ArtworkDraw> {
		val drawables = allDrawables.filter { it.mesh != null && it.id in geometry.worldPositions }
			.sortedBy(displayOrder)
		val byId by lazy(LazyThreadSafetyMode.NONE) { allDrawables.associateBy { it.id } }
		val visible = options.visibleLayerIds
		val out = ArrayList<ArtworkDraw>(drawables.size)
		for (drawable in drawables) {
			val layerId = layerIdByDrawableId[drawable.id.raw]
			// A reference layer's quad has no atlas tile: the canvas draws its pixels on their own.
			if (layerId != null && layerId in referenceLayerIds) continue
			if (visible != null && layerId != null && layerId !in visible) continue
			if (visible != null && layerId == null && drawable.id.raw !in visible && !modelShows(drawable)) continue
			val highlighted = options.highlightedLayerIds == null ||
				(layerId != null && layerId in options.highlightedLayerIds) || drawable.id.raw in options.highlightedLayerIds
			val dim = if (options.dimUnselected && !highlighted) options.dimmedAlphaMultiplier else 1f
			val opacity = ((geometry.opacity[drawable.id] ?: drawable.opacity) * options.alpha * dim).coerceIn(0f, 1f)
			if (opacity <= 0.001f) continue
			val page = pageByDrawableId[drawable.id.raw] ?: drawable.texturePage
			val tinted = options.tintColor != 0 && options.tintLayerIds != null &&
				((layerId != null && layerId in options.tintLayerIds) || drawable.id.raw in options.tintLayerIds)
			val unmasked = options.showUnmasked && highlighted
			val masks = if (drawable.maskedBy.isEmpty() || unmasked) emptyList()
				else geometry.masksInEffect(drawable.maskedBy, drawable.invertMask, byId) ?: continue
			val maskPages = if (masks.isEmpty()) EMPTY_INT_ARRAY
				else IntArray(masks.size) { pageByDrawableId[masks[it].raw] ?: byId.getValue(masks[it]).texturePage }
			out += ArtworkDraw(drawable.id, page, opacity, if (tinted) options.tintColor else 0, options.tintAlpha, masks, maskPages,
				invertMask = masks.isNotEmpty() && drawable.invertMask, blendMode = drawable.blendMode, alphaBlend = drawable.alphaBlendMode,
				multiply = geometry.multiplyColor[drawable.id] ?: ColorRgb.MultiplyIdentity,
				screen = geometry.screenColor[drawable.id] ?: ColorRgb.ScreenIdentity, unmasked = unmasked)
		}
		return out
	}

	/** What the group of [node] is drawn through, as [RigDeformedGeometry.masksInEffect] has it. */
	fun groupMasks(
		node: RigRenderPlanComposite,
		drawsById: Map<DrawableId, ArtworkDraw>,
		drawablesById: Map<DrawableId, Drawable>,
		geometry: RigDeformedGeometry,
	): List<DrawableId>? {
		fun showsUnmasked(nodes: List<RigRenderPlanNode>): Boolean = nodes.any {
			when (it) {
				is RigRenderPlanDrawable -> drawsById[it.id]?.unmasked == true
				is RigRenderPlanComposite -> showsUnmasked(it.children)
			}
		}
		val composite = node.composite
		return if (showsUnmasked(node.children)) emptyList()
			else geometry.masksInEffect(composite.maskedBy, composite.invertMask, drawablesById)
	}

	/**
	 * Converts [plan] into a hierarchical [ArtworkNode] tree filtered to [draws], resolving group composite states
	 * and group mask textures once so [NativeCanvasRenderer] and [io.github.psd2live.ui.SkiaRigPainter] agree 1-to-1.
	 */
	fun buildNodes(
		plan: List<RigRenderPlanNode>?,
		allDrawables: List<Drawable>,
		pageByDrawableId: Map<String, Int>,
		geometry: RigDeformedGeometry,
		draws: List<ArtworkDraw>,
	): List<ArtworkNode> {
		if (plan == null || draws.isEmpty()) return emptyList()
		val drawsById = draws.associateBy { it.drawableId }
		val drawablesById = allDrawables.associateBy { it.id }
		fun convert(nodes: List<RigRenderPlanNode>): List<ArtworkNode> {
			val out = ArrayList<ArtworkNode>(nodes.size)
			for (node in nodes) when (node) {
				is RigRenderPlanDrawable -> drawsById[node.id]?.let { out += ArtworkNode.Leaf(it) }
				is RigRenderPlanComposite -> {
					val composite = node.composite
					val state = geometry.partCompositeStates[node.partId]
					val opacity = (state?.opacity ?: composite.opacity).coerceIn(0f, 1f)
					if (opacity <= 0.001f) continue
					val children = convert(node.children)
					if (children.isEmpty()) continue
					val multiply = state?.multiplyColor ?: composite.multiplyColor
					val screen = state?.screenColor ?: composite.screenColor
					val masks = groupMasks(node, drawsById, drawablesById, geometry) ?: continue
					val maskPages = IntArray(masks.size) {
						pageByDrawableId[masks[it].raw] ?: drawablesById.getValue(masks[it]).texturePage
					}
					out += ArtworkNode.Group(
						children = children,
						opacity = opacity,
						blendMode = composite.blendMode,
						alphaBlend = composite.alphaBlendMode,
						multiply = multiply,
						screen = screen,
						maskIds = masks,
						maskPages = maskPages,
						invertMask = masks.isNotEmpty() && composite.invertMask,
					)
				}
			}
			return out
		}
		return convert(plan)
	}
}

/** Hierarchical render tree for models with [io.github.psd2live.rig.model.RenderGroup] subtrees. */
internal sealed interface ArtworkNode {
	class Leaf(val draw: ArtworkDraw) : ArtworkNode

	class Group(
		val children: List<ArtworkNode>,
		val opacity: Float,
		val blendMode: BlendMode = BlendMode.Normal,
		val alphaBlend: AlphaBlendMode = AlphaBlendMode.Over,
		val multiply: ColorRgb = ColorRgb.MultiplyIdentity,
		val screen: ColorRgb = ColorRgb.ScreenIdentity,
		val maskIds: List<DrawableId> = emptyList(),
		val maskPages: IntArray = IntArray(0),
		val invertMask: Boolean = false,
	) : ArtworkNode {
		/**
		 * True when this group composites identically to drawing its children directly into the parent target
		 * (unmasked source-over at full opacity with neutral colors over children that also composite as Normal/Over).
		 */
		val drawsInPlace: Boolean =
			blendMode == BlendMode.Normal &&
				alphaBlend == AlphaBlendMode.Over &&
				maskIds.isEmpty() &&
				opacity >= 0.9999f &&
				multiply == ColorRgb.MultiplyIdentity &&
				screen == ColorRgb.ScreenIdentity &&
				children.all { child ->
					when (child) {
						is Leaf -> child.draw.blendMode == BlendMode.Normal && child.draw.alphaBlend == AlphaBlendMode.Over
						is Group -> child.blendMode == BlendMode.Normal && child.alphaBlend == AlphaBlendMode.Over
					}
				}
	}
}

internal class ArtworkPlan(
	val draws: List<ArtworkDraw>,
	val nodes: List<ArtworkNode>,
) {
	companion object {
		val EMPTY = ArtworkPlan(emptyList(), emptyList())
	}
}
