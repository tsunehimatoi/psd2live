/** Unified face part plugin combining base face binding with optional depth-turn and neck sub-features. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierPartConfig
import io.github.psd2live.core.modifier.ChangingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Unified face part plugin (`mode: fitted | legacy`) combining base face binding with optional
 * `depthTurn` and `neck` sub-features in one single pass.
 */
class FacePartAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(
        input: RigIR,
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        checkpoint: () -> Unit,
    ): ModifierModelChanges {
        val mode = context.values["mode"]?.jsonPrimitive?.content
            ?: instance.config["mode"]?.jsonPrimitive?.content
            ?: "fitted"
        require(mode == "fitted" || mode == "legacy") { "Unsupported face mode: $mode" }
        require(mode == "legacy" || !ModifierPartConfig.enabled(instance.config, "depthTurn")) { "${instance.id}: depthTurn requires legacy mode" }

        val baseType = if (mode == "fitted") "face/fitted" else "face/legacy"
        val baseConfig = partBaseConfig(instance, "strength", "tuning", "values")
        val baseInstance = partBaseInstance(instance, baseType, 1, baseConfig)
        val upstream = context.upstream.toMutableList()
        val baseContext = partBaseContext(context, upstream, filterSubPrefix = false)

        var current = if (mode == "fitted") {
            FittedFaceBindingAlgorithm.changes(input, baseInstance, baseContext, checkpoint).apply(input, checkpoint)
        } else {
            LegacyFaceAlgorithm().changes(input, baseInstance, baseContext, checkpoint).apply(input, checkpoint)
        }

        upstream += partUpstreamCapability(instance, baseType, baseType, 1, baseConfig)
        if (mode == "fitted") {
            upstream += partUpstreamCapability(instance, "face/legacy", "face/legacy", 1, baseConfig)
        }

        val subContexts = context.values["sub_contexts"]?.jsonObject.orEmpty()
        val subConfigs = context.values["sub_configs"]?.jsonObject.orEmpty()

        if (mode == "legacy" && ModifierPartConfig.enabled(instance.config, "depthTurn")) {
            val subContext = partSubContext(instance, context, subContexts, "face.depth-turn", upstream, filterSubPrefix = false)
            val subInstance = ModifierPartConfig.child(instance.copy(type = TYPE), "face.depth-turn", 1, upstream, subConfigs["face.depth-turn"]?.jsonObject)
            current = DepthTurnAlgorithm().changes(current, subInstance.copy(version = 1), subContext, checkpoint).apply(current, checkpoint)
        }

        if (ModifierPartConfig.enabled(instance.config, "neck")) {
            val subContext = partSubContext(instance, context, subContexts, "face.neck", upstream)
            val subInstance = ModifierPartConfig.child(instance.copy(type = TYPE), "face.neck", NeckAlgorithm.VERSION, upstream, subConfigs["face.neck"]?.jsonObject)
            current = NeckAlgorithm().changes(ModifierEvaluationInput(current, subContext), subInstance.copy(version = NeckAlgorithm.VERSION), checkpoint).apply(current, checkpoint)
        }

        return PartChangeComposer.between(input, current, checkpoint)
    }

    companion object {
        const val TYPE = "face"
        const val ENTRYPOINT = "part"
        const val VERSION = 1
    }
}
