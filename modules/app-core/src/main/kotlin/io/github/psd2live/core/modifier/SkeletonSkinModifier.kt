/** Bakes skeleton skinning against the finished binding hierarchy and parent frames. */
package io.github.psd2live.core.modifier

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.core.*
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.PuppetModel

/** Bake against the finished binding hierarchy, where the meshes are in their actual parent frames. */
object SkeletonSkinModifier {
    private val frameIds = listOf(SkeletonRig.bodyId, SkeletonRig.breathId, DeformerId(BodyStance.leanWarpId),
        DeformerId(BodyStance.legsWarpId), DeformerId("DeformHeadRotation"), DeformerId("DeformArmHang_L"), DeformerId("DeformArmHang_R"))

    const val TYPE = "skeleton.skin"

    fun definition(source: RigModifierSource?) = RigModifierDefinition(
        type = TYPE, version = 1,
        composableKinds = setOf("mesh", "deformer", "bone", "part", "parameter", "glue", "vertex_group", "hierarchy"),
        authorContext = { instance ->
            ModifierAlgorithmContext(buildJsonObject {
                source?.config?.rigEdits?.skeleton?.let { put("skeleton", bakeSpec(it).toJson()) }
                if (source != null) {
                    val downstream = downstreamOverridesFor(source.stack, instance.id)
                    if (downstream.isNotEmpty()) {
                        val counts = SkeletonCanvasSkin.addressedCounts(downstream)
                        if (counts.isNotEmpty()) {
                            putJsonObject("downstreamCounts") {
                                for ((id, set) in counts.toSortedMap()) {
                                    put(id, JsonArray(set.sorted().map(::JsonPrimitive)))
                                }
                            }
                        }
                    }
                }
            })
        },
        plugin = ModifierAlgorithmPlugin { input, instance, checkpoint ->
            val author = requireNotNull(source) { "Skeleton skinning requires the authoring document" }
            val skel = author.config.rigEdits.skeleton
            if (skel?.enabled != true) input else {
                checkpoint()
                val model = RigBuildProfile.stage("skeleton: read puppet") { RigIrMapper.fromIr(input) }
                val binding = bindingInput(model, author, skel)
                val puppet = skin(model, binding, author, instance.id)
                val available = puppet.parameters.mapTo(hashSetOf()) { it.id.raw }
                val claimed = input.physics.groups.flatMapTo(hashSetOf()) { group -> Physics3Json.setting(group).outputParameters }
                val rules = if (author.stack.meshOnlyExport || instance.config["followPhysics"]?.jsonPrimitive?.booleanOrNull == false) emptyList()
                    else PhysicsGenerator.skeletonRules(skel, available).filter { rule ->
                        rule.id !in author.config.rigEdits.disabledPhysicsIds && rule.outputParameters.none { it in claimed } &&
                            input.physics.groups.none { it.id == rule.id }
                    }
                val generated = RigBuildProfile.stage("skeleton: write puppet") { input.withPuppet(puppet) }
                generated.copy(physics = input.physics.copy(groups = input.physics.groups + rules.map(Physics3Json::group)))
            }
        },
    )

    /** Root joints have no parent band. Keep their authored widths for a future reparent. */
    fun bakeSpec(spec: SkeletonSpec): SkeletonSpec {
        val parents = SkeletonRig.jointParents(spec)
        return spec.copy(bones = spec.bones.map { bone ->
            if (bone.blendWidth != null && parents.containsKey(bone.id) && parents[bone.id] == null)
                bone.copy(blendWidth = null) else bone
        })
    }

    fun bindingInput(model: PuppetModel, source: RigModifierSource, spec: SkeletonSpec): SkeletonBindingInput {
        val config = source.config
        val stack = source.stack
        val present = model.deformers.mapTo(hashSetOf()) { it.id }
        val renamed = emptyMap<String, String>()
        val scaffold = ModifierScaffoldFrames(stack) { id -> DeformerId(renamed[id] ?: id).takeIf { it in present } }
        // When generation ran in batches there may be several body frames. Anchor to the torso's provider first.
        val targets = spec.bones.sortedByDescending { it.role.body }.flatMap { it.drawableIds }.distinct()
        val frames = frameIds.mapNotNull { canonical ->
            scaffold.resolve(canonical, targets)?.takeUnless { it == canonical }?.let { canonical to it }
        }.toMap()
        if (config.meshOnly && frames.isEmpty() && spec.attachment !is BoneAttachment.SemanticSlot)
            return SkeletonBindingInput.standalone(spec, model)
        val context = source.skeletonContext
        return SkeletonBindingInput(spec, context.bodyFrame, frames)
    }

    private fun downstreamOverridesFor(stack: RigModifierStack, instanceId: String): List<JsonObject> {
        val skinIndex = stack.instances.indexOfFirst { it.id == instanceId }
            .takeIf { it >= 0 }
            ?: stack.instances.indexOfFirst { it.type == TYPE && it.enabled }.coerceAtLeast(0)
        return stack.instances.drop(skinIndex)
            .filter { it.enabled }
            .flatMap { stack.overrides[it.id].orEmpty() }
    }

    private fun skin(model: PuppetModel, binding: SkeletonBindingInput, source: RigModifierSource, instanceId: String): PuppetModel {
        val spec = binding.canonicalSpec()
        val config = source.config
        val frames = binding.frames
        val canonical = RigBuildProfile.stage("skeleton: resolve frames") { RigModelIdRemap(deformers = frames.entries.associate { (key, value) -> value to key }).model(model) }
        val stance = if (config.meshOnly && frames.isEmpty() && spec.attachment !is BoneAttachment.SemanticSlot) null else source.skeletonContext.stance
        val bound = SkeletonCanvasSkin.boundMeshes(config.rigEdits)
        // Public carriers are replaced by the anatomical hierarchy. Keep authored and instance-local parents.
        val carried = canonical.drawables.filter { it.id.raw in bound && it.parentDeformerId != null && it.parentDeformerId !in frameIds }
            .mapTo(hashSetOf()) { it.id.raw }
        val downstreamOverrides = downstreamOverridesFor(source.stack, instanceId)
        val locked = RigBuilder.handEditedTopology(config) +
            SkeletonCanvasSkin.lockedTopology(canonical, config.rigEdits, carried, downstreamOverrides)
        val remap = RigModelIdRemap(deformers = frames)
        val skinned = RigBuildProfile.stage("skeleton: bind native limbs") {
            SkeletonRig.applyNative(canonical, spec, binding.frame, locked, stance, carried, source.meshCache)
        }
        val posed = RigBuildProfile.stage("skeleton: canvas skin") { SkeletonCanvasSkin.cached(skinned, spec, carried, source.meshCache) }
        val groups = spec.manualWeights.keys.filter { id -> posed.vertexGroups.none { it.drawableId.raw == id && it.kind == io.github.psd2live.rig.model.VertexGroupKind.BONE } }.flatMap { id ->
            val map = SkeletonManualWeights.capture(spec, posed, id) ?: return@flatMap emptyList()
            SkeletonManualWeights.treeIds(spec, id).map { bone ->
                io.github.psd2live.rig.model.VertexGroup(bone, io.github.psd2live.rig.model.DrawableId(id), io.github.psd2live.rig.model.VertexGroupKind.BONE,
                    FloatArray(map.weights.size) { index -> map.weights[index][bone] ?: 0f })
            }
        }
        val names = groups.mapTo(hashSetOf()) { it.drawableId to it.name }
        require(posed.vertexGroups.none { it.kind != io.github.psd2live.rig.model.VertexGroupKind.BONE && (it.drawableId to it.name) in names }) {
            "A bone group conflicts with an authored vertex group"
        }
        return remap.model(posed.copy(vertexGroups = posed.vertexGroups.filterNot { (it.drawableId to it.name) in names } + groups))
    }
}
