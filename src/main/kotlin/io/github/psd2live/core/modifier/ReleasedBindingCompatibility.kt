package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.BustBindingAlgorithm
import io.github.psd2live.algorithms.binding.BustBindingInputs
import io.github.psd2live.algorithms.binding.EyeAftershockAlgorithm
import io.github.psd2live.algorithms.binding.EyeEmotionAlgorithm
import io.github.psd2live.algorithms.binding.EyeSmileAlgorithm
import io.github.psd2live.algorithms.binding.EyeSmileInputs
import io.github.psd2live.format.model.Parameter

/** Host contracts for specific historical executable bindings from the PSD2Live 3.8.5 code line. */
internal object ReleasedBindingCompatibility {
    private const val HAIR_PACKAGE_ID = "builtin.68616972.v1"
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

    fun supportsFittedMouthSource(reference: ModifierPluginReference) = reference == fittedMouth

    private fun isHistoricalHair(reference: ModifierPluginReference): Boolean =
        reference in historicalHair ||
            // 1.0.68 shipped across multiple source builds before hair-part declared body/face requirements in 1.0.69.
            reference.id == HAIR_PACKAGE_ID && reference.version == "1.0.68" && reference.dependencyDigests.isEmpty()

    fun matchesRequirements(reference: ModifierPluginReference, adapter: RigModifierDefinition,
                            algorithm: ModifierPluginAlgorithm): Boolean =
        adapter.requires == algorithm.requires ||
            isHistoricalHair(reference) && adapter.type == "hair" &&
            algorithm.type == "$HAIR_PACKAGE_ID/part" && algorithm.requires == setOf("rig.scaffold") &&
            adapter.requires == setOf("rig.scaffold", "body/legacy", "face/legacy")

    // These workers predate manifest declarations for their generated standard axes. Derive
    // complete definitions from trusted source capture and validate through the ordinary worker path.
    fun workerParameters(reference: ModifierPluginReference, instance: RigModifierInstance,
                         context: ModifierAlgorithmContext, checkpoint: () -> Unit): List<Parameter> =
        when (instance.type) {
            EyeSmileAlgorithm.TYPE -> if (reference == smile)
                EyeSmileAlgorithm.parameters(EyeSmileInputs.decode(context, checkpoint).measurements.parameterNames) else emptyList()
            EyeEmotionAlgorithm.TYPE -> if (reference == emotion) EyeEmotionAlgorithm.parameters(context) else emptyList()
            EyeAftershockAlgorithm.TYPE -> if (reference == aftershock) EyeAftershockAlgorithm.parameters(context) else emptyList()
            BustBindingAlgorithm.TYPE -> if (reference == bust)
                BustBindingAlgorithm.parameters(BustBindingInputs.decode(context), instance, checkpoint) else emptyList()
            else -> emptyList()
        }
}
