package io.github.psd2live.core.modifier

/** Host contracts for specific executable bindings shipped with PSD2Live 3.8.5. */
internal object ReleasedBindingCompatibility {
    private val hair = ModifierPluginReference("builtin.68616972.v1", "1.0.67",
        "2ef615df15e70574377a7fb9ce391e463cb3fed13816a00a1cda0313090f6003")

    fun matchesRequirements(reference: ModifierPluginReference, adapter: RigModifierDefinition,
                            algorithm: ModifierPluginAlgorithm): Boolean =
        adapter.requires == algorithm.requires ||
            reference == hair && adapter.type == "hair" &&
            algorithm.type == "${hair.id}/part" && algorithm.requires == setOf("rig.scaffold") &&
            adapter.requires == setOf("rig.scaffold", "body/legacy", "face/legacy")
}
