package io.github.psd2live.core

import io.github.psd2live.algorithms.binding.BlendShapeLowering
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.toRig
import io.github.psd2live.rig.model.toUmamo

/** Localized application adapter for the independent binding kernel. */
internal object CubismBlendShapes {
    fun lawful(generated: PuppetModel): PuppetModel = BlendShapeLowering(
        carrierName = { head, meshName ->
            tr(if (head) "model.deformer.meshTurn" else "model.deformer.meshShape", meshName)
        },
    ).lawful(generated.toUmamo()).toRig()
}
