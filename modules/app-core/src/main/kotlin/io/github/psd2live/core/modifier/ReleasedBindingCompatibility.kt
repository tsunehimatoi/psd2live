/** Dynamic parameter derivation for bundled binding algorithms run across the plugin worker boundary. */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.ArmSwingAlgorithm
import io.github.psd2live.algorithms.binding.BustBindingAlgorithm
import io.github.psd2live.algorithms.binding.BustBindingInputs
import io.github.psd2live.algorithms.binding.EyeAftershockAlgorithm
import io.github.psd2live.algorithms.binding.EyeEmotionAlgorithm
import io.github.psd2live.algorithms.binding.EyeGazeLidAlgorithm
import io.github.psd2live.algorithms.binding.EyeSmileAlgorithm
import io.github.psd2live.algorithms.binding.EyeSmileInputs
import io.github.psd2live.format.model.Parameter
import kotlinx.serialization.json.jsonObject
import java.util.HexFormat

/**
 * Dynamic parameter derivation for bundled binding algorithms executed via the plugin worker boundary.
 *
 * Uses only canonical builtin plugin IDs (never hardcoded historical SHA-256 digests or version-specific
 * black-box compatibility patches). Outdated packages that no longer satisfy the current adapter contract
 * must be recovered transparently through the explicit restore or freeze-IR flows.
 */
object ReleasedBindingCompatibility {
    private fun builtinId(type: String, version: Int = 1): String =
        "builtin." + HexFormat.of().formatHex(type.encodeToByteArray()) + ".v$version"

    private fun isBuiltinPackage(reference: ModifierPluginReference, type: String): Boolean =
        reference.id == builtinId(type) && reference.dependencyDigests.isEmpty()

    // Builtin binding workers whose shared standard axes depend on source measurements (e.g. dynamic
    // blend/keys or fitted-side presence) derive their approved parameter definitions from trusted
    // host-captured context rather than static manifest declarations.
    fun workerParameters(reference: ModifierPluginReference, instance: RigModifierInstance,
                         context: ModifierAlgorithmContext, checkpoint: () -> Unit): List<Parameter> =
        when (instance.type) {
            EyeSmileAlgorithm.TYPE -> if (isBuiltinPackage(reference, EyeSmileAlgorithm.TYPE))
                EyeSmileAlgorithm.parameters(EyeSmileInputs.decode(context, checkpoint).measurements.parameterNames) else emptyList()
            EyeEmotionAlgorithm.TYPE -> if (isBuiltinPackage(reference, EyeEmotionAlgorithm.TYPE))
                EyeEmotionAlgorithm.parameters(context) else emptyList()
            EyeAftershockAlgorithm.TYPE -> if (isBuiltinPackage(reference, EyeAftershockAlgorithm.TYPE))
                EyeAftershockAlgorithm.parameters(context) else emptyList()
            BustBindingAlgorithm.TYPE -> if (isBuiltinPackage(reference, BustBindingAlgorithm.TYPE))
                BustBindingAlgorithm.parameters(BustBindingInputs.decode(context), instance, checkpoint) else emptyList()
            ArmSwingAlgorithm.TYPE -> if (isBuiltinPackage(reference, ArmSwingAlgorithm.TYPE))
                ArmSwingAlgorithm.parameters(context) else emptyList()
            RigSourceModifiers.EYE -> if (isBuiltinPackage(reference, RigSourceModifiers.EYE))
                partWorkerParameters(instance, context, checkpoint, listOf(
                    "smile" to EyeSmileAlgorithm.TYPE,
                    "emotion" to EyeEmotionAlgorithm.TYPE,
                    "aftershock" to EyeAftershockAlgorithm.TYPE,
                    "gazeLid" to EyeGazeLidAlgorithm.TYPE,
                )) else emptyList()
            RigSourceModifiers.BODY -> if (isBuiltinPackage(reference, RigSourceModifiers.BODY))
                partWorkerParameters(instance, context, checkpoint, listOf(
                    "bust" to BustBindingAlgorithm.TYPE,
                    "arms" to ArmSwingAlgorithm.TYPE,
                )) else emptyList()
            else -> emptyList()
        }

    private fun partWorkerParameters(
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        checkpoint: () -> Unit,
        subFeatures: List<Pair<String, String>>,
    ): List<Parameter> {
        val subContexts = context.values["sub_contexts"]?.jsonObject ?: return emptyList()
        val subConfigs = context.values["sub_configs"]?.jsonObject.orEmpty()
        val collected = LinkedHashMap<String, Parameter>()
        for ((flag, subType) in subFeatures) {
            if (!ModifierPartConfig.enabled(instance.config, flag)) continue
            val subValues = subContexts[subType]?.jsonObject ?: continue
            val prefix = "sub:$subType:"
            val subResources = context.resources.entries
                .filter { (k, _) -> k.startsWith(prefix) }
                .associate { (k, v) -> k.removePrefix(prefix) to v }
            val subContext = ModifierAlgorithmContext(subValues, subResources, context.upstream)
            val subInstance = ModifierPartConfig.child(instance, subType, upstream = context.upstream, captured = subConfigs[subType]?.jsonObject)
            val params = when (subType) {
                EyeSmileAlgorithm.TYPE -> EyeSmileAlgorithm.parameters(EyeSmileInputs.decode(subContext, checkpoint).measurements.parameterNames)
                EyeEmotionAlgorithm.TYPE -> EyeEmotionAlgorithm.parameters(subContext)
                EyeAftershockAlgorithm.TYPE -> EyeAftershockAlgorithm.parameters(subContext)
                EyeGazeLidAlgorithm.TYPE -> {
                    val sourceValues = subValues["source"]?.jsonObject ?: continue
                    val sourceCtx = ModifierAlgorithmContext(sourceValues, subResources, context.upstream)
                    EyeGazeLidAlgorithm.parameters(EyeSmileInputs.decode(sourceCtx, checkpoint).measurements.parameterNames)
                }
                BustBindingAlgorithm.TYPE -> BustBindingAlgorithm.parameters(BustBindingInputs.decode(subContext), subInstance, checkpoint)
                ArmSwingAlgorithm.TYPE -> ArmSwingAlgorithm.parameters(subContext)
                else -> emptyList()
            }
            for (param in params) collected.putIfAbsent(param.id, param)
        }
        return collected.values.toList()
    }
}
