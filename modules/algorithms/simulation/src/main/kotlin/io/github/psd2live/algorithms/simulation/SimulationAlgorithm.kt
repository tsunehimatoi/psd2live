/** Modifier plugin that bakes and applies cloth/hair simulation outputs onto a RigIR. */
package io.github.psd2live.algorithms.simulation

import io.github.psd2live.algorithms.physics.PhysicsGroups
import io.github.psd2live.core.modifier.*
import io.github.psd2live.core.sim.*
import io.github.psd2live.format.eval.withParametersSyncedFromTree
import io.github.psd2live.format.model.RigIR

class SimulationAlgorithm : ContextualModifierAlgorithmPlugin {
    override fun evaluate(input: RigIR, instance: RigModifierInstance, checkpoint: () -> Unit): RigIR =
        evaluate(input, instance, ModifierAlgorithmContext.Empty, checkpoint)

    override fun evaluate(
        input: RigIR,
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        checkpoint: () -> Unit,
    ): RigIR {
        val rig = input
        require(instance.targets.all { it.kind == "mesh" }) { "A simulation modifier targets meshes" }
        checkpoint()
        val source = RigSimEdit.fromJson(instance.config)
        require(source.enabled) { "A simulation modifier must be enabled" }
        require(source.targets == instance.targets.map { it.id }) { "Simulation targets changed; bake again before adding the modifier" }
        val weighted = RigSimulationWeights.apply(rig, instance.config)
        val bakedSource = if (source.bake == null || (source.autoBake && SimBake.stale(weighted, source))) {
            source.copy(bake = SimBaker.bake(weighted, source.copy(bake = null), SimBaker.Options(cancelled = { checkpoint(); false })))
        } else {
            require(!SimBake.stale(weighted, source)) { "Simulation inputs changed; bake again before adding the modifier" }
            require(SimulationInput.simulationMatches(rig, source, instance.inputFingerprint)) {
                "${instance.id}: upstream modifier input changed; bake the simulation again"
            }
            source
        }
        val edit = SimulationOutputs.outputs(instance, bakedSource)
        val folderId = ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.PHYSICS)
        val folderName = ModifierParameterI18n.fromContext(context)
            .resolveGroup(ModifierParameterGroups.PHYSICS)
            .let { if (it == ModifierParameterGroups.PHYSICS) "Physics" else it }
        val (model, issues) = SimGenerator.applyOne(weighted, edit, folderId, folderName)
        require(issues.isEmpty()) { issues.joinToString("; ") }
        checkpoint()
        val groups = SimulationOutputs.physics(instance, edit, model.parameters.mapTo(HashSet()) { it.id })
        val result = model.withParametersSyncedFromTree()
        return PhysicsGroups.append(result, groups.values.map(PhysicsGroups::fromSetting))
    }
}
