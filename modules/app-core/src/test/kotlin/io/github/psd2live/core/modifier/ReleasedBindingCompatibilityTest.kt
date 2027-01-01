/** Verifies built-in modifier plugin adapter contracts, parameter ranges, localization, and dynamic axes. */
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
import kotlin.test.assertTrue

class ReleasedBindingCompatibilityTest {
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
                val _ = definition.providers(probe)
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

    @Test fun incompatibleRequiresContractIsRejectedTransparentlyWithoutBlackBoxOverrides() {
        val captured = BuiltinModifierPlugins.definitions(null)
        val hairEntry = requireNotNull(BuiltinModifierPlugins.entry(RigSourceModifiers.HAIR, 1))
        val hairManifest = requireNotNull(hairEntry.artifact).manifest
        val mismatchedRef = hairEntry.reference.copy(version = "1.0.67", digest = "a".repeat(64))
        val mismatchedManifest = hairManifest.copy(
            version = "1.0.67",
            algorithms = hairManifest.algorithms.map { it.copy(requires = setOf("rig.scaffold")) },
        )
        val pkg = InstalledModifierPlugin(mismatchedManifest, mismatchedRef, java.nio.file.Path.of("."), enabled = true)
        val defs = ModifierPluginCatalog.definitions(
            captured = captured,
            references = setOf(mismatchedRef),
            overlayPackages = listOf(pkg),
        )
        val def = defs.single { it.type == RigSourceModifiers.HAIR && it.pluginReference == mismatchedRef }
        val instance = RigModifierInstance("hair", RigSourceModifiers.HAIR, 1,
            listOf(ModifierTarget("mesh", "hair")), plugin = mismatchedRef)
        assertFailsWith<IllegalArgumentException> { def.providers(instance) }
    }

    @Test fun manifestDeclaredParameterRangesAreHonoredWithoutHiddenHistoricalRewrites() {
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
        val noParamsRef = currentEntry.reference.copy(version = "1.0.68", digest = "a".repeat(64))
        val noParamsManifest = currentManifest.copy(
            version = "1.0.68",
            algorithms = listOf(currentAlg.copy(parameters = emptyList())),
        )
        val noParamsPkg = InstalledModifierPlugin(noParamsManifest, noParamsRef, dummyRoot, enabled = true)
        val customRangeRef = currentEntry.reference.copy(version = "1.0.70", digest = "b".repeat(64))
        val customRangePkg = InstalledModifierPlugin(currentManifest.copy(version = "1.0.70"), customRangeRef, dummyRoot, enabled = true)

        val defs = ModifierPluginCatalog.definitions(
            captured = captured,
            references = setOf(noParamsRef, customRangeRef),
            overlayPackages = listOf(noParamsPkg, customRangePkg),
        )
        val instance = RigModifierInstance("face", "face/fitted", 1, listOf(ModifierTarget("mesh", "skin")))

        // Without manifest-declared overrides, adapter parameters stay transparent (no secret -45..45 rewrite).
        val adapterParams = currentEntry.definition.parameters(instance).associateBy { it.id }
        val noParamsDef = defs.single { it.type == "face/fitted" && it.pluginReference == noParamsRef }
        val resolvedNoParams = noParamsDef.parameters(instance.copy(plugin = noParamsRef)).associateBy { it.id }
        assertEquals(adapterParams.getValue("ParamAngleX").min, resolvedNoParams.getValue("ParamAngleX").min)
        assertEquals(adapterParams.getValue("ParamAngleX").max, resolvedNoParams.getValue("ParamAngleX").max)
        assertEquals(adapterParams.getValue("ParamAngleY").min, resolvedNoParams.getValue("ParamAngleY").min)
        assertEquals(adapterParams.getValue("ParamAngleY").max, resolvedNoParams.getValue("ParamAngleY").max)

        // Manifest-declared ranges remain honored explicitly.
        val futureDef = defs.single { it.type == "face/fitted" && it.pluginReference == customRangeRef }
        val futureParams = futureDef.parameters(instance.copy(plugin = customRangeRef)).associateBy { it.id }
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
        val localizedOutput = rig.copy(parameters = listOf(
            Parameter("ParamMouthForm", "Mouth Form", -1f, 1f, 0f),
            Parameter("ParamMouthOpenY", "Mouth Open", 0f, 1f, 0f),
            Parameter("ParamAngleX", "Angle X", -30f, 30f, 0f),
            Parameter("ParamAngleY", "Angle Y", -20f, 20f, 0f),
            Parameter("ParamEyeLOpen", "左目 開閉", 0f, 1f, 1f),
        ))
        assertEquals(localizedOutput, ModifierPluginOutput.validate(rig, localizedOutput, instance, algorithm, declared))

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

    @Test fun builtinWorkersDeriveDynamicAxesByCanonicalIdWithoutDigestHardcoding() {
        val smileRef = ModifierPluginReference("builtin.6579652e736d696c65.v1", "1.0.69", "a".repeat(64))
        val smileIds = mapOf("ParamEyeLSmile" to "Left eye smile", "ParamEyeRSmile" to "Right eye smile")
        val smileMeasurements = EyeSmileInputs(0f, null, emptyMap(), emptyMap(), emptyMap(), emptyMap(), smileIds, "Eyes")
        val topology = ScaffoldMeshContext.capture(emptyList()).resources.getValue("source_meshes")
        val smileContext = smileMeasurements.encode(ModifierSourceInputs(emptyList(), emptyMap()), topology)
        val smileInstance = RigModifierInstance("smile", "eye.smile", 1, listOf(ModifierTarget("mesh", "lid")), plugin = smileRef)
        val declared = ReleasedBindingCompatibility.workerParameters(smileRef, smileInstance, smileContext) {}
        assertEquals(smileIds.map { (id, name) -> Parameter(id, name, 0f, 1f, 0f) }, declared)

        // Third-party plugin IDs or dependency-locked repackages are never granted builtin dynamic axes.
        val foreignRef = ModifierPluginReference("com.example.smile", "1.0.0", "0".repeat(64))
        assertTrue(ReleasedBindingCompatibility.workerParameters(foreignRef, smileInstance, smileContext) {}.isEmpty())

        val eyePartRef = ModifierPluginReference("builtin.657965.v1", "1.0.69", "c".repeat(64))
        val eyePartInstance = RigModifierInstance("eye", "eye", 1, listOf(ModifierTarget("mesh", "lid")),
            config = buildJsonObject { put("scaffold", "m1"); put("smile", true) }, plugin = eyePartRef)
        val eyePartContext = ModifierAlgorithmContext(
            values = buildJsonObject {
                put("mode", "fitted")
                putJsonObject("sub_contexts") { put("eye.smile", smileContext.values) }
            },
            resources = smileContext.resources.mapKeys { (k, _) -> "sub:eye.smile:$k" },
        )
        assertEquals(
            smileIds.map { (id, name) -> Parameter(id, name, 0f, 1f, 0f) },
            ReleasedBindingCompatibility.workerParameters(eyePartRef, eyePartInstance, eyePartContext) {},
        )

        val armsRef = ModifierPluginReference("builtin.626f64792e61726d73.v1", "1.0.69", "d".repeat(64))
        val armsInstance = RigModifierInstance("arms", "body.arms", 1, listOf(ModifierTarget("mesh", "arm")), plugin = armsRef)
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
        val armParams = ReleasedBindingCompatibility.workerParameters(armsRef, armsInstance, armsContext) {}
        assertEquals(listOf("ParamArmLSwing", "ParamArmRSwing"), armParams.map { it.id })
    }
}
