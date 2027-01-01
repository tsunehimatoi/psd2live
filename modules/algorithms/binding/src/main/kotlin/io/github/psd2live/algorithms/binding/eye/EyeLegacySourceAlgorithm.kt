/** Reading modifier plugin that binds legacy eye motion within a v2 scaffold. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

/** Binds source blink and gaze in the eye scaffold, preserving motion on its ancestors. */
class EyeLegacySourceAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val scaffold = instance.config.getValue("scaffold").jsonPrimitive.content
        val provider = input.providers("rig.scaffold").singleOrNull { it.instanceId == scaffold }
        require(provider != null && provider.version == 2 && provider.targets.toSet() == instance.targets.toSet()) {
            "Legacy eyes v2 require the complete version 2 scaffold scope"
        }
        require(input.upstream.none { it.type in STYLED_HEAD && it.targets.any(instance.targets::contains) }) {
            "Legacy eyes v2 require ordinary head-turn frames"
        }
        val context = input.context
        val source = context.values.getValue("scaffold").jsonObject
        require(source["schema"] == JsonPrimitive("scaffold/5") && "template" !in context.resources)
        val measurement = EyeLegacyInputs.decode(ModifierAlgorithmContext(context.values.getValue("eye").jsonObject,
            mapOf("source_meshes" to context.resources.getValue("source_meshes"))))
        val structure = ScaffoldAlgorithm().buildSource(ModifierAlgorithmContext(source, context.resources), checkpoint)
        val canonical = source.getValue("canonical_targets").jsonObject
        val parameterNames = context.values.getValue("parameter_names").jsonObject.mapValues { it.value.jsonPrimitive.content }
        val opacity = context.values.getValue("opacity").jsonObject
        val definitions = EyeFittedAlgorithm.parameters(parameterNames)
        val groupName = context.values.getValue("group_name").jsonPrimitive.content
        val algorithm = EyeLegacyAlgorithm(measurement, checkpoint)
        val neutral = algorithm.before(structure)
        val bound = algorithm.project(neutral, definitions, groupName, checkpoint)
        val authoredParameters = input.parameters
        val existing = authoredParameters.associateBy { it.id }
        val additions = definitions.filter { it.id !in existing }
        val liveParameters = authoredParameters + additions
        val defaults = liveParameters.associate { it.id to it.default }
        val idSource = RigModifierInstance(scaffold, provider.type, provider.version, provider.targets,
            config = provider.config, outputAliases = provider.outputAliases, plugin = provider.plugin)
        fun mapped(target: String, id: String) = ScaffoldBinding.deformerId(idSource, target, id)
        val neutralMeshes = neutral.meshes.associateBy { it.id }
        val generatedMeshes = bound.meshes.associateBy { it.id }
        val updates = instance.targets.mapNotNull { target ->
            checkpoint()
            val canonicalId = canonical.getValue(target.id).jsonPrimitive.content
            if (canonicalId !in measurement.layers) return@mapNotNull null
            val before = requireNotNull(input.mesh(target.id))
            val base = neutralMeshes.getValue(canonicalId).copy(id = target.id, opacity = opacity.getValue(canonicalId).jsonPrimitive.float)
            val next = generatedMeshes.getValue(canonicalId).copy(id = base.id, opacity = base.opacity)
            val authoredFrame = base.parent?.let { mapped(target.id, it) }
            val offsets = when {
                base.offsets === next.offsets -> before.offsets
                before.parent == authoredFrame && before.geometry == base.geometry && before.offsets == base.offsets -> next.offsets
                else -> {
                    require(before.geometry?.uvs == base.geometry?.uvs && before.geometry?.indices == base.geometry?.indices) {
                        "Legacy eyes v2 require the captured eye topology"
                    }
                    val branch = input.parentsOfMesh(target.id)
                    val live = RigIR(input.canvas, liveParameters, deformers = branch, meshes = listOf(before))
                    val original = neutral.copy(meshes = listOf(base), parameters = bound.parameters, canvas = live.canvas)
                    val vertices = List(requireNotNull(base.geometry).positions.size / 2) { VertexSource.FromOld(it) }
                    GeometryResidual.geometry(live, original, original.copy(meshes = listOf(next)), base.id,
                        vertices, vertices, checkpoint)
                }
            }
            val channels = if (base.channels === next.channels) before.channels else {
                val live = RigIR(input.canvas, liveParameters, meshes = listOf(before))
                if (before.channels.isEmpty() && before.opacity == base.opacity) next.channels else
                    GeometryResidual.channels(live, before, base, next, checkpoint)
            }
            val masks = if (base.maskedBy == next.maskedBy) before.maskedBy else {
                require(!before.invertMask && (before.maskedBy == base.maskedBy || before.maskedBy == next.maskedBy)) {
                    "${instance.id}: incompatible authored masks on ${target.id}"
                }
                next.maskedBy
            }
            val updated = before.copy(offsets = offsets, channels = channels, maskedBy = masks)
            ModifierObjectUpdate(before, updated).takeIf { before != updated }
        }
        val gazes = neutral.deformers.zip(bound.deformers).mapNotNull { (before, after) ->
            checkpoint()
            if (before === after) return@mapNotNull null
            require(before is Deformer.Warp && after is Deformer.Warp)
            val id = mapped(instance.targets.first().id, before.id)
            val warp = requireNotNull(input.deformer(id) as? Deformer.Warp) { "Missing eye gaze scaffold: $id" }
            require(warp.rows == before.rows && warp.columns == before.columns &&
                warp.parent == before.parent?.let { mapped(instance.targets.first().id, it) }) { "Incompatible eye gaze scaffold: $id" }
            val grid = BindingMerge.warpDelta(warp.lattice, before.lattice, after.lattice, defaults, checkpoint)
            val updated = warp.copy(lattice = grid)
            ModifierObjectUpdate<Deformer>(warp, updated).takeIf { warp != updated }
        }
        val tree = input.parameterTree
        val folder = (bound.parameterTree.single() as ParameterNode.Group).copy(
            id = ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.EYES))
        val updatedTree = BindingMerge.appendTree(RigIR(input.canvas, liveParameters, parameterTree = tree),
            listOf(folder), additions.mapTo(hashSetOf()) { it.id },
            instance.outputAliases.containsKey("parameter-folder:ParamGroupEyes"))
        val links = input.parameterLinks
        val link = ParameterLink(EyeLegacyMotion.gazeX, EyeLegacyMotion.gazeY)
        require(links.none { it != link && (it.horizontal in setOf(link.horizontal, link.vertical) ||
            it.vertical in setOf(link.horizontal, link.vertical)) }) { "Incompatible eye gaze parameter link" }
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            meshes = ModifierObjectChanges(updated = updates), deformers = ModifierObjectChanges(updated = gazes),
            parameterLinks = if (link in links) null else ModifierFieldChange(links, links + link),
            parameterTree = updatedTree.takeIf { it != tree }?.let { ModifierFieldChange(tree, it) })
    }

    companion object {
        const val TYPE = "eye/legacy"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6579652f6c6567616379.v2/legacy"
        val STYLED_HEAD = setOf("face/fitted", "face.depth-turn")
        val WRITES = setOf("mesh", "deformer", "parameter", "relations", "hierarchy")
    }
}
