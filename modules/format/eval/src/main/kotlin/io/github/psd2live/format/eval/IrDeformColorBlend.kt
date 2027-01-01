/** Blend-key, channel-cascade, parameter normalization, and mesh-offset helpers for RigIR deformation. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR

internal const val PI_F: Float = DEFORM_PI_F

internal fun screenCompose(a: Float, b: Float): Float = a + b - a * b

internal fun Rgb.coerceToUnit(): Rgb = Rgb(red.coerceIn(0f, 1f), green.coerceIn(0f, 1f), blue.coerceIn(0f, 1f))

internal class DeformerChannels(
	val opacity: Float,
	val multiplyColor: Rgb,
	val screenColor: Rgb,
)

internal class DeformerBlendChannelDeltas(
	val opacity: Float,
	val multiplyColor: Rgb,
	val screenColor: Rgb,
)

internal fun cascadeDeformerChannels(local: DeformerChannels, parent: IrDeformerWorld?): DeformerChannels {
	val localOpacity = local.opacity.coerceAtLeast(0f)
	val clampedMultiply = local.multiplyColor.coerceToUnit()
	val clampedScreen = local.screenColor.coerceToUnit()
	val parentOpacity = parent?.accumulatedOpacity ?: 1f
	val parentMultiply = parent?.accumulatedMultiplyColor ?: Rgb.White
	val parentScreen = parent?.accumulatedScreenColor ?: Rgb.Black
	return DeformerChannels(
		opacity = localOpacity * parentOpacity,
		multiplyColor = Rgb(
			clampedMultiply.red * parentMultiply.red,
			clampedMultiply.green * parentMultiply.green,
			clampedMultiply.blue * parentMultiply.blue,
		).coerceToUnit(),
		screenColor = Rgb(
			screenCompose(clampedScreen.red, parentScreen.red),
			screenCompose(clampedScreen.green, parentScreen.green),
			screenCompose(clampedScreen.blue, parentScreen.blue),
		).coerceToUnit(),
	)
}

internal fun withBlendChannelDeltas(
	local: DeformerChannels,
	deltas: DeformerBlendChannelDeltas?,
	hasBlendShapes: Boolean,
): DeformerChannels {
	if (deltas == null) {
		val opacity = if (hasBlendShapes) local.opacity.coerceIn(0f, 1f) else local.opacity.coerceAtLeast(0f)
		return DeformerChannels(opacity, local.multiplyColor.coerceToUnit(), local.screenColor.coerceToUnit())
	}
	return DeformerChannels(
		(local.opacity + deltas.opacity).coerceIn(0f, 1f),
		Rgb(
			local.multiplyColor.red + deltas.multiplyColor.red,
			local.multiplyColor.green + deltas.multiplyColor.green,
			local.multiplyColor.blue + deltas.multiplyColor.blue,
		).coerceToUnit(),
		Rgb(
			local.screenColor.red + deltas.screenColor.red,
			local.screenColor.green + deltas.screenColor.green,
			local.screenColor.blue + deltas.screenColor.blue,
		).coerceToUnit(),
	)
}

internal class ActiveBlendKey(val keyIndex: Int, val weight: Float)

internal fun activeBlendKeys(binding: BlendBinding<*>, value: Float, limitMultiplier: Float): List<ActiveBlendKey> {
	val keys = binding.keys
	if (limitMultiplier <= 0f || keys.size < 2) return emptyList()
	val active = ArrayList<ActiveBlendKey>(2)
	evalBlendBracket(keys.size, { keys[it] }, binding.neutralIndex, value, limitMultiplier) { keyIndex, weight ->
		active.add(ActiveBlendKey(keyIndex, weight))
	}
	return active
}

internal fun limitMultiplier(limits: List<BlendLimit>, paramValue: (String) -> Float): Float {
	var multiplier = 1f
	for (limit in limits) {
		val points = limit.points
		if (points.isEmpty()) continue
		val capped = evalPiecewiseLimit(points.size, { points[it].value }, { points[it].weight }, paramValue(limit.parameter))
		if (capped < multiplier) multiplier = capped
	}
	return multiplier
}

internal fun <F> deformerBlendChannelDeltas(
	bindings: List<BlendBinding<F>>,
	channels: Channels,
	staticOpacity: Float,
	staticMultiply: Rgb,
	staticScreen: Rgb,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	channelsOf: (F) -> DeformerBlendChannelDeltas,
): DeformerBlendChannelDeltas? {
	if (bindings.isEmpty()) return null
	var opacity = 0f
	var multiplyRed = 0f
	var multiplyGreen = 0f
	var multiplyBlue = 0f
	var screenRed = 0f
	var screenGreen = 0f
	var screenBlue = 0f
	var contributed = false
	var reference: DeformerBlendChannelDeltas? = null
	for (binding in bindings) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			if (reference == null) {
				reference = DeformerBlendChannelDeltas(
					channels.scalarAt(Channel.OPACITY, staticOpacity, defaultValue),
					channels.colorAt(Channel.MULTIPLY_COLOR, staticMultiply, defaultValue),
					channels.colorAt(Channel.SCREEN_COLOR, staticScreen, defaultValue),
				)
			}
			val c = channelsOf(form)
			contributed = true
			opacity += key.weight * (c.opacity - reference.opacity)
			multiplyRed += key.weight * (c.multiplyColor.red - reference.multiplyColor.red)
			multiplyGreen += key.weight * (c.multiplyColor.green - reference.multiplyColor.green)
			multiplyBlue += key.weight * (c.multiplyColor.blue - reference.multiplyColor.blue)
			screenRed += key.weight * (c.screenColor.red - reference.screenColor.red)
			screenGreen += key.weight * (c.screenColor.green - reference.screenColor.green)
			screenBlue += key.weight * (c.screenColor.blue - reference.screenColor.blue)
		}
	}
	return if (contributed) DeformerBlendChannelDeltas(opacity, Rgb(multiplyRed, multiplyGreen, multiplyBlue), Rgb(screenRed, screenGreen, screenBlue)) else null
}

internal fun warpBlendDeltas(
	warp: Deformer.Warp,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
): FloatArray? {
	if (warp.shapes.isEmpty()) return null
	var deltas: FloatArray? = null
	var reference: FloatArray? = null
	for (binding in warp.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			if (reference == null) {
				reference = warpControlPointsAt(warp.lattice, defaultValue) ?: FloatArray(form.points.size)
			}
			val target = deltas ?: FloatArray(form.points.size).also { deltas = it }
			val count = minOf(target.size, form.points.size, reference.size)
			for (i in 0 until count) {
				target[i] += key.weight * (form.points[i] - reference[i])
			}
		}
	}
	return deltas
}

internal class RotationBlendDeltas(val originX: Float, val originY: Float, val angle: Float, val scale: Float)

internal fun rotationBlendDeltas(
	rotation: Deformer.Rotation,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
): RotationBlendDeltas? {
	if (rotation.shapes.isEmpty()) return null
	var originX = 0f
	var originY = 0f
	var angle = 0f
	var scale = 0f
	var contributed = false
	var reference: Pivot? = null
	for (binding in rotation.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			if (reference == null) {
				reference = rotationFormAt(rotation.pivot, defaultValue) ?: Pivot(0f, 0f, 0f, 1f)
			}
			originX += key.weight * (form.x - reference.x)
			originY += key.weight * (form.y - reference.y)
			angle += key.weight * (form.angle - reference.angle)
			scale += key.weight * (form.scale - reference.scale)
			contributed = true
		}
	}
	return if (contributed) RotationBlendDeltas(originX, originY, angle, scale) else null
}

/**
 * Normalizes [raw] into [param]'s `[min, max]` range (non-finite falls back to `param.default`).
 * Repeating parameters preserve both endpoints `[lo, hi]` and wrap values strictly outside.
 */
public fun normalizeParameterValue(param: Parameter, raw: Float): Float =
	normalizeParameterScalar(param.min, param.max, param.default, param.repeat, raw)

internal fun normalizedParamLookup(ir: RigIR, parameters: Map<String, Float>): (String) -> Float {
	val byId = ir.parameters.associateBy { it.id }
	return { id ->
		val param = byId[id]
		if (param == null) {
			parameters[id]?.takeIf { it.isFinite() } ?: 0f
		} else {
			normalizeParameterValue(param, parameters[id] ?: param.default)
		}
	}
}

internal class MeshBlendContribution(val form: MeshShape, val weight: Float)

internal class MeshBlendState(
	val contributions: List<MeshBlendContribution>,
	/** The corners of the mesh's grid at the default pose, null without a grid or outside its keys. */
	val referenceCorners: List<WeightedCell>?,
	val referenceDrawOrder: Float,
	val referenceOpacity: Float,
	val referenceMultiplyColor: Rgb = Rgb.White,
	val referenceScreenColor: Rgb = Rgb.Black,
)

internal fun meshBlendState(mesh: Mesh, paramValue: (String) -> Float, defaultValue: (String) -> Float): MeshBlendState? {
	if (mesh.shapes.isEmpty()) return null
	val contributions = ArrayList<MeshBlendContribution>()
	for (binding in mesh.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			contributions.add(MeshBlendContribution(form, key.weight))
		}
	}
	return MeshBlendState(
		contributions = contributions,
		referenceCorners = mesh.offsets?.let { gridCorners(it, defaultValue) },
		referenceDrawOrder = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, defaultValue),
		referenceOpacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, defaultValue),
		referenceMultiplyColor = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, defaultValue),
		referenceScreenColor = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, defaultValue),
	)
}

internal fun partBlendDrawOrderDelta(part: Part, paramValue: (String) -> Float, defaultValue: (String) -> Float): Float? {
	if (part.shapes.isEmpty()) return null
	var delta = 0f
	var contributed = false
	var reference: Float? = null
	for (binding in part.shapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.shapes[key.keyIndex] ?: continue
			if (reference == null) {
				reference = part.channels.scalarAt(Channel.DRAW_ORDER, part.drawOrder.toFloat(), defaultValue)
			}
			contributed = true
			delta += key.weight * (form.drawOrder - reference)
		}
	}
	return if (contributed) delta else null
}

/**
 * [base] moved by [grid]'s offsets at [corners] and by the blend shapes in [contributions]. Shape offsets are targets:
 * they replace the offsets the default pose has at [referenceCorners]. Without a grid, or outside its keys (null
 * corners), the vertices are at rest.
 */
internal fun blendLocalFromCorners(
	grid: KeyGrid<MeshOffsets>?,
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
		else for (corner in at) sum.add(cells[corner.linearIndex]?.form?.deltas?.shared(), corner.weight * share)
	}
	addCorners(corners, 1f)
	var shaped = 0f
	for (contribution in contributions) {
		sum.add(contribution.form.deltas.shared(), contribution.weight)
		shaped += contribution.weight
	}
	if (shaped != 0f) addCorners(referenceCorners, -shaped)
	sum.finish()
	return out
}

internal fun sampleMeshLocal(grid: KeyGrid<MeshOffsets>, base: FloatArray, paramValue: (String) -> Float): FloatArray? {
	val corners = gridCorners(grid, paramValue) ?: return null
	return blendLocalFromCorners(grid, base, corners)
}
