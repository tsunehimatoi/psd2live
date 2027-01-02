/** Unified body part plugin combining torso motion with optional bust and arm bindings. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierPartConfig
import io.github.psd2live.core.modifier.ChangingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.jsonObject

/**
 * Unified body part plugin combining `body/legacy` torso motion with optional `bust` and `arms`
 * physics/swing bindings in one pass.
 */
class BodyPartAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(
        input: RigIR,
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        checkpoint: () -> Unit,
    ): ModifierModelChanges {
        val baseConfig = partBaseConfig(instance, "strength", "tuning")
        val baseInstance = partBaseInstance(instance, "body/legacy", 1, baseConfig)
        val upstream = context.upstream.toMutableList()
        val baseContext = partBaseContext(context, upstream)

        var current = LegacyBodyAlgorithm().changes(input, baseInstance, baseContext, checkpoint).apply(input, checkpoint)
        upstream += partUpstreamCapability(instance, "body/legacy", "body/legacy", 1, baseConfig)

        val subContexts = context.values["sub_contexts"]?.jsonObject.orEmpty()
        val subConfigs = context.values["sub_configs"]?.jsonObject.orEmpty()

        for ((flagKey, subType, subVersion) in listOf(
            Triple("bust", BustBindingAlgorithm.TYPE, BustBindingAlgorithm.VERSION),
            Triple("arms", ArmSwingAlgorithm.TYPE, ArmSwingAlgorithm.VERSION),
        )) {
            if (!ModifierPartConfig.enabled(instance.config, flagKey)) continue
            val subContext = partSubContext(instance, context, subContexts, subType, upstream)
            val subInstance = ModifierPartConfig.child(instance.copy(type = TYPE), subType, subVersion, upstream, subConfigs[subType]?.jsonObject)
            val evalInput = ModifierEvaluationInput(current, subContext)
            val subChanges = if (subType == BustBindingAlgorithm.TYPE) {
                BustBindingAlgorithm().changes(evalInput, subInstance.copy(version = subVersion), checkpoint)
            } else {
                ArmSwingAlgorithm().changes(evalInput, subInstance.copy(version = subVersion), checkpoint)
            }
            current = subChanges.apply(current, checkpoint)
        }

        return PartChangeComposer.between(input, current, checkpoint)
    }

    companion object {
        const val TYPE = "body"
        const val ENTRYPOINT = "part"
        const val VERSION = 1
    }
}
