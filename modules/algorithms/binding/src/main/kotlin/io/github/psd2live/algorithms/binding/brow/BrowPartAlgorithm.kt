/** Unified brow part plugin composing base brow binding with optional sub-features. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierPartConfig
import io.github.psd2live.core.modifier.ModifierAlgorithmStages
import io.github.psd2live.core.modifier.ChangingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Unified brow part plugin (`mode: fitted | legacy`) combining base brow fitting/binding and
 * optional brow sub-features (`shape`, `spring`, `blink`, `lidCoupling`) in one single pass.
 */
class BrowPartAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(
        input: RigIR,
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        checkpoint: () -> Unit,
    ): ModifierModelChanges {
        val mode = (context.values["mode"]?.jsonPrimitive?.content
            ?: instance.config["mode"]?.jsonPrimitive?.content
            ?: "fitted")
        require(mode == "fitted" || mode == "legacy") { "Unsupported brow mode: $mode" }

        val baseType = if (mode == "fitted") "brow/fitted" else "brow/legacy"
        val baseConfig = partBaseConfig(instance, "tuning", "values")
        val baseInstance = partBaseInstance(instance, baseType, 1, baseConfig)
        val upstream = context.upstream.toMutableList()
        val baseContext = partBaseContext(context, upstream)

        var current = ModifierAlgorithmStages.stage("part brow base: $baseType") {
            if (mode == "fitted") {
                BrowFittedAlgorithm().changes(input, baseInstance, baseContext, checkpoint)
            } else {
                val evalInput = ModifierEvaluationInput(input, baseContext)
                BrowLegacyAlgorithm().changes(evalInput, baseInstance, checkpoint)
            }
        }.apply(input, checkpoint)

        if (mode == "legacy") {
            require(ModifierPartConfig.features.getValue(TYPE).keys.none { ModifierPartConfig.enabled(instance.config, it) }) { "${instance.id}: sub-features require fitted mode" }
            return PartChangeComposer.between(input, current, checkpoint)
        }

        upstream += partUpstreamCapability(instance, baseType, baseType, 1, baseConfig)

        val subContexts = context.values["sub_contexts"]?.jsonObject.orEmpty()
        val subConfigs = context.values["sub_configs"]?.jsonObject.orEmpty()

        for ((flagKey, subType, subPlugin) in subFeatures) {
            if (!ModifierPartConfig.enabled(instance.config, flagKey)) continue
            val subContext = partSubContext(instance, context, subContexts, subType, upstream)
            val subInstance = ModifierPartConfig.child(instance.copy(type = TYPE), subType, 2, upstream, subConfigs[subType]?.jsonObject)
            val evalInput = ModifierEvaluationInput(current, subContext)
            current = ModifierAlgorithmStages.stage("part brow sub: $subType") {
                subPlugin.changes(evalInput, subInstance.copy(version = 2), checkpoint)
            }.apply(current, checkpoint)
            upstream += partUpstreamCapability(subInstance, subType, subType, 2)
        }

        return PartChangeComposer.between(input, current, checkpoint)
    }

    private data class SubFeature(
        val configFlag: String,
        val type: String,
        val plugin: ReadingModifierAlgorithmPlugin,
    )

    companion object {
        const val TYPE = "brow"
        const val ENTRYPOINT = "part"
        const val VERSION = 1

        private val subFeatures: List<SubFeature> = listOf(
            SubFeature("shape", BrowShapeAlgorithm.TYPE, BrowShapeAlgorithm()),
            SubFeature("spring", BrowSpringAlgorithm.TYPE, BrowSpringAlgorithm()),
            SubFeature("blink", BrowBlinkAlgorithm.TYPE, BrowBlinkAlgorithm()),
            SubFeature("lidCoupling", BrowLidAlgorithm.TYPE, BrowLidAlgorithm()),
        )
    }
}
