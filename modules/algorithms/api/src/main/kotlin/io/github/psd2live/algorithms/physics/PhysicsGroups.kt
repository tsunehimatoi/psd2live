/** Neutral conversion and conflict validation for generated and authored physics groups. */
package io.github.psd2live.algorithms.physics

import io.github.psd2live.format.model.Physics
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.PhysicsInput as IrPhysicsInput
import io.github.psd2live.format.model.PhysicsNormalization as IrPhysicsNormalization
import io.github.psd2live.format.model.PhysicsOutput as IrPhysicsOutput
import io.github.psd2live.format.model.PhysicsSegment as IrPhysicsSegment
import io.github.psd2live.format.model.PhysicsSource
import io.github.psd2live.format.model.RigIR

/** Shared neutral conversion and conflict validation for generated and authored physics groups. */
object PhysicsGroups {
    fun fromSetting(setting: RigPhysicsEdit): PhysicsGroup = PhysicsGroup(setting.id, setting.name,
        setting.inputs.map { IrPhysicsInput(it.parameter, it.weight, source(it.type), it.reflect) },
        setting.outputs.map { IrPhysicsOutput(it.parameter, it.vertex, it.scale, it.weight, source(it.type), it.reflect) },
        setting.segments.map { IrPhysicsSegment(it.length, it.mobility, it.delay, it.acceleration) },
        setting.normalization.let { IrPhysicsNormalization(it.positionMin, it.positionDefault, it.positionMax,
            it.angleMin, it.angleDefault, it.angleMax) })

    private fun source(type: PhysicsSourceType) = when (type) {
        PhysicsSourceType.X -> PhysicsSource.X
        PhysicsSourceType.Y -> PhysicsSource.Y
        PhysicsSourceType.ANGLE -> PhysicsSource.ANGLE
    }

    fun validateAppend(input: RigIR, groups: List<PhysicsGroup>) = validateAppend(input.physics, groups)

    fun validateAppend(input: Physics, groups: List<PhysicsGroup>) {
        val ids = input.groups.mapTo(HashSet()) { it.id }
        require(groups.map { it.id }.distinct().size == groups.size && groups.none { it.id in ids }) { "Physics group ID collision" }
        val claimed = input.groups.flatMapTo(HashSet()) { group -> group.outputs.map { it.parameter } }
        for (group in groups) for (output in group.outputs) require(claimed.add(output.parameter)) {
            "Multiple physics groups drive ${output.parameter}"
        }
    }

    fun append(input: RigIR, groups: List<PhysicsGroup>): RigIR {
        validateAppend(input, groups)
        return input.copy(physics = input.physics.copy(groups = input.physics.groups + groups))
    }
}
