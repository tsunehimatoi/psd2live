/** Replays verified baked simulation worker outputs across unchanged disconnected limb geometry. */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.format.model.RigIR

/** Reuse a verified baked worker response over disconnected limb geometry. */
class BakedSimulationReplay(
    private val instance: RigModifierInstance,
    private val context: ModifierAlgorithmContext,
    private val input: RigIR,
    private val output: RigIR,
) {
    companion object {
        // This exact archived release evaluates the stored axes with SimGenerator.applyOne.
        // Unrecognized packages can read the whole document and must execute.
        private val archived = ModifierPluginReference("builtin.73696d756c6174696f6e.v1", "1.0.14",
            "560777c152ba4f50a347cea7bf8d5864619ac04d3b4ad8cd30f09c811b64e63e")

        fun eligible(item: RigModifierInstance) = item.type == "simulation" && item.plugin != null &&
            (item.plugin == archived || item.plugin == BuiltinModifierPlugins.reference(item.type, item.version))
    }

    private val edit = RigSimEdit.fromJson(instance.config)
    private val meshIds = RigModifierInput.simulationMeshes(input, edit)
    private val prefix by lazy { RigModifierInput.skinInput(input, meshIds) }
    private val stamp by lazy { RigModifierInput.skinFingerprint(input, edit) }

    fun preparedStamp(previous: RigIR, item: RigModifierInstance): String? =
        if (previous === input && item == instance) stamp else null

    fun replay(current: RigIR, item: RigModifierInstance, captured: ModifierAlgorithmContext): RigIR? {
        if (item.inputFingerprint != stamp || captured != context ||
            instance.copy(inputFingerprint = stamp) != item || input.textures != current.textures) return null
        // The worker stamp covers every target, collider, glued neighbour and ancestor, plus
        // all non-bone sidecars. Check it on the actual input even after preparation.
        if (RigModifierInput.simulationMeshes(current, edit) != meshIds ||
            RigModifierInput.skinInput(current, meshIds) != prefix) return null
        fun <T> carry(previous: List<T>, updated: List<T>, generated: List<T>, id: (T) -> String): List<T>? {
            if (previous == updated) return generated
            if (previous.size != updated.size || previous.size != generated.size) return null
            return previous.indices.map { i ->
                if (id(previous[i]) != id(updated[i]) || id(previous[i]) != id(generated[i])) return null
                when {
                    previous[i] == updated[i] -> generated[i]
                    previous[i] == generated[i] -> updated[i]
                    else -> return null
                }
            }
        }
        if (output.glues != input.glues || output.authoring.vertexGroups.take(input.authoring.vertexGroups.size) != input.authoring.vertexGroups) return null
        val added = output.authoring.vertexGroups.drop(input.authoring.vertexGroups.size)
        if (added.any { g -> current.authoring.vertexGroups.any { it.mesh == g.mesh && it.name == g.name } }) return null
        return output.copy(
            meshes = carry(input.meshes, current.meshes, output.meshes) { it.id } ?: return null,
            deformers = carry(input.deformers, current.deformers, output.deformers) { it.id } ?: return null,
            glues = current.glues,
            authoring = output.authoring.copy(vertexGroups = current.authoring.vertexGroups + added),
        )
    }
}
