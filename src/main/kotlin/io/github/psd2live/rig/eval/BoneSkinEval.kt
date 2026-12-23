package io.github.psd2live.rig.eval

import io.github.psd2live.format.eval.BoneSkinEntry
import io.github.psd2live.format.eval.BoneSkinMatrix
import io.github.psd2live.format.eval.applyBoneSkinDqs as kernelApplyBoneSkinDqs
import io.github.psd2live.format.eval.applyBoneSkinLbs as kernelApplyBoneSkinLbs
import io.github.psd2live.format.eval.probeInheritedAngleRadians
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.BoneId
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.KeyableTarget
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.WeightedCell
import io.github.psd2live.rig.model.cellsByLinearIndex
import io.github.psd2live.rig.model.gridCorners
import io.github.psd2live.rig.model.rotationFormAt
import io.github.psd2live.rig.model.scalarAt
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Per-bone skinning delta transform `S = T_posed * T_bind^-1` in pre-Y-flip canvas space,
 * carrying both its 2D affine coefficients (for [InfluenceBlendMode.SKIN_LBS]) and its 2D unit
 * dual quaternion + uniform scale (for [InfluenceBlendMode.SKIN_DQS]).
 */
internal typealias BoneSkinTransform = BoneSkinMatrix

private fun boneSkinFromWorldPair(bind: RotationXform, posed: RotationXform): BoneSkinMatrix =
	BoneSkinMatrix.fromWorldAffinePair(
		bind.c12, bind.c13, bind.c14, bind.c15, bind.ox, bind.oy,
		posed.c12, posed.c13, posed.c14, posed.c15, posed.ox, posed.oy,
	)

/**
 * Evaluates all [deformers] and [bones] topologically in one unified pass (parents before children),
 * supporting bones attached under warps/rotations/bones and deformers/meshes attached under bones.
 */
internal fun buildTransformWorlds(
	deformers: List<Deformer>,
	bones: List<Bone>,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
	channelOverrides: Map<KeyableTarget, ChannelValue> = emptyMap(),
): Map<String, DeformerWorld> {
	if (bones.isEmpty()) {
		val legacy = buildDeformerWorlds(deformers, paramValue, defaultValue, channelOverrides)
		val out = HashMap<String, DeformerWorld>(legacy.size)
		for ((id, world) in legacy) out[id.raw] = world
		return out
	}
	val total = deformers.size + bones.size
	val worlds = HashMap<String, DeformerWorld>(total)
	val knownIds = HashSet<String>(total)
	for (d in deformers) knownIds.add(d.id.raw)
	for (b in bones) knownIds.add(b.id.raw)

	var pendingDeformers: List<Deformer> = deformers
	var pendingBones: List<Bone> = bones
	var passes = 0
	while ((pendingDeformers.isNotEmpty() || pendingBones.isNotEmpty()) && passes <= total + 2) {
		passes++
		val deferredDeformers = ArrayList<Deformer>()
		val deferredBones = ArrayList<Bone>()
		var built = false

		for (deformer in pendingDeformers) {
			val parentId = deformer.parent?.raw
			if (parentId != null && parentId in knownIds && parentId !in worlds) {
				deferredDeformers.add(deformer)
				continue
			}
			val parentWorld = parentId?.let { worlds[it] }
			val world = buildSingleDeformerWorld(deformer, paramValue, defaultValue, parentWorld, channelOverrides)
			if (world != null) {
				worlds[deformer.id.raw] = world
				built = true
			}
		}

		for (bone in pendingBones) {
			if (!bone.isEnabled) continue
			val parentId = bone.parent
			if (parentId != null && parentId in knownIds && parentId !in worlds) {
				deferredBones.add(bone)
				continue
			}
			val parentWorld = parentId?.let { worlds[it] }
			val world = buildBoneWorld(bone, paramValue, defaultValue, parentWorld)
			if (world != null) {
				worlds[bone.id.raw] = world
				built = true
			}
		}

		if (!built) break
		pendingDeformers = deferredDeformers
		pendingBones = deferredBones
	}
	return worlds
}

/** Evaluates a single native [Bone] given its [parentWorld] (matching [buildRotationWorld] probing). */
internal fun buildBoneWorld(
	bone: Bone,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
	parentWorld: DeformerWorld?,
): RotationWorld? {
	var originX: Float
	var originY: Float
	var scaleAccum: Float
	var angleAccum: Float
	val grid = bone.geometryGrid
	if (grid != null) {
		val corners = gridCorners(grid, paramValue) ?: return null
		val cells = cellsByLinearIndex(grid)
		originX = 0f
		originY = 0f
		scaleAccum = 0f
		angleAccum = 0f
		for (corner in corners) {
			val form = cells[corner.linearIndex]?.form ?: continue
			originX += corner.weight * form.originX
			originY += corner.weight * form.originY
			scaleAccum += corner.weight * form.scale
			angleAccum += corner.weight * form.angle
		}
	} else {
		originX = bone.restX
		originY = bone.restY
		scaleAccum = 1f
		angleAccum = 0f
	}
	boneBlendDeltas(bone, paramValue, defaultValue)?.let { deltas ->
		originX += deltas.originX
		originY += deltas.originY
		scaleAccum += deltas.scale
		angleAccum += deltas.angle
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
	} else if (parentWorld is RotationWorld) {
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
	return RotationWorld(
		rotationXform(worldAngle, scale, bone.flipX, bone.flipY, worldOriginX, worldOriginY),
		scale,
		parentWorld?.accumulatedOpacity ?: 1f,
		parentWorld?.accumulatedMultiplyColor ?: ColorRgb.MultiplyIdentity,
		parentWorld?.accumulatedScreenColor ?: ColorRgb.ScreenIdentity,
		worldAngle,
		bone.flipY,
	)
}

private fun boneBlendDeltas(
	bone: Bone,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
): RotationBlendDeltas? {
	if (bone.blendShapes.isEmpty()) return null
	var originX = 0f
	var originY = 0f
	var angle = 0f
	var scale = 0f
	var contributed = false
	var reference: RotationPivotForm? = null
	for (binding in bone.blendShapes) {
		val active = activeBlendKeys(binding, paramValue(binding.parameterId), limitMultiplier(binding.limits, paramValue))
		for (key in active) {
			val form = binding.forms[key.keyIndex] ?: continue
			if (reference == null) {
				reference = rotationFormAt(bone.geometryGrid, defaultValue)
					?: RotationPivotForm(bone.restX, bone.restY, 0f, 1f)
			}
			originX += key.weight * (form.originX - reference.originX)
			originY += key.weight * (form.originY - reference.originY)
			angle += key.weight * (form.angle - reference.angle)
			scale += key.weight * (form.scale - reference.scale)
			contributed = true
		}
	}
	return if (contributed) RotationBlendDeltas(originX, originY, angle, scale) else null
}

/** Computes skinning delta transforms `T_posed * T_bind^-1` for all active [bones]. */
internal fun computeBoneSkinTransforms(
	deformers: List<Deformer>,
	bones: List<Bone>,
	posedWorlds: Map<String, DeformerWorld>,
	defaultValue: (ParameterId) -> Float,
	inactiveTransforms: Set<String> = emptySet(),
): Map<BoneId, BoneSkinTransform> {
	if (bones.isEmpty()) return emptyMap()
	val bindWorlds = buildTransformWorlds(deformers, bones, defaultValue, defaultValue)
	val skins = HashMap<BoneId, BoneSkinTransform>(bones.size)
	for (bone in bones) {
		if (bone.id.raw in inactiveTransforms) continue
		val posed = posedWorlds[bone.id.raw] as? RotationWorld ?: continue
		val bind = bindWorlds[bone.id.raw] as? RotationWorld ?: continue
		skins[bone.id] = boneSkinFromWorldPair(bind.xform, posed.xform)
	}
	return skins
}

/** Resolved per-pose state for one [DeformInfluence] on a mesh. */
internal class ResolvedInfluence(
	val influence: DeformInfluence,
	val effectiveIntensity: Float,
	val boneSkin: BoneSkinTransform?,
	val deformerWorld: DeformerWorld?,
	val localCorners: List<WeightedCell>?,
	val localBlendContributions: List<MeshBlendContribution>,
	val localBlendRefDeltas: FloatArray?,
)

/** Resolves all [DeformInfluence] bindings for a mesh at the current pose. */
internal fun resolveInfluences(
	influences: List<DeformInfluence>,
	transformWorlds: Map<String, DeformerWorld>,
	boneSkins: Map<BoneId, BoneSkinTransform>,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
	inactiveTransforms: Set<String> = emptySet(),
): List<ResolvedInfluence> {
	if (influences.isEmpty()) return emptyList()
	val resolved = ArrayList<ResolvedInfluence>(influences.size)
	for (inf in influences) {
		var phi = inf.intensity
		for (track in inf.intensityChannels) {
			phi *= trackScalarAt(track, 1f, paramValue)
		}
		for (mod in inf.intensityModulators) {
			val baseVal = mod.track?.let { trackScalarAt(it, mod.base, paramValue) } ?: mod.base
			val refVal = mod.track?.let { trackScalarAt(it, mod.base, defaultValue) } ?: mod.base
			var eff = baseVal
			for (binding in mod.shapes) {
				val active = activeBlendKeys(binding, paramValue(binding.parameterId), limitMultiplier(binding.limits, paramValue))
				for (key in active) {
					val target = binding.forms[key.keyIndex] ?: continue
					eff += key.weight * (target - refVal)
				}
			}
			phi *= eff.coerceIn(0f, 1f)
		}
		if (phi == 0f) continue
		val boneSkin = (inf.source as? InfluenceSource.Bone)?.let { boneSkins[it.boneId] }
		val deformerWorld = (inf.source as? InfluenceSource.DeformerChain)?.deformerId?.let { id ->
			if (id.raw in inactiveTransforms) null else transformWorlds[id.raw]
		}
		if (inf.source is InfluenceSource.Bone && boneSkin == null) continue
		if (inf.source is InfluenceSource.DeformerChain && inf.source.deformerId != null && deformerWorld == null) continue

		val localCorners = inf.localOffsets?.let { gridCorners(it, paramValue) }
		val localBlendContributions = ArrayList<MeshBlendContribution>()
		var localBlendRef: FloatArray? = null
		if (inf.localShapes.isNotEmpty()) {
			for (bindingIndex in inf.localShapes.indices) {
				val binding = inf.localShapes[bindingIndex]
				val active = activeBlendKeys(binding, paramValue(binding.parameterId), limitMultiplier(binding.limits, paramValue))
				for (key in active) {
					val form = binding.forms[key.keyIndex] ?: continue
					localBlendContributions.add(MeshBlendContribution(bindingIndex, key.keyIndex, form, key.weight))
				}
			}
			if (localBlendContributions.isNotEmpty() && inf.localOffsets != null) {
				val refCorners = gridCorners(inf.localOffsets, defaultValue)
				if (refCorners != null) {
					val cells = cellsByLinearIndex(inf.localOffsets)
					val size = localBlendContributions[0].form.positionDeltas.size
					val ref = FloatArray(size)
					for (c in refCorners) {
						val d = cells[c.linearIndex]?.form?.positionDeltas ?: continue
						val n = minOf(size, d.size)
						for (k in 0 until n) ref[k] += c.weight * d[k]
					}
					localBlendRef = ref
				}
			}
		}
		resolved.add(
			ResolvedInfluence(
				influence = inf,
				effectiveIntensity = phi,
				boneSkin = boneSkin,
				deformerWorld = deformerWorld,
				localCorners = localCorners,
				localBlendContributions = localBlendContributions,
				localBlendRefDeltas = localBlendRef,
			),
		)
	}
	return resolved
}

private fun trackScalarAt(grid: KeyformGrid<ChannelValue>, fallback: Float, paramValue: (ParameterId) -> Float): Float {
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

/**
 * Applies resolved [influences] onto [world] (pre-Y-flip canvas space, mutated in place):
 * 1. Bone skinning group (`SKIN_LBS` / `SKIN_DQS`) on `P_self`;
 * 2. Residual affine weighted sum (`WEIGHTED_SUM`): `P' = P_self + sum_k w_k * phi_k * (F_k - P_self)`.
 */
internal fun applyInfluencesPreFlip(
	base: FloatArray,
	world: FloatArray,
	influences: List<ResolvedInfluence>,
) {
	if (influences.isEmpty()) return
	val vertexCount = world.size / 2

	// 1. Bone skinning pass (SKIN_LBS or SKIN_DQS)
	var hasLbs = false
	var hasDqs = false
	for (res in influences) {
		when (res.influence.blendMode) {
			InfluenceBlendMode.SKIN_LBS -> hasLbs = true
			InfluenceBlendMode.SKIN_DQS -> hasDqs = true
			InfluenceBlendMode.WEIGHTED_SUM -> Unit
		}
	}
	if (hasDqs) {
		applyBoneSkinDqs(world, vertexCount, influences)
	} else if (hasLbs) {
		applyBoneSkinLbs(world, vertexCount, influences)
	}

	// 2. WEIGHTED_SUM pass: P' = P_self + sum_k w_k * phi_k * (F_k - P_self)
	var deltaAccum: FloatArray? = null
	val scratch = FloatArray(2)
	for (res in influences) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.WEIGHTED_SUM) continue
		val phi = res.effectiveIntensity
		val sparse = inf.vertexIndices
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = inf.weights
		val restOverride = inf.sourceRestPositions
		val localGrid = inf.localOffsets
		val localCells = localGrid?.let(::cellsByLinearIndex)
		val localCorners = res.localCorners
		val localBlends = res.localBlendContributions
		val localRef = res.localBlendRefDeltas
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
					fx = scratch[0]
					fy = scratch[1]
				}
				is InfluenceSource.DeformerChain -> {
					val srcIdx = if (restOverride != null) i * 2 else vx
					var lx = if (restOverride != null && srcIdx + 1 < restOverride.size) restOverride[srcIdx] else base[vx]
					var ly = if (restOverride != null && srcIdx + 1 < restOverride.size) restOverride[srcIdx + 1] else base[vx + 1]
					if (localCells != null && localCorners != null) {
						val deltaIdx = i * 2
						for (corner in localCorners) {
							val d = localCells[corner.linearIndex]?.form?.positionDeltas ?: continue
							if (deltaIdx + 1 < d.size) {
								lx += corner.weight * d[deltaIdx]
								ly += corner.weight * d[deltaIdx + 1]
							}
						}
					}
					if (localBlends.isNotEmpty()) {
						val deltaIdx = i * 2
						for (contrib in localBlends) {
							val d = contrib.form.positionDeltas
							if (deltaIdx + 1 < d.size) {
								val refX = if (localRef != null && deltaIdx < localRef.size) localRef[deltaIdx] else 0f
								val refY = if (localRef != null && deltaIdx + 1 < localRef.size) localRef[deltaIdx + 1] else 0f
								lx += contrib.weight * (d[deltaIdx] - refX)
								ly += contrib.weight * (d[deltaIdx + 1] - refY)
							}
						}
					}
					val deformerWorld = res.deformerWorld
					if (deformerWorld != null) {
						deformerWorld.apply(lx, ly, scratch, 0)
						fx = scratch[0]
						fy = scratch[1]
					} else {
						fx = lx
						fy = ly
					}
				}
			}
			acc[vx] += alpha * (fx - selfX)
			acc[vx + 1] += alpha * (fy - selfY)
		}
	}
	deltaAccum?.let { acc ->
		for (i in world.indices) {
			world[i] += acc[i]
		}
	}
}

private fun applyBoneSkinLbs(world: FloatArray, vertexCount: Int, influences: List<ResolvedInfluence>) {
	val entries = influences.mapNotNull { res ->
		val skin = res.boneSkin ?: return@mapNotNull null
		val mode = res.influence.blendMode
		if (mode != InfluenceBlendMode.SKIN_LBS) return@mapNotNull null
		BoneSkinEntry(skin, res.effectiveIntensity, res.influence.vertexIndices, res.influence.weights, isLbs = true, isDqs = false)
	}
	if (entries.isNotEmpty()) kernelApplyBoneSkinLbs(world, vertexCount, entries)
}

private fun applyBoneSkinDqs(world: FloatArray, vertexCount: Int, influences: List<ResolvedInfluence>) {
	val entries = influences.mapNotNull { res ->
		val skin = res.boneSkin ?: return@mapNotNull null
		val mode = res.influence.blendMode
		if (mode != InfluenceBlendMode.SKIN_DQS && mode != InfluenceBlendMode.SKIN_LBS) return@mapNotNull null
		BoneSkinEntry(
			skin,
			res.effectiveIntensity,
			res.influence.vertexIndices,
			res.influence.weights,
			isLbs = mode == InfluenceBlendMode.SKIN_LBS,
			isDqs = mode == InfluenceBlendMode.SKIN_DQS,
		)
	}
	if (entries.isNotEmpty()) kernelApplyBoneSkinDqs(world, vertexCount, entries)
}
