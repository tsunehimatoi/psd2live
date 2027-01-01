/** Built-in modifier plugin definition for the geometry bend algorithm. */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.geometry.BendAlgorithm

object BendAlgorithmPlugin {
    const val TYPE = "geometry.bend"
    val definition = RigModifierDefinition(
        type = TYPE,
        version = 1,
        composableKinds = setOf("mesh"),
        changeWrites = setOf("mesh"),
        plugin = BendAlgorithm(),
    )

    val algorithm: ModifierPluginAlgorithm
        get() = requireNotNull(BundledAlgorithmArtifacts.find(TYPE, definition.version)).manifest.algorithms.single()
}
