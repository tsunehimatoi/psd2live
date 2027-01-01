/** Standalone legacy face binding modifier algorithm using resolved scaffold landmarks. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ChangingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR

/** Standalone legacy face binding algorithm eliminating host before/after transition delegation. */
class LegacyFaceAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(
        input: RigIR,
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        checkpoint: () -> Unit,
    ): ModifierModelChanges {
        val base = LegacyFaceInputs.decode(context, checkpoint)
        val angles = listOf(LegacyFaceBinding.angleX, LegacyFaceBinding.angleY, LegacyFaceBinding.angleZ).mapIndexed { i, id ->
            val limit = when (i) { 0 -> 30f; 1 -> 20f; else -> 30f }
            Parameter(id, base.parameterLabels[i], -limit, limit, 0f)
        }
        val liveMeasurements = BindingLandmarks.resolveLegacyFaceMeasurements(base.measurements, BindingLandmarks.of(input))
        val bound = LegacyFaceBinding.bind(
            before = input,
            source = liveMeasurements,
            tuning = base.tuning,
            strength = base.strength,
            angleParameters = angles,
            folderName = base.folderLabel,
            checkpoint = checkpoint,
            folderId = ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.FACE),
        )
        return LegacyFaceChanges.lower(input, input, bound)
    }

    companion object {
        const val TYPE = "face/legacy"
        const val VERSION = 1
    }
}
