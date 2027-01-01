/** Bakes available skeleton rig poses and leg IK offsets as blend-shape bindings on deformers. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.core.SkeletonRig.BodyBend
import io.github.psd2live.core.SkeletonRig.LegJointPose
import io.github.psd2live.core.SkeletonRig.blendBinding
import io.github.psd2live.core.SkeletonRig.bodyId
import io.github.psd2live.core.SkeletonRig.legs
import io.github.psd2live.core.SkeletonRig.solveLegPoses
import io.github.psd2live.core.SkeletonRig.stancePose
import io.github.psd2live.i18n.tr
import kotlin.math.max
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.rig.model.rotationFormAt
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.warpControlPointsAt
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RotationForm
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.WarpForm

/**
 * Adds every rig pose of [SkeletonPoses.available] as a blend-shape parameter; the gestures play on
 * the bones' own parameters instead (see [SkeletonPoses]).
 *
 * Cubism parameters cannot drive other parameters, so a pose is baked where it acts: the leg poses
 * move the pelvis by the hip motion, bend the legs warp under it as a [BodyStance] pose, and turn every
 * skinned leg's rotation deformers by the joint angles that keep its ankle planted, solved by two-bone
 * IK at each key; the other poses turn their bones by
 * [SkeletonPoses.rigTurns] - a body half by turning its warp's lattice about the waist, as its own
 * parameter does. Each is a blend shape on those deformers, so it adds to the bones' own
 * parameters - a posed limb can still be swung by hand - and poses add to each other instead of
 * multiplying keyforms. Each leg pose is solved with the other at rest, so both at once only
 * approximate the joint solve. The knee gives outward, which is how a front-facing figure reads as
 * bending its knees, except under [SkeletonPoses.kneesIn].
 */
fun addPoses(
	base: PuppetModel,
	spec: SkeletonSpec,
	bones: List<SkeletonBone>,
	poses: List<SkeletonPose>,
	bends: Map<String, BodyBend>,
	stance: BodyStance,
): PuppetModel {
	if (poses.isEmpty()) return base
	var model = base.copy(
		parameters = base.parameters.filterNot { p -> SkeletonPoses.all.any { it.id == p.id } } +
			poses.map { Parameter(it.id, tr(it.nameKey), it.min, it.max, 0f, kind = ParameterKind.BLEND_SHAPE) },
	)
	// World degrees each bone turns per pose, one entry per key of the pose.
	val offsets = HashMap<String, LinkedHashMap<SkeletonPose, FloatArray>>()
	fun offset(boneId: String, pose: SkeletonPose) =
		offsets.getOrPut(boneId) { LinkedHashMap() }.getOrPut(pose) { FloatArray(pose.keys.size) }
	val legPoses = poses.filter { it.legs }
	val joints: Map<String, LegJointPose> = if (legPoses.isEmpty()) emptyMap() else addLegPoses(model, spec, legPoses, stance).let { (posed, joints) ->
		model = posed
		joints
	}
	for ((boneId, joint) in joints) for ((pose, turns) in joint.turns) {
		if (pose in legPoses) offset(boneId, pose).let { for (i in it.indices) it[i] += turns[i] }
	}
	val byId = bones.associateBy { it.id }
	for (pose in poses) for ((ki, key) in pose.keys.withIndex()) {
		for ((boneId, turn) in SkeletonPoses.rigTurns(spec, pose, key)) {
			val bone = byId[boneId] ?: continue
			offset(boneId, pose)[ki] += turn * bone.direction
		}
	}
	val defaults = model.parameters.associate { it.id to it.default }
	val default: (ParameterId) -> Float = { defaults[it] ?: 0f }
	val bendById = bends.values.associateBy { it.id }
	return model.copy(deformers = model.deformers.map { deformer ->
		when (deformer) {
			is Deformer.Rotation -> {
				val bone = bones.firstOrNull { it.deformerId == deformer.id.raw && !it.role.body }
				val table = bone?.let { offsets[it.id] } ?: return@map deformer
				val reference = rotationFormAt(deformer.geometryGrid, default) ?: RotationPivotForm(0f, 0f, 0f, 1f)
				deformer.copy(blendShapes = deformer.blendShapes.filterNot { b -> table.keys.any { it.id == b.parameterId } } +
					table.map { (pose, angles) ->
						poseBinding(pose) { ki ->
							RotationForm(reference.originX, reference.originY, reference.angle + angles[ki],
								reference.scale * (joints[bone.id]?.scales?.get(pose)?.get(ki) ?: 1f), false, false,
								deformer.opacity, deformer.multiplyColor, deformer.screenColor)
						}
					})
			}
			// A bend warp turns its lattice about the waist by what each of its halves takes from the pose, on
			// top of whatever the halves' own parameters hold.
			is Deformer.Warp -> {
				val bend = bendById[deformer.id] ?: return@map deformer
				val posed = poses.filter { pose -> bend.bones.any { offsets[it.id]?.containsKey(pose) == true } }
				if (posed.isEmpty()) return@map deformer
				val reference = warpControlPointsAt(deformer.geometryGrid, default) ?: return@map deformer
				val straight = bend.lattice(DoubleArray(bend.bones.size))
				deformer.copy(blendShapes = deformer.blendShapes.filterNot { b -> posed.any { it.id == b.parameterId } } +
					posed.map { pose ->
						poseBinding(pose) { ki ->
							val turned = bend.lattice(DoubleArray(bend.bones.size) { b ->
								offsets[bend.bones[b].id]?.get(pose)?.get(ki)?.toDouble() ?: 0.0
							})
							WarpForm(FloatArray(reference.size) { reference[it] + turned[it] - straight[it] },
								deformer.opacity, deformer.multiplyColor, deformer.screenColor)
						}
					})
			}
		}
	})
}

/** A blend binding of [pose] over its keys, with [form] at every key but the neutral one. */
private fun <T : Any> poseBinding(pose: SkeletonPose, form: (Int) -> T): BlendShapeBinding<T> = blendBinding(pose.id, pose.keys, form)

/**
 * The leg [poses] as blend shapes: the hips' motion on the body warp, the legs bending under it on the
 * legs warp, and how every skinned leg joint turns under them
 * (see [solveLegPoses]).
 */
private fun addLegPoses(
	base: PuppetModel,
	spec: SkeletonSpec,
	poses: List<SkeletonPose>,
	stance: BodyStance,
): Pair<PuppetModel, Map<String, LegJointPose>> {
	val legs = legs(spec)
	if (legs.isEmpty()) return base to emptyMap()
	val hipsId = bodyId
	val defaults = base.parameters.associate { it.id to it.default }
	val default: (ParameterId) -> Float = { defaults[it] ?: 0f }
	// Both warps are roots, so their control points are canvas pixels.
	fun shaped(warp: Deformer.Warp, moved: (SkeletonPose, Float, Double, Double) -> DoubleArray): Deformer.Warp {
		val reference = warpControlPointsAt(warp.geometryGrid, default) ?: return warp
		val opacity = warp.channelGrids.scalarAt(FormChannel.OPACITY, warp.opacity, default)
		val multiply = warp.channelGrids.colorAt(FormChannel.MULTIPLY_COLOR, warp.multiplyColor, default)
		val screen = warp.channelGrids.colorAt(FormChannel.SCREEN_COLOR, warp.screenColor, default)
		return warp.copy(blendShapes = warp.blendShapes.filterNot { b -> poses.any { it.id == b.parameterId } } + poses.map { pose ->
			poseBinding(pose) { ki ->
				val out = FloatArray(reference.size)
				for (i in reference.indices step 2) {
					val p = moved(pose, pose.keys[ki], reference[i].toDouble(), reference[i + 1].toDouble())
					out[i] = p[0].toFloat()
					out[i + 1] = p[1].toFloat()
				}
				WarpForm(out, opacity, multiply, screen)
			}
		})
	}
	val solved = HashMap<Pair<SkeletonPose, Float>, BodyStance.Solved>()
	fun solve(pose: SkeletonPose, key: Float) = solved.getOrPut(pose to key) { stance.Solved(stancePose(pose, key, stance)) }
	val model = base.copy(deformers = base.deformers.map { deformer ->
		when {
			deformer !is Deformer.Warp -> deformer
			deformer.id == hipsId -> shaped(deformer) { pose, key, x, y -> solve(pose, key).pelvis.apply(x, y) }
			deformer.id == DeformerId(BodyStance.legsWarpId) -> shaped(deformer) { pose, key, x, y -> solve(pose, key).legPoint(x, y) }
			else -> deformer
		}
	})
	return model to solveLegPoses(model, legs, stance)
}
