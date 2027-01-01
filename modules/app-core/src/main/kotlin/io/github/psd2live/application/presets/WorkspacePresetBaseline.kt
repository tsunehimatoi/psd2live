/** Configures complete pre-stack pipeline defaults for legacy and modern binding presets. */
package io.github.psd2live.application

import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.settings.RigTuning
import io.github.psd2live.document.settings.RigRecipe

/** Complete pre-stack defaults, independent of the previous project's recipe or preset tier. */
object WorkspacePresetBaseline {
    val ids get() = WorkspaceModelPresetLibrary.shared.snapshot().map { it.id }

    fun configure(config: PipelineConfig, id: String): PipelineConfig {
        val entry = WorkspaceModelPresetLibrary.shared.get(id)
        return configure(config, entry)
    }

    fun configure(config: PipelineConfig, entry: WorkspaceModelPresetEntry): PipelineConfig {
        require(entry.baseline == "legacy" || entry.baseline == "modern") { "Preset has no binding baseline: ${entry.id}" }
        return entry.choices.configure(config).copy(
            recipe = if (entry.baseline == "legacy") RigRecipe.Legacy else RigRecipe.Modern,
            rigTuning = RigTuning(), meshOnly = false, generateDeformers = true,
            seeThroughBrows = true, seeThroughEyes = true,
            generatePhysics = true, exportMotions = true,
            motionIdle = true, motionBlink = true, motionNod = true, motionShake = true,
            hairSimulationFront = entry.choices.frontHair == WorkspaceInitialHair.SIMULATION,
            hairSimulationBack = entry.choices.backHair == WorkspaceInitialHair.SIMULATION,
        )
    }
}
