/** Welds overlapping split limb parts with rest-pose glues across skeleton joints. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.core.SkeletonRig.homeBone
import io.github.psd2live.core.SkeletonRig.skinBones
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.GluePair
import io.github.psd2live.rig.model.PuppetModel

/**
 * How far, in canvas pixels, a vertex of one part may sit from a vertex or the outline of another and
 * still be welded to it, as the glue brush's matching distance.
 */
private const val GLUE_TOLERANCE = 2f

/**
 * Weld weights of a glue across a joint. The two sides sum to 1, so a pair still meets on one point,
 * and that point lies near the child part: the child keeps its shape and the parent's end follows it.
 */
private const val GLUE_CHILD_WEIGHT = 0.2f
private const val GLUE_PARENT_WEIGHT = 1f - GLUE_CHILD_WEIGHT

/** Split parts welded at rest: the model, every mesh's rest vertices after, and the glues to add. */
class Seams(val model: PuppetModel, val canvas: Map<DrawableId, FloatArray>, val glues: List<Glue>)

/**
 * Welds the parts of a split limb together wherever they overlap, the way the glue brush welds a
 * stroke over the whole of both meshes.
 *
 * Every vertex of one part that lies over the other, or within [GLUE_TOLERANCE] of its outline, gets a
 * partner there: a nearby vertex of the other part slides onto it, or the other part gains a vertex
 * exactly there. Both only rearrange the mesh under the same picture, and each pair starts on one
 * point, so the glue never pulls the artwork at rest. Skinning alone moves two overlapping parts almost
 * alike; the glue closes what their different triangles and keys leave, and holds through any keyform
 * later added to one side only.
 *
 * Parts hanging under the same bone move identically and are left alone. A part in [lockedTopology]
 * keeps its vertices and only pairs with seeds already on one of them.
 */
fun weldSplitParts(
	base: PuppetModel,
	baseCanvas: Map<DrawableId, FloatArray>,
	drawableRoot: Map<String, String>,
	treeBones: Map<String, List<SkeletonBone>>,
	parentOf: Map<String, SkeletonBone?>,
	lockedTopology: Set<String>,
	candidates: Set<String>,
	manualWeights: Map<String, SkeletonWeightMap>,
    cache: RigStageCache? = null,
): Seams {
	var model = base
	val canvas = HashMap(baseCanvas)
	val glues = ArrayList<Glue>()
	for ((root, tree) in treeBones) {
		val members = drawableRoot.filterValues { it == root }.keys.map(::DrawableId)
		if (members.size < 2) continue
		val skinBones = skinBones(tree, parentOf)
		val home = members.associateWith { id ->
			val frame = canvas.getValue(id)
			val triangles = model.drawables.first { it.id == id }.mesh!!.indices
			homeBone(SkeletonManualWeights.weights(frame, triangles, tree, parentOf, manualWeights[id.raw]), skinBones, frame, triangles) { tree[it].parameterId in candidates }
		}
		fun isAncestor(ancestor: Int, bone: Int) =
			generateSequence(skinBones[bone].parent.takeIf { it >= 0 }) { skinBones[it].parent.takeIf { p -> p >= 0 } }.any { it == ancestor }
		for (i in members.indices) for (j in i + 1 until members.size) {
			val a = members[i]
			val b = members[j]
			val homeA = home.getValue(a)
			val homeB = home.getValue(b)
			if (homeA == homeB) continue
			if (model.glues.any { (it.meshA == a && it.meshB == b) || (it.meshA == b && it.meshB == a) }) continue
			val frameA = canvas.getValue(a)
			val frameB = canvas.getValue(b)
			val welded = weldGlueFrames(
				model, a, b, frameA, frameB,
				hitsA = (0 until frameA.size / 2).toSet(),
				hitsB = (0 until frameB.size / 2).toSet(),
				tolerance = GLUE_TOLERANCE,
				fixedA = a.raw in lockedTopology,
				fixedB = b.raw in lockedTopology,
                cache = cache,
			)
			model = welded.model
			canvas[a] = welded.frameA
			canvas[b] = welded.frameB
			if (welded.pairs.isEmpty()) continue
			val (weightA, weightB) = when {
				isAncestor(homeA, homeB) -> GLUE_PARENT_WEIGHT to GLUE_CHILD_WEIGHT
				isAncestor(homeB, homeA) -> GLUE_CHILD_WEIGHT to GLUE_PARENT_WEIGHT
				else -> GLUE_DEFAULT_WEIGHT to GLUE_DEFAULT_WEIGHT
			}
			val pairs = welded.pairs.map { GluePair(it.indexA, it.indexB, weightA, weightB) }
			glues += Glue(a, b, pairs, intensity = 1f, id = "GlueSkel__${a.raw}__${b.raw}")
		}
	}
	return Seams(model, canvas, glues)
}
