/** Contextual modifier plugin that binds expression layer opacity tracks and physics inputs. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.eval.withParametersSyncedFromTree
import io.github.psd2live.format.model.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

/** Source-aware expression binding without application, project or history services. */
class ExpressionAlgorithm : ContextualModifierAlgorithmPlugin {
    override fun evaluate(input: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext, checkpoint: () -> Unit): RigIR {
        checkpoint()
        val source = context.values
        require(source["schema"]?.jsonPrimitive?.content == "expression/1") { "Missing expression author inputs" }
        val layers = source.getValue("layers").jsonObject.mapValues { (_, value) ->
            val layer = value.jsonObject
            ExpressionChannels.Layer(layer.getValue("parameter").jsonPrimitive.content, layer["switch"]?.jsonPrimitive?.int)
        }
        val meshes = source.getValue("meshes").jsonObject
        val targets = instance.targets.mapTo(HashSet()) { it.id }
        val ids = instance.targets.mapNotNullTo(linkedSetOf()) { target ->
            meshes[target.id]?.jsonPrimitive?.content?.let { layers[it]?.parameter }
        }
        if (ids.isEmpty()) return input
        val catalog = ExpressionChannels.catalog(layers.values.toList(), staggered = true)
        val definitions = RigIrBinary.decode(context.resources.getValue("parameters").read()).parameters
        val existing = input.parameters.mapTo(HashSet()) { it.id }
        val additions = definitions.filter { it.id in ids && it.id !in existing }
        val nextTree = if (additions.isEmpty()) input.parameterTree else {
            val folderId = ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.CUSTOM)
            val folderName = source["folder"]?.jsonPrimitive?.contentOrNull ?: "Custom Parameters"
            val folder = ParameterNode.Group(folderId, folderName, true, additions.map { ParameterNode.Param(it.id) })
            BindingMerge.appendTree(input, listOf(folder), additions.mapTo(hashSetOf()) { it.id },
                instance.outputAliases.keys.any { it.startsWith("parameter-folder:") })
        }
        val model = input.copy(parameters = input.parameters + additions, parameterTree = nextTree)
        val opacities = source.getValue("opacity").jsonObject
        val drawables = model.meshes.map { actual ->
            val layerId = meshes[actual.id]?.jsonPrimitive?.content
            val layer = layers[layerId]
            if (actual.id !in targets || layer == null) return@map actual
            require(actual.channels[Channel.OPACITY]?.axes.orEmpty().none { it.parameter in ids }) {
                "${instance.id}: expression track already exists on ${actual.id}"
            }
            checkpoint()
            val grid = requireNotNull(ExpressionChannels.opacity(layer, catalog.switchKeys))
            val neutral = actual.copy(channels = emptyMap(), opacity = opacities.getValue(requireNotNull(layerId)).jsonPrimitive.float)
            val desired = neutral.copy(channels = mapOf(Channel.OPACITY to grid))
            actual.copy(channels = ChannelResidual.channels(model, actual, neutral, desired, checkpoint))
        }
        val result = model.copy(meshes = drawables).withParametersSyncedFromTree()
        val owners = Json.decodeFromJsonElement(ListSerializer(RigModifierInstance.serializer()), source.getValue("chain_owners"))
        return addPhysicsInputs(result, owners, ids.toList())
    }

    companion object {
        fun addPhysicsInputs(rig: RigIR, owners: List<RigModifierInstance>, parameters: List<String>): RigIR {
            val live = rig.parameters.mapTo(HashSet()) { it.id }
            val inputs = parameters.filter { it in live }.distinct().sorted().map {
                io.github.psd2live.format.model.PhysicsInput(it, 6f, io.github.psd2live.format.model.PhysicsSource.X, false)
            }
            if (inputs.isEmpty()) return rig
            val groups = rig.physics.groups.map { group ->
                val slot = owners.firstNotNullOfOrNull { it.localOutputName(group.id) }
                if (slot?.startsWith("physics:chain:") != true || slot.endsWith(":Y")) return@map group
                val existing = group.inputs.groupBy { it.parameter }
                for (input in inputs) require(existing[input.parameter].orEmpty().all { it == input }) {
                    "Incompatible expression input ${input.parameter} in physics group ${group.id}"
                }
                group.copy(inputs = group.inputs + inputs.filter { it.parameter !in existing })
            }
            return rig.copy(physics = rig.physics.copy(groups = groups))
        }
    }
}
