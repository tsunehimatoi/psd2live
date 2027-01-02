/** CPU RigIR deformation evaluator producing world-space vertex positions and render channel states. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.compile.GeometryEvaluator
import io.github.psd2live.format.compile.GeometrySession
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR

private val REST_CORNERS: List<WeightedCell> = listOf(WeightedCell(0, 1f))

/** An isolated part's pose-blended composite channels. */
public class IrPartRenderState(
	public val opacity: Float,
	public val multiplyColor: Rgb,
	public val screenColor: Rgb,
)

/**
 * Computed render state for one parameter pose in Y-down-negated world space (matching Cubism/editor). [inactive] are
 * the meshes and slices whose part is out of its key range: they have positions but neither draw nor mask. Those out
 * of their own range or their deformers' have none.
 */
public class IrDeformedGeometry(
	public val worldPositions: Map<String, FloatArray>,
	public val drawOrder: Map<String, Float>,
	public val opacity: Map<String, Float>,
	public val multiplyColor: Map<String, Rgb> = emptyMap(),
	public val screenColor: Map<String, Rgb> = emptyMap(),
	public val partDrawOrders: Map<String, Float> = emptyMap(),
	public val partCompositeStates: Map<String, IrPartRenderState> = emptyMap(),
	public val inactive: Set<String> = emptySet(),
)

private fun deformMeshWorldFromCorners(
	grid: KeyGrid<MeshOffsets>?,
	base: FloatArray,
	corners: List<WeightedCell>,
	parent: IrDeformerWorld?,
	blend: MeshBlendState? = null,
	influences: List<ResolvedIrInfluence> = emptyList(),
): FloatArray {
	val local = blendLocalFromCorners(grid, base, corners, blend?.contributions.orEmpty(), blend?.referenceCorners)
	val world = FloatArray(local.size)
	val vertexCount = local.size / 2
	for (vertexIndex in 0 until vertexCount) {
		if (parent != null) {
			parent.apply(local[vertexIndex * 2], local[vertexIndex * 2 + 1], world, vertexIndex * 2)
		} else {
			world[vertexIndex * 2] = local[vertexIndex * 2]
			world[vertexIndex * 2 + 1] = local[vertexIndex * 2 + 1]
		}
	}
	if (influences.isNotEmpty()) {
		applyIrInfluencesPreFlip(base, world, influences)
	}
	for (vertexIndex in 0 until vertexCount) {
		world[vertexIndex * 2 + 1] = -world[vertexIndex * 2 + 1]
	}
	return world
}

/** CPU [RigIR] deformation evaluator matching the runtime and editor's keyform/deformer/influence math. */
public object IrDeformationEvaluator : GeometryEvaluator {
	override fun open(ir: RigIR): GeometrySession {
		val prepared = liftLegacyGlues(ir)
		return object : GeometrySession {
			override fun evaluate(parameters: Map<String, Float>): PoseGeometry {
				val geometry = evaluatePrepared(prepared, parameters, emptyMap())
				return PoseGeometry(
					positions = geometry.worldPositions.entries.associate { (id, points) ->
						id to FloatArray(points.size) { if (it % 2 == 0) points[it] else -points[it] }
					},
					opacity = geometry.opacity,
					drawOrder = geometry.drawOrder,
					multiplyColor = geometry.multiplyColor.mapValues { (_, c) -> floatArrayOf(c.red, c.green, c.blue) },
					screenColor = geometry.screenColor.mapValues { (_, c) -> floatArrayOf(c.red, c.green, c.blue) },
					inactive = geometry.inactive,
				)
			}

			override fun close() {}
		}
	}

	/** Evaluates [ir] at [parameters] (missing parameters fall back to their defaults) in world space (Y up). */
	public fun evaluate(
		ir: RigIR,
		parameters: Map<String, Float> = emptyMap(),
		channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
	): IrDeformedGeometry = evaluatePrepared(liftLegacyGlues(ir, channelOverrides), parameters, channelOverrides)

	private fun evaluatePrepared(
		ir: RigIR,
		parameters: Map<String, Float>,
		channelOverrides: Map<Pair<String, Channel>, ChannelValue>,
	): IrDeformedGeometry {
		val defaults = ir.parameters.associate { it.id to it.default }
		val paramValue = normalizedParamLookup(ir, parameters)
		val defaultValue: (String) -> Float = { defaults[it] ?: 0f }
		val overrides = channelOverrides.takeIf { it.isNotEmpty() }
		val inactiveParts = inactivePartIds(ir.parts, paramValue)
		val inactiveTransforms = inactiveTransformIds(ir.deformers, ir.bones, inactiveParts)
		val inactiveMeshesFromParts = if (inactiveParts.isEmpty()) emptySet() else HashSet<String>().also { out ->
			for (part in ir.parts) {
				if (part.id !in inactiveParts) continue
				for (child in part.children) {
					if (child is ChildRef.MeshRef) out.add(child.id)
				}
			}
		}
		val deformerWorlds = buildTransformWorlds(ir.deformers, ir.bones, paramValue, defaultValue, channelOverrides)
		val boneSkins = computeBoneSkinTransforms(ir.deformers, ir.bones, deformerWorlds, defaultValue, inactiveTransforms)

		val totalDrawables = ir.meshes.size + ir.surfaceSlices.size
		val worldPositions = HashMap<String, FloatArray>(totalDrawables)
		val drawOrders = HashMap<String, Float>(totalDrawables)
		val opacities = HashMap<String, Float>(totalDrawables)
		val multiplyColors = HashMap<String, Rgb>()
		val screenColors = HashMap<String, Rgb>()
		val hostParentWorlds = if (ir.surfaceSlices.isEmpty()) null else HashMap<String, IrDeformerWorld?>(ir.meshes.size)
		val inactive = HashSet<String>()

		for (mesh in ir.meshes) {
			val base = mesh.geometry?.positions?.shared() ?: continue
			val grid = mesh.offsets
			val corners = (if (grid != null) gridCorners(grid, paramValue) else REST_CORNERS) ?: continue
			val parentWorld = mesh.parent?.let { deformerWorlds[it] }
			if (mesh.parent != null && parentWorld == null) continue
			hostParentWorlds?.put(mesh.id, parentWorld)
			val meshInactive = (mesh.id in inactiveMeshesFromParts) ||
				(mesh.parent != null && mesh.parent in inactiveTransforms)
			if (meshInactive) inactive.add(mesh.id)

			val blend = meshBlendState(mesh, paramValue, defaultValue)
			val resolvedInfluences = resolveIrInfluences(mesh.influences, deformerWorlds, boneSkins, paramValue, defaultValue, inactiveTransforms)
			var drawOrder = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, paramValue, overrides?.get(mesh.id to Channel.DRAW_ORDER))
			var opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, paramValue, overrides?.get(mesh.id to Channel.OPACITY))
			var multiplyColor = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, paramValue, overrides?.get(mesh.id to Channel.MULTIPLY_COLOR))
			var screenColor = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, paramValue, overrides?.get(mesh.id to Channel.SCREEN_COLOR))
			if (blend != null) {
				for (contribution in blend.contributions) {
					val form = contribution.form
					drawOrder += contribution.weight * (form.drawOrder - blend.referenceDrawOrder)
					opacity += contribution.weight * (form.opacity - blend.referenceOpacity)
					multiplyColor = Rgb(
						multiplyColor.red + contribution.weight * (form.multiply.red - blend.referenceMultiplyColor.red),
						multiplyColor.green + contribution.weight * (form.multiply.green - blend.referenceMultiplyColor.green),
						multiplyColor.blue + contribution.weight * (form.multiply.blue - blend.referenceMultiplyColor.blue),
					)
					screenColor = Rgb(
						screenColor.red + contribution.weight * (form.screen.red - blend.referenceScreenColor.red),
						screenColor.green + contribution.weight * (form.screen.green - blend.referenceScreenColor.green),
						screenColor.blue + contribution.weight * (form.screen.blue - blend.referenceScreenColor.blue),
					)
				}
				opacity = opacity.coerceIn(0f, 1f)
			}
			opacity = opacity.coerceAtLeast(0f)
			multiplyColor = multiplyColor.coerceToUnit()
			screenColor = screenColor.coerceToUnit()
			parentWorld?.let { world ->
				opacity = (opacity * world.accumulatedOpacity).coerceIn(0f, 1f)
				multiplyColor = Rgb(
					(multiplyColor.red * world.accumulatedMultiplyColor.red).coerceIn(0f, 1f),
					(multiplyColor.green * world.accumulatedMultiplyColor.green).coerceIn(0f, 1f),
					(multiplyColor.blue * world.accumulatedMultiplyColor.blue).coerceIn(0f, 1f),
				)
				screenColor = Rgb(
					screenCompose(screenColor.red, world.accumulatedScreenColor.red).coerceIn(0f, 1f),
					screenCompose(screenColor.green, world.accumulatedScreenColor.green).coerceIn(0f, 1f),
					screenCompose(screenColor.blue, world.accumulatedScreenColor.blue).coerceIn(0f, 1f),
				)
			}
			opacity = if (meshInactive) 0f else opacity.coerceIn(0f, 1f)

			worldPositions[mesh.id] = deformMeshWorldFromCorners(grid, base, corners, parentWorld, blend, resolvedInfluences)
			drawOrders[mesh.id] = drawOrder
			opacities[mesh.id] = opacity
			if (multiplyColor != Rgb.White) multiplyColors[mesh.id] = multiplyColor
			if (screenColor != Rgb.Black) screenColors[mesh.id] = screenColor
		}

		for (slice in ir.surfaceSlices) {
			val hostVerts = worldPositions[slice.meshId] ?: continue
			val sliceInactive = slice.meshId in inactive || (slice.part != null && slice.part in inactiveParts)
			if (sliceInactive) inactive.add(slice.id)
			var drawOrder = slice.channels.scalarAt(Channel.DRAW_ORDER, slice.drawOrder, paramValue, overrides?.get(slice.id to Channel.DRAW_ORDER))
			var opacity = slice.channels.scalarAt(Channel.OPACITY, slice.opacity, paramValue, overrides?.get(slice.id to Channel.OPACITY))
			var multiplyColor = slice.channels.colorAt(Channel.MULTIPLY_COLOR, slice.multiply, paramValue, overrides?.get(slice.id to Channel.MULTIPLY_COLOR))
			var screenColor = slice.channels.colorAt(Channel.SCREEN_COLOR, slice.screen, paramValue, overrides?.get(slice.id to Channel.SCREEN_COLOR))
			if (slice.shapes.isNotEmpty()) {
				val refOrder = slice.channels.scalarAt(Channel.DRAW_ORDER, slice.drawOrder, defaultValue)
				val refOpacity = slice.channels.scalarAt(Channel.OPACITY, slice.opacity, defaultValue)
				val refMul = slice.channels.colorAt(Channel.MULTIPLY_COLOR, slice.multiply, defaultValue)
				val refScr = slice.channels.colorAt(Channel.SCREEN_COLOR, slice.screen, defaultValue)
				for (binding in slice.shapes) {
					val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
					for (key in active) {
						val form = binding.shapes[key.keyIndex] ?: continue
						drawOrder += key.weight * (form.drawOrder - refOrder)
						opacity += key.weight * (form.opacity - refOpacity)
						multiplyColor = Rgb(
							multiplyColor.red + key.weight * (form.multiply.red - refMul.red),
							multiplyColor.green + key.weight * (form.multiply.green - refMul.green),
							multiplyColor.blue + key.weight * (form.multiply.blue - refMul.blue),
						)
						screenColor = Rgb(
							screenColor.red + key.weight * (form.screen.red - refScr.red),
							screenColor.green + key.weight * (form.screen.green - refScr.green),
							screenColor.blue + key.weight * (form.screen.blue - refScr.blue),
						)
					}
				}
				opacity = opacity.coerceIn(0f, 1f)
			}
			opacity = opacity.coerceAtLeast(0f)
			multiplyColor = multiplyColor.coerceToUnit()
			screenColor = screenColor.coerceToUnit()
			hostParentWorlds?.get(slice.meshId)?.let { world ->
				opacity = (opacity * world.accumulatedOpacity).coerceIn(0f, 1f)
				multiplyColor = Rgb(
					(multiplyColor.red * world.accumulatedMultiplyColor.red).coerceIn(0f, 1f),
					(multiplyColor.green * world.accumulatedMultiplyColor.green).coerceIn(0f, 1f),
					(multiplyColor.blue * world.accumulatedMultiplyColor.blue).coerceIn(0f, 1f),
				)
				screenColor = Rgb(
					screenCompose(screenColor.red, world.accumulatedScreenColor.red).coerceIn(0f, 1f),
					screenCompose(screenColor.green, world.accumulatedScreenColor.green).coerceIn(0f, 1f),
					screenCompose(screenColor.blue, world.accumulatedScreenColor.blue).coerceIn(0f, 1f),
				)
			}
			opacity = if (sliceInactive) 0f else opacity.coerceIn(0f, 1f)
			worldPositions[slice.id] = hostVerts
			drawOrders[slice.id] = drawOrder
			opacities[slice.id] = opacity
			if (multiplyColor != Rgb.White) multiplyColors[slice.id] = multiplyColor
			if (screenColor != Rgb.Black) screenColors[slice.id] = screenColor
		}

		val partDrawOrders = HashMap<String, Float>()
		val partCompositeStates = HashMap<String, IrPartRenderState>()
		val partsById = ir.parts.associateBy { it.id }

		fun blendGroupStates(group: RenderGroup) {
			val partId = group.part
			val part = partId?.let { partsById[it] }
			if (partId != null) {
				val tracked = group.channels.scalarOrNull(Channel.DRAW_ORDER, paramValue, overrides?.get(partId to Channel.DRAW_ORDER))
				val blendDelta = part?.let { partBlendDrawOrderDelta(it, paramValue, defaultValue) }
				if (tracked != null || blendDelta != null) {
					val baseOrder = tracked ?: part?.drawOrder?.toFloat() ?: RigIR.DEFAULT_DRAW_ORDER.toFloat()
					partDrawOrders[partId] = baseOrder + (blendDelta ?: 0f)
				}
			}
			val composite = group.composite
			if (partId != null && composite != null) {
				var opacity = group.channels.scalarAt(Channel.OPACITY, composite.opacity, paramValue, overrides?.get(partId to Channel.OPACITY))
				var multiply = group.channels.colorAt(Channel.MULTIPLY_COLOR, composite.multiply, paramValue, overrides?.get(partId to Channel.MULTIPLY_COLOR))
				var screen = group.channels.colorAt(Channel.SCREEN_COLOR, composite.screen, paramValue, overrides?.get(partId to Channel.SCREEN_COLOR))
				if (part != null && part.shapes.isNotEmpty()) {
					val refOpacity = group.channels.scalarAt(Channel.OPACITY, composite.opacity, defaultValue)
					val refMul = group.channels.colorAt(Channel.MULTIPLY_COLOR, composite.multiply, defaultValue)
					val refScr = group.channels.colorAt(Channel.SCREEN_COLOR, composite.screen, defaultValue)
					for (binding in part.shapes) {
						val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
						for (key in active) {
							val form = binding.shapes[key.keyIndex] ?: continue
							opacity += key.weight * (form.opacity - refOpacity)
							multiply = Rgb(
								multiply.red + key.weight * (form.multiply.red - refMul.red),
								multiply.green + key.weight * (form.multiply.green - refMul.green),
								multiply.blue + key.weight * (form.multiply.blue - refMul.blue),
							)
							screen = Rgb(
								screen.red + key.weight * (form.screen.red - refScr.red),
								screen.green + key.weight * (form.screen.green - refScr.green),
								screen.blue + key.weight * (form.screen.blue - refScr.blue),
							)
						}
					}
				}
				partCompositeStates[partId] = IrPartRenderState(
					opacity.coerceIn(0f, 1f),
					multiply.coerceToUnit(),
					screen.coerceToUnit(),
				)
			}
			for (child in group.children) {
				if (child is RenderGroup) blendGroupStates(child)
			}
		}
		blendGroupStates(ir.renderRoot)

		return IrDeformedGeometry(worldPositions, drawOrders, opacities, multiplyColors, screenColors, partDrawOrders, partCompositeStates, inactive)
	}
}
