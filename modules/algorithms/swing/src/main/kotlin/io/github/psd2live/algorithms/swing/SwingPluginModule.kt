/**
 * In-process modifier module registering the built-in sway algorithm.
 */
package io.github.psd2live.algorithms.swing

import io.github.psd2live.core.modifier.InProcessModifierModule
import io.github.psd2live.core.modifier.ModifierAlgorithmPlugin

object SwingPluginModule : InProcessModifierModule {
    private val algorithm = SwingAlgorithm()

    override fun resolve(algorithmType: String, version: Int): ModifierAlgorithmPlugin? =
        if (algorithmType == "builtin.7377696e67.v1/sway" && version == 1) algorithm else null
}
