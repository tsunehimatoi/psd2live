/** In-process modifier module exposing the built-in world, cast, and form shadow algorithms. */
package io.github.psd2live.algorithms.shadow

import io.github.psd2live.core.modifier.InProcessModifierModule
import io.github.psd2live.core.modifier.ModifierAlgorithmPlugin
import java.util.HexFormat

object ShadowPluginModule : InProcessModifierModule {
    private val algorithms: Map<Pair<String, Int>, ModifierAlgorithmPlugin> = mapOf(
        "shadow.world" to ShadowWorldAlgorithm(),
        "shadow.cast" to CastShadowAlgorithm(),
        "shadow.form" to FormShadowAlgorithm(),
    ).mapKeys { (alias, _) ->
        val hex = HexFormat.of().formatHex(alias.encodeToByteArray())
        "builtin.$hex.v1/${alias.substringAfterLast('.')}" to 1
    }

    override fun resolve(algorithmType: String, version: Int): ModifierAlgorithmPlugin? =
        algorithms[algorithmType to version]
}
