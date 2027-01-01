/** CPU RigIR deformation evaluator, transform hierarchy builder, mesh/canvas space mapping, and legacy glue lifter. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.compile.GeometryEvaluator
import io.github.psd2live.format.compile.GeometrySession
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal const val PI_F: Float = DEFORM_PI_F

private const val WARP_INVERSE_MAX_ITERATIONS: Int = 20
private const val WARP_INVERSE_JACOBIAN_STEP: Float = 1e-4f
private const val WARP_INVERSE_MAX_STEP: Float = 0.5f
private const val RIGID_INVERSE_MAX_ITERATIONS: Int = 24
private const val LATTICE_CENTRE: Float = 0.5f

private val REST_CORNERS: List<WeightedCell> = listOf(WeightedCell(0, 1f))

internal fun screenCompose(a: Float, b: Float): Float = a + b - a * b

internal fun Rgb.coerceToUnit(): Rgb = Rgb(red.coerceIn(0f, 1f), green.coerceIn(0f, 1f), blue.coerceIn(0f, 1f))

/** A rotation deformer's baked world affine: `x' = c15*y + c12*x + ox`, `y' = c13*y + c14*x + oy`. */
public class IrRotationXform(
	public val c12: Float,
	public val c13: Float,
	public val c14: Float,
	public val c15: Float,
	public val ox: Float,
	public val oy: Float,
) {
	public fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		out[outIndex] = c15 * y + c12 * x + ox
		out[outIndex + 1] = y * c13 + x * c14 + oy
	}
}

/** Builds an [IrRotationXform] from a rotation's world angle (degrees), scale, reflection flags, and origin. */
public fun rotationXform(
	angleDegrees: Float,
	scale: Float,
	flipX: Boolean,
	flipY: Boolean,
	ox: Float,
	oy: Float,
): IrRotationXform {
	val radians = angleDegrees * PI_F / 180f
	val sn = sin(radians.toDouble()).toFloat()
	val cs = cos(radians.toDouble()).toFloat()
	val fx = if (flipX) -1f else 1f
	val fy = if (flipY) -1f else 1f
	return IrRotationXform(
		c12 = cs * scale * fx,
		c13 = fy * cs * scale,
		c14 = fx * scale * sn,
		c15 = -sn * scale * fy,
		ox = ox,
		oy = oy,
	)
}

/** The squared convergence tolerance for the warp inverse, scaled to [cp]'s bounding extent. */
public fun warpInverseToleranceSquared(cp: FloatArray): Float {
	var minX = Float.MAX_VALUE
	var maxX = -Float.MAX_VALUE
	var minY = Float.MAX_VALUE
	var maxY = -Float.MAX_VALUE
	val pointCount = cp.size / 2
	for (pointIndex in 0 until pointCount) {
		val x = cp[pointIndex * 2]
		val y = cp[pointIndex * 2 + 1]
		minX = minOf(minX, x)
		maxX = maxOf(maxX, x)
		minY = minOf(minY, y)
		maxY = maxOf(maxY, y)
	}
	val span = max(maxX - minX, maxY - minY)
	val tolerance = max(1e-5f * span, 1e-6f)
	return tolerance * tolerance
}

/** Remaps one `(u, v)` point from [cpOld] to [cpNew] preserving its parent-space position. */
public fun warpRemapPoint(
	cpOld: FloatArray,
	cpNew: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	scratch: FloatArray = FloatArray(2),
	toleranceSquared: Float = warpInverseToleranceSquared(cpNew),
): Pair<Float, Float> {
	warpApply(cpOld, cols, rows, bilinear, u, v, scratch, 0)
	val targetX = scratch[0]
	val targetY = scratch[1]
	var currentU = u
	var currentV = v
	var bestU = currentU
	var bestV = currentV
	var bestErrorSquared = Float.MAX_VALUE
	val h = WARP_INVERSE_JACOBIAN_STEP
	for (iteration in 0 until RIGID_INVERSE_MAX_ITERATIONS) {
		warpApply(cpNew, cols, rows, bilinear, currentU, currentV, scratch, 0)
		val resX = scratch[0] - targetX
		val resY = scratch[1] - targetY
		val err = resX * resX + resY * resY
		if (err < bestErrorSquared) {
			bestErrorSquared = err
			bestU = currentU
			bestV = currentV
		}
		if (err <= toleranceSquared) break
		warpApply(cpNew, cols, rows, bilinear, currentU + h, currentV, scratch, 0)
		val dxDu = (scratch[0] - targetX - resX) / h
		val dyDu = (scratch[1] - targetY - resY) / h
		warpApply(cpNew, cols, rows, bilinear, currentU, currentV + h, scratch, 0)
		val dxDv = (scratch[0] - targetX - resX) / h
		val dyDv = (scratch[1] - targetY - resY) / h
		val det = dxDu * dyDv - dxDv * dyDu
		if (abs(det) < 1e-12f) break
		currentU += (-resX * dyDv + dxDv * resY) / det
		currentV += (-resY * dxDu + dyDu * resX) / det
	}
	return Pair(bestU, bestV)
}

/** Remaps interleaved `(u, v)` points from [cpOld] to [cpNew] preserving parent-space positions. */
public fun warpRemapPoints(
	cpOld: FloatArray,
	cpNew: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	points: FloatArray,
	scratch: FloatArray = FloatArray(2),
	toleranceSquared: Float = warpInverseToleranceSquared(cpNew),
): FloatArray {
	val out = FloatArray(points.size)
	for (i in points.indices step 2) {
		val (nu, nv) = warpRemapPoint(cpOld, cpNew, cols, rows, bilinear, points[i], points[i + 1], scratch, toleranceSquared)
		out[i] = nu
		out[i + 1] = nv
	}
	return out
}

/** A deformer's baked world transform and accumulated render channels. */
public sealed interface IrDeformerWorld {
	public val accY: Float
	public val accumulatedOpacity: Float
	public val accumulatedMultiplyColor: Rgb
	public val accumulatedScreenColor: Rgb
	public fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int)
}

/** A warp deformer's baked world lattice transform. */
public class IrWarpWorld(
	public val cp: FloatArray,
	public val cols: Int,
	public val rows: Int,
	public val bilinear: Boolean,
	override val accY: Float,
	override val accumulatedOpacity: Float = 1f,
	override val accumulatedMultiplyColor: Rgb = Rgb.White,
	override val accumulatedScreenColor: Rgb = Rgb.Black,
) : IrDeformerWorld {
	override fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		warpApply(cp, cols, rows, bilinear, x, y, out, outIndex)
	}
}

/** A rotation deformer's baked world affine transform. */
public class IrRotationWorld(
	public val xform: IrRotationXform,
	override val accY: Float,
	override val accumulatedOpacity: Float = 1f,
	override val accumulatedMultiplyColor: Rgb = Rgb.White,
	override val accumulatedScreenColor: Rgb = Rgb.Black,
	public val worldAngle: Float = 0f,
	public val flipY: Boolean = false,
) : IrDeformerWorld {
	override fun apply(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		xform.apply(x, y, out, outIndex)
	}
}

private class DeformerChannels(
	val opacity: Float,
	val multiplyColor: Rgb,
	val screenColor: Rgb,
)

private class DeformerBlendChannelDeltas(
	val opacity: Float,
	val multiplyColor: Rgb,
	val screenColor: Rgb,
)

private fun cascadeDeformerChannels(local: DeformerChannels, parent: IrDeformerWorld?): DeformerChannels {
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

private fun withBlendChannelDeltas(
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

private fun <F> deformerBlendChannelDeltas(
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

private fun warpBlendDeltas(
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

private class RotationBlendDeltas(val originX: Float, val originY: Float, val angle: Float, val scale: Float)

private fun rotationBlendDeltas(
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

private fun normalizedParamLookup(ir: RigIR, parameters: Map<String, Float>): (String) -> Float {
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

/** Builds every deformer's (and bone's) world transform top-down for [ir] at [parameters]. */
public fun buildDeformerWorlds(
	ir: RigIR,
	parameters: Map<String, Float> = emptyMap(),
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
): Map<String, IrDeformerWorld> {
	val defaults = ir.parameters.associate { it.id to it.default }
	return buildTransformWorlds(
		deformers = ir.deformers,
		bones = ir.bones,
		paramValue = normalizedParamLookup(ir, parameters),
		defaultValue = { defaults[it] ?: 0f },
		channelOverrides = channelOverrides,
	)
}

/** Builds every deformer's and bone's world transform top-down in one unified topological pass. */
public fun buildTransformWorlds(
	deformers: List<Deformer>,
	bones: List<Bone>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
): Map<String, IrDeformerWorld> {
	if (bones.isEmpty()) return buildDeformerWorlds(deformers, paramValue, defaultValue, channelOverrides)
	val total = deformers.size + bones.size
	val worlds = HashMap<String, IrDeformerWorld>(total)
	val knownIds = HashSet<String>(total)
	for (d in deformers) knownIds.add(d.id)
	for (b in bones) knownIds.add(b.id)
	var pendingDeformers = deformers
	var pendingBones = bones
	var passes = 0
	while ((pendingDeformers.isNotEmpty() || pendingBones.isNotEmpty()) && passes <= total + 2) {
		passes++
		val deferredDeformers = ArrayList<Deformer>()
		val deferredBones = ArrayList<Bone>()
		var built = false
		for (deformer in pendingDeformers) {
			val parentId = deformer.parent
			if (parentId != null && parentId in knownIds && parentId !in worlds) {
				deferredDeformers.add(deformer)
				continue
			}
			val parentWorld = parentId?.let { worlds[it] }
			val world = when (deformer) {
				is Deformer.Warp -> buildWarpWorld(deformer, paramValue, defaultValue, parentWorld, channelOverrides)
				is Deformer.Rotation -> buildRotationWorld(deformer, paramValue, defaultValue, parentWorld, channelOverrides)
			}
			if (world != null) {
				worlds[deformer.id] = world
				built = true
			}
		}
		for (bone in pendingBones) {
			if (!bone.enabled) continue
			val parentId = bone.parent
			if (parentId != null && parentId in knownIds && parentId !in worlds) {
				deferredBones.add(bone)
				continue
			}
			val parentWorld = parentId?.let { worlds[it] }
			val world = buildBoneWorld(bone, paramValue, defaultValue, parentWorld)
			if (world != null) {
				worlds[bone.id] = world
				built = true
			}
		}
		if (!built) break
		pendingDeformers = deferredDeformers
		pendingBones = deferredBones
	}
	return worlds
}

/** Builds a native [Bone]'s world transform given its [parentWorld]. */
public fun buildBoneWorld(
	bone: Bone,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	parentWorld: IrDeformerWorld?,
): IrRotationWorld? {
	var originX: Float
	var originY: Float
	var scaleAccum: Float
	var angleAccum: Float
	val grid = bone.pivot
	if (grid != null) {
		val corners = gridCorners(grid, paramValue) ?: return null
		val cells = cellsByLinearIndex(grid)
		originX = 0f
		originY = 0f
		scaleAccum = 0f
		angleAccum = 0f
		for (corner in corners) {
			val form = cells[corner.linearIndex]?.form ?: continue
			originX += corner.weight * form.x
			originY += corner.weight * form.y
			scaleAccum += corner.weight * form.scale
			angleAccum += corner.weight * form.angle
		}
	} else {
		originX = bone.restX
		originY = bone.restY
		scaleAccum = 1f
		angleAccum = 0f
	}
	if (bone.shapes.isNotEmpty()) {
		var dx = 0f; var dy = 0f; var da = 0f; var ds = 0f
		var ref: Pivot? = null
		for (binding in bone.shapes) {
			val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
			for (key in active) {
				val form = binding.shapes[key.keyIndex] ?: continue
				if (ref == null) ref = rotationFormAt(bone.pivot, defaultValue) ?: Pivot(bone.restX, bone.restY, 0f, 1f)
				dx += key.weight * (form.x - ref.x)
				dy += key.weight * (form.y - ref.y)
				da += key.weight * (form.angle - ref.angle)
				ds += key.weight * (form.scale - ref.scale)
			}
		}
		originX += dx; originY += dy; angleAccum += da; scaleAccum += ds
	}
	val angleDegrees = bone.restAngle + angleAccum
	val parentAccY = parentWorld?.accY ?: 1f
	val scale = parentAccY * scaleAccum
	val worldOriginX: Float
	val worldOriginY: Float
	val worldAngle: Float
	if (parentWorld == null) {
		worldOriginX = originX
		worldOriginY = originY
		worldAngle = angleDegrees
	} else if (parentWorld is IrRotationWorld) {
		val scratch = FloatArray(2)
		parentWorld.apply(originX, originY, scratch, 0)
		worldOriginX = scratch[0]
		worldOriginY = scratch[1]
		val half = (if (parentWorld.flipY) 180f else 0f) + (if (parentWorld.accY < 0f) 180f else 0f)
		worldAngle = parentWorld.worldAngle + angleDegrees + half
	} else {
		val scratch = FloatArray(2)
		parentWorld.apply(originX, originY, scratch, 0)
		val worldPosX = scratch[0]
		val worldPosY = scratch[1]
		val inherited = probeInheritedAngleRadians(originX, originY, worldPosX, worldPosY, -0.1f, scratch, parentWorld::apply)
		worldOriginX = worldPosX
		worldOriginY = worldPosY
		worldAngle = angleDegrees - inherited * 180f / PI_F
	}
	return IrRotationWorld(
		rotationXform(worldAngle, scale, bone.flipX, bone.flipY, worldOriginX, worldOriginY),
		scale,
		parentWorld?.accumulatedOpacity ?: 1f,
		parentWorld?.accumulatedMultiplyColor ?: Rgb.White,
		parentWorld?.accumulatedScreenColor ?: Rgb.Black,
		worldAngle,
		bone.flipY,
	)
}

private fun inactivePartIds(parts: List<Part>, paramValue: (String) -> Float): Set<String> {
	if (parts.none { it.channels.isNotEmpty() }) return emptySet()
	val parentByPart = HashMap<String, String>()
	for (part in parts) {
		for (child in part.children) {
			if (child is io.github.psd2live.format.model.ChildRef.PartRef) {
				parentByPart[child.id] = part.id
			}
		}
	}
	val ownOk = HashMap<String, Boolean>(parts.size)
	for (part in parts) {
		ownOk[part.id] = part.channels.values.all { gridCorners(it, paramValue) != null }
	}
	val activeMemo = HashMap<String, Boolean>(parts.size)
	fun isActive(id: String, depth: Int = 0): Boolean {
		activeMemo[id]?.let { return it }
		if (depth > parts.size) return true
		val self = ownOk[id] ?: true
		val parentId = parentByPart[id]
		val result = self && (parentId == null || isActive(parentId, depth + 1))
		activeMemo[id] = result
		return result
	}
	val inactive = HashSet<String>()
	for (part in parts) {
		if (!isActive(part.id)) inactive.add(part.id)
	}
	return inactive
}

private fun inactiveTransformIds(
	deformers: List<Deformer>,
	bones: List<Bone>,
	inactiveParts: Set<String>,
): Set<String> {
	if (inactiveParts.isEmpty()) return emptySet()
	val parentOf = HashMap<String, String?>(deformers.size + bones.size)
	val partOf = HashMap<String, String?>(deformers.size + bones.size)
	for (d in deformers) {
		parentOf[d.id] = d.parent
		partOf[d.id] = d.part
	}
	for (b in bones) {
		parentOf[b.id] = b.parent
		partOf[b.id] = b.part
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

internal fun computeBoneSkinTransforms(
	deformers: List<Deformer>,
	bones: List<Bone>,
	posedWorlds: Map<String, IrDeformerWorld>,
	defaultValue: (String) -> Float,
	inactiveTransforms: Set<String> = emptySet(),
): Map<String, BoneSkinMatrix> {
	if (bones.isEmpty()) return emptyMap()
	val bindWorlds = buildTransformWorlds(deformers, bones, defaultValue, defaultValue)
	val skins = HashMap<String, BoneSkinMatrix>(bones.size)
	for (bone in bones) {
		if (bone.id in inactiveTransforms) continue
		val posed = posedWorlds[bone.id] as? IrRotationWorld ?: continue
		val bind = bindWorlds[bone.id] as? IrRotationWorld ?: continue
		val bx = bind.xform
		val px = posed.xform
		skins[bone.id] = BoneSkinMatrix.fromWorldAffinePair(
			bx.c12, bx.c13, bx.c14, bx.c15, bx.ox, bx.oy,
			px.c12, px.c13, px.c14, px.c15, px.ox, px.oy,
		)
	}
	return skins
}

private class ResolvedIrInfluence(
	val influence: DeformInfluence,
	val effectiveIntensity: Float,
	val boneSkin: BoneSkinMatrix?,
	val deformerWorld: IrDeformerWorld?,
	val localCorners: List<WeightedCell>?,
	val localBlendContributions: List<MeshBlendContribution>,
	val localReferenceCorners: List<WeightedCell>?,
)

private fun trackScalarAt(grid: KeyGrid<ChannelValue>, fallback: Float, paramValue: (String) -> Float): Float {
	val corners = gridCorners(grid, paramValue) ?: return fallback
	val cells = cellsByLinearIndex(grid)
	var sum = 0f
	var hit = false
	for (corner in corners) {
		val scalar = cells[corner.linearIndex]?.form as? ChannelValue.Scalar ?: continue
		sum += corner.weight * scalar.value
		hit = true
	}
	return if (hit) sum else fallback
}

private fun resolveIrInfluences(
	influences: List<DeformInfluence>,
	transformWorlds: Map<String, IrDeformerWorld>,
	boneSkins: Map<String, BoneSkinMatrix>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	inactiveTransforms: Set<String> = emptySet(),
): List<ResolvedIrInfluence> {
	if (influences.isEmpty()) return emptyList()
	val resolved = ArrayList<ResolvedIrInfluence>(influences.size)
	for (inf in influences) {
		var phi = inf.intensity
		for (track in inf.intensityChannels) phi *= trackScalarAt(track, 1f, paramValue)
		for (mod in inf.intensityModulators) {
			val baseVal = mod.track?.let { trackScalarAt(it, mod.base, paramValue) } ?: mod.base
			val refVal = mod.track?.let { trackScalarAt(it, mod.base, defaultValue) } ?: mod.base
			var eff = baseVal
			for (binding in mod.shapes) {
				val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
				for (key in active) {
					val target = binding.shapes[key.keyIndex] ?: continue
					eff += key.weight * (target - refVal)
				}
			}
			phi *= eff.coerceIn(0f, 1f)
		}
		if (phi == 0f) continue
		val source = inf.source
		val boneSkin = (source as? InfluenceSource.Bone)?.let { boneSkins[it.boneId] }
		val deformerWorld = (source as? InfluenceSource.DeformerChain)?.deformerId?.let { id ->
			if (id in inactiveTransforms) null else transformWorlds[id]
		}
		if (source is InfluenceSource.Bone && boneSkin == null) continue
		if (source is InfluenceSource.DeformerChain && source.deformerId != null && deformerWorld == null) continue
		val localOffsets = inf.localOffsets
		val localCorners = localOffsets?.let { gridCorners(it, paramValue) }
		val localBlends = ArrayList<MeshBlendContribution>()
		for (binding in inf.localShapes) {
			val active = activeBlendKeys(binding, paramValue(binding.parameter), limitMultiplier(binding.limits, paramValue))
			for (key in active) {
				val form = binding.shapes[key.keyIndex] ?: continue
				localBlends.add(MeshBlendContribution(form, key.weight))
			}
		}
		val localReference = if (localBlends.isEmpty()) null else localOffsets?.let { gridCorners(it, defaultValue) }
		resolved.add(ResolvedIrInfluence(inf, phi, boneSkin, deformerWorld, localCorners, localBlends, localReference))
	}
	return resolved
}

/**
 * Evaluates a [DeformInfluence]'s effective intensity multiplier at [ir]'s default parameter pose
 * (`intensity * intensityChannels * intensityModulators`). Used by static-skinning export targets
 * so bone skin weights match the rest-pose evaluation semantics.
 */
public fun restInfluenceIntensity(ir: RigIR, influence: DeformInfluence): Float {
	val paramsById = ir.parameters.associateBy { it.id }
	val defaultValue: (String) -> Float = { id ->
		val p = paramsById[id]
		if (p != null) normalizeParameterValue(p, p.default) else 0f
	}
	var phi = influence.intensity
	for (track in influence.intensityChannels) phi *= trackScalarAt(track, 1f, defaultValue)
	for (mod in influence.intensityModulators) {
		val baseVal = mod.track?.let { trackScalarAt(it, mod.base, defaultValue) } ?: mod.base
		var eff = baseVal
		for (binding in mod.shapes) {
			val active = activeBlendKeys(binding, defaultValue(binding.parameter), limitMultiplier(binding.limits, defaultValue))
			for (key in active) {
				val target = binding.shapes[key.keyIndex] ?: continue
				eff += key.weight * (target - baseVal)
			}
		}
		phi *= eff.coerceIn(0f, 1f)
	}
	return phi
}

/** Where the source's own keys and shapes put the first [count] vertices of an influence, before its deformer moves them. */
private fun influenceLocal(res: ResolvedIrInfluence, base: FloatArray, count: Int): FloatArray {
	val inf = res.influence
	val rest = inf.sourceRestPositions?.shared()
	val sparse = inf.vertexIndices.shared()
	val at = FloatArray(count * 2)
	for (i in 0 until count) {
		val vertex = if (sparse.isNotEmpty()) sparse[i] else i
		val own = rest != null && i * 2 + 1 < rest.size
		if (!own && (vertex < 0 || vertex * 2 + 1 >= base.size)) continue
		at[i * 2] = if (own) rest[i * 2] else base[vertex * 2]
		at[i * 2 + 1] = if (own) rest[i * 2 + 1] else base[vertex * 2 + 1]
	}
	return blendLocalFromCorners(inf.localOffsets, at, res.localCorners, res.localBlendContributions, res.localReferenceCorners)
}

private fun applyIrInfluencesPreFlip(base: FloatArray, world: FloatArray, influences: List<ResolvedIrInfluence>) {
	if (influences.isEmpty()) return
	val vertexCount = world.size / 2
	var hasLbs = false
	var hasDqs = false
	for (res in influences) {
		when (res.influence.blendMode) {
			InfluenceBlendMode.SKIN_LBS -> hasLbs = true
			InfluenceBlendMode.SKIN_DQS -> hasDqs = true
			InfluenceBlendMode.WEIGHTED_SUM -> Unit
		}
	}
	if (hasDqs) applyIrBoneSkinDqs(world, vertexCount, influences)
	else if (hasLbs) applyIrBoneSkinLbs(world, vertexCount, influences)

	var deltaAccum: FloatArray? = null
	val scratch = FloatArray(2)
	for (res in influences) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.WEIGHTED_SUM) continue
		val phi = res.effectiveIntensity
		val sparse = inf.vertexIndices.shared()
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = inf.weights.shared()
		// Where the vertices are before the source's deformer moves them: at rest, by entry of the influence or by vertex of
		// the mesh, unless the source has keys or shapes of its own.
		val ownRest = inf.sourceRestPositions?.shared()
		val keyed = inf.localOffsets != null || res.localBlendContributions.isNotEmpty()
		val placed = inf.source is InfluenceSource.DeformerChain && (keyed || (if (ownRest != null) ownRest.size < count * 2 else base.size < world.size))
		val from = if (placed) influenceLocal(res, base, count) else ownRest ?: base
		val byEntry = placed || ownRest != null
		val acc = deltaAccum ?: FloatArray(world.size).also { deltaAccum = it }
		for (i in 0 until count) {
			if (i >= weights.size) break
			val alpha = weights[i] * phi
			if (alpha == 0f) continue
			val v = if (isSparse) sparse[i] else i
			if (v < 0 || v >= vertexCount) continue
			val vx = v * 2
			val selfX = world[vx]
			val selfY = world[vx + 1]
			val fx: Float
			val fy: Float
			when (inf.source) {
				is InfluenceSource.Bone -> {
					val skin = res.boneSkin ?: continue
					skin.applyAffine(selfX, selfY, scratch, 0)
					fx = scratch[0]; fy = scratch[1]
				}
				is InfluenceSource.DeformerChain -> {
					val at = if (byEntry) i * 2 else vx
					val lx = from[at]
					val ly = from[at + 1]
					val deformerWorld = res.deformerWorld
					if (deformerWorld != null) {
						deformerWorld.apply(lx, ly, scratch, 0)
						fx = scratch[0]; fy = scratch[1]
					} else {
						fx = lx; fy = ly
					}
				}
			}
			acc[vx] += alpha * (fx - selfX)
			acc[vx + 1] += alpha * (fy - selfY)
		}
	}
	deltaAccum?.let { acc ->
		for (i in world.indices) world[i] += acc[i]
	}
}

private fun applyIrBoneSkinLbs(world: FloatArray, vertexCount: Int, influences: List<ResolvedIrInfluence>) {
	val entries = influences.mapNotNull { res ->
		val skin = res.boneSkin ?: return@mapNotNull null
		val mode = res.influence.blendMode
		if (mode != InfluenceBlendMode.SKIN_LBS) return@mapNotNull null
		BoneSkinEntry(skin, res.effectiveIntensity, res.influence.vertexIndices.shared(), res.influence.weights.shared(), isLbs = true, isDqs = false)
	}
	if (entries.isNotEmpty()) applyBoneSkinLbs(world, vertexCount, entries)
}

private fun applyIrBoneSkinDqs(world: FloatArray, vertexCount: Int, influences: List<ResolvedIrInfluence>) {
	val entries = influences.mapNotNull { res ->
		val skin = res.boneSkin ?: return@mapNotNull null
		val mode = res.influence.blendMode
		if (mode != InfluenceBlendMode.SKIN_DQS && mode != InfluenceBlendMode.SKIN_LBS) return@mapNotNull null
		BoneSkinEntry(
			skin,
			res.effectiveIntensity,
			res.influence.vertexIndices.shared(),
			res.influence.weights.shared(),
			isLbs = mode == InfluenceBlendMode.SKIN_LBS,
			isDqs = mode == InfluenceBlendMode.SKIN_DQS,
		)
	}
	if (entries.isNotEmpty()) applyBoneSkinDqs(world, vertexCount, entries)
}

/** Builds every deformer's world transform top-down (parents first). */
public fun buildDeformerWorlds(
	deformers: List<Deformer>,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
): Map<String, IrDeformerWorld> {
	val worlds = HashMap<String, IrDeformerWorld>(deformers.size)
	val ids = deformers.mapTo(HashSet()) { it.id }
	var pending = deformers
	var passes = 0
	while (pending.isNotEmpty() && passes <= deformers.size + 2) {
		passes++
		val deferred = ArrayList<Deformer>()
		var built = false
		for (deformer in pending) {
			val parentId = deformer.parent
			val parentKnown = parentId == null || parentId !in ids || parentId in worlds
			if (!parentKnown) {
				deferred.add(deformer)
				continue
			}
			val parentWorld = parentId?.let { worlds[it] }
			val world = when (deformer) {
				is Deformer.Warp -> buildWarpWorld(deformer, paramValue, defaultValue, parentWorld, channelOverrides)
				is Deformer.Rotation -> buildRotationWorld(deformer, paramValue, defaultValue, parentWorld, channelOverrides)
			}
			if (world != null) {
				worlds[deformer.id] = world
				built = true
			}
		}
		if (!built) break
		pending = deferred
	}
	return worlds
}

private fun buildWarpWorld(
	warp: Deformer.Warp,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	parentWorld: IrDeformerWorld?,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue>,
): IrDeformerWorld? {
	val grid = warp.lattice ?: return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val cells = cellsByLinearIndex(grid)
	val pointCount = (warp.rows + 1) * (warp.columns + 1)
	val cp = FloatArray(pointCount * 2)
	for (corner in corners) {
		val controlPoints = cells[corner.linearIndex]?.form?.points ?: continue
		val count = minOf(cp.size, controlPoints.size)
		for (coordIndex in 0 until count) {
			cp[coordIndex] += corner.weight * controlPoints[coordIndex]
		}
	}
	warpBlendDeltas(warp, paramValue, defaultValue)?.let { deltas ->
		val count = minOf(cp.size, deltas.size)
		for (coordIndex in 0 until count) {
			cp[coordIndex] += deltas[coordIndex]
		}
	}
	val overrideFor: (Channel) -> ChannelValue? =
		if (channelOverrides.isEmpty()) ({ null })
		else ({ channel -> channelOverrides[warp.id to channel] })
	val channels = cascadeDeformerChannels(
		withBlendChannelDeltas(
			DeformerChannels(
				warp.channels.scalarAt(Channel.OPACITY, warp.opacity, paramValue, overrideFor(Channel.OPACITY)),
				warp.channels.colorAt(Channel.MULTIPLY_COLOR, warp.multiply, paramValue, overrideFor(Channel.MULTIPLY_COLOR)),
				warp.channels.colorAt(Channel.SCREEN_COLOR, warp.screen, paramValue, overrideFor(Channel.SCREEN_COLOR)),
			),
			deformerBlendChannelDeltas(warp.shapes, warp.channels, warp.opacity, warp.multiply, warp.screen, paramValue, defaultValue) {
				DeformerBlendChannelDeltas(it.opacity, it.multiply, it.screen)
			},
			hasBlendShapes = warp.shapes.isNotEmpty(),
		),
		parentWorld,
	)
	val parentAccY = parentWorld?.accY ?: 1f
	if (parentWorld != null) {
		for (pointIndex in 0 until pointCount) {
			parentWorld.apply(cp[pointIndex * 2], cp[pointIndex * 2 + 1], cp, pointIndex * 2)
		}
	}
	return IrWarpWorld(cp, warp.columns, warp.rows, warp.bilinear, parentAccY, channels.opacity, channels.multiplyColor, channels.screenColor)
}

/** Builds a rotation deformer's world transform given its [parentWorld]. */
public fun buildRotationWorld(
	rotation: Deformer.Rotation,
	paramValue: (String) -> Float,
	defaultValue: (String) -> Float,
	parentWorld: IrDeformerWorld?,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
): IrDeformerWorld? {
	val grid = rotation.pivot ?: return null
	val corners = gridCorners(grid, paramValue) ?: return null
	val cells = cellsByLinearIndex(grid)
	var originX = 0f
	var originY = 0f
	var scaleAccum = 0f
	var angleAccum = 0f
	for (corner in corners) {
		val form = cells[corner.linearIndex]?.form ?: continue
		originX += corner.weight * form.x
		originY += corner.weight * form.y
		scaleAccum += corner.weight * form.scale
		angleAccum += corner.weight * form.angle
	}
	val overrideFor: (Channel) -> ChannelValue? =
		if (channelOverrides.isEmpty()) ({ null })
		else ({ channel -> channelOverrides[rotation.id to channel] })
	val channels = cascadeDeformerChannels(
		withBlendChannelDeltas(
			DeformerChannels(
				rotation.channels.scalarAt(Channel.OPACITY, rotation.opacity, paramValue, overrideFor(Channel.OPACITY)),
				rotation.channels.colorAt(Channel.MULTIPLY_COLOR, rotation.multiply, paramValue, overrideFor(Channel.MULTIPLY_COLOR)),
				rotation.channels.colorAt(Channel.SCREEN_COLOR, rotation.screen, paramValue, overrideFor(Channel.SCREEN_COLOR)),
			),
			deformerBlendChannelDeltas(rotation.shapes, rotation.channels, rotation.opacity, rotation.multiply, rotation.screen, paramValue, defaultValue) {
				DeformerBlendChannelDeltas(it.opacity, it.multiply, it.screen)
			},
			hasBlendShapes = rotation.shapes.isNotEmpty(),
		),
		parentWorld,
	)
	rotationBlendDeltas(rotation, paramValue, defaultValue)?.let { deltas ->
		originX += deltas.originX
		originY += deltas.originY
		scaleAccum += deltas.scale
		angleAccum += deltas.angle
	}
	val flipX = rotation.channels.flagAt(Channel.FLIP_X, rotation.flipX, paramValue, overrideFor(Channel.FLIP_X))
	val flipY = rotation.channels.flagAt(Channel.FLIP_Y, rotation.flipY, paramValue, overrideFor(Channel.FLIP_Y))
	val angleDegrees = rotation.baseAngle + angleAccum
	val parentAccY = parentWorld?.accY ?: 1f
	val scale = parentAccY * scaleAccum
	val worldOriginX: Float
	val worldOriginY: Float
	val worldAngle: Float
	if (parentWorld == null) {
		worldOriginX = originX
		worldOriginY = originY
		worldAngle = angleDegrees
	} else if (parentWorld is IrRotationWorld) {
		val scratch = FloatArray(2)
		parentWorld.apply(originX, originY, scratch, 0)
		worldOriginX = scratch[0]
		worldOriginY = scratch[1]
		val half = (if (parentWorld.flipY) 180f else 0f) + (if (parentWorld.accY < 0f) 180f else 0f)
		worldAngle = parentWorld.worldAngle + angleDegrees + half
	} else {
		val scratch = FloatArray(2)
		parentWorld.apply(originX, originY, scratch, 0)
		val worldPosX = scratch[0]
		val worldPosY = scratch[1]
		val inherited = probeInheritedAngleRadians(originX, originY, worldPosX, worldPosY, -0.1f, scratch, parentWorld::apply)
		worldOriginX = worldPosX
		worldOriginY = worldPosY
		worldAngle = angleDegrees - inherited * 180f / PI_F
	}
	return IrRotationWorld(
		rotationXform(worldAngle, scale, flipX, flipY, worldOriginX, worldOriginY),
		scale,
		channels.opacity,
		channels.multiplyColor,
		channels.screenColor,
		worldAngle,
		flipY,
	)
}

/** An isolated part's pose-blended composite channels. */
public class IrPartRenderState(
	public val opacity: Float,
	public val multiplyColor: Rgb,
	public val screenColor: Rgb,
)

/** Computed render state for one parameter pose in Y-down-negated world space (matching Cubism/editor). */
public class IrDeformedGeometry(
	public val worldPositions: Map<String, FloatArray>,
	public val drawOrder: Map<String, Float>,
	public val opacity: Map<String, Float>,
	public val multiplyColor: Map<String, Rgb> = emptyMap(),
	public val screenColor: Map<String, Rgb> = emptyMap(),
	public val partDrawOrders: Map<String, Float> = emptyMap(),
	public val partCompositeStates: Map<String, IrPartRenderState> = emptyMap(),
)

private class MeshBlendContribution(val form: MeshShape, val weight: Float)

private class MeshBlendState(
	val contributions: List<MeshBlendContribution>,
	/** The corners of the mesh's grid at the default pose, null without a grid or outside its keys. */
	val referenceCorners: List<WeightedCell>?,
	val referenceDrawOrder: Float,
	val referenceOpacity: Float,
	val referenceMultiplyColor: Rgb = Rgb.White,
	val referenceScreenColor: Rgb = Rgb.Black,
)

private fun meshBlendState(mesh: Mesh, paramValue: (String) -> Float, defaultValue: (String) -> Float): MeshBlendState? {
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

private fun partBlendDrawOrderDelta(part: Part, paramValue: (String) -> Float, defaultValue: (String) -> Float): Float? {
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
private fun blendLocalFromCorners(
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

private fun sampleMeshLocal(grid: KeyGrid<MeshOffsets>, base: FloatArray, paramValue: (String) -> Float): FloatArray? {
	val corners = gridCorners(grid, paramValue) ?: return null
	return blendLocalFromCorners(grid, base, corners)
}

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
					if (child is io.github.psd2live.format.model.ChildRef.MeshRef) out.add(child.id)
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
		val hostInactive = if (ir.surfaceSlices.isEmpty()) null else HashSet<String>()

		for (mesh in ir.meshes) {
			val base = mesh.geometry?.positions?.shared() ?: continue
			val grid = mesh.offsets
			val corners = (if (grid != null) gridCorners(grid, paramValue) else REST_CORNERS) ?: continue
			val parentWorld = mesh.parent?.let { deformerWorlds[it] }
			if (mesh.parent != null && parentWorld == null) continue
			hostParentWorlds?.put(mesh.id, parentWorld)
			val meshInactive = (mesh.id in inactiveMeshesFromParts) ||
				(mesh.parent != null && mesh.parent in inactiveTransforms)
			if (meshInactive) hostInactive?.add(mesh.id)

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
			val sliceInactive = (hostInactive != null && slice.meshId in hostInactive) ||
				(slice.part != null && slice.part in inactiveParts)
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

		return IrDeformedGeometry(worldPositions, drawOrders, opacities, multiplyColors, screenColors, partDrawOrders, partCompositeStates)
	}
}

private const val LEGACY_LIFT_WEIGHT_EPS: Float = 1e-7f

private data class LegacyLiftTermKey(
	val originMesh: String,
	val originVertex: Int,
	val channelIds: List<Int>,
)

private data class LegacyLiftTermMeta(
	val weight: Float,
	val groupId: String?,
	val order: Int,
)

private data class LegacyLiftBucketKey(
	val originMesh: String,
	val channelIds: List<Int>,
	val groupId: String?,
	val order: Int,
)

private data class LegacyLiftVertexEntry(
	val targetVertex: Int,
	val originVertex: Int,
	val weight: Float,
)

/**
 * Lifts any legacy cross-mesh bindings (`ir.glues`) once at load/prepare time into per-mesh
 * independent [DeformInfluence] (`WEIGHTED_SUM`) entries via exact symbolic linear expansion.
 */
private fun liftLegacyGlues(
	ir: RigIR,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
): RigIR {
	if (ir.glues.isEmpty()) return ir
	val meshById = ir.meshes.associateBy { it.id }
	val dynamicChannels = ArrayList<KeyGrid<ChannelValue>>()
	val state = HashMap<String, HashMap<Int, MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta>>>()

	fun exprOf(meshId: String, vertex: Int): MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta> {
		val byVertex = state.getOrPut(meshId) { HashMap() }
		return byVertex.getOrPut(vertex) {
			LinkedHashMap<LegacyLiftTermKey, LegacyLiftTermMeta>().apply {
				put(LegacyLiftTermKey(meshId, vertex, emptyList()), LegacyLiftTermMeta(1f, null, -1))
			}
		}
	}

	fun mergeInto(
		target: MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta>,
		key: LegacyLiftTermKey,
		deltaWeight: Float,
		groupId: String?,
		order: Int,
	) {
		if (abs(deltaWeight) < LEGACY_LIFT_WEIGHT_EPS) return
		val prev = target[key]
		if (prev == null) {
			target[key] = LegacyLiftTermMeta(deltaWeight, groupId, order)
		} else {
			val nextWeight = prev.weight + deltaWeight
			if (abs(nextWeight) < LEGACY_LIFT_WEIGHT_EPS) {
				target.remove(key)
			} else {
				target[key] = LegacyLiftTermMeta(nextWeight, prev.groupId ?: groupId, if (prev.order >= 0) prev.order else order)
			}
		}
	}

	for ((glueIndex, glue) in ir.glues.withIndex()) {
		val meshA = meshById[glue.meshA] ?: continue
		val meshB = meshById[glue.meshB] ?: continue
		val vertCountA = (meshA.geometry?.positions?.size ?: 0) / 2
		val vertCountB = (meshB.geometry?.positions?.size ?: 0) / 2
		if (vertCountA == 0 || vertCountB == 0 || glue.pairs.isEmpty()) continue

		val groupId = glue.id?.takeIf { it.isNotEmpty() } ?: "Seam_${glue.meshA}_${glue.meshB}_$glueIndex"
		val override = channelOverrides.takeIf { it.isNotEmpty() }?.let {
			glue.id?.let { id -> it[id to Channel.GLUE_INTENSITY] }
				?: it["${glue.meshA}->${glue.meshB}" to Channel.GLUE_INTENSITY]
		} as? ChannelValue.Scalar
		val dynamicTrack = if (override != null) null else glue.channels[Channel.GLUE_INTENSITY]
		val dynamicChannelId = if (dynamicTrack != null) {
			dynamicChannels.add(dynamicTrack)
			dynamicChannels.lastIndex
		} else {
			-1
		}
		val staticIntensity = when {
			override != null -> override.value
			dynamicTrack == null -> glue.intensity
			else -> 1f
		}
		if (dynamicTrack == null && abs(staticIntensity) < LEGACY_LIFT_WEIGHT_EPS) continue

		for (pair in glue.pairs) {
			if (pair.a !in 0 until vertCountA || pair.b !in 0 until vertCountB) continue
			if (abs(pair.weightA) < LEGACY_LIFT_WEIGHT_EPS && abs(pair.weightB) < LEGACY_LIFT_WEIGHT_EPS) continue

			val snapA = exprOf(glue.meshA, pair.a).toMap()
			val snapB = exprOf(glue.meshB, pair.b).toMap()

			fun applyUpdate(
				targetMesh: String,
				targetVertex: Int,
				selfSnap: Map<LegacyLiftTermKey, LegacyLiftTermMeta>,
				otherSnap: Map<LegacyLiftTermKey, LegacyLiftTermMeta>,
				weight: Float,
			) {
				if (abs(weight) < LEGACY_LIFT_WEIGHT_EPS) return
				val next = LinkedHashMap<LegacyLiftTermKey, LegacyLiftTermMeta>()
				if (dynamicChannelId < 0) {
					val f = weight * staticIntensity
					val invF = 1f - f
					for ((k, meta) in selfSnap) {
						mergeInto(next, k, meta.weight * invF, meta.groupId, meta.order)
					}
					for ((k, meta) in otherSnap) {
						val g = meta.groupId ?: groupId
						val o = if (meta.order >= 0) meta.order else glueIndex
						mergeInto(next, k, meta.weight * f, g, o)
					}
				} else {
					for ((k, meta) in selfSnap) {
						mergeInto(next, k, meta.weight, meta.groupId, meta.order)
					}
					for ((k, meta) in otherSnap) {
						val nextCh = (k.channelIds + dynamicChannelId).sorted()
						val g = meta.groupId ?: groupId
						val o = if (meta.order >= 0) meta.order else glueIndex
						mergeInto(next, LegacyLiftTermKey(k.originMesh, k.originVertex, nextCh), meta.weight * weight, g, o)
					}
					for ((k, meta) in selfSnap) {
						val nextCh = (k.channelIds + dynamicChannelId).sorted()
						val g = meta.groupId ?: groupId
						val o = if (meta.order >= 0) meta.order else glueIndex
						mergeInto(next, LegacyLiftTermKey(k.originMesh, k.originVertex, nextCh), -meta.weight * weight, g, o)
					}
				}
				state.getOrPut(targetMesh) { HashMap() }[targetVertex] = next
			}

			applyUpdate(glue.meshA, pair.a, snapA, snapB, pair.weightA)
			applyUpdate(glue.meshB, pair.b, snapB, snapA, pair.weightB)
		}
	}

	if (state.isEmpty()) return ir.copy(glues = emptyList())

	val liftedMeshes = ir.meshes.map { mesh ->
		val byVertex = state[mesh.id] ?: return@map mesh
		val buckets = LinkedHashMap<LegacyLiftBucketKey, ArrayList<LegacyLiftVertexEntry>>()
		for (v in byVertex.keys.sorted()) {
			val terms = byVertex[v] ?: continue
			for ((key, meta) in terms) {
				if (key.originMesh == mesh.id && key.originVertex == v) continue
				if (abs(meta.weight) < LEGACY_LIFT_WEIGHT_EPS) continue
				val bucketKey = LegacyLiftBucketKey(
					originMesh = key.originMesh,
					channelIds = key.channelIds,
					groupId = meta.groupId,
					order = if (meta.order >= 0) meta.order else 0,
				)
				buckets.getOrPut(bucketKey) { ArrayList() }.add(LegacyLiftVertexEntry(v, key.originVertex, meta.weight))
			}
		}
		if (buckets.isEmpty()) return@map mesh

		val lifted = ArrayList<DeformInfluence>(buckets.size)
		for ((bucketKey, allEntries) in buckets) {
			val srcMesh = meshById[bucketKey.originMesh] ?: continue
			val srcBase = srcMesh.geometry?.positions?.shared() ?: continue
			val tracks = bucketKey.channelIds.map { dynamicChannels[it] }
			val layers = partitionUniqueLiftVertices(allEntries)
			for ((layerIdx, entries) in layers.withIndex()) {
				val count = entries.size
				val vertexIndices = IntArray(count)
				val weights = FloatArray(count)
				val restPositions = FloatArray(count * 2)
				val originVertices = IntArray(count)
				for (i in 0 until count) {
					val e = entries[i]
					vertexIndices[i] = e.targetVertex
					weights[i] = e.weight
					originVertices[i] = e.originVertex
					val srcIdx = e.originVertex * 2
					if (srcIdx + 1 < srcBase.size) {
						restPositions[i * 2] = srcBase[srcIdx]
						restPositions[i * 2 + 1] = srcBase[srcIdx + 1]
					}
				}
				val slicedOffsets = sliceLiftOffsets(srcMesh.offsets, originVertices)
				val slicedShapes = sliceLiftShapes(srcMesh.shapes, originVertices)
				val idSuffix = if (layerIdx == 0) "" else "_$layerIdx"
				val infId = bucketKey.groupId?.let { "${it}_${mesh.id}$idSuffix" }
				lifted.add(
					DeformInfluence(
						source = InfluenceSource.DeformerChain(srcMesh.parent),
						weights = Floats.wrap(weights),
						blendMode = InfluenceBlendMode.WEIGHTED_SUM,
						vertexIndices = Ints.wrap(vertexIndices),
						intensity = 1f,
						intensityChannels = tracks,
						sourceRestPositions = Floats.wrap(restPositions),
						localOffsets = slicedOffsets,
						localShapes = slicedShapes,
						id = infId,
						groupId = bucketKey.groupId,
						order = bucketKey.order,
					),
				)
			}
		}
		if (lifted.isEmpty()) mesh else mesh.copy(influences = mesh.influences + lifted)
	}
	return ir.copy(meshes = liftedMeshes, glues = emptyList())
}

private fun partitionUniqueLiftVertices(entries: List<LegacyLiftVertexEntry>): List<List<LegacyLiftVertexEntry>> {
	val layers = ArrayList<ArrayList<LegacyLiftVertexEntry>>()
	val seenPerLayer = ArrayList<HashSet<Int>>()
	for (entry in entries) {
		var placed = false
		for (i in layers.indices) {
			if (seenPerLayer[i].add(entry.targetVertex)) {
				layers[i].add(entry)
				placed = true
				break
			}
		}
		if (!placed) {
			layers.add(arrayListOf(entry))
			seenPerLayer.add(hashSetOf(entry.targetVertex))
		}
	}
	return layers
}

private fun sliceLiftOffsets(grid: KeyGrid<MeshOffsets>?, originVertices: IntArray): KeyGrid<MeshOffsets>? {
	if (grid == null || originVertices.isEmpty()) return null
	var anyNonZero = false
	val slicedCells = ArrayList<KeyCell<MeshOffsets>>(grid.cells.size)
	for (cell in grid.cells) {
		val srcDeltas = cell.form.deltas.shared()
		val out = FloatArray(originVertices.size * 2)
		for (i in originVertices.indices) {
			val srcIdx = originVertices[i] * 2
			if (srcIdx + 1 < srcDeltas.size) {
				val dx = srcDeltas[srcIdx]
				val dy = srcDeltas[srcIdx + 1]
				out[i * 2] = dx
				out[i * 2 + 1] = dy
				if (dx != 0f || dy != 0f) anyNonZero = true
			}
		}
		slicedCells.add(KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(out))))
	}
	return if (anyNonZero) KeyGrid(grid.axes, slicedCells) else null
}

private fun sliceLiftShapes(bindings: List<BlendBinding<MeshShape>>, originVertices: IntArray): List<BlendBinding<MeshShape>> {
	if (bindings.isEmpty() || originVertices.isEmpty()) return emptyList()
	val result = ArrayList<BlendBinding<MeshShape>>()
	for (binding in bindings) {
		var anyNonZero = false
		val slicedShapes = binding.shapes.map { shape ->
			if (shape == null) null
			else {
				val srcDeltas = shape.deltas.shared()
				val out = FloatArray(originVertices.size * 2)
				for (i in originVertices.indices) {
					val srcIdx = originVertices[i] * 2
					if (srcIdx + 1 < srcDeltas.size) {
						val dx = srcDeltas[srcIdx]
						val dy = srcDeltas[srcIdx + 1]
						out[i * 2] = dx
						out[i * 2 + 1] = dy
						if (dx != 0f || dy != 0f) anyNonZero = true
					}
				}
				shape.copy(deltas = Floats.wrap(out))
			}
		}
		if (anyNonZero) {
			result.add(binding.copy(shapes = slicedShapes))
		}
	}
	return result
}

/**
 * Maps between a mesh's local space and world space (`IrDeformedGeometry.worldPositions`, Y negated
 * relative to canvas) at one fixed pose.
 */
public class IrMeshSpaceMapping(private val parentWorld: IrDeformerWorld?) {
	public fun rotationFrame(originX: Float, originY: Float): IrMeshSpaceMapping {
		val reference = Deformer.Rotation(
			"__rotation_guide__", "", null, null, 0f,
			KeyGrid.single(Pivot(originX, originY, 0f, 1f)),
		)
		return IrMeshSpaceMapping(buildRotationWorld(reference, { 0f }, { 0f }, parentWorld, emptyMap()))
	}

	public fun localToWorld(local: FloatArray): FloatArray {
		val world = FloatArray(local.size)
		val vertexCount = local.size / 2
		for (vertexIndex in 0 until vertexCount) {
			if (parentWorld != null) {
				parentWorld.apply(local[vertexIndex * 2], local[vertexIndex * 2 + 1], world, vertexIndex * 2)
			} else {
				world[vertexIndex * 2] = local[vertexIndex * 2]
				world[vertexIndex * 2 + 1] = local[vertexIndex * 2 + 1]
			}
			world[vertexIndex * 2 + 1] = -world[vertexIndex * 2 + 1]
		}
		return world
	}

	public fun worldToLocal(world: FloatArray, seedLocal: FloatArray, indices: Set<Int>): FloatArray {
		val local = seedLocal.copyOf()
		val scratch = FloatArray(2)
		for (vertexIndex in indices) {
			val coordIndex = vertexIndex * 2
			if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
			val targetX = world[coordIndex]
			val targetY = -world[coordIndex + 1]
			when (parentWorld) {
				null -> {
					local[coordIndex] = targetX
					local[coordIndex + 1] = targetY
				}
				is IrRotationWorld -> invertRotation(parentWorld, targetX, targetY, local, coordIndex)
				is IrWarpWorld -> invertWarp(parentWorld, targetX, targetY, local, coordIndex, scratch)
			}
		}
		return local
	}

	public fun worldToLocalLinearized(world: FloatArray, seedLocal: FloatArray, worldRest: FloatArray, indices: Set<Int>): FloatArray =
		worldToLocalLinearized(world, seedLocal, worldRest, indices, null)

	public fun worldToLocalLinearized(
		world: FloatArray,
		seedLocal: FloatArray,
		worldRest: FloatArray,
		indices: Set<Int>,
		worldTolerance: Float?,
	): FloatArray {
		require(worldTolerance == null || worldTolerance.isFinite() && worldTolerance > 0f) { "Invalid inverse world tolerance" }
		val local = seedLocal.copyOf()
		when (parentWorld) {
			null -> {
				for (vertexIndex in indices) {
					val coordIndex = vertexIndex * 2
					if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
					local[coordIndex] = world[coordIndex]
					local[coordIndex + 1] = -world[coordIndex + 1]
				}
			}
			is IrRotationWorld -> {
				for (vertexIndex in indices) {
					val coordIndex = vertexIndex * 2
					if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
					invertRotation(parentWorld, world[coordIndex], -world[coordIndex + 1], local, coordIndex)
				}
			}
			is IrWarpWorld -> {
				val relativeTolerance = warpInverseToleranceSquared(parentWorld.cp)
				val toleranceSquared = worldTolerance?.let { minOf(relativeTolerance, it * it) } ?: relativeTolerance
				val scratch = FloatArray(2)
				for (vertexIndex in indices) {
					val coordIndex = vertexIndex * 2
					if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
					invertWarpUncapped(parentWorld, world[coordIndex], -world[coordIndex + 1], local, coordIndex, toleranceSquared, scratch)
				}
			}
		}
		return local
	}

	private fun invertRotation(rotation: IrRotationWorld, targetX: Float, targetY: Float, local: FloatArray, coordIndex: Int) {
		val xform = rotation.xform
		val determinant = xform.c12 * xform.c13 - xform.c15 * xform.c14
		if (abs(determinant) < 1e-12f) return
		val relativeX = targetX - xform.ox
		val relativeY = targetY - xform.oy
		local[coordIndex] = (relativeX * xform.c13 - xform.c15 * relativeY) / determinant
		local[coordIndex + 1] = (xform.c12 * relativeY - xform.c14 * relativeX) / determinant
	}

	private fun invertWarp(warp: IrWarpWorld, targetX: Float, targetY: Float, local: FloatArray, coordIndex: Int, scratch: FloatArray) {
		val toleranceSquared = warpInverseToleranceSquared(warp.cp)
		var currentU = local[coordIndex]
		var currentV = local[coordIndex + 1]
		var bestU = currentU
		var bestV = currentV
		var bestErrorSquared = Float.MAX_VALUE
		for (iteration in 0 until WARP_INVERSE_MAX_ITERATIONS) {
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV, scratch, 0)
			val residualX = scratch[0] - targetX
			val residualY = scratch[1] - targetY
			val errorSquared = residualX * residualX + residualY * residualY
			if (errorSquared < bestErrorSquared) {
				bestErrorSquared = errorSquared
				bestU = currentU
				bestV = currentV
			}
			if (errorSquared <= toleranceSquared) break
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU + WARP_INVERSE_JACOBIAN_STEP, currentV, scratch, 0)
			val dxDu = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDu = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV + WARP_INVERSE_JACOBIAN_STEP, scratch, 0)
			val dxDv = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDv = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			val determinant = dxDu * dyDv - dxDv * dyDu
			if (abs(determinant) < 1e-12f) break
			var stepU = (-residualX * dyDv + dxDv * residualY) / determinant
			var stepV = (-residualY * dxDu + dyDu * residualX) / determinant
			val stepLength = sqrt(stepU * stepU + stepV * stepV)
			if (stepLength > WARP_INVERSE_MAX_STEP) {
				val damping = WARP_INVERSE_MAX_STEP / stepLength
				stepU *= damping
				stepV *= damping
			}
			currentU += stepU
			currentV += stepV
		}
		local[coordIndex] = bestU
		local[coordIndex + 1] = bestV
	}

	private fun invertWarpUncapped(
		warp: IrWarpWorld,
		targetX: Float,
		targetY: Float,
		local: FloatArray,
		coordIndex: Int,
		toleranceSquared: Float,
		scratch: FloatArray,
	) {
		var currentU = local[coordIndex]
		var currentV = local[coordIndex + 1]
		var bestU = currentU
		var bestV = currentV
		var bestErrorSquared = Float.MAX_VALUE
		for (iteration in 0 until RIGID_INVERSE_MAX_ITERATIONS) {
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV, scratch, 0)
			val residualX = scratch[0] - targetX
			val residualY = scratch[1] - targetY
			val errorSquared = residualX * residualX + residualY * residualY
			if (errorSquared < bestErrorSquared) {
				bestErrorSquared = errorSquared
				bestU = currentU
				bestV = currentV
			}
			if (errorSquared <= toleranceSquared) break
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU + WARP_INVERSE_JACOBIAN_STEP, currentV, scratch, 0)
			val dxDu = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDu = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV + WARP_INVERSE_JACOBIAN_STEP, scratch, 0)
			val dxDv = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDv = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			val determinant = dxDu * dyDv - dxDv * dyDu
			if (abs(determinant) < 1e-12f) break
			currentU += (-residualX * dyDv + dxDv * residualY) / determinant
			currentV += (-resYTimesDx(residualY, dxDu, dyDu, residualX)) / determinant
		}
		local[coordIndex] = bestU
		local[coordIndex + 1] = bestV
	}

	private fun resYTimesDx(residualY: Float, dxDu: Float, dyDu: Float, residualX: Float): Float =
		residualY * dxDu - dyDu * residualX
}

/** Builds the local<->world mapping for [meshId] at [parameters], or null when missing or hidden. */
public fun meshSpaceMapping(ir: RigIR, parameters: Map<String, Float>, meshId: String): IrMeshSpaceMapping? {
	val mesh = ir.meshes.firstOrNull { it.id == meshId } ?: return null
	val parentId = mesh.parent ?: return IrMeshSpaceMapping(null)
	val defaults = ir.parameters.associate { it.id to it.default }
	val paramValue = normalizedParamLookup(ir, parameters)
	val parentWorld = buildTransformWorlds(ir.deformers, ir.bones, paramValue, { defaults[it] ?: 0f })[parentId] ?: return null
	return IrMeshSpaceMapping(parentWorld)
}

/** [meshId]'s blended local posed positions at [parameters], or null when missing or hidden. */
public fun meshLocalPosed(ir: RigIR, parameters: Map<String, Float>, meshId: String): FloatArray? {
	val mesh = ir.meshes.firstOrNull { it.id == meshId } ?: return null
	val geo = mesh.geometry ?: return null
	val grid = mesh.offsets ?: return geo.positions.toArray()
	return sampleMeshLocal(grid, geo.positions.shared(), normalizedParamLookup(ir, parameters))
}

/**
 * Where each mesh of [ir] shows without its glue: at the default pose changed by [wanted] or, hidden there, at the nearest
 * pose that shows it. All hidden meshes share one if there is one that shows them all. Those that take turns have none.
 */
private class ShownMeshes(private val ir: RigIR, private val wanted: Map<String, Float>) {
	private val unglued = ir.copy(
		glues = emptyList(),
		meshes = ir.meshes.map { if (it.influences.isEmpty()) it else it.copy(influences = emptyList()) },
	)
	private val poseById = HashMap<String, Map<String, Float>>()
	val worldPositions = HashMap<String, FloatArray>()

	init {
		show(ir.meshes, wanted)
		hidden().let { if (it.isNotEmpty()) show(it, nearestShowing(it)) }
		for (mesh in hidden()) show(listOf(mesh), nearestShowing(listOf(mesh)))
	}

	private fun hidden(): List<Mesh> = ir.meshes.filter { it.geometry != null && it.id !in worldPositions }

	private fun nearestShowing(meshes: List<Mesh>): Map<String, Float> = clampedDefaultsFor(ir, meshes.map { it.id }) + wanted

	private fun show(meshes: List<Mesh>, pose: Map<String, Float>) {
		val shown = IrDeformationEvaluator.evaluate(unglued, pose).worldPositions
		for (mesh in meshes) shown[mesh.id]?.let { worldPositions[mesh.id] = it; poseById[mesh.id] = pose }
	}

	fun poseOf(meshId: String): Map<String, Float> = poseById[meshId] ?: wanted
}

private fun clampedDefaultsFor(ir: RigIR, hiddenIds: List<String>): Map<String, Float> {
	val meshById = ir.meshes.associateBy { it.id }
	val deformerById = ir.deformers.associateBy { it.id }
	val lowerByParameter = HashMap<String, Float>()
	val upperByParameter = HashMap<String, Float>()

	fun addAxes(grid: KeyGrid<*>?) {
		for (axis in grid?.axes.orEmpty()) {
			if (axis.keys.isEmpty()) continue
			val firstKey = axis.keys[0]
			val lastKey = axis.keys[axis.keys.size - 1]
			lowerByParameter[axis.parameter] = max(lowerByParameter[axis.parameter] ?: firstKey, firstKey)
			upperByParameter[axis.parameter] = min(upperByParameter[axis.parameter] ?: lastKey, lastKey)
		}
	}

	for (meshId in hiddenIds) {
		val mesh = meshById[meshId] ?: continue
		addAxes(mesh.offsets)
		var parentId = mesh.parent
		var chainSteps = 0
		while (parentId != null && chainSteps <= ir.deformers.size) {
			val deformer = deformerById[parentId] ?: break
			when (deformer) {
				is Deformer.Warp -> addAxes(deformer.lattice)
				is Deformer.Rotation -> addAxes(deformer.pivot)
			}
			deformer.channels.values.forEach(::addAxes)
			parentId = deformer.parent
			chainSteps++
		}
	}

	val defaultByParameter = ir.parameters.associate { it.id to it.default }
	return buildMap {
		for ((parameterId, lowerBound) in lowerByParameter) {
			val upperBound = upperByParameter[parameterId] ?: lowerBound
			val defaultValue = defaultByParameter[parameterId] ?: 0f
			put(parameterId, if (lowerBound <= upperBound) defaultValue.coerceIn(lowerBound, upperBound) else lowerBound)
		}
	}
}

/**
 * Where the vertices of each mesh lie on the canvas at the default pose, in pixels with y down, by mesh id.
 * [initialPoseOverrides] change that pose. A mesh it hides is taken at the nearest pose that shows it; glue does not count.
 */
public fun meshesOnCanvas(ir: RigIR, initialPoseOverrides: Map<String, Float> = emptyMap()): Map<String, FloatArray> =
	ShownMeshes(ir, initialPoseOverrides).worldPositions.mapValues { (_, world) ->
		FloatArray(world.size) { i -> if (i % 2 == 1) -world[i] else world[i] }
	}

/**
 * Where the vertices of each mesh lie on the canvas at rest, like [meshesOnCanvas] for a pose. The parent puts them there,
 * except in a project saved by an older .cmo3 import: its meshes rest on the canvas as they are, whatever their parent.
 * The key nearest to the rest tells the two apart. It shows the mesh close to its rest in only one of the two places.
 */
public fun meshesAtRestOnCanvas(ir: RigIR): Map<String, FloatArray> {
	fun place(offsetsOf: (Mesh) -> MeshOffsets?) = meshesOnCanvas(
		ir.copy(meshes = ir.meshes.map { mesh -> mesh.copy(offsets = offsetsOf(mesh)?.let { KeyGrid.single(it) }, shapes = emptyList()) }),
	)
	val throughParents = place { null }
	val nearestKeys = place { mesh -> mesh.offsets?.cells?.map { it.form }?.minByOrNull { key -> key.deltas.shared().maxOfOrNull(::abs) ?: 0f } }
	val rests = ir.meshes.associate { it.id to it.geometry?.positions?.shared() }
	return throughParents.mapValues { (id, place) ->
		val rest = rests[id]
		val key = nearestKeys[id]
		if (rest != null && key != null && rest.restsOnCanvas(place, key)) rest else place
	}
}

/** Whether this rest lies on the canvas itself: nearer to where [key] shows the mesh than the [place] its parent gives it. */
private fun FloatArray.restsOnCanvas(place: FloatArray, key: FloatArray): Boolean {
	fun farthest(points: FloatArray) = points.indices.maxOfOrNull { abs(points[it] - key[it]) } ?: 0f
	fun size(points: FloatArray) = points.indices.maxOfOrNull { abs(points[it] - points[it % 2]) } ?: 0f
	// A rest in the 0..1 of a warp is near a key in the top left corner of the canvas too, but tiny beside it.
	return farthest(this) < farthest(place) && size(this) * 10f >= size(key)
}

/**
 * Rewrites each mesh's rest geometry to its default-pose canvas-space geometry (pre-Y-negation),
 * rebasing `offsets` and `shapes` so `base + delta` continues to reconstruct parent-space positions.
 * Under a warp the pixels take digits from every offset; [meshesOnCanvas] gives the same geometry beside an exact rig.
 */
public fun restMeshesToCanvasSpace(ir: RigIR, initialPoseOverrides: Map<String, Float> = emptyMap()): RigIR {
	val onCanvas = meshesOnCanvas(ir, initialPoseOverrides)
	val updatedMeshes = ir.meshes.map { mesh ->
		val geo = mesh.geometry ?: return@map mesh
		val canvasBase = onCanvas[mesh.id] ?: return@map mesh
		if (canvasBase.size != geo.positions.size) return@map mesh
		val anyCellMismatches =
			(mesh.offsets?.cells?.any { it.form.deltas.size != geo.positions.size } ?: false) ||
				mesh.shapes.any { binding -> binding.shapes.any { shape -> shape != null && shape.deltas.size != geo.positions.size } }
		if (anyCellMismatches) return@map mesh

		val oldPositions = geo.positions.shared()
		val rebasedOffsets = mesh.offsets?.let { grid ->
			KeyGrid(
				grid.axes,
				grid.cells.map { cell ->
					val oldDeltas = cell.form.deltas.shared()
					KeyCell(
						cell.coordinate,
						MeshOffsets(Floats.wrap(FloatArray(oldDeltas.size) { i -> (oldPositions[i] + oldDeltas[i]) - canvasBase[i] })),
					)
				},
			)
		}
		val rebasedShapes = if (mesh.offsets == null) mesh.shapes else mesh.shapes.map { binding ->
			binding.copy(
				shapes = binding.shapes.map { shape ->
					shape?.let { s ->
						val oldDeltas = s.deltas.shared()
						MeshShape(
							Floats.wrap(FloatArray(oldDeltas.size) { i -> (oldPositions[i] + oldDeltas[i]) - canvasBase[i] }),
							s.drawOrder,
							s.opacity,
							s.multiply,
							s.screen,
						)
					}
				},
			)
		}
		mesh.copy(
			geometry = MeshGeometry(Floats.wrap(canvasBase), geo.uvs, geo.indices),
			offsets = rebasedOffsets,
			shapes = rebasedShapes,
		)
	}
	return ir.copy(meshes = updatedMeshes)
}

/**
 * Inverts a mesh's canvas-space rest positions back through its parent-deformer chain at the same
 * pose [restMeshesToCanvasSpace] mapped it forward with.
 */
public fun canvasToParentSpaceFor(
	ir: RigIR,
	initialPoseOverrides: Map<String, Float> = emptyMap(),
): (String, FloatArray) -> FloatArray? {
	val shown = ShownMeshes(ir, initialPoseOverrides)
	return { meshId, positions ->
		meshSpaceMapping(ir, shown.poseOf(meshId), meshId)?.let { mapping ->
			val world = FloatArray(positions.size) { index -> if (index % 2 == 0) positions[index] else -positions[index] }
			val seed = FloatArray(positions.size) { LATTICE_CENTRE }
			mapping.worldToLocal(world, seed, (0 until positions.size / 2).toSet())
		}
	}
}
