/** In-process modifier module exposing the built-in geometry bend algorithm. */
package io.github.psd2live.algorithms.geometry

import io.github.psd2live.core.modifier.InProcessModifierModule
import io.github.psd2live.core.modifier.ModifierAlgorithmPlugin

object GeometryPluginModule : InProcessModifierModule {
    private val algorithm = BendAlgorithm()

    override fun resolve(algorithmType: String, version: Int): ModifierAlgorithmPlugin? =
        if (algorithmType == "builtin.67656f6d657472792e62656e64.v1/bend" && version == 1) algorithm else null
}
