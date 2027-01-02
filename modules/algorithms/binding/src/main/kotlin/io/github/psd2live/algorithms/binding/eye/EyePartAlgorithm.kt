/** Unified eye part modifier plugin composing base eye fitting/legacy binding and sub-features. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierPartConfig
import io.github.psd2live.core.modifier.ModifierAlgorithmStages
import io.github.psd2live.core.modifier.ChangingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Unified eye part plugin (`mode: fitted | legacy`) combining base eye fitting/binding and
 * optional eye sub-features (`wide`, `smile`, `emotion`, `gazeLid`, `highlight`, `lidFade`,
 * `squash`, `aftershock`) in one single pass.
 */
class EyePartAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(
        input: RigIR,
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        checkpoint: () -> Unit,
    ): ModifierModelChanges {
        val mode = (context.values["mode"]?.jsonPrimitive?.content
            ?: instance.config["mode"]?.jsonPrimitive?.content
            ?: "fitted")
        require(mode == "fitted" || mode == "legacy") { "Unsupported eye mode: $mode" }

        val baseType = if (mode == "fitted") EyeFittedSourceAlgorithm.TYPE else EyeLegacySourceAlgorithm.TYPE
        val baseVersion = if (mode == "fitted") EyeFittedAlgorithm.VERSION else EyeLegacySourceAlgorithm.VERSION
        val baseConfig = partBaseConfig(instance, "tuning", "values")
        val baseInstance = partBaseInstance(instance, baseType, baseVersion, baseConfig)
        val upstream = context.upstream.toMutableList()
        val baseContext = partBaseContext(context, upstream)

        var current = ModifierAlgorithmStages.stage("part eye base: $baseType") {
            if (mode == "fitted") {
                EyeFittedSourceAlgorithm().changes(input, baseInstance, baseContext, checkpoint)
            } else {
                val evalInput = ModifierEvaluationInput(input, baseContext)
                EyeLegacySourceAlgorithm().changes(evalInput, baseInstance, checkpoint)
            }
        }.apply(input, checkpoint)

        if (mode == "legacy") {
            require(ModifierPartConfig.features.getValue(TYPE).keys.none { ModifierPartConfig.enabled(instance.config, it) }) { "${instance.id}: sub-features require fitted mode" }
            return PartChangeComposer.between(input, current, checkpoint)
        }

        upstream += partUpstreamCapability(instance, baseType, baseType, baseVersion, baseConfig)

        val subContexts = context.values["sub_contexts"]?.jsonObject.orEmpty()
        val subConfigs = context.values["sub_configs"]?.jsonObject.orEmpty()

        for ((flagKey, subType, subPlugin) in subFeatures) {
            if (!ModifierPartConfig.enabled(instance.config, flagKey)) continue
            val subContext = partSubContext(instance, context, subContexts, subType, upstream)
            val subInstance = ModifierPartConfig.child(instance.copy(type = TYPE), subType, 2, upstream, subConfigs[subType]?.jsonObject)
            val evalInput = ModifierEvaluationInput(current, subContext)
            current = ModifierAlgorithmStages.stage("part eye sub: $subType") {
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
        const val TYPE = "eye"
        const val ENTRYPOINT = "part"
        const val VERSION = 1

        private val subFeatures: List<SubFeature> = listOf(
            SubFeature("wide", EyeWideAlgorithm.TYPE, EyeWideAlgorithm()),
            SubFeature("smile", EyeSmileAlgorithm.TYPE, EyeSmileAlgorithm()),
            SubFeature("emotion", EyeEmotionAlgorithm.TYPE, EyeEmotionAlgorithm()),
            SubFeature("gazeLid", EyeGazeLidAlgorithm.TYPE, EyeGazeLidAlgorithm()),
            SubFeature("highlight", EyeHighlightAlgorithm.TYPE, EyeHighlightAlgorithm()),
            SubFeature("lidFade", LidFadeAlgorithm.TYPE, LidFadeAlgorithm()),
            SubFeature("squash", EyeSquashAlgorithm.TYPE, EyeSquashAlgorithm()),
            SubFeature("aftershock", EyeAftershockAlgorithm.TYPE, EyeAftershockAlgorithm()),
        )
    }
}
