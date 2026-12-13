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
            assertTrue(ReleasedBindingCompatibility.matchesRequirements(pin.copy(version = "1.0.68"), adapter, manifest))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin.copy(version = "1.0.68",
                dependencyDigests = mapOf("example@1.0.0" to "0".repeat(64))), adapter, manifest))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin.copy(version = "1.0.69"), adapter, manifest))
            val otherLock = pin.copy(dependencyDigests = mapOf("example@1.0.0" to "0".repeat(64)))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(otherLock, adapter, manifest))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin, adapter, manifest.copy(type = "${pin.id}/other")))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin, adapter, manifest.copy(requires = emptySet())))
            assertFalse(ReleasedBindingCompatibility.matchesRequirements(pin, adapter.copy(requires = setOf("rig.scaffold", "other")), manifest))
        }
    }

    @Test fun everyBuiltinPluginMatchesItsNativeSourceAdapterContract() {
        val captured = BuiltinModifierPlugins.definitions(null)
        val bundledPackages = BuiltinModifierPlugins.entries.map { entry ->
            val artifact = requireNotNull(entry.artifact) { "Missing bundled artifact for ${entry.reference}" }
            InstalledModifierPlugin(artifact.manifest, entry.reference, java.nio.file.Path.of("."), enabled = true)
        }
        val catalogDefinitions = ModifierPluginCatalog.definitions(
            captured = captured,
            references = bundledPackages.mapTo(HashSet()) { it.reference },
            overlayPackages = bundledPackages,
        )
        assertTrue(catalogDefinitions.isNotEmpty())
        for (definition in catalogDefinitions) {
            val probe = RigModifierInstance("probe", definition.type, definition.version,
                listOf(ModifierTarget("mesh", "probe")), plugin = definition.pluginReference)
            try {
                definition.providers(probe)
            } catch (e: IllegalArgumentException) {
                if (e.message?.startsWith("Source adapter contract mismatch:") == true) {
                    throw AssertionError(e.message, e)
                }
            } catch (_: NoSuchElementException) {
                // Missing config keys (e.g. scaffold) occur only after native(...) contract validation succeeds.
            }
        }
        for (entry in BuiltinModifierPlugins.entries) {
            val artifact = requireNotNull(entry.artifact)
            val adapter = entry.definition
            val algorithm = artifact.manifest.algorithms.single { it.version == adapter.version && adapter.type in it.aliases }
            assertEquals(adapter.requires, algorithm.requires, "requires mismatch for ${adapter.type} (${entry.reference})")
            assertEquals(adapter.provides, algorithm.provides, "provides mismatch for ${adapter.type} (${entry.reference})")
            assertEquals(adapter.exclusiveFamily, algorithm.exclusiveFamily, "exclusiveFamily mismatch for ${adapter.type} (${entry.reference})")
            assertEquals(adapter.composableKinds, algorithm.composableKinds, "composableKinds mismatch for ${adapter.type} (${entry.reference})")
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

    @Test fun historicalFacePluginsKeepLegacyAngleRangesWhileManifestDeclaredPackagesUseVtsRanges() {
        val currentEntry = requireNotNull(BuiltinModifierPlugins.entry("face/fitted", 1))
        val currentArtifact = requireNotNull(currentEntry.artifact)
        val currentManifest = currentArtifact.manifest
        val currentAlg = currentManifest.algorithms.single()
        assertEquals(-30f, currentAlg.parameters.single { it.id == "ParamAngleX" }.min)
        assertEquals(30f, currentAlg.parameters.single { it.id == "ParamAngleX" }.max)
        assertEquals(-20f, currentAlg.parameters.single { it.id == "ParamAngleY" }.min)
        assertEquals(20f, currentAlg.parameters.single { it.id == "ParamAngleY" }.max)

        val captured = BuiltinModifierPlugins.definitions(null)
        val dummyRoot = java.nio.file.Path.of(".")
        val historicalRef = currentEntry.reference.copy(version = "1.0.68", digest = "a".repeat(64))
        val historicalManifest = currentManifest.copy(
            version = "1.0.68",
            algorithms = listOf(currentAlg.copy(parameters = emptyList())),
        )
        val historicalPkg = InstalledModifierPlugin(historicalManifest, historicalRef, dummyRoot, enabled = true)
        val futureRef = currentEntry.reference.copy(version = "1.0.70", digest = "b".repeat(64))
        val futurePkg = InstalledModifierPlugin(currentManifest.copy(version = "1.0.70"), futureRef, dummyRoot, enabled = true)

        val defs = ModifierPluginCatalog.definitions(
            captured = captured,
            references = setOf(historicalRef, futureRef),
            overlayPackages = listOf(historicalPkg, futurePkg),
        )
        val instance = RigModifierInstance("face", "face/fitted", 1, listOf(ModifierTarget("mesh", "skin")))

        val historicalDef = defs.single { it.type == "face/fitted" && it.pluginReference == historicalRef }
        val historicalParams = historicalDef.parameters(instance.copy(plugin = historicalRef)).associateBy { it.id }
        assertEquals(-45f, historicalParams.getValue("ParamAngleX").min)
        assertEquals(45f, historicalParams.getValue("ParamAngleX").max)
        assertEquals(-30f, historicalParams.getValue("ParamAngleY").min)
        assertEquals(30f, historicalParams.getValue("ParamAngleY").max)

        val rig = RigIR(Canvas(1f, 1f), emptyList())
        val historicalOutput = rig.copy(parameters = historicalParams.values.toList())
        assertEquals(historicalOutput, ModifierPluginOutput.validate(
            rig, historicalOutput, instance.copy(plugin = historicalRef), historicalManifest.algorithms.single(),
            historicalParams.values.toList(),
        ))

        val futureDef = defs.single { it.type == "face/fitted" && it.pluginReference == futureRef }
        val futureParams = futureDef.parameters(instance.copy(plugin = futureRef)).associateBy { it.id }
        assertEquals(-30f, futureParams.getValue("ParamAngleX").min)
        assertEquals(30f, futureParams.getValue("ParamAngleX").max)
        assertEquals(-20f, futureParams.getValue("ParamAngleY").min)
        assertEquals(20f, futureParams.getValue("ParamAngleY").max)
    }
}
