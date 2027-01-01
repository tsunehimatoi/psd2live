/** Modifier plugin implementing the model-wide lighting anchor for shadow worlds. */
package io.github.psd2live.algorithms.shadow

import io.github.psd2live.core.modifier.ChangingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.RigIR

/** Model-wide lighting anchor; validates world lighting config and passes upstream model unchanged. */
class ShadowWorldAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(
        input: RigIR,
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        checkpoint: () -> Unit,
    ): ModifierModelChanges {
        checkpoint()
        ShadowWorldConfig.fromJson(instance.config)
        return ModifierModelChanges()
    }
}
