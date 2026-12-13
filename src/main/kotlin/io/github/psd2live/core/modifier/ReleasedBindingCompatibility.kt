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
 * Host compatibility contracts for versioned builtin binding packages across releases.
 *
 * Historical 1.0.67 packages from the PSD2Live 3.8.5 line remain digest-pinned where required;
 * 1.0.68+ builtin packages are handled systematically by canonical builtin ID and version bounds
 * so package version bumps never break existing pinned projects.
 */
internal object ReleasedBindingCompatibility {
    private const val HAIR_PACKAGE_ID = "builtin.68616972.v1"
    private const val MESH_SPLIT_PACKAGE_ID = "builtin.6d6573682e73706c6974.v1"

    private val V_1_0_67 = ModifierPluginVersion.parse("1.0.67")
    private val V_1_0_68 = ModifierPluginVersion.parse("1.0.68")

    // The 75ff3edc source build and the 3.8.5 release used the same hair contract but have distinct payloads.
    private val historicalHair = setOf(
        ModifierPluginReference(HAIR_PACKAGE_ID, "1.0.67",
            "2ef615df15e70574377a7fb9ce391e463cb3fed13816a00a1cda0313090f6003"),
        ModifierPluginReference(HAIR_PACKAGE_ID, "1.0.67",
            "18396c7a24bc2016607b56ca44ec0d369ced7abff61469b60ebd04587089b57c"),
    )

    private val smile = ModifierPluginReference("builtin.6579652e736d696c65.v1", "1.0.67",
        "a22360dfc577d82cacc22ac7da9d2c30fc56e17fa43a9e433bcad422e2c78b5b")
    private val emotion = ModifierPluginReference("builtin.6579652e656d6f74696f6e.v1", "1.0.67",
        "f57ea91b5892b6adc06418f9d94e2f476d02dbc4d2e6bab0c5093a59c357b0e9")
    private val aftershock = ModifierPluginReference("builtin.6579652e616674657273686f636b.v1", "1.0.67",
        "e79048718e0b07ce60f5757f09eb38f9a4a0297fbcf602fb0a0124f8ea2521e3")
    private val bust = ModifierPluginReference("builtin.626f64792e62757374.v1", "1.0.67",
        "72368263eb7e0dffe34d81952dcbfa27f7bec553dbbcaaa1bf7644b3530fea63")

    private val fittedMouth = ModifierPluginReference("builtin.6d6f7574682f666974746564.v1", "1.0.67",
        "9322eb8660390d4b371459637ef2fdd8664d5e009c9a8114e61196567dbbcb9a")

    private fun builtinId(type: String, version: Int = 1): String =
        "builtin." + HexFormat.of().formatHex(type.encodeToByteArray()) + ".v$version"

    private fun isBuiltinPackage(
        reference: ModifierPluginReference,
        type: String,
        minVersion: ModifierPluginVersion? = null,
        maxVersion: ModifierPluginVersion? = null,
    ): Boolean {
        if (reference.id != builtinId(type) || reference.dependencyDigests.isNotEmpty()) return false
        val parsed = runCatching { ModifierPluginVersion.parse(reference.version, legacy = true) }.getOrNull() ?: return false
        if (minVersion != null && parsed < minVersion) return false
        if (maxVersion != null && parsed > maxVersion) return false
        return true
    }

    fun supportsFittedMouthSource(reference: ModifierPluginReference): Boolean =
        reference == fittedMouth || isBuiltinPackage(reference, "mouth/fitted", minVersion = V_1_0_68)

    private fun isHistoricalHair(reference: ModifierPluginReference): Boolean =
        reference in historicalHair ||
            // 1.0.68 shipped across multiple source builds before hair-part declared body/face requirements in 1.0.69.
            isBuiltinPackage(reference, RigSourceModifiers.HAIR, minVersion = V_1_0_68, maxVersion = V_1_0_68)

    private fun isHistoricalMeshSplit(reference: ModifierPluginReference): Boolean =
        // <= 1.0.68 declared requires=["rig.scaffold"] before mesh-split aligned to empty requires in 1.0.69.
        isBuiltinPackage(reference, "mesh.split", maxVersion = V_1_0_68)

    fun matchesRequirements(reference: ModifierPluginReference, adapter: RigModifierDefinition,
                            algorithm: ModifierPluginAlgorithm): Boolean =
        adapter.requires == algorithm.requires ||
            (isHistoricalHair(reference) && adapter.type == RigSourceModifiers.HAIR &&
                algorithm.type == "$HAIR_PACKAGE_ID/part" && algorithm.requires == setOf("rig.scaffold") &&
                adapter.requires == setOf("rig.scaffold", "body/legacy", "face/legacy")) ||
            (isHistoricalMeshSplit(reference) && adapter.type == "mesh.split" &&
                algorithm.type == "$MESH_SPLIT_PACKAGE_ID/split" && algorithm.requires == setOf("rig.scaffold") &&
                adapter.requires.isEmpty())

    // Builtin binding workers whose shared standard axes depend on source measurements (e.g. dynamic
    // blend/keys or fitted-side presence) derive their approved parameter definitions from trusted
    // host-captured context rather than static manifest declarations.
    fun workerParameters(reference: ModifierPluginReference, instance: RigModifierInstance,
                         context: ModifierAlgorithmContext, checkpoint: () -> Unit): List<Parameter> =
        when (instance.type) {
            EyeSmileAlgorithm.TYPE -> if (reference == smile || isBuiltinPackage(reference, EyeSmileAlgorithm.TYPE, minVersion = V_1_0_68))
                EyeSmileAlgorithm.parameters(EyeSmileInputs.decode(context, checkpoint).measurements.parameterNames) else emptyList()
            EyeEmotionAlgorithm.TYPE -> if (reference == emotion || isBuiltinPackage(reference, EyeEmotionAlgorithm.TYPE, minVersion = V_1_0_68))
                EyeEmotionAlgorithm.parameters(context) else emptyList()
            EyeAftershockAlgorithm.TYPE -> if (reference == aftershock || isBuiltinPackage(reference, EyeAftershockAlgorithm.TYPE, minVersion = V_1_0_68))
                EyeAftershockAlgorithm.parameters(context) else emptyList()
            BustBindingAlgorithm.TYPE -> if (reference == bust || isBuiltinPackage(reference, BustBindingAlgorithm.TYPE, minVersion = V_1_0_68))
                BustBindingAlgorithm.parameters(BustBindingInputs.decode(context), instance, checkpoint) else emptyList()
            ArmSwingAlgorithm.TYPE -> if (isBuiltinPackage(reference, ArmSwingAlgorithm.TYPE, minVersion = V_1_0_67))
                ArmSwingAlgorithm.parameters(context) else emptyList()
            RigSourceModifiers.EYE -> if (isBuiltinPackage(reference, RigSourceModifiers.EYE, minVersion = V_1_0_67))
                partWorkerParameters(instance, context, checkpoint, listOf(
                    "smile" to EyeSmileAlgorithm.TYPE,
                    "emotion" to EyeEmotionAlgorithm.TYPE,
                    "aftershock" to EyeAftershockAlgorithm.TYPE,
                    "gazeLid" to EyeGazeLidAlgorithm.TYPE,
                )) else emptyList()
            RigSourceModifiers.BODY -> if (isBuiltinPackage(reference, RigSourceModifiers.BODY, minVersion = V_1_0_67))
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
