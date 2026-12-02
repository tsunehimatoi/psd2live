package io.github.psd2live.core

import io.github.psd2live.algorithms.binding.ModelIdRemap
import io.github.psd2live.core.quality.SkeletonBindingIssue
import io.github.psd2live.core.quality.SkeletonBindingQuality
import org.umamo.runtime.model.*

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
    internal fun resolve(model: PuppetModel, captured: List<Deformer.Rotation>? = null): ResolvedSkeletonBinding {
        val canonical = ModelIdRemap(deformers = frames.entries.associate { it.value to it.key }).model(model)
        val actual = ModelIdRemap(deformers = frames)
        val virtual = captured ?: SkeletonRig.virtualBones(canonical, spec, frame)
        val deformers = canonical.deformers.associateBy { it.id }
        val parameters = canonical.parameters.mapTo(hashSetOf()) { it.id }
        val folded = virtual.mapTo(hashSetOf()) { it.id }
        val bones = SkeletonRig.limbBones(spec).map { bone ->
            val id = SkeletonRig.deformerOf(canonical, bone)
            ResolvedBone(bone.id, ParameterId(bone.parameterId).takeIf { it in parameters },
                id.takeIf { it in deformers || it in folded }?.let(actual::deformer), id in folded)
        }
        val handled = bones.mapNotNullTo(hashSetOf()) { it.deformer }
        val issues = SkeletonBindingQuality.issues(canonical, spec)
        val ineffective = issues.filter { it.bone != null }.mapTo(hashSetOf()) { it.mesh }
        val drawables = model.drawables.associateBy { it.id.raw }
        val live = model.deformers.associateBy { it.id }
        val mounts = spec.bones.flatMap { it.drawableIds }.distinct().associateWith { id ->
            val mesh = drawables[id]
            when {
                mesh?.mesh == null || id in ineffective -> SkeletonMount.Unbound
                generateSequence(mesh.parentDeformerId) { live[it]?.parent }.any { it in handled } -> SkeletonMount.BoneHierarchy
                else -> SkeletonMount.ParentPreserved
            }
        }
        return ResolvedSkeletonBinding(bones, mounts, virtual.map { actual.deformer(it) as Deformer.Rotation }, issues)
    }
}
