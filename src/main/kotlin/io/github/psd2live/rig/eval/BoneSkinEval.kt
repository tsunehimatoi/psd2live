package io.github.psd2live.rig.eval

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
internal class BoneSkinTransform(
	val a00: Float,
	val a01: Float,
	val a10: Float,
	val a11: Float,
	val tx: Float,
	val ty: Float,
	val rw: Float,
	val rz: Float,
	val dx: Float,
	val dy: Float,
	val scale: Float,
) {
	fun applyAffine(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		out[outIndex] = a00 * x + a01 * y + tx
		out[outIndex + 1] = a10 * x + a11 * y + ty
	}

	companion object {
		val Identity: BoneSkinTransform = BoneSkinTransform(
			a00 = 1f, a01 = 0f, a10 = 0f, a11 = 1f, tx = 0f, ty = 0f,
			rw = 1f, rz = 0f, dx = 0f, dy = 0f, scale = 1f,
		)

		fun fromWorldPair(bind: RotationXform, posed: RotationXform): BoneSkinTransform {
			// RotationXform: x' = c12*x + c15*y + ox, y' = c14*x + c13*y + oy
			val det = bind.c12 * bind.c13 - bind.c15 * bind.c14
			if (abs(det) < 1e-12f) return Identity
			val invDet = 1f / det
			val inv00 = bind.c13 * invDet
			val inv01 = -bind.c15 * invDet
			val inv10 = -bind.c14 * invDet
			val inv11 = bind.c12 * invDet
			val invTx = -(inv00 * bind.ox + inv01 * bind.oy)
			val invTy = -(inv10 * bind.ox + inv11 * bind.oy)

			val a00 = posed.c12 * inv00 + posed.c15 * inv10
			val a01 = posed.c12 * inv01 + posed.c15 * inv11
			val a10 = posed.c14 * inv00 + posed.c13 * inv10
			val a11 = posed.c14 * inv01 + posed.c13 * inv11
			val tx = posed.c12 * invTx + posed.c15 * invTy + posed.ox
			val ty = posed.c14 * invTx + posed.c13 * invTy + posed.oy

			val scale = hypot(a00.toDouble(), a10.toDouble()).toFloat().let { if (it > 1e-8f) it else 1f }
			val angle = atan2(a10.toDouble(), a00.toDouble())
			val half = angle * 0.5
			val rw = cos(half).toFloat()
			val rz = sin(half).toFloat()
			val dx = 0.5f * (tx * rw + ty * rz)
			val dy = 0.5f * (ty * rw - tx * rz)
			return BoneSkinTransform(a00, a01, a10, a11, tx, ty, rw, rz, dx, dy, scale)
		}
	}
}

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
	} else {
		val disp = if (parentWorld is RotationWorld) -10f else -0.1f
		val scratch = FloatArray(2)
		parentWorld.apply(originX, originY, scratch, 0)
		val worldPosX = scratch[0]
		val worldPosY = scratch[1]
		var dx = 0f
		var dy = 0f
		var found = false
		val epsX = 4f * Math.ulp(worldPosX)
		val epsY = 4f * Math.ulp(worldPosY)
		var probeScale = 1f
		var iteration = 0
		while (iteration < 10) {
			parentWorld.apply(originX, originY + disp * probeScale, scratch, 0)
			dx = scratch[0] - worldPosX
			dy = scratch[1] - worldPosY
			if (abs(dx) > epsX || abs(dy) > epsY) {
				found = true
				break
			}
			parentWorld.apply(originX, originY - disp * probeScale, scratch, 0)
			dx = worldPosX - scratch[0]
			dy = worldPosY - scratch[1]
			if (abs(dx) > epsX || abs(dy) > epsY) {
				found = true
				break
			}
			probeScale *= 0.1f
			iteration++
		}
		var inherited = if (!found) {
			0f
		} else {
			atan2(disp.toDouble(), 0.0).toFloat() - atan2(dy.toDouble(), dx.toDouble()).toFloat()
		}
		while (inherited > PI_F) inherited -= 2f * PI_F
		while (inherited < -PI_F) inherited += 2f * PI_F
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
): Map<BoneId, BoneSkinTransform> {
	if (bones.isEmpty()) return emptyMap()
	val bindWorlds = buildTransformWorlds(deformers, bones, defaultValue, defaultValue)
	val skins = HashMap<BoneId, BoneSkinTransform>(bones.size)
	for (bone in bones) {
		val posed = posedWorlds[bone.id.raw] as? RotationWorld ?: continue
		val bind = bindWorlds[bone.id.raw] as? RotationWorld ?: continue
		skins[bone.id] = BoneSkinTransform.fromWorldPair(bind.xform, posed.xform)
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
		val deformerWorld = (inf.source as? InfluenceSource.DeformerChain)?.deformerId?.let { transformWorlds[it.raw] }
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
	val totalWeight = FloatArray(vertexCount)
	val accum = FloatArray(world.size)
	val scratch = FloatArray(2)
	for (res in influences) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.SKIN_LBS) continue
		val skin = res.boneSkin ?: continue
		val phi = res.effectiveIntensity
		val sparse = inf.vertexIndices
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = inf.weights
		for (i in 0 until count) {
			if (i >= weights.size) break
			val alpha = weights[i] * phi
			if (alpha == 0f) continue
			val v = if (isSparse) sparse[i] else i
			if (v < 0 || v >= vertexCount) continue
			val vx = v * 2
			skin.applyAffine(world[vx], world[vx + 1], scratch, 0)
			accum[vx] += alpha * scratch[0]
			accum[vx + 1] += alpha * scratch[1]
			totalWeight[v] += alpha
		}
	}
	for (v in 0 until vertexCount) {
		val w = totalWeight[v]
		if (w == 0f) continue
		val rem = 1f - w
		val vx = v * 2
		world[vx] = rem * world[vx] + accum[vx]
		world[vx + 1] = rem * world[vx + 1] + accum[vx + 1]
	}
}

private fun applyBoneSkinDqs(world: FloatArray, vertexCount: Int, influences: List<ResolvedInfluence>) {
	val totalWeight = FloatArray(vertexCount)
	val rwAcc = FloatArray(vertexCount)
	val rzAcc = FloatArray(vertexCount)
	val dxAcc = FloatArray(vertexCount)
	val dyAcc = FloatArray(vertexCount)
	val scaleAcc = FloatArray(vertexCount)
	val refRw = FloatArray(vertexCount)
	val refRz = FloatArray(vertexCount)
	val hasRef = BooleanArray(vertexCount)

	for (res in influences) {
		val inf = res.influence
		if (inf.blendMode != InfluenceBlendMode.SKIN_DQS && inf.blendMode != InfluenceBlendMode.SKIN_LBS) continue
		val skin = res.boneSkin ?: continue
		val phi = res.effectiveIntensity
		val sparse = inf.vertexIndices
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = inf.weights
		for (i in 0 until count) {
			if (i >= weights.size) break
			val alpha = weights[i] * phi
			if (alpha == 0f) continue
			val v = if (isSparse) sparse[i] else i
			if (v < 0 || v >= vertexCount) continue
			var rw = skin.rw
			var rz = skin.rz
			var dx = skin.dx
			var dy = skin.dy
			if (!hasRef[v]) {
				refRw[v] = rw
				refRz[v] = rz
				hasRef[v] = true
			} else if (rw * refRw[v] + rz * refRz[v] < 0f) {
				rw = -rw
				rz = -rz
				dx = -dx
				dy = -dy
			}
			rwAcc[v] += alpha * rw
			rzAcc[v] += alpha * rz
			dxAcc[v] += alpha * dx
			dyAcc[v] += alpha * dy
			scaleAcc[v] += alpha * skin.scale
			totalWeight[v] += alpha
		}
	}

	for (v in 0 until vertexCount) {
		val wSum = totalWeight[v]
		if (wSum == 0f) continue
		var rw = rwAcc[v]
		var rz = rzAcc[v]
		var dx = dxAcc[v]
		var dy = dyAcc[v]
		var scale = scaleAcc[v]
		val rem = 1f - wSum
		if (rem > 1e-6f) {
			val sign = if (refRw[v] < 0f) -1f else 1f
			rw += rem * sign
			scale += rem
		} else if (wSum > 1f) {
			scale /= wSum
		}
		val norm = sqrt(rw * rw + rz * rz)
		if (norm < 1e-8f) continue
		val invNorm = 1f / norm
		rw *= invNorm
		rz *= invNorm
		dx *= invNorm
		dy *= invNorm
		val cosA = rw * rw - rz * rz
		val sinA = 2f * rw * rz
		val tx = 2f * (dx * rw - dy * rz)
		val ty = 2f * (dy * rw + dx * rz)
		val vx = v * 2
		val px = world[vx]
		val py = world[vx + 1]
		world[vx] = scale * (cosA * px - sinA * py) + tx
		world[vx + 1] = scale * (sinA * px + cosA * py) + ty
	}
}
