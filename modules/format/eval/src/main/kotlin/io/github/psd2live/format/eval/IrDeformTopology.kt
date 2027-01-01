/** Transform hierarchy, bone skinning, visibility, and influence resolution for RigIR deformation. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import kotlin.math.cos
import kotlin.math.sin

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

internal fun inactivePartIds(parts: List<Part>, paramValue: (String) -> Float): Set<String> {
	if (parts.none { it.channels.isNotEmpty() }) return emptySet()
	val parentByPart = HashMap<String, String>()
	for (part in parts) {
		for (child in part.children) {
			if (child is ChildRef.PartRef) {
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

internal fun inactiveTransformIds(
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

internal class ResolvedIrInfluence(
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

internal fun resolveIrInfluences(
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

internal fun applyIrInfluencesPreFlip(base: FloatArray, world: FloatArray, influences: List<ResolvedIrInfluence>) {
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
