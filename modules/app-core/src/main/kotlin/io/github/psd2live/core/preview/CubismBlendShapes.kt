/** Localized adapter for lowering blend shapes into Cubism-compatible deformers. */
package io.github.psd2live.core

import io.github.psd2live.algorithms.binding.BlendShapeLowering
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper

/** Localized application adapter for stack-end and Cubism compilation blend-shape lowering. */
object CubismBlendShapes {
    fun lawfulIr(generated: RigIR, checkpoint: () -> Unit = {}): RigIR = BlendShapeLowering(
        carrierName = { head, meshName ->
            tr(if (head) "model.deformer.meshTurn" else "model.deformer.meshShape", meshName)
        },
        checkpoint = checkpoint,
    ).lawful(generated)

    fun lawful(generated: PuppetModel): PuppetModel =
        lawfulIr(RigIrMapper.toIr(generated)).let(RigIrMapper::fromIr)
}
