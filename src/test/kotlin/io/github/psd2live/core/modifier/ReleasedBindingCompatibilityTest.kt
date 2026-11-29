package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.EyeSmileInputs
import io.github.psd2live.algorithms.binding.ScaffoldMeshContext
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReleasedBindingCompatibilityTest {
    @Test fun onlyKnownHistoricalHairCanUseTheStricterHostDependencies() {
        val releasedHair = ModifierPluginReference("builtin.68616972.v1", "1.0.67",
            "2ef615df15e70574377a7fb9ce391e463cb3fed13816a00a1cda0313090f6003")
        val sourceBuildHair = releasedHair.copy(digest = "18396c7a24bc2016607b56ca44ec0d369ced7abff61469b60ebd04587089b57c")
        val adapter = BuiltinModifierPlugins.definitions(null).single { it.type == "hair" }
        val manifest = ModifierPluginAlgorithm("${releasedHair.id}/part", name = "Hair",
            requires = setOf("rig.scaffold"), configSchema = JsonObject(emptyMap()), defaults = JsonObject(emptyMap()))
        for (pin in listOf(releasedHair, sourceBuildHair)) {
            assertTrue(ReleasedBindingCompatibility.matchesRequirements(pin, adapter, manifest))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin.copy(digest = "0".repeat(64)), adapter, manifest))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin.copy(id = "example.hair"), adapter, manifest))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin.copy(version = "1.0.68"), adapter, manifest))
            val otherLock = pin.copy(dependencyDigests = mapOf("example@1.0.0" to "0".repeat(64)))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(otherLock, adapter, manifest))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin, adapter, manifest.copy(type = "${pin.id}/other")))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin, adapter, manifest.copy(requires = emptySet())))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin, adapter.copy(requires = setOf("rig.scaffold", "other")), manifest))
        }
    }

    @Test fun releasedEyeSmileDeclaresOnlyTheCapturedStandardAxes() {
        val releasedSmile = ModifierPluginReference("builtin.6579652e736d696c65.v1", "1.0.67",
            "a22360dfc577d82cacc22ac7da9d2c30fc56e17fa43a9e433bcad422e2c78b5b")
        val ids = mapOf("ParamEyeLSmile" to "Left eye smile", "ParamEyeRSmile" to "Right eye smile")
        val measurements = EyeSmileInputs(0f, null, emptyMap(), emptyMap(), emptyMap(), emptyMap(), ids, "Eyes")
        val topology = ScaffoldMeshContext.capture(emptyList()).resources.getValue("source_meshes")
        val context = measurements.encode(ModifierSourceInputs(emptyList(), emptyMap()), topology)
        val instance = RigModifierInstance("smile", "eye.smile", 1, listOf(ModifierTarget("mesh", "lid")), plugin = releasedSmile)
        val declared = ReleasedBindingCompatibility.workerParameters(releasedSmile, instance, context) {}
        assertEquals(ids.map { (id, name) -> Parameter(id, name, 0f, 1f, 0f) }, declared)

        val rig = RigIR(Canvas(1f, 1f), emptyList())
        val output = rig.copy(parameters = declared)
        val algorithm = ModifierPluginAlgorithm("${releasedSmile.id}/smile", name = "Smile", writes = setOf("parameter"),
            configSchema = JsonObject(emptyMap()), defaults = JsonObject(emptyMap()))
        assertEquals(output, ModifierPluginOutput.validate(rig, output, instance, algorithm, declared))
        val repackaged = releasedSmile.copy(digest = "0".repeat(64))
        val unapproved = ReleasedBindingCompatibility.workerParameters(repackaged, instance, context) {}
        assertTrue(unapproved.isEmpty())
        assertFailsWith<IllegalArgumentException> {
            ModifierPluginOutput.validate(rig, output, instance, algorithm, unapproved)
        }
        assertFailsWith<IllegalArgumentException> {
            ModifierPluginOutput.validate(rig, rig.copy(parameters = listOf(declared.first().copy(max = 2f))),
                instance, algorithm, declared)
        }
    }
}
