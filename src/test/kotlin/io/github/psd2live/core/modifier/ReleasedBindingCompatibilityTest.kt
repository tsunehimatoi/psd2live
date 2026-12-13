package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.Bounds
import io.github.psd2live.algorithms.binding.EyeSmileInputs
import io.github.psd2live.algorithms.binding.ScaffoldBranchesContext
import io.github.psd2live.algorithms.binding.ScaffoldFramesContext
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.algorithms.binding.ScaffoldMeshContext
import io.github.psd2live.algorithms.binding.ScaffoldParts
import io.github.psd2live.algorithms.binding.Side
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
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

    @Test fun localizedSharedParameterNamesDoNotTriggerParameterMismatch() {
        val rig = RigIR(Canvas(1f, 1f), emptyList())
        val instance = RigModifierInstance("mouth", "mouth/fitted", 1, listOf(ModifierTarget("mesh", "mouth")))
        val algorithm = ModifierPluginAlgorithm("builtin.6d6f7574682f666974746564.v1/binding", name = "Fitted mouth",
            writes = setOf("parameter"), configSchema = JsonObject(emptyMap()), defaults = JsonObject(emptyMap()))
        val declared = listOf(
            Parameter("ParamMouthForm", "嘴部变形", -1f, 1f, 0f),
            Parameter("ParamMouthOpenY", "嘴部张开", 0f, 1f, 0f),
            Parameter("ParamAngleX", "角度 X", -30f, 30f, 0f),
            Parameter("ParamAngleY", "角度 Y", -20f, 20f, 0f),
            Parameter("ParamEyeLOpen", "左眼开闭", 0f, 1f, 1f),
        )
        // Emitted with English / Japanese display names while preserving exact structural contracts.
        val localizedOutput = rig.copy(parameters = listOf(
            Parameter("ParamMouthForm", "Mouth Form", -1f, 1f, 0f),
            Parameter("ParamMouthOpenY", "Mouth Open", 0f, 1f, 0f),
            Parameter("ParamAngleX", "Angle X", -30f, 30f, 0f),
            Parameter("ParamAngleY", "Angle Y", -20f, 20f, 0f),
            Parameter("ParamEyeLOpen", "左目 開閉", 0f, 1f, 1f),
        ))
        assertEquals(localizedOutput, ModifierPluginOutput.validate(rig, localizedOutput, instance, algorithm, declared))

        // Structural changes (min, max, default, blend, repeat, keys) must still be rejected.
        val structuralViolations = listOf(
            declared.first().copy(min = -2f),
            declared.first().copy(max = 2f),
            declared.first().copy(default = 0.5f),
            declared.first().copy(blend = true),
            declared.first().copy(repeat = true),
            declared.first().copy(keys = Floats.values(-1f, 0f, 1f)),
        )
        for (mutated in structuralViolations) {
            val error = assertFailsWith<IllegalArgumentException> {
                ModifierPluginOutput.validate(rig, rig.copy(parameters = listOf(mutated)), instance, algorithm, declared)
            }
            assertTrue(error.message?.contains("Plugin changed captured shared parameter ParamMouthForm") == true,
                "Unexpected error for $mutated: ${error.message}")
        }
    }

    @Test fun historicalMeshSplitRequirementsAreAcceptedUpTo1068() {
        val adapter = BuiltinModifierPlugins.definitions(null).single { it.type == "mesh.split" }
        val splitId = "builtin.6d6573682e73706c6974.v1"
        val legacyManifest = ModifierPluginAlgorithm("$splitId/split", name = "Mesh split",
            requires = setOf("rig.scaffold"), configSchema = JsonObject(emptyMap()), defaults = JsonObject(emptyMap()))
        val v1067 = ModifierPluginReference(splitId, "1.0.67", "a".repeat(64))
        val v1068 = ModifierPluginReference(splitId, "1.0.68", "b".repeat(64))
        val v1069 = ModifierPluginReference(splitId, "1.0.69", "c".repeat(64))
        assertTrue(ReleasedBindingCompatibility.matchesRequirements(v1067, adapter, legacyManifest))
        assertTrue(ReleasedBindingCompatibility.matchesRequirements(v1068, adapter, legacyManifest))
        assertFalse(ReleasedBindingCompatibility.matchesRequirements(v1069, adapter, legacyManifest))
        assertFalse(ReleasedBindingCompatibility.matchesRequirements(v1068.copy(id = "example.split"), adapter, legacyManifest))
        assertFalse(ReleasedBindingCompatibility.matchesRequirements(
            v1068.copy(dependencyDigests = mapOf("example@1.0.0" to "0".repeat(64))), adapter, legacyManifest))
    }

    @Test fun versionedBuiltinWorkersDeclareDynamicAxesAndSupportFittedMouthSource() {
        val mouthId = "builtin.6d6f7574682f666974746564.v1"
        assertTrue(ReleasedBindingCompatibility.supportsFittedMouthSource(
            ModifierPluginReference(mouthId, "1.0.67", "9322eb8660390d4b371459637ef2fdd8664d5e009c9a8114e61196567dbbcb9a")))
        assertFalse(ReleasedBindingCompatibility.supportsFittedMouthSource(
            ModifierPluginReference(mouthId, "1.0.67", "0".repeat(64))))
        assertTrue(ReleasedBindingCompatibility.supportsFittedMouthSource(
            ModifierPluginReference(mouthId, "1.0.68", "a".repeat(64))))
        assertTrue(ReleasedBindingCompatibility.supportsFittedMouthSource(
            ModifierPluginReference(mouthId, "1.0.69", "b".repeat(64))))
        assertFalse(ReleasedBindingCompatibility.supportsFittedMouthSource(
            ModifierPluginReference(mouthId, "1.0.68", "a".repeat(64), mapOf("dep@1.0.0" to "0".repeat(64)))))

        val smile1068 = ModifierPluginReference("builtin.6579652e736d696c65.v1", "1.0.68", "a".repeat(64))
        val smileIds = mapOf("ParamEyeLSmile" to "Left eye smile", "ParamEyeRSmile" to "Right eye smile")
        val smileMeasurements = EyeSmileInputs(0f, null, emptyMap(), emptyMap(), emptyMap(), emptyMap(), smileIds, "Eyes")
        val topology = ScaffoldMeshContext.capture(emptyList()).resources.getValue("source_meshes")
        val smileContext = smileMeasurements.encode(ModifierSourceInputs(emptyList(), emptyMap()), topology)
        val smileInstance = RigModifierInstance("smile", "eye.smile", 1, listOf(ModifierTarget("mesh", "lid")), plugin = smile1068)
        assertEquals(
            smileIds.map { (id, name) -> Parameter(id, name, 0f, 1f, 0f) },
            ReleasedBindingCompatibility.workerParameters(smile1068, smileInstance, smileContext) {},
        )

        // Eye part plugin running as a worker also receives dynamic sub-feature parameters (e.g. smile).
        val eyePart1068 = ModifierPluginReference("builtin.657965.v1", "1.0.68", "c".repeat(64))
        val eyePartInstance = RigModifierInstance("eye", "eye", 1, listOf(ModifierTarget("mesh", "lid")),
            config = buildJsonObject { put("scaffold", "m1"); put("smile", true) }, plugin = eyePart1068)
        val eyePartContext = ModifierAlgorithmContext(
            values = buildJsonObject {
                put("mode", "fitted")
                putJsonObject("sub_contexts") { put("eye.smile", smileContext.values) }
            },
            resources = smileContext.resources.mapKeys { (k, _) -> "sub:eye.smile:$k" },
        )
        assertEquals(
            smileIds.map { (id, name) -> Parameter(id, name, 0f, 1f, 0f) },
            ReleasedBindingCompatibility.workerParameters(eyePart1068, eyePartInstance, eyePartContext) {},
        )

        // Arm swing 1.0.68 worker declares ParamArmLSwing / ParamArmRSwing when handwear layers are present.
        val arms1068 = ModifierPluginReference("builtin.626f64792e61726d73.v1", "1.0.68", "d".repeat(64))
        val armsInstance = RigModifierInstance("arms", "body.arms", 1, listOf(ModifierTarget("mesh", "arm")), plugin = arms1068)
        val bodyBounds = Bounds(0f, 0f, 100f, 200f)
        val headInput = ScaffoldHead.Input(
            bodyFrame = bodyBounds,
            headFrame = Bounds(25f, 0f, 75f, 50f),
            faceFrame = Bounds(30f, 10f, 70f, 45f),
            alignedPivot = ScaffoldHead.Point(50f, 50f),
            canvasPivot = ScaffoldHead.Point(50f, 50f),
            initialAngle = 0f,
            featureDisplacement = false,
            regions = emptyList(),
        )
        val framesJson = ScaffoldFramesContext.capture(bodyBounds, null, headInput) { it }
        val branchesJson = ScaffoldBranchesContext.capture(
            layers = listOf(ScaffoldBranchesContext.Layer(
                id = "arm",
                name = "Arm",
                tag = "HANDWEAR",
                side = Side.LEFT,
                bounds = Bounds(0f, 60f, 20f, 120f),
                slot = ScaffoldParts.Slot.BODY,
            )),
            body = bodyBounds,
            legs = null,
            head = headInput,
            pairLabel = { it },
            armLabel = { it },
        )
        val armsContext = ModifierAlgorithmContext(buildJsonObject {
            put("torso", buildJsonArray { add(50f); add(50f); add(150f); add(60f) })
            put("frames", framesJson)
            put("branches", branchesJson)
            putJsonObject("parameter_names") { put("L", "Left arm swing"); put("R", "Right arm swing") }
        })
        val armParams = ReleasedBindingCompatibility.workerParameters(arms1068, armsInstance, armsContext) {}
        assertEquals(listOf("ParamArmLSwing", "ParamArmRSwing"), armParams.map { it.id })
    }
}
