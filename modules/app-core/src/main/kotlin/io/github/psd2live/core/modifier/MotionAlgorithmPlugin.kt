/** Registers the bundled standalone motion algorithm as a modifier definition. */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.motion.MotionAlgorithm

/** Bundled registration for the standalone motion implementation. */
object MotionAlgorithmPlugin {
    private val implementation = MotionAlgorithm()
    val definition = RigModifierDefinition("motion", 1, motionOutputs = { setOf(it.outputId("motion")) },
        plugin = implementation, changeWrites = setOf("motion", "relations"))
}
