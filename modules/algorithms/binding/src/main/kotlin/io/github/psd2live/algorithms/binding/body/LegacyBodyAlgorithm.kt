/** Modifier plugin applying body motion grids and head pitch compensation onto a scaffold. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

/** Independent legacy body candidate, with explicit scaffold and optional head pitch input. */
class LegacyBodyAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(
        input: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext, checkpoint: () -> Unit,
    ): ModifierModelChanges {
        require(instance.version >= 1 && instance.targets.all { it.kind == "mesh" }) { "Invalid legacy body invocation" }
        val values = context.values
        require(values["schema"]?.jsonPrimitive?.content == LegacyBodyInputs.SCHEMA)
        val providerId = instance.config.getValue("scaffold").jsonPrimitive.content
        val capability = context.upstream.singleOrNull {
            it.capability == "rig.scaffold" && it.instanceId == providerId && instance.targets.all(it.targets::contains)
        } ?: throw IllegalArgumentException("Missing body scaffold provider $providerId")
        require(capability.version in 1..2) { "Unsupported body scaffold version" }
        val shared = capability.version == 2 || capability.outputAliases.keys.any { it.startsWith("shared/deformer:") }
        require(!shared || instance.targets.toSet() == capability.targets.toSet()) { "Shared body scaffold requires its complete target scope" }
        val provider = RigModifierInstance(providerId, "rig.scaffold", capability.version, capability.targets,
            config = capability.config, outputAliases = capability.outputAliases, plugin = capability.plugin)
        val scaffold = ModifierAlgorithmContext(values.getValue("scaffold").jsonObject,
            context.resources - LegacyBodyInputs.HEAD_POSES)
        require(scaffold.values["schema"]?.jsonPrimitive?.content == "scaffold/5") { "Body requires source scaffold inputs" }
        val frames = ScaffoldFramesContext.decode(scaffold.values.getValue("frames").jsonObject, checkpoint)
        val neutral = ScaffoldAlgorithm().buildSource(scaffold, checkpoint)
        val branches = ScaffoldBranchesContext.build(scaffold.values.getValue("branches").jsonObject,
            neutral.deformers.filter { ScaffoldFramesContext.owns(it.id) }, checkpoint)
        val tuning = LegacyBodyInputs.tuning(values.getValue("tuning").jsonObject)
        val strength = instance.config["strength"]?.let(LegacyBodyInputs::finite) ?: 1f
        require(strength in 0f..4f)
        val standing = frames.standing
        val legs = standing?.legs.orEmpty().map { leg ->
            BodyStance.Leg(Side.NONE, leg.hip.x, leg.hip.y, leg.knee.x, leg.knee.y, leg.ankle.x, leg.ankle.y, leg.floorY)
        }
        val stance = BodyStance(frames.body, LegacyBodyInputs.torso(values.getValue("torso")), legs, standing?.frame, strength, tuning)
        val moved = LegacyBodyMotion.deformers(neutral.deformers, frames.body, stance, strength, frames.head.canvasPivot.y,
            branches.armFrames, checkpoint)
        val canonical = scaffold.values.getValue("canonical_targets").jsonObject
        val headPitch = headPitchGrids(context, instance, neutral, canonical, tuning, checkpoint)
        val parameters = LegacyBodyMotion.parameters.map { id ->
            Parameter(id, values.getValue("parameter_names").jsonObject.getValue(id).jsonPrimitive.content,
                if (id == LegacyBodyMotion.breath) 0f else -10f, if (id == LegacyBodyMotion.breath) 1f else 10f, 0f)
        }
        val groups = values.getValue("group_names").jsonObject.map { (id, name) ->
            ParameterNode.Group(id, name.jsonPrimitive.content, true,
                if (id == "ParamGroupBody") parameters.map { ParameterNode.Param(it.id) } else emptyList())
        }
        val desired = neutral.copy(parameters = parameters, deformers = moved.map { headPitch[it.id] ?: it },
            parameterTree = groups, parameterLinks = listOf(ParameterLink(LegacyBodyMotion.bodyX, LegacyBodyMotion.bodyY)))
        val comparison = BindingComparison()
        val statics = java.util.IdentityHashMap<RigIR, RigIR>()
        val projections = HashMap<String, Pair<RigIR, RigIR>>()
        val source = object : BindingMerge.Source {
            override fun provider(instance: RigModifierInstance) = provider
            override fun transition(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit) =
                projections.getOrPut(target.id) {
                    val original = canonical.getValue(target.id).jsonPrimitive.content
                    if (original == target.id) neutral to desired else {
                        val remap = ModelIdRemap(drawables = mapOf(original to target.id))
                        remap.model(neutral) to remap.model(desired)
                    }
                }
            override fun resolveParameter(instance: RigModifierInstance, before: Parameter, declared: Parameter): Parameter? = null
            override fun static(model: RigIR) = statics.getOrPut(model) { BindingProjection.retain(model, emptySet(), checkpoint = checkpoint) }
            override fun onlyMasksChange(before: RigIR, after: RigIR, target: ModifierTarget, branch: Set<String>) =
                comparison.onlyMasksChange(before, after, target.id, branch)
            override fun deformerIds(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit) =
                neutral.deformers.associate { it.id to ScaffoldBinding.deformerId(provider, target.id, it.id) }
            override fun partIds(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit) =
                neutral.parts.associate { it.id to ScaffoldBinding.partId(provider, target.id, it.id) }
            override fun requiredParts(model: RigIR, target: ModifierTarget): Set<String> =
                error("Legacy body cannot change scaffold membership")
            override fun partId(instance: RigModifierInstance, mesh: String, canonical: String, shared: Boolean) =
                ScaffoldBinding.partId(instance, mesh, canonical, shared)
            override fun vertexSources(from: RigIR, original: Mesh, to: RigIR, target: Mesh,
                                       checkpoint: () -> Unit): List<VertexSource> =
                BodyVertexSources.match(input, original, target, checkpoint)
        }
        val result = BindingMerge.apply(input, instance, source, checkpoint)
        return ModifierModelChanges(
            parameters = ModifierObjectChanges(added = result.parameters.filter { p -> input.parameters.none { it.id == p.id } }),
            parameterTree = change(input.parameterTree, result.parameterTree),
            parameterLinks = change(input.parameterLinks, result.parameterLinks),
            renderRoot = change(input.renderRoot, result.renderRoot),
            meshes = edits(input.meshes, result.meshes) { it.id },
            deformers = edits(input.deformers, result.deformers) { it.id },
        )
    }

    private fun headPitchGrids(
        context: ModifierAlgorithmContext, instance: RigModifierInstance, neutral: RigIR, canonical: JsonObject,
        tuning: BodyMotionTuning, checkpoint: () -> Unit,
    ): Map<String, Deformer> {
        val byId = neutral.deformers.associateBy { it.id }
        val targets = instance.targets.map { canonical.getValue(it.id).jsonPrimitive.content }.toSet()
        val headTarget = neutral.meshes.any { mesh ->
            mesh.id in targets && generateSequence(mesh.parent) { byId.getValue(it).parent }.any { it == ScaffoldHead.rotationId }
        }
        val resource = context.resources[LegacyBodyInputs.HEAD_POSES]
        if (!headTarget) return emptyMap()
        require(resource != null) { "Legacy body requires independent head pitch grids for head targets" }
        val data = RigIrBinary.decode(resource.read())
        require(data == RigIR(data.canvas, emptyList(), deformers = data.deformers)) { "Body head input may contain only head pitch grids" }
        val grids = data.deformers.associateBy { it.id }
        require(ScaffoldHead.headId in grids && grids.size == data.deformers.size && grids.keys.all { id ->
            val node = byId[id]
            grids[id] is Deformer.Warp && node is Deformer.Warp && generateSequence(node.parent) { byId.getValue(it).parent }.any { it == ScaffoldHead.rotationId }
        }) { "Head pitch inputs must belong to the scaffold head" }
        val headY = "ParamAngleY"
        val headX = "ParamAngleX"
        val headZ = "ParamAngleZ"
        val warps = neutral.deformers.mapNotNull { node ->
            checkpoint()
            val sample = grids[node.id] as? Deformer.Warp ?: return@mapNotNull null
            require(node is Deformer.Warp && sample.rows == node.rows && sample.columns == node.columns)
            val grid = requireNotNull(sample.lattice)
            require(grid.axes.any { it.parameter == headY } && grid.axes.all { it.parameter in setOf(headX, headY, headZ) })
            node.copy(lattice = grid)
        }
        val pose = neutral.copy(parameters = listOf(Parameter(headX, headX, -30f, 30f, 0f),
            Parameter(headY, headY, -20f, 20f, 0f), Parameter(headZ, headZ, -30f, 30f, 0f), Parameter(LegacyBodyMotion.lean, "", -10f, 10f, 0f)),
            deformers = LegacyBodyMotion.withFaceLean(warps, tuning), meshes = emptyList())
        return BindingProjection.retain(pose, setOf(LegacyBodyMotion.lean), checkpoint = checkpoint).deformers.associateBy { it.id }
    }

    private fun <T> change(before: T, after: T) = if (before == after) null else ModifierFieldChange(before, after)

    private fun <I> edits(
        before: List<I>, after: List<I>, id: (I) -> String,
    ): ModifierObjectChanges<I> {
        val existing = before.associateBy(id)
        val added = mutableListOf<I>()
        val updated = mutableListOf<ModifierObjectUpdate<I>>()
        for (item in after) {
            val previous = existing[id(item)]
            if (previous === item) continue
            if (previous == null) added += item else if (previous != item) updated += ModifierObjectUpdate(previous, item)
        }
        val kept = after.mapTo(HashSet(), id)
        return ModifierObjectChanges(added, updated, before.filter { id(it) !in kept })
    }
}
