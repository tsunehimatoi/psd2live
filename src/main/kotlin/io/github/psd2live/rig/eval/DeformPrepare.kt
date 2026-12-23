package io.github.psd2live.rig.eval

import io.github.psd2live.rig.model.WeightedCell
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.rig.model.gridCorners
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.scalarOrNull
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
import kotlin.math.floor

/**
 * Backend-neutral per-pose deform inputs for one drawable - the cheap output of [preparePose]: which
 * keyform cells are active and their weights ([corners]), the mesh's baked parent-deformer transform
 * ([parentWorld]; null for a direct, deformer-less mesh), and the blended scalar attributes. [corners]
 * null means the mesh is hidden at this pose; [isParented] with a null [parentWorld] means a hidden
 * ancestor deformer (also hidden). Nothing here is per-vertex - the CPU finishes it in [applyCpuDeform],
 * and the GPU path uploads the same corners (→ weight uniforms) + baked transform instead.
 */
internal class DrawableDeformInputs(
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
)

/** Per-pose resolved attributes for one [SurfaceSlice] sharing [meshId]'s deformed vertex buffer. */
internal class SliceDeformInputs(
	val sliceId: DrawableId,
	val meshId: DrawableId,
	val drawOrder: Float,
	val opacity: Float,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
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
internal class PoseDeformInputs(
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

private fun normalizeParameterValue(param: Parameter, raw: Float): Float {
	val lo = minOf(param.min, param.max)
	val hi = maxOf(param.min, param.max)
	val span = hi - lo
	if (span <= 0f) return lo
	val value = if (raw.isFinite()) raw else param.default
	return if (param.repeat) {
		if (value in lo..hi) return value
		val offset = value - lo
		val wrapped = offset - floor((offset / span).toDouble()).toFloat() * span
		(lo + wrapped).coerceIn(lo, hi)
	} else {
		value.coerceIn(lo, hi)
	}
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
internal fun preparePose(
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
	val transformWorlds = buildTransformWorlds(evalModel.deformers, evalModel.bones, paramValue, defaultValue, channelOverrides)
	val boneSkins = computeBoneSkinTransforms(evalModel.deformers, evalModel.bones, transformWorlds, defaultValue)
	val drawables = ArrayList<DrawableDeformInputs>(evalModel.drawables.size)
	val hostParentWorlds = if (evalModel.surfaceSlices.isNotEmpty()) HashMap<DrawableId, DeformerWorld?>(evalModel.drawables.size) else null
	for (drawable in evalModel.drawables) {
		if (drawable.mesh?.positions == null) {
			continue
		}
		// An UNKEYED drawable renders at its rest mesh rather than vanishing: one full-weight corner into
		// an empty cell map contributes no deltas, and every blend site already treats a missing cell as a
		// zero contribution. Null corners keep meaning HIDDEN (a pose outside a keyed grid's range), so
		// "no grid" and "out of range" stay distinguishable - they are opposite outcomes.
		val grid = drawable.geometryGrid
		val corners = if (grid != null) gridCorners(grid, paramValue) else REST_CORNERS
		val parentDeformerId = drawable.parentDeformerId
		val parentWorld = parentDeformerId?.let { transformWorlds[it.raw] }
		hostParentWorlds?.put(drawable.id, parentWorld)
		val blend = meshBlendState(drawable, paramValue, defaultValue)
		val resolvedInfluences = resolveInfluences(drawable.influences, transformWorlds, boneSkins, paramValue, defaultValue)
		// Each channel resolves against its own track and falls back to the drawable's static; a channel
		// out of range never hides, which is the geometry grid's decision alone (corners == null above).
		val drawableOwner = KeyformOwner.Drawable(drawable.id)
		var drawOrder =
			drawable.channelGrids.scalarAt(
				FormChannel.DRAW_ORDER,
				drawable.drawOrder,
				paramValue,
				overrides?.get(KeyableTarget(drawableOwner, FormChannel.DRAW_ORDER)),
			)
		var opacity =
			drawable.channelGrids.scalarAt(
				FormChannel.OPACITY,
				drawable.opacity,
				paramValue,
				overrides?.get(KeyableTarget(drawableOwner, FormChannel.OPACITY)),
			)
		var multiplyColor =
			drawable.channelGrids.colorAt(
				FormChannel.MULTIPLY_COLOR,
				drawable.multiplyColor,
				paramValue,
				overrides?.get(KeyableTarget(drawableOwner, FormChannel.MULTIPLY_COLOR)),
			)
		var screenColor =
			drawable.channelGrids.colorAt(
				FormChannel.SCREEN_COLOR,
				drawable.screenColor,
				paramValue,
				overrides?.get(KeyableTarget(drawableOwner, FormChannel.SCREEN_COLOR)),
			)
		// Blend shapes: additive deltas on every channel the record carries, not just the scalars.  Each
		// contribution's form holds its stored delta plus the grid-at-default reference (added at import),
		// so subtracting that reference back out here recovers the delta exactly.  Opacity and the colours
		// clamp to [0,1] only AFTER summing - clamping per contribution would bias a record whose
		// neighbours pull the other way.  Draw order is left unrounded (the Umamo C++ Runtime rounds
		// (int)(0.001+v) at sort time; Umamo sorts floats - MOC3.md §5.6).
		if (blend != null) {
			for (contribution in blend.contributions) {
				val form = contribution.form
				drawOrder += contribution.weight * (form.drawOrder - blend.referenceDrawOrder)
				opacity += contribution.weight * (form.opacity - blend.referenceOpacity)
				multiplyColor =
					ColorRgb(
						multiplyColor.red + contribution.weight * (form.multiplyColor.red - blend.referenceMultiplyColor.red),
						multiplyColor.green +
							contribution.weight * (form.multiplyColor.green - blend.referenceMultiplyColor.green),
						multiplyColor.blue +
							contribution.weight * (form.multiplyColor.blue - blend.referenceMultiplyColor.blue),
					)
				screenColor =
					ColorRgb(
						screenColor.red + contribution.weight * (form.screenColor.red - blend.referenceScreenColor.red),
						screenColor.green + contribution.weight * (form.screenColor.green - blend.referenceScreenColor.green),
						screenColor.blue + contribution.weight * (form.screenColor.blue - blend.referenceScreenColor.blue),
					)
			}
			opacity = opacity.coerceIn(0f, 1f)
			multiplyColor = multiplyColor.coerceToUnit()
			screenColor = screenColor.coerceToUnit()
		}
		opacity = opacity.coerceIn(0f, 1f)
		multiplyColor = multiplyColor.coerceToUnit()
		screenColor = screenColor.coerceToUnit()
		// Then the parent deformer chain's accumulated channels. A deformer's opacity multiplies, its
		// multiply color multiplies, its screen color screens - each already folded over every ancestor
		// deformer by buildDeformerWorlds, so one composition here covers the whole chain. Clamped
		// because a blended color can leave [0,1] at the ends of a keyed range.
		parentWorld?.let { world ->
			opacity = (opacity * world.accumulatedOpacity).coerceIn(0f, 1f)
			multiplyColor =
				ColorRgb(
					(multiplyColor.red * world.accumulatedMultiplyColor.red).coerceIn(0f, 1f),
					(multiplyColor.green * world.accumulatedMultiplyColor.green).coerceIn(0f, 1f),
					(multiplyColor.blue * world.accumulatedMultiplyColor.blue).coerceIn(0f, 1f),
				)
			screenColor =
				ColorRgb(
					screenCompose(screenColor.red, world.accumulatedScreenColor.red).coerceIn(0f, 1f),
					screenCompose(screenColor.green, world.accumulatedScreenColor.green).coerceIn(0f, 1f),
					screenCompose(screenColor.blue, world.accumulatedScreenColor.blue).coerceIn(0f, 1f),
				)
		}
		drawables.add(
			DrawableDeformInputs(
				drawableId = drawable.id,
				corners = corners,
				parentWorld = parentWorld,
				isParented = parentDeformerId != null,
				drawOrder = drawOrder,
				opacity = opacity,
				multiplyColor = multiplyColor,
				screenColor = screenColor,
				blend = blend,
				influences = resolvedInfluences,
			),
		)
	}
	val slices = if (evalModel.surfaceSlices.isEmpty()) emptyList() else ArrayList<SliceDeformInputs>(evalModel.surfaceSlices.size).also { out ->
		for (slice in evalModel.surfaceSlices) {
			val sliceOwner = KeyformOwner.Drawable(slice.id)
			var drawOrder = slice.channelGrids.scalarAt(
				FormChannel.DRAW_ORDER, slice.drawOrder, paramValue,
				overrides?.get(KeyableTarget(sliceOwner, FormChannel.DRAW_ORDER)),
			)
			var opacity = slice.channelGrids.scalarAt(
				FormChannel.OPACITY, slice.opacity, paramValue,
				overrides?.get(KeyableTarget(sliceOwner, FormChannel.OPACITY)),
			)
			var multiplyColor = slice.channelGrids.colorAt(
				FormChannel.MULTIPLY_COLOR, slice.multiplyColor, paramValue,
				overrides?.get(KeyableTarget(sliceOwner, FormChannel.MULTIPLY_COLOR)),
			)
			var screenColor = slice.channelGrids.colorAt(
				FormChannel.SCREEN_COLOR, slice.screenColor, paramValue,
				overrides?.get(KeyableTarget(sliceOwner, FormChannel.SCREEN_COLOR)),
			)
			if (slice.blendShapes.isNotEmpty()) {
				val refOrder = slice.channelGrids.scalarAt(FormChannel.DRAW_ORDER, slice.drawOrder, defaultValue)
				val refOpacity = slice.channelGrids.scalarAt(FormChannel.OPACITY, slice.opacity, defaultValue)
				val refMul = slice.channelGrids.colorAt(FormChannel.MULTIPLY_COLOR, slice.multiplyColor, defaultValue)
				val refScr = slice.channelGrids.colorAt(FormChannel.SCREEN_COLOR, slice.screenColor, defaultValue)
				for (binding in slice.blendShapes) {
					val active = activeBlendKeys(binding, paramValue(binding.parameterId), limitMultiplier(binding.limits, paramValue))
					for (key in active) {
						val form = binding.forms[key.keyIndex] ?: continue
						drawOrder += key.weight * (form.drawOrder - refOrder)
						opacity += key.weight * (form.opacity - refOpacity)
						multiplyColor = ColorRgb(
							multiplyColor.red + key.weight * (form.multiplyColor.red - refMul.red),
							multiplyColor.green + key.weight * (form.multiplyColor.green - refMul.green),
							multiplyColor.blue + key.weight * (form.multiplyColor.blue - refMul.blue),
						)
						screenColor = ColorRgb(
							screenColor.red + key.weight * (form.screenColor.red - refScr.red),
							screenColor.green + key.weight * (form.screenColor.green - refScr.green),
							screenColor.blue + key.weight * (form.screenColor.blue - refScr.blue),
						)
					}
				}
			}
			opacity = opacity.coerceIn(0f, 1f)
			multiplyColor = multiplyColor.coerceToUnit()
			screenColor = screenColor.coerceToUnit()
			hostParentWorlds?.get(slice.meshId)?.let { world ->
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
			out.add(SliceDeformInputs(slice.id, slice.meshId, drawOrder, opacity, multiplyColor, screenColor))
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
internal fun applyCpuDeform(model: PuppetModel, inputs: PoseDeformInputs): DeformedGeometry {
	val drawableById = model.drawables.associateBy { it.id }
	val worldPositions = HashMap<DrawableId, FloatArray>(inputs.drawables.size)
	val drawOrders = HashMap<DrawableId, Float>(inputs.drawables.size)
	val opacities = HashMap<DrawableId, Float>(inputs.drawables.size)
	val multiplyColors = HashMap<DrawableId, ColorRgb>()
	val screenColors = HashMap<DrawableId, ColorRgb>()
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
		if (drawableInputs.multiplyColor != ColorRgb.MultiplyIdentity) multiplyColors[drawableInputs.drawableId] = drawableInputs.multiplyColor
		if (drawableInputs.screenColor != ColorRgb.ScreenIdentity) screenColors[drawableInputs.drawableId] = drawableInputs.screenColor
	}
	for (slice in inputs.slices) {
		val hostPositions = worldPositions[slice.meshId] ?: continue
		worldPositions[slice.sliceId] = hostPositions
		drawOrders[slice.sliceId] = slice.drawOrder
		opacities[slice.sliceId] = slice.opacity
		if (slice.multiplyColor != ColorRgb.MultiplyIdentity) multiplyColors[slice.sliceId] = slice.multiplyColor
		if (slice.screenColor != ColorRgb.ScreenIdentity) screenColors[slice.sliceId] = slice.screenColor
	}
	return DeformedGeometry(worldPositions, drawOrders, opacities, multiplyColors, screenColors,
		inputs.partDrawOrders, inputs.partCompositeStates)
}
