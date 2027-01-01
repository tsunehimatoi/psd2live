/** Modifier algorithm that validates and appends a pendulum physics group from persisted config. */
package io.github.psd2live.algorithms.physics

import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.RigModifierInstance

/** Complete physics-group implementation; no application services or mutable workspace access. */
class PendulumAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance,
                         checkpoint: () -> Unit): ModifierModelChanges {
        checkpoint()
        val edit = RigPhysicsEdit.fromJson(instance.config).copy(id = instance.outputId("physics"))
        require(edit.inputs.isNotEmpty() && edit.outputs.isNotEmpty() && edit.parameters.all { input.parameter(it) != null }) {
            "${instance.id}: physics inputs and outputs must reference existing parameters"
        }
        val groups = listOf(PhysicsGroups.fromSetting(edit))
        PhysicsGroups.validateAppend(input.physics, groups)
        return ModifierModelChanges(physicsGroups = ModifierObjectChanges(added = groups))
    }
}
