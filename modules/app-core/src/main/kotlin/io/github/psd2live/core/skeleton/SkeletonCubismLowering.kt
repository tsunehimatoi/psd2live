/** Prunes empty bone deformers and folds intermediate link-bone rotations down into their child bones for Cubism output. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.core.SkeletonRig.angleKeys
import io.github.psd2live.core.SkeletonRig.arcStep
import io.github.psd2live.core.SkeletonRig.blendBinding
import io.github.psd2live.core.SkeletonRig.cartesian
import io.github.psd2live.core.SkeletonRig.inverse
import io.github.psd2live.core.SkeletonRig.legs
import io.github.psd2live.core.SkeletonRig.worlds
import kotlin.math.hypot
import io.github.psd2live.rig.eval.RotationWorld
import io.github.psd2live.rig.model.rotationFormAt
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RotationForm
import io.github.psd2live.rig.model.RotationPivotForm

/**
 * Bone deformers with nothing under them - no mesh and no other deformer - removed, deepest first, and
 * the legs bend with them when no leg or tail hangs from it.
 */
fun pruneEmptyBones(model: PuppetModel, bones: List<SkeletonBone>, held: Set<DeformerId>): PuppetModel {
	val boneDeformers = bones.mapTo(HashSet()) { DeformerId(it.deformerId) }
	var deformers = model.deformers
	while (true) {
		val used = HashSet<DeformerId>(held)
		deformers.forEach { d -> d.parent?.let(used::add) }
		model.drawables.forEach { d -> d.parentDeformerId?.let(used::add) }
		val empty = deformers.filter { it.id in boneDeformers && it.id !in used }.mapTo(HashSet()) { it.id }
		if (empty.isEmpty()) break
		deformers = deformers.filterNot { it.id in empty }
	}
	return model.copy(deformers = deformers)
}

/**
 * Bone rotations that hold no mesh but still carry the bones below them folded into those bones, top
 * down, so one mesh never has more than one rotation deformer: a thigh and shin drawn as one mesh hang
 * under the thigh alone, and the shoe below takes the knee into its own keyforms instead of hanging
 * from a shin rotation that turns nothing else.
 *
 * Only a link under another bone's rotation folds: angles add across two rotations, so the child's
 * angle is the sum of both and only its pivot needs keys along the link's arc (see [foldLink]).
 */
fun foldLinkBones(model: PuppetModel, bones: List<SkeletonBone>, sampling: SkeletonSampling, held: Set<DeformerId>): PuppetModel {
	val boneDeformers = bones.mapTo(HashSet()) { DeformerId(it.deformerId) }
	val boneParameters = bones.mapTo(HashSet()) { ParameterId(it.parameterId) }
	var result = model
	for (bone in bones) {
		val id = DeformerId(bone.deformerId)
		val link = result.deformers.firstOrNull { it.id == id } as? Deformer.Rotation ?: continue
		val parent = link.parent?.takeIf { it in boneDeformers } ?: continue
		if (result.deformers.none { it.id == parent && it is Deformer.Rotation }) continue
		if (id in held || result.drawables.any { it.parentDeformerId == id }) continue
		val children = result.deformers.filter { it.parent == id }
		if (children.isEmpty() || children.any { it !is Deformer.Rotation }) continue
		result = foldLink(result, link, parent, children.map { it as Deformer.Rotation }, boneParameters, sampling)
	}
	return result
}

/**
 * Re-hangs [children] from [link]'s parent [host] with [link] folded into each. The link's axes join
 * each child's, keyed densely enough that the child's pivot keeps to its arc between keys as closely
 * as the meshes around it keep to theirs; its angle and scale compose with the child's, and its pose
 * shapes add to the child's. A link whose own turn is a blend shape passes it on the same way, re-keyed
 * along the arc.
 */
private fun foldLink(
	model: PuppetModel,
	link: Deformer.Rotation,
	host: DeformerId,
	children: List<Deformer.Rotation>,
	boneParameters: Set<ParameterId>,
	sampling: SkeletonSampling,
): PuppetModel {
	val defaults = model.parameters.associate { it.id to it.default }
	val default: (ParameterId) -> Float = { defaults[it] ?: 0f }
	// The children's pivots swing round the link's at this reach, keyed to stay as close to the arc as the
	// meshes around them stay to theirs.
	val reach = children.maxOf { child -> rotationFormAt(child.geometryGrid, default)?.let { hypot(it.originX, it.originY) } ?: 0f }
	val step = arcStep(reach.toDouble(), sampling)
	val linkAxes = link.geometryGrid!!.axes.map { axis -> KeyformAxis(axis.parameterId, angleKeys(axis.keys.first() to axis.keys.last(), step)) }
	val linkRest = rotationFormAt(link.geometryGrid, default) ?: RotationPivotForm(0f, 0f, 0f, 1f)
	val linkShapes = link.blendShapes.map { binding ->
		if (binding.parameterId !in boneParameters || binding.keys.size < 2) binding
		else resampled(binding, linkRest, angleKeys(binding.keys.first() to binding.keys.last(), step))
	}

	val folded = children.associate { child ->
		val keys = LinkedHashMap<ParameterId, FloatArray>()
		for (axis in linkAxes + child.geometryGrid!!.axes) {
			keys[axis.parameterId] = (keys[axis.parameterId]?.let { it + axis.keys } ?: axis.keys).distinct().sorted().toFloatArray()
		}
		val axes = keys.map { KeyformAxis(it.key, it.value) }
		val childRest = rotationFormAt(child.geometryGrid, default) ?: RotationPivotForm(0f, 0f, 0f, 1f)

		// The child's pivot in the host's space, where the evaluator puts it at [values].
		fun pivot(values: Map<ParameterId, Float>): FloatArray {
			val worlds = worlds(model, values, setOf(child.id))
			val world = worlds.getValue(child.id) as RotationWorld
			return inverse(worlds.getValue(host), world.xform.ox, world.xform.oy)
		}

		val grid = KeyformGrid(axes, cartesian(axes).map { coordinate ->
			val values = axes.indices.associate { axes[it].parameterId to axes[it].keys[coordinate[it]] }
			val at: (ParameterId) -> Float = { values[it] ?: default(it) }
			val l = rotationFormAt(link.geometryGrid, at)!!
			val c = rotationFormAt(child.geometryGrid, at)!!
			val origin = pivot(values)
			KeyformCell(coordinate, RotationPivotForm(origin[0], origin[1], l.angle + c.angle, l.scale * c.scale))
		})

		val poses = (linkShapes + child.blendShapes).map { it.parameterId }.distinct()
		val blendShapes = child.blendShapes.filterNot { it.parameterId in poses } + poses.map { pose ->
			val linkShape = linkShapes.firstOrNull { it.parameterId == pose }
			val childShape = child.blendShapes.firstOrNull { it.parameterId == pose }
			val binding = childShape ?: linkShape!!
			binding.copy(forms = binding.keys.indices.map { ki ->
				if (ki == binding.neutralIndex) return@map null
				val l = linkShape?.forms?.getOrNull(ki)
				val c = childShape?.forms?.getOrNull(ki)
				val origin = pivot(mapOf(pose to binding.keys[ki]))
				RotationForm(origin[0], origin[1], (l?.angle ?: linkRest.angle) + (c?.angle ?: childRest.angle),
					(l?.scale ?: linkRest.scale) * (c?.scale ?: childRest.scale), false, false,
					child.opacity, child.multiplyColor, child.screenColor)
			})
		}
		child.id to child.copy(parent = host, baseAngle = link.baseAngle + child.baseAngle, geometryGrid = grid, blendShapes = blendShapes)
	}
	return model.copy(deformers = model.deformers.mapNotNull { if (it.id == link.id) null else folded[it.id] ?: it })
}

/** [binding], a turn linear between its keys, re-keyed at [keys]; [rest] stands at its neutral key. */
private fun resampled(binding: BlendShapeBinding<RotationForm>, rest: RotationPivotForm, keys: FloatArray): BlendShapeBinding<RotationForm> {
	val sample = binding.forms.firstNotNullOf { it }
	fun at(i: Int) = binding.forms[i] ?: RotationForm(rest.originX, rest.originY, rest.angle, rest.scale,
		sample.flipX, sample.flipY, sample.opacity, sample.multiplyColor, sample.screenColor)
	return blendBinding(binding.parameterId, keys) { k ->
		val value = keys[k]
		val upper = binding.keys.indexOfFirst { it >= value }.coerceIn(1, binding.keys.size - 1)
		val a = at(upper - 1)
		val b = at(upper)
		val t = ((value - binding.keys[upper - 1]) / (binding.keys[upper] - binding.keys[upper - 1])).coerceIn(0f, 1f)
		fun mix(x: Float, y: Float) = x + (y - x) * t
		RotationForm(mix(a.originX, b.originX), mix(a.originY, b.originY), mix(a.angle, b.angle), mix(a.scale, b.scale),
			a.flipX, a.flipY, a.opacity, a.multiplyColor, a.screenColor)
	}
}
