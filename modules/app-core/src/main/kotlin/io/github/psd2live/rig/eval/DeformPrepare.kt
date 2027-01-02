/** Prepares backend-neutral per-pose deformation inputs and finishes them on the CPU. */
package io.github.psd2live.rig.eval

import io.github.psd2live.format.eval.normalizeParameterScalar
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.WeightedCell
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.rig.model.gridCorners
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.scalarOrNull
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DEFAULT_DRAW_ORDER
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyableTarget
import io.github.psd2live.rig.model.KeyformOwner
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RenderGroup
import io.github.psd2live.rig.model.guideDrawableIds

/**
 * Backend-neutral per-pose deform inputs for one drawable - the cheap output of [preparePose]: which
 * keyform cells are active and their weights ([corners]), the mesh's baked parent-deformer transform
 * ([parentWorld]; null for a direct, deformer-less mesh), and the blended scalar attributes. [corners]
 * null means the mesh is hidden at this pose; [isParented] with a null [parentWorld] means a hidden
 * ancestor deformer (also hidden). Nothing here is per-vertex - the CPU finishes it in [applyCpuDeform],
 * and the GPU path uploads the same corners (→ weight uniforms) + baked transform instead.
 */
class DrawableDeformInputs(
	val drawableId: DrawableId,
	val corners: List<WeightedCell>?,
	val parentWorld: DeformerWorld?,
	val isParented: Boolean,
	val drawOrder: Float,
	val opacity: Float,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
	val blend: MeshBlendState? = null,
	val influences: List<ResolvedInfluence> = emptyList(),
	val inactive: Boolean = false,
)

/** Per-pose resolved attributes for one [SurfaceSlice] sharing [meshId]'s deformed vertex buffer. */
class SliceDeformInputs(
	val sliceId: DrawableId,
	val meshId: DrawableId,
	val drawOrder: Float,
	val opacity: Float,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
	val inactive: Boolean = false,
)

/**
 * The corner set of an entity with no keyform grid: one full-weight corner into a cell map that holds
 * nothing, so every blend contributes zero and the entity evaluates at its rest state.
 *
 * Shared rather than rebuilt per drawable per frame, and deliberately NOT an empty list - an empty corner
 * set would make the weights sum to zero, which is a different thing entirely.
 */
private val REST_CORNERS: List<WeightedCell> = listOf(WeightedCell(0, 1f))

/**
 * The full per-pose, backend-neutral deform inputs ([preparePose]'s output): per-drawable weights + baked
 * transforms and per-part render state. The CPU finishes it per vertex via [applyCpuDeform]; the GPU path
 * uploads the same data as uniforms instead of re-uploading every deformed vertex - that re-use is exactly
 * why the deformation is split into a cheap "prepare" and a backend-specific "apply".
 */
class PoseDeformInputs(
	val drawables: List<DrawableDeformInputs>,
	/** Pose-blended draw order per grouped part (animated part order); missing → the static value. */
	val partDrawOrders: Map<PartId, Float> = emptyMap(),
	/**
	 * Pose-blended composite channels per ISOLATED part (opacity, multiply/screen colors), present
	 * for every isolated group - a static or out-of-range part carries its PartComposite fallbacks,
	 * so the composite pass never has to re-derive them.
	 */
	val partCompositeStates: Map<PartId, PartRenderState> = emptyMap(),
	/** Resolved surface slices sharing their host mesh's deformed vertex buffer. */
	val slices: List<SliceDeformInputs> = emptyList(),
)

private data class ResolvedChannels(val drawOrder: Float, val opacity: Float, val multiplyColor: ColorRgb, val screenColor: ColorRgb)

private fun addWeightedColor(base: ColorRgb, target: ColorRgb, reference: ColorRgb, weight: Float): ColorRgb =
	ColorRgb(
		base.red + weight * (target.red - reference.red),
		base.green + weight * (target.green - reference.green),
		base.blue + weight * (target.blue - reference.blue),
	)

private fun resolveEntityChannels(
	ownerId: DrawableId, channelGrids: ChannelGrids,
	staticDrawOrder: Float, staticOpacity: Float, staticMultiply: ColorRgb, staticScreen: ColorRgb,
	paramValue: (ParameterId) -> Float, overrides: Map<KeyableTarget, ChannelValue>?,
	hasBlend: Boolean, refOrder: Float, refOpacity: Float, refMultiply: ColorRgb, refScreen: ColorRgb,
	forEachBlend: ((Float, Float, Float, ColorRgb, ColorRgb) -> Unit) -> Unit, parentWorld: DeformerWorld?, inactive: Boolean,
): ResolvedChannels {
	val owner = KeyformOwner.Drawable(ownerId)
	var drawOrder = channelGrids.scalarAt(FormChannel.DRAW_ORDER, staticDrawOrder, paramValue, overrides?.get(KeyableTarget(owner, FormChannel.DRAW_ORDER)))
	var opacity = channelGrids.scalarAt(FormChannel.OPACITY, staticOpacity, paramValue, overrides?.get(KeyableTarget(owner, FormChannel.OPACITY)))
	var multiplyColor = channelGrids.colorAt(FormChannel.MULTIPLY_COLOR, staticMultiply, paramValue, overrides?.get(KeyableTarget(owner, FormChannel.MULTIPLY_COLOR)))
	var screenColor = channelGrids.colorAt(FormChannel.SCREEN_COLOR, staticScreen, paramValue, overrides?.get(KeyableTarget(owner, FormChannel.SCREEN_COLOR)))
	// Blend shapes: additive deltas; clamp to [0,1] only after summing so neighbours do not bias each other.
	if (hasBlend) {
		forEachBlend { weight, fOrder, fOpacity, fMul, fScr ->
			drawOrder += weight * (fOrder - refOrder)
			opacity += weight * (fOpacity - refOpacity)
			multiplyColor = addWeightedColor(multiplyColor, fMul, refMultiply, weight)
			screenColor = addWeightedColor(screenColor, fScr, refScreen, weight)
		}
		opacity = opacity.coerceIn(0f, 1f)
	}
	opacity = opacity.coerceAtLeast(0f)
	multiplyColor = multiplyColor.coerceToUnit()
	screenColor = screenColor.coerceToUnit()
	parentWorld?.let { world ->
		opacity = (opacity * world.accumulatedOpacity).coerceIn(0f, 1f)
		multiplyColor = ColorRgb(
			(multiplyColor.red * world.accumulatedMultiplyColor.red).coerceIn(0f, 1f),
			(multiplyColor.green * world.accumulatedMultiplyColor.green).coerceIn(0f, 1f),
			(multiplyColor.blue * world.accumulatedMultiplyColor.blue).coerceIn(0f, 1f),
		)
		screenColor = ColorRgb(
			screenCompose(screenColor.red, world.accumulatedScreenColor.red).coerceIn(0f, 1f),
			screenCompose(screenColor.green, world.accumulatedScreenColor.green).coerceIn(0f, 1f),
			screenCompose(screenColor.blue, world.accumulatedScreenColor.blue).coerceIn(0f, 1f),
		)
	}
	return ResolvedChannels(drawOrder, if (inactive) 0f else opacity.coerceIn(0f, 1f), multiplyColor, screenColor)
}

private fun normalizeParameterValue(param: Parameter, raw: Float): Float =
	normalizeParameterScalar(param.min, param.max, param.default, param.repeat, raw)

private fun inactivePartIds(parts: List<Part>, paramValue: (ParameterId) -> Float): Set<PartId> {
	if (parts.none { !it.channelGrids.isEmpty }) return emptySet()
	val parentByPart = HashMap<PartId, PartId>()
	for (part in parts) {
		for (child in part.children) {
			if (child is OrgChild.Part) parentByPart[child.id] = part.id
		}
	}
	val ownOk = HashMap<PartId, Boolean>(parts.size)
	for (part in parts) {
		ownOk[part.id] = part.channelGrids.gridsByChannel.values.all { gridCorners(it, paramValue) != null }
	}
	val memo = HashMap<PartId, Boolean>(parts.size)
	fun isActive(id: PartId, depth: Int = 0): Boolean {
		memo[id]?.let { return it }
		if (depth > parts.size) return true
		val self = ownOk[id] ?: true
		val parentId = parentByPart[id]
		val result = self && (parentId == null || isActive(parentId, depth + 1))
		memo[id] = result
		return result
	}
	val inactive = HashSet<PartId>()
	for (part in parts) {
		if (!isActive(part.id)) inactive.add(part.id)
	}
	return inactive
}

private fun inactiveTransformIds(model: PuppetModel, inactiveParts: Set<PartId>): Set<String> {
	if (inactiveParts.isEmpty()) return emptySet()
	val parentOf = HashMap<String, String?>(model.deformers.size + model.bones.size)
	val partOf = HashMap<String, PartId?>(model.deformers.size + model.bones.size)
	for (d in model.deformers) {
		parentOf[d.id.raw] = d.parent?.raw
		partOf[d.id.raw] = d.partId
	}
	for (b in model.bones) {
		parentOf[b.id.raw] = b.parent
		partOf[b.id.raw] = b.partId
	}
	val memo = HashMap<String, Boolean>(parentOf.size)
	fun isInactive(id: String, depth: Int = 0): Boolean {
		memo[id]?.let { return it }
		if (depth > parentOf.size) return false
		val ownInactive = partOf[id]?.let { it in inactiveParts } ?: false
		val parentId = parentOf[id]
		val result = ownInactive || (parentId != null && parentId in parentOf && isInactive(parentId, depth + 1))
		memo[id] = result
		return result
	}
	val out = HashSet<String>()
	for (id in parentOf.keys) {
		if (isInactive(id)) out.add(id)
	}
	return out
}

/**
 * Computes the cheap, backend-neutral deform inputs for [model] at [parameters]: the multilinear keyform
 * weights per mesh and each mesh's baked deformer-cascade transform - never per-vertex geometry. Shared
 * verbatim by the CPU ([applyCpuDeform]) and the eventual GPU apply paths.
 *
 * @param PuppetModel model      The rig.
 * @param Map         parameters Parameter id → value (partial; the rest default).
 * @param Map         channelOverrides Pending unkeyed channel edits, which win over the stored value - how
 *   a value the user typed but has not keyed shows in the viewport without entering the document.
 * @return PoseDeformInputs The backend-neutral per-pose inputs.
 */
fun preparePose(
	model: PuppetModel,
	parameters: Map<ParameterId, Float>,
	channelOverrides: Map<KeyableTarget, ChannelValue> = emptyMap(),
): PoseDeformInputs {
	val evalModel = if (model.glues.isEmpty()) model else SeamInfluenceLifter.liftAll(model, channelOverrides)
	val paramById = evalModel.parameters.associateBy { it.id }
	val paramValue: (ParameterId) -> Float = { id ->
		val p = paramById[id]
		if (p != null) {
			val raw = parameters[id] ?: p.default
			normalizeParameterValue(p, raw)
		} else {
			parameters[id] ?: 0f
		}
	}
	val defaultValue: (ParameterId) -> Float = { paramById[it]?.default ?: 0f }
	// Null in the steady state (no pending unkeyed edit), so every lookup below short-circuits before
	// constructing its KeyableTarget key - the per-frame path otherwise allocated a handful of key
	// objects per entity purely to probe an empty map.
	val overrides = channelOverrides.takeIf { pending -> pending.isNotEmpty() }
	val inactiveParts = inactivePartIds(evalModel.parts, paramValue)
	val inactiveTransforms = inactiveTransformIds(evalModel, inactiveParts)
	val inactiveDrawablesFromParts = if (inactiveParts.isEmpty()) emptySet() else HashSet<DrawableId>().also { out ->
		for (part in evalModel.parts) {
			if (part.id !in inactiveParts) continue
			for (child in part.children) {
				if (child is OrgChild.Drawable) out.add(child.id)
			}
		}
	}
	val transformWorlds = buildTransformWorlds(evalModel.deformers, evalModel.bones, paramValue, defaultValue, channelOverrides)
	val boneSkins = computeBoneSkinTransforms(evalModel.deformers, evalModel.bones, transformWorlds, defaultValue, inactiveTransforms)
	val drawables = ArrayList<DrawableDeformInputs>(evalModel.drawables.size)
	val hostParentWorlds = if (evalModel.surfaceSlices.isNotEmpty()) HashMap<DrawableId, DeformerWorld?>(evalModel.drawables.size) else null
	val hostInactive = if (evalModel.surfaceSlices.isNotEmpty()) HashSet<DrawableId>() else null
	for (drawable in evalModel.drawables) {
		if (drawable.mesh?.positions == null) {
			continue
		}
		val grid = drawable.geometryGrid
		val corners = if (grid != null) gridCorners(grid, paramValue) else REST_CORNERS
		val parentDeformerId = drawable.parentDeformerId
		val parentWorld = parentDeformerId?.let { transformWorlds[it.raw] }
		hostParentWorlds?.put(drawable.id, parentWorld)
		val drawableInactive = (drawable.id in inactiveDrawablesFromParts) ||
			(parentDeformerId != null && parentDeformerId.raw in inactiveTransforms)
		if (drawableInactive) hostInactive?.add(drawable.id)
		val blend = meshBlendState(drawable, paramValue, defaultValue)
		val resolvedInfluences = resolveInfluences(drawable.influences, transformWorlds, boneSkins, paramValue, defaultValue, inactiveTransforms)
		// Each channel resolves against its own track and falls back to the drawable's static.
		val ch = resolveEntityChannels(
			drawable.id, drawable.channelGrids, drawable.drawOrder, drawable.opacity, drawable.multiplyColor, drawable.screenColor,
			paramValue, overrides, blend != null,
			blend?.referenceDrawOrder ?: 0f, blend?.referenceOpacity ?: 0f,
			blend?.referenceMultiplyColor ?: ColorRgb.MultiplyIdentity, blend?.referenceScreenColor ?: ColorRgb.ScreenIdentity,
			{ emit -> if (blend != null) for (c in blend.contributions) emit(c.weight, c.form.drawOrder, c.form.opacity, c.form.multiplyColor, c.form.screenColor) },
			parentWorld, drawableInactive,
		)
		drawables.add(
			DrawableDeformInputs(
				drawable.id, corners, parentWorld, parentDeformerId != null,
				ch.drawOrder, ch.opacity, ch.multiplyColor, ch.screenColor, blend, resolvedInfluences, drawableInactive,
			),
		)
	}
	val slices = if (evalModel.surfaceSlices.isEmpty()) emptyList() else ArrayList<SliceDeformInputs>(evalModel.surfaceSlices.size).also { out ->
		for (slice in evalModel.surfaceSlices) {
			val hasBlend = slice.blendShapes.isNotEmpty()
			val sliceInactive = (hostInactive != null && slice.meshId in hostInactive) || (slice.partId != null && slice.partId in inactiveParts)
			val ch = resolveEntityChannels(
				slice.id, slice.channelGrids, slice.drawOrder, slice.opacity, slice.multiplyColor, slice.screenColor,
				paramValue, overrides, hasBlend,
				if (hasBlend) slice.channelGrids.scalarAt(FormChannel.DRAW_ORDER, slice.drawOrder, defaultValue) else 0f,
				if (hasBlend) slice.channelGrids.scalarAt(FormChannel.OPACITY, slice.opacity, defaultValue) else 0f,
				if (hasBlend) slice.channelGrids.colorAt(FormChannel.MULTIPLY_COLOR, slice.multiplyColor, defaultValue) else ColorRgb.MultiplyIdentity,
				if (hasBlend) slice.channelGrids.colorAt(FormChannel.SCREEN_COLOR, slice.screenColor, defaultValue) else ColorRgb.ScreenIdentity,
				{ emit ->
					for (binding in slice.blendShapes) {
						for (key in activeBlendKeys(binding, paramValue(binding.parameterId), limitMultiplier(binding.limits, paramValue))) {
							binding.forms[key.keyIndex]?.let { form -> emit(key.weight, form.drawOrder, form.opacity, form.multiplyColor, form.screenColor) }
						}
					}
				},
				hostParentWorlds?.get(slice.meshId), sliceInactive,
			)
			out.add(SliceDeformInputs(slice.id, slice.meshId, ch.drawOrder, ch.opacity, ch.multiplyColor, ch.screenColor, sliceInactive))
		}
	}
	// Blend each group's (animated) part draw order, so the renderer can position whole groups per
	// pose - part groups with parameter-driven draw order swap front/back as their parameter moves.
	// The same walk blends each ISOLATED group's composite channels (opacity, multiply/screen
	// colors), falling back to the PartComposite statics when the part has no grid or the axis is
	// out of range.
	val partDrawOrders = HashMap<PartId, Float>()
	val partCompositeStates = HashMap<PartId, PartRenderState>()
	// The render tree carries a group's tracks but not its part's blend records, so the blend pass
	// needs the part itself.  Taken from the model, which memoizes it: this runs once per rendered
	// frame, so building the map here would allocate one entry per part per frame for data that is
	// immutable across all of them.
	val partsById = evalModel.partById

	fun blendGroupStates(group: RenderGroup) {
		val partId = group.partId
		val channels = group.channelGrids
		val partOwner = partId?.let { KeyformOwner.Part(it) }
		if (partId != null && partOwner != null) {
			// Null when the part has no draw-order track or the pose is out of its range; with no blend
			// record contributing either, the map entry is then left ABSENT so the renderer keeps the
			// part's static slot - the map's sparseness is the signal.
			val tracked =
				channels.scalarOrNull(
					FormChannel.DRAW_ORDER,
					paramValue,
					overrides?.get(KeyableTarget(partOwner, FormChannel.DRAW_ORDER)),
				)
			// A part-target blend record moves the slot too, and it can do so on a part with no track at
			// all - so an entry appears whenever EITHER contributes, with the static standing in as the
			// base when only the record does.
			val blendDelta = partsById[partId]?.let { part -> partBlendDrawOrderDelta(part, paramValue, defaultValue) }
			if (tracked != null || blendDelta != null) {
				val base = tracked ?: partsById[partId]?.drawOrder?.toFloat() ?: DEFAULT_DRAW_ORDER.toFloat()
				partDrawOrders[partId] = base + (blendDelta ?: 0f)
			}
		}
		val composite = group.composite
		if (partId != null && composite != null) {
			// Each composite channel resolves independently against its own static, so an isolated part
			// can key opacity alone without dragging its tints onto the same axes.
			var compOpacity = channels.scalarAt(
				FormChannel.OPACITY,
				composite.opacity,
				paramValue,
				partOwner?.let { owner -> overrides?.get(KeyableTarget(owner, FormChannel.OPACITY)) },
			)
			var compMultiply = channels.colorAt(
				FormChannel.MULTIPLY_COLOR,
				composite.multiplyColor,
				paramValue,
				partOwner?.let { owner -> overrides?.get(KeyableTarget(owner, FormChannel.MULTIPLY_COLOR)) },
			)
			var compScreen = channels.colorAt(
				FormChannel.SCREEN_COLOR,
				composite.screenColor,
				paramValue,
				partOwner?.let { owner -> overrides?.get(KeyableTarget(owner, FormChannel.SCREEN_COLOR)) },
			)
			partsById[partId]?.let { part ->
				deformerBlendChannelDeltas(
					part.blendShapes,
					channels,
					composite.opacity,
					composite.multiplyColor,
					composite.screenColor,
					paramValue,
					defaultValue,
				) { form -> DeformerBlendChannelDeltas(form.opacity, form.multiplyColor, form.screenColor) }?.let { deltas ->
					compOpacity += deltas.opacity
					compMultiply = ColorRgb(
						compMultiply.red + deltas.multiplyColor.red,
						compMultiply.green + deltas.multiplyColor.green,
						compMultiply.blue + deltas.multiplyColor.blue,
					)
					compScreen = ColorRgb(
						compScreen.red + deltas.screenColor.red,
						compScreen.green + deltas.screenColor.green,
						compScreen.blue + deltas.screenColor.blue,
					)
				}
			}
			partCompositeStates[partId] =
				PartRenderState(
					compOpacity.coerceIn(0f, 1f),
					compMultiply.coerceToUnit(),
					compScreen.coerceToUnit(),
				)
		}
		for (child in group.children) {
			if (child is RenderGroup) {
				blendGroupStates(child)
			}
		}
	}
	blendGroupStates(evalModel.renderRoot)
	return PoseDeformInputs(drawables, partDrawOrders, partCompositeStates, slices)
}

/**
 * Finishes [inputs] on the CPU: per drawable, blends the active corners into local positions, pushes them
 * through the baked parent transform, applies per-mesh influences, and negates Y. Output is identical
 * to evaluating the model in one pass.
 *
 * @param PuppetModel      model  The rig (for each drawable's base positions + grid).
 * @param PoseDeformInputs inputs The prepared per-pose inputs.
 * @return DeformedGeometry World positions + scalars per visible drawable.
 */
fun applyCpuDeform(model: PuppetModel, inputs: PoseDeformInputs): DeformedGeometry {
	val drawableById = model.drawables.associateBy { it.id }
	val worldPositions = HashMap<DrawableId, FloatArray>(inputs.drawables.size)
	val drawOrders = HashMap<DrawableId, Float>(inputs.drawables.size)
	val opacities = HashMap<DrawableId, Float>(inputs.drawables.size)
	val multiplyColors = HashMap<DrawableId, ColorRgb>()
	val screenColors = HashMap<DrawableId, ColorRgb>()
	val inactive = HashSet<DrawableId>()
	for (drawableInputs in inputs.drawables) {
		val corners = drawableInputs.corners ?: continue
		// A parented mesh whose ancestor deformer is hidden produces no geometry (the cascade omitted it).
		if (drawableInputs.isParented && drawableInputs.parentWorld == null) {
			continue
		}
		val drawable = drawableById[drawableInputs.drawableId] ?: continue
		val base = drawable.mesh?.positions ?: continue
		// A null grid is an unkeyed drawable, which deforms to its rest mesh - see preparePose.
		worldPositions[drawableInputs.drawableId] =
			deformMeshWorldFromCorners(
				drawable.geometryGrid,
				base,
				corners,
				drawableInputs.parentWorld,
				drawableInputs.blend,
				drawableInputs.influences,
			)
		drawOrders[drawableInputs.drawableId] = drawableInputs.drawOrder
		opacities[drawableInputs.drawableId] = drawableInputs.opacity
		if (drawableInputs.inactive) inactive += drawableInputs.drawableId
		if (drawableInputs.multiplyColor != ColorRgb.MultiplyIdentity) multiplyColors[drawableInputs.drawableId] = drawableInputs.multiplyColor
		if (drawableInputs.screenColor != ColorRgb.ScreenIdentity) screenColors[drawableInputs.drawableId] = drawableInputs.screenColor
	}
	for (slice in inputs.slices) {
		val hostPositions = worldPositions[slice.meshId] ?: continue
		worldPositions[slice.sliceId] = hostPositions
		drawOrders[slice.sliceId] = slice.drawOrder
		opacities[slice.sliceId] = slice.opacity
		if (slice.inactive) inactive += slice.sliceId
		if (slice.multiplyColor != ColorRgb.MultiplyIdentity) multiplyColors[slice.sliceId] = slice.multiplyColor
		if (slice.screenColor != ColorRgb.ScreenIdentity) screenColors[slice.sliceId] = slice.screenColor
	}
	return DeformedGeometry(worldPositions, drawOrders, opacities, multiplyColors, screenColors,
		inputs.partDrawOrders, inputs.partCompositeStates, inactive = inactive, guides = model.guideDrawableIds())
}
