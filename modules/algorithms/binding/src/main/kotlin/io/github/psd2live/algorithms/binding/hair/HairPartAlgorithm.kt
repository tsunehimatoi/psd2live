/** Dispatches the unified `hair` part plugin to either `HairChainsAlgorithm` or `HairLegacyAlgorithm`. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ChangingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.jsonPrimitive

/**
 * Unified hair part plugin (`mode: chains | legacy`) combining `hair/chains` and `hair/legacy`.
 */
class HairPartAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(
        input: RigIR,
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        checkpoint: () -> Unit,
    ): ModifierModelChanges {
        val mode = context.values["mode"]?.jsonPrimitive?.content
            ?: instance.config["mode"]?.jsonPrimitive?.content
            ?: "chains"
        require(mode == "chains" || mode == "legacy") { "Unsupported hair mode: $mode" }

        val baseType = if (mode == "chains") "hair/chains" else "hair/legacy"
        val baseConfig = partBaseConfig(instance, "dependencies", "tuning", "values", "physics", "physicsEnabled")
        val baseInstance = partBaseInstance(instance, baseType, 1, baseConfig)
        val baseContext = partBaseContext(context, context.upstream, filterSubPrefix = false)
        return if (mode == "chains") {
            HairChainsAlgorithm().changes(input, baseInstance, baseContext, checkpoint)
        } else {
            HairLegacyAlgorithm().changes(input, baseInstance, baseContext, checkpoint)
        }
    }

    companion object {
        const val TYPE = "hair"
        const val ENTRYPOINT = "part"
        const val VERSION = 1
    }
}
