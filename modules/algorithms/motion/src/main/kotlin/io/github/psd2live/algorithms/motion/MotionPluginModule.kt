/** In-process modifier module exposing the built-in motion clip algorithm. */
package io.github.psd2live.algorithms.motion

import io.github.psd2live.core.modifier.InProcessModifierModule
import io.github.psd2live.core.modifier.ModifierAlgorithmPlugin

object MotionPluginModule : InProcessModifierModule {
    private val algorithm = MotionAlgorithm()

    override fun resolve(algorithmType: String, version: Int): ModifierAlgorithmPlugin? =
        if (algorithmType == "builtin.6d6f74696f6e.v1/clip" && version == 1) algorithm else null
}
