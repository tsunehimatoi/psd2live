/** Resolves skeleton bone bindings, virtual deformers, and mesh mount states against a puppet model. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.core.quality.SkeletonBindingIssue
import io.github.psd2live.core.quality.SkeletonBindingQuality
import io.github.psd2live.rig.model.*

enum class SkeletonMount { BoneHierarchy, ParentPreserved, Unbound }

data class ResolvedBone(val id: String, val parameter: ParameterId?, val deformer: DeformerId?, val folded: Boolean)
data class ResolvedSkeletonBinding(
    val bones: List<ResolvedBone>,
    val meshes: Map<String, SkeletonMount>,
    val virtualBones: List<Deformer.Rotation>,
    val issues: List<SkeletonBindingIssue>,
)

/** Keep the generator's coordinate frame and instance aliases through journal replay and atlas rebinding. */
data class SkeletonBindingInput(
    val spec: SkeletonSpec,
    val frame: Bounds,
    val frames: Map<DeformerId, DeformerId> = emptyMap(),
) {
    companion object {
        fun standalone(spec: SkeletonSpec, model: PuppetModel) =
            SkeletonBindingInput(spec, Bounds(0f, 0f, model.canvasWidth, model.canvasHeight))
    }

    fun canonicalSpec(): SkeletonSpec {
        val anchor = spec.attachment as? BoneAttachment.DeformerAnchor ?: return spec
        val canonical = frames.entries.firstOrNull { it.value.raw == anchor.id }?.key ?: return spec
        return spec.copy(attachment = BoneAttachment.DeformerAnchor(canonical.raw))
    }

    fun resolve(model: PuppetModel, captured: List<Deformer.Rotation>? = null): ResolvedSkeletonBinding {
        val spec = canonicalSpec()
        val canonical = RigModelIdRemap(deformers = frames.entries.associate { it.value to it.key }).model(model)
        val actual = RigModelIdRemap(deformers = frames)
        val virtual = captured ?: SkeletonRig.virtualBones(canonical, spec, frame)
        val deformers = canonical.deformers.associateBy { it.id }
        val parameters = canonical.parameters.mapTo(hashSetOf()) { it.id }
        val folded = virtual.mapTo(hashSetOf()) { it.id }
        val bones = SkeletonRig.limbBones(spec).map { bone ->
            val id = DeformerId(bone.deformerId).takeIf { it in folded } ?: SkeletonRig.deformerOf(canonical, bone)
            ResolvedBone(bone.id, ParameterId(bone.parameterId).takeIf { it in parameters },
                id.takeIf { it in deformers || it in folded }?.let(actual::deformer), id in folded)
        }
        val owners = spec.bones.flatMap { bone -> bone.drawableIds.map { it to bone } }.toMap()
        val byBone = bones.associateBy { it.id }
        val joints = SkeletonRig.jointBones(spec)
        val roots = SkeletonRig.skinRoots(joints, SkeletonRig.jointParents(spec))
        val treeDeformers = joints.groupBy { roots[it.id] }.mapValues { (_, tree) ->
            tree.mapNotNullTo(hashSetOf()) { byBone[it.id]?.deformer }
        }
        val issues = SkeletonBindingQuality.issues(canonical, spec)
        val ineffective = issues.filter { it.bone != null }.mapTo(hashSetOf()) { it.mesh }
        val drawables = model.drawables.associateBy { it.id.raw }
        val live = model.deformers.associateBy { it.id }
        val mounts = spec.bones.flatMap { it.drawableIds }.distinct().associateWith { id ->
            val mesh = drawables[id]
            val owner = owners.getValue(id)
            val handled = if (owner.role.body) setOfNotNull(byBone[owner.id]?.deformer)
                else treeDeformers[roots[owner.id]].orEmpty()
            when {
                mesh?.mesh == null || id in ineffective -> SkeletonMount.Unbound
                mesh.influences.any { it.source is InfluenceSource.Bone } ||
                    generateSequence(mesh.parentDeformerId) { live[it]?.parent }.any { it in handled } -> SkeletonMount.BoneHierarchy
                else -> SkeletonMount.ParentPreserved
            }
        }
        return ResolvedSkeletonBinding(bones, mounts, virtual.map { actual.deformer(it) as Deformer.Rotation }, issues)
    }
}
