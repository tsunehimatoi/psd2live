package io.github.psd2live.core.modifier

import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReleasedBindingCompatibilityTest {
    @Test fun releasedHairCanUseTheStricterHostDependencies() {
        val releasedHair = ModifierPluginReference("builtin.68616972.v1", "1.0.67",
            "2ef615df15e70574377a7fb9ce391e463cb3fed13816a00a1cda0313090f6003")
        val adapter = BuiltinModifierPlugins.definitions(null).single { it.type == "hair" }
        val manifest = ModifierPluginAlgorithm("${releasedHair.id}/part", name = "Hair",
            requires = setOf("rig.scaffold"), configSchema = JsonObject(emptyMap()), defaults = JsonObject(emptyMap()))
        assertTrue(ReleasedBindingCompatibility.matchesRequirements(releasedHair, adapter, manifest))
        assertFalse(ReleasedBindingCompatibility.matchesRequirements(releasedHair.copy(digest = "0".repeat(64)), adapter, manifest))
        assertFalse(ReleasedBindingCompatibility.matchesRequirements(releasedHair.copy(id = "example.hair"), adapter, manifest))
        assertFalse(ReleasedBindingCompatibility.matchesRequirements(releasedHair, adapter, manifest.copy(requires = emptySet())))
        assertFalse(ReleasedBindingCompatibility.matchesRequirements(releasedHair, adapter.copy(requires = setOf("rig.scaffold", "other")), manifest))
    }
}
