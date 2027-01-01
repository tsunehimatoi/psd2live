/** In-process modifier module exposing the built-in pendulum physics algorithm. */
package io.github.psd2live.algorithms.physics

import io.github.psd2live.core.modifier.InProcessModifierModule
import io.github.psd2live.core.modifier.ModifierAlgorithmPlugin

object PhysicsPluginModule : InProcessModifierModule {
    private val algorithm = PendulumAlgorithm()

    override fun resolve(algorithmType: String, version: Int): ModifierAlgorithmPlugin? =
        if (algorithmType == "builtin.70687973696373.v1/pendulum" && version == 1) algorithm else null
}
