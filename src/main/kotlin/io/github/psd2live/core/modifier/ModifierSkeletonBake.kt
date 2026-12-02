package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.algorithms.binding.ModelIdRemap
import io.github.psd2live.core.*
import org.umamo.runtime.model.DeformerId
import org.umamo.runtime.model.PuppetModel

/** Bake against the finished binding hierarchy, where the meshes are in their actual parent frames. */
internal object ModifierSkeletonBake {
    private val frameIds = listOf(SkeletonRig.bodyId, SkeletonRig.breathId, BodyStance.leanWarpId,
        BodyStance.legsWarpId, DeformerId("DeformHeadRotation"), DeformerId("DeformArmHang_L"), DeformerId("DeformArmHang_R"))

    fun apply(model: PuppetModel, stack: RigModifierStack, analysis: PipelineAnalysis, config: PipelineConfig,
              meshCache: PreviewMeshCache): Pair<PuppetModel, SkeletonBindingInput?> {
        val spec = config.rigEdits.skeleton?.takeIf { it.enabled } ?: return model to null
        val present = model.deformers.mapTo(hashSetOf()) { it.id }
        val renamed = config.rigEdits.idRenames.of("deformer")
        val scaffold = ModifierScaffoldFrames(stack) { id -> DeformerId(renamed[id] ?: id).takeIf { it in present } }
        // When generation ran in batches there may be several body frames. Anchor to the torso's provider first.
        val targets = spec.bones.sortedByDescending { it.role.body }.flatMap { it.drawableIds }.distinct()
        val frames = frameIds.mapNotNull { canonical ->
            scaffold.resolve(canonical, targets)?.takeUnless { it == canonical }?.let { canonical to it }
        }.toMap()
        val canonical = ModelIdRemap(deformers = frames.entries.associate { (key, value) -> value to key }).model(model)
        val context = RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), meshCache)
        val bound = SkeletonCanvasSkin.boundMeshes(config.rigEdits)
        // Public carriers are replaced by the anatomical hierarchy. Keep authored and instance-local parents.
        val carried = canonical.drawables.filter { it.id.raw in bound && it.parentDeformerId != null && it.parentDeformerId !in frameIds }
            .mapTo(hashSetOf()) { it.id.raw }
        val locked = RigBuilder.handEditedTopology(config) + SkeletonCanvasSkin.lockedTopology(canonical, config.rigEdits, carried)
        val baked = SkeletonRig.generate(canonical, spec, context.bodyFrame, locked, context.stance, carried)
        return ModelIdRemap(deformers = frames).model(SkeletonCanvasSkin.apply(baked, spec, carried)) to
            SkeletonBindingInput(spec, context.bodyFrame, frames)
    }
}
