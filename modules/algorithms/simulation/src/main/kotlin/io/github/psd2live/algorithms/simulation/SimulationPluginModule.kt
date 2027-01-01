/** In-process modifier module registering the builtin baked simulation algorithm. */
package io.github.psd2live.algorithms.simulation

import io.github.psd2live.core.modifier.InProcessModifierModule
import io.github.psd2live.core.modifier.ModifierAlgorithmPlugin

object SimulationPluginModule : InProcessModifierModule {
    private val algorithm = SimulationAlgorithm()

    override fun resolve(algorithmType: String, version: Int): ModifierAlgorithmPlugin? =
        if (algorithmType == "builtin.73696d756c6174696f6e.v1/baked" && version == 1) algorithm else null
}
