/** Modifier plugin applying chest bounce blend shapes and physics groups to torso meshes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.model.Authoring
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.Textures
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Computes chest-only shapes in the neutral scaffold branch and adds their residual to the authored mesh. */
class BustBindingAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" }) { "Invalid chest binding invocation" }
        val source = BustBindingInputs.decode(input.context)
        if (!source.applies) return ModifierModelChanges()
        require(instance.targets.mapTo(hashSetOf()) { it.id }.containsAll(source.targets.keys))
        val dependencies = instance.config["dependencies"]?.jsonObject.orEmpty()
        val providers = dependencies + ("rig.scaffold" to instance.config.getValue("scaffold"))
        require(providers.keys == setOf("rig.scaffold", "body/legacy", "face/legacy"))
        for ((capability, provider) in providers) {
            require(input.providers(capability).any { it.instanceId == provider.jsonPrimitive.content &&
                it.targets.containsAll(instance.targets) }) { "Missing chest binding provider: $capability" }
        }
        val meshes = readMeshes(source, checkpoint)
        val chest = rig(source, bounce(instance), checkpoint)
        val definitions = definitions(source, meshes, chest)
        val added = definitions.filter { input.parameter(it.id) == null }
        val parameters = input.parameters + added
        val updates = if (source.targets.isEmpty() || definitions.none { it.blend }) emptyList() else {
            val frames = ScaffoldFramesContext.build(source.frames, checkpoint)
            val branches = ScaffoldBranchesContext.build(source.branches, frames, checkpoint)
            val scaffold = frames + branches.deformers
            source.targets.mapNotNull { (id, canonical) ->
                checkpoint()
                val original = requireNotNull(input.mesh(id)) { "Missing chest target: $id" }
                val geometry = original.geometry ?: return@mapNotNull null
                val layer = source.layers.getValue(canonical)
                val parent = branches.parents.getValue(layer.sourceId)
                val raw = meshes.getValue(canonical)
                val shapes = chest.shapes(raw.rigPositions, parent.frame, bustY, bustX, layer.rigid)
                if (shapes.isEmpty()) return@mapNotNull null
                val (sourceMesh, rest) = ScaffoldMesh.build(raw, parent, ScaffoldMesh.Geometry.Zero, checkpoint)
                val actual = RigIR(input.canvas, parameters, deformers = input.parentsOfMesh(id), meshes = listOf(original))
                fun neutralized(bindings: List<BlendBinding<MeshShape>>) = bindings.map { binding ->
                        binding.copy(shapes = binding.shapes.map { form ->
                            form?.let { MeshShape(it.deltas, original.drawOrder, original.opacity, original.multiply, original.screen) }
                        })
                }
                val generated = original.copy(parent = parent.id, geometry = sourceMesh, offsets = rest,
                    channels = emptyMap(), shapes = neutralized(shapes))
                val prior = source.previousBounce[id]?.let {
                    rig(source, it, checkpoint).shapes(raw.rigPositions, parent.frame, bustY, bustX, layer.rigid)
                }.orEmpty()
                val branch = generateSequence(parent.id) { node -> scaffold.single { it.id == node }.parent }
                    .map { node -> scaffold.single { it.id == node } }.toList()
                val before = actual.copy(deformers = branch, meshes = listOf(generated.copy(shapes = neutralized(prior))))
                val desired = before.copy(meshes = listOf(generated))
                val originalUV = canvasUV(raw.atlasUvs, layer.tile, source.textureSpace.textures, source.textureSpace.authoring)
                val liveUV = canvasUV(geometry.uvs.shared(), original.tile, input.textures, input.authoring)
                val vertices = correspondences(originalUV, raw.triangles, liveUV, geometry.indices.shared(), checkpoint)
                fun chestBinding(binding: BlendBinding<MeshShape>) = shapes.any {
                    it.parameter == binding.parameter && it.keys == binding.keys &&
                        it.neutralIndex == binding.neutralIndex && it.limits == binding.limits
                }
                val current = actual.copy(meshes = listOf(original.copy(shapes = original.shapes.filter(::chestBinding))))
                val merged = MeshBlendResidual.merge(current, actual, before, desired, original.id, vertices, vertices, checkpoint)
                val replacement = merged.associateBy { it.parameter }.toMutableMap()
                val changed = original.copy(shapes = original.shapes.mapIndexedNotNull { index, shape ->
                    if (chestBinding(original.shapes[index])) replacement.remove(shape.parameter) else shape
                } + replacement.values)
                ModifierObjectUpdate(original, changed).takeIf { original != changed }
            }
        }
        val treeChange = appendParameterFolderChange(
            input, instance, added.map { it.id }, GROUP, source.names.folder,
        )
        val physics = physicsChanges(input, instance, source, parameters.mapTo(hashSetOf()) { it.id })
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = added), meshes = ModifierObjectChanges(updated = updates),
            physicsGroups = physics, parameterTree = treeChange)
    }

    private fun physicsChanges(input: ModifierEvaluationInput, instance: RigModifierInstance, source: BustBindingInputs,
                               available: Set<String>): ModifierObjectChanges<PhysicsGroup> {
        if (instance.config["physicsEnabled"]?.jsonPrimitive?.boolean == false) return ModifierObjectChanges()
        val slots = source.physics.filter { rule -> rule.outputs.all { it.parameter in available } }
        val overrides = source.overrides.associateBy { it.id }
        require(overrides.keys.all { id -> slots.any { it.id == id } }) { "Unavailable chest physics slot" }
        val additions = mutableListOf<PhysicsGroup>()
        val reused = mutableListOf<PhysicsGroup>()
        for (rule in slots) {
            val group = (overrides[rule.id] ?: rule.copy(inputs = rule.inputs.filter { it.parameter in available }))
                .copy(id = instance.outputId("physics:${rule.id}"))
            require(group.inputs.isNotEmpty() && group.inputs.all { it.parameter in available } &&
                group.outputs.isNotEmpty() && group.outputs.all { it.parameter in available }) { "Invalid chest physics inputs or outputs" }
            val existing = input.physics.groups
            val compatible = existing.firstOrNull { it.copy(id = group.id, name = group.name) == group }
            if (compatible != null) {
                if (compatible !in reused) reused += compatible
                continue
            }
            val outputs = group.outputs.mapTo(hashSetOf()) { it.parameter }
            require((existing + additions).none { it.id == group.id || it.outputs.any { output -> output.parameter in outputs } }) {
                "Conflicting chest physics group: ${group.id}"
            }
            additions += group
        }
        return ModifierObjectChanges(added = additions, reused = reused)
    }

    companion object {
        const val TYPE = "body.bust"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.626f64792e62757374.v2/bust"
        val WRITES = setOf("mesh", "parameter", "hierarchy", "physics")
        private const val GROUP = ModifierParameterGroups.PHYSICS
        private const val bustY = "ParamBustY"
        private const val bustX = "ParamBustX"

        fun parameters(source: BustBindingInputs, instance: RigModifierInstance, checkpoint: () -> Unit = {}): List<Parameter> {
            if (!source.applies) return emptyList()
            return definitions(source, readMeshes(source, checkpoint), rig(source, bounce(instance), checkpoint))
        }

        private fun definitions(source: BustBindingInputs, meshes: Map<String, ScaffoldMesh.RawMesh>, rig: BustRig): List<Parameter> {
            val blend = source.layers.any { (id, layer) -> rig.shapes(meshes.getValue(id).rigPositions, Bounds(0f, 0f, 1f, 1f), bustY, bustX, layer.rigid).isNotEmpty() }
            return listOf(bustY to source.names.y, bustX to source.names.x).map { (id, name) ->
                Parameter(id, name, -1f, 1f, 0f, blend = blend, keys = if (blend) Floats.values(-1f, 0f, 1f) else null)
            }
        }

        private fun bounce(instance: RigModifierInstance): Float {
            val values = instance.config["values"]?.jsonObject.orEmpty()
            require(values.keys.all { it == "bounce" })
            val bounce = values["bounce"]?.jsonPrimitive?.float ?: 100f
            require(bounce.isFinite() && bounce in 0f..200f)
            return bounce
        }

        private fun readMeshes(source: BustBindingInputs, checkpoint: () -> Unit): Map<String, ScaffoldMesh.RawMesh> {
            val raw = ScaffoldMeshContext.decodeRawMeshes(source.sourceMeshes, checkpoint)
            require(raw.keys == source.layers.keys) { "Chest source geometry and layer measurements disagree" }
            return raw
        }

        private fun rig(source: BustBindingInputs, bounce: Float, checkpoint: () -> Unit) = source.torso.let {
            BustRig(it.centerX, it.shoulderY, it.waistY, it.halfWidth, bounce / 100f, checkpoint)
        }

        private fun canvasUV(uvs: FloatArray, tileId: String?, textures: Textures, authoring: Authoring): FloatArray =
            BodyVertexSources.canvasUV(uvs, tileId, textures, authoring,
                "Chest vertex transfer requires source artwork", "Degenerate chest texture placement")

        private fun correspondences(original: FloatArray, originalTriangles: IntArray, uvs: FloatArray, triangles: IntArray,
                                    checkpoint: () -> Unit): List<VertexSource> =
            BodyVertexSources.correspondences(original, originalTriangles, uvs, triangles, checkpoint)
    }
}
