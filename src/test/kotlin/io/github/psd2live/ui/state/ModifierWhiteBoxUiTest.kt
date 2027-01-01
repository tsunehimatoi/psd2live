/** Verifies modifier parameter rebinding and host/add-on order hierarchy computation. */
package io.github.psd2live.ui.state

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionKey
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceModifierEdits
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.modifier.*
import io.github.psd2live.project.SyntheticProject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class ModifierWhiteBoxUiTest {
    @TempDir lateinit var temp: Path

    private val eyeTarget = ModifierTarget("mesh", "eye_l")
    private val hairTarget = ModifierTarget("mesh", "hair_front")

    private fun noopPlugin() = ModifierAlgorithmPlugin { rig, _, _ -> rig }

    @Test
    fun rebindParameterInConfigUpdatesPhysicsInputWithoutTouchingOutputsOrUnrelatedFields() {
        val config = buildJsonObject {
            put("id", "phys_hair")
            put("name", "ParamAngleX")
            putJsonArray("inputs") {
                addJsonObject {
                    put("parameter", "ParamAngleX")
                    put("weight", 60.0)
                    put("type", "x")
                    put("reflect", false)
                }
                addJsonObject {
                    put("parameter", "ParamBodyAngleX")
                    put("weight", 40.0)
                    put("type", "x")
                    put("reflect", false)
                }
            }
            putJsonArray("outputs") {
                addJsonObject {
                    put("parameter", "ParamAngleX")
                    put("vertex", 1)
                    put("scale", 2.0)
                    put("weight", 100.0)
                    put("type", "angle")
                    put("reflect", false)
                }
            }
            putJsonArray("segments") {
                addJsonObject {
                    put("length", 10.0)
                    put("mobility", 0.9)
                    put("delay", 0.9)
                    put("acceleration", 1.2)
                }
            }
        }

        assertTrue(ModifierController.canRebindParameterInConfig(config, "ParamAngleX"))
        assertFalse(ModifierController.canRebindParameterInConfig(config, "ParamUnknown"))
        assertEquals(setOf("ParamBodyAngleX"), ModifierController.conflictingRebindParameters(config, "ParamAngleX"))

        val updated = assertNotNull(ModifierController.rebindParameterInConfig(config, "ParamAngleX", "ParamAngleZ"))
        assertEquals("ParamAngleZ", updated.getValue("inputs").jsonArray[0].jsonObject.getValue("parameter").jsonPrimitive.content)
        assertEquals(60.0, updated.getValue("inputs").jsonArray[0].jsonObject.getValue("weight").jsonPrimitive.double)
        assertEquals("ParamBodyAngleX", updated.getValue("inputs").jsonArray[1].jsonObject.getValue("parameter").jsonPrimitive.content)
        // Outputs and unrelated name field must remain untouched.
        assertEquals("ParamAngleX", updated.getValue("outputs").jsonArray[0].jsonObject.getValue("parameter").jsonPrimitive.content)
        assertEquals("ParamAngleX", updated.getValue("name").jsonPrimitive.content)
        assertEquals(config["segments"], updated["segments"])

        // Rejects duplicate input parameter collision.
        assertNull(ModifierController.rebindParameterInConfig(config, "ParamAngleX", "ParamBodyAngleX"))
        // Rejects no-op rebinding.
        assertNull(ModifierController.rebindParameterInConfig(config, "ParamAngleX", "ParamAngleX"))
    }

    @Test
    fun rebindParameterInConfigUpdatesSimulationInputsAndCompanionFieldsSafely() {
        val config = buildJsonObject {
            put("id", "sim_hair")
            put("name", "Front Hair Sim")
            put("kind", "hair")
            putJsonArray("targets") { add("hair_front") }
            putJsonArray("inputs") {
                addJsonObject {
                    put("parameter", "ParamAngleX")
                    put("weight", 100.0)
                    put("type", "x")
                    put("reflect", false)
                }
            }
            putJsonArray("static_inputs") { add("ParamAngleY") }
            putJsonArray("force_inputs") { add("ParamAngleX") }
            putJsonObject("input_ranges") {
                putJsonArray("ParamAngleX") { add(-30.0); add(30.0) }
            }
            putJsonObject("output_names") {
                put("ParamAngleX", "Untouched Output Name")
            }
        }

        val updatedInput = assertNotNull(ModifierController.rebindParameterInConfig(config, "ParamAngleX", "ParamAngleZ"))
        assertEquals("ParamAngleZ", updatedInput.getValue("inputs").jsonArray[0].jsonObject.getValue("parameter").jsonPrimitive.content)
        assertEquals(listOf("ParamAngleZ"), updatedInput.getValue("force_inputs").jsonArray.map { it.jsonPrimitive.content })
        assertTrue("ParamAngleZ" in updatedInput.getValue("input_ranges").jsonObject)
        assertFalse("ParamAngleX" in updatedInput.getValue("input_ranges").jsonObject)
        assertEquals(listOf("ParamAngleY"), updatedInput.getValue("static_inputs").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(config["output_names"], updatedInput["output_names"])

        val updatedStatic = assertNotNull(ModifierController.rebindParameterInConfig(config, "ParamAngleY", "ParamBodyAngleY"))
        assertEquals(listOf("ParamBodyAngleY"), updatedStatic.getValue("static_inputs").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("ParamAngleX", updatedStatic.getValue("inputs").jsonArray[0].jsonObject.getValue("parameter").jsonPrimitive.content)
    }

    @Test
    fun rebindParameterInConfigUpdatesMotionCurvesAndSwingMotions() {
        val motionConfig = buildJsonObject {
            put("id", "motion_1")
            put("name", "Idle")
            put("duration", 2.0)
            put("fps", 30.0)
            putJsonArray("curves") {
                addJsonObject {
                    put("parameter", "ParamBreath")
                    putJsonArray("keys") {
                        addJsonObject { put("time", 0.0); put("value", 0.0) }
                        addJsonObject { put("time", 2.0); put("value", 1.0) }
                    }
                }
                addJsonObject {
                    put("parameter", "ParamAngleX")
                    putJsonArray("keys") {
                        addJsonObject { put("time", 0.0); put("value", 0.0) }
                    }
                }
            }
            putJsonObject("captured_ranges") {
                putJsonObject("ParamBreath") { put("min", 0.0); put("max", 1.0) }
            }
            putJsonObject("parameter_roles") {
                putJsonArray("Body") { add("ParamBreath"); add("ParamAngleX") }
            }
        }

        val reboundMotion = assertNotNull(ModifierController.rebindParameterInConfig(motionConfig, "ParamBreath", "ParamAngleZ"))
        assertEquals("ParamAngleZ", reboundMotion.getValue("curves").jsonArray[0].jsonObject.getValue("parameter").jsonPrimitive.content)
        assertTrue("ParamAngleZ" in reboundMotion.getValue("captured_ranges").jsonObject)
        assertFalse("ParamBreath" in reboundMotion.getValue("captured_ranges").jsonObject)
        assertEquals(
            listOf("ParamAngleZ", "ParamAngleX"),
            reboundMotion.getValue("parameter_roles").jsonObject.getValue("Body").jsonArray.map { it.jsonPrimitive.content },
        )
        assertNull(ModifierController.rebindParameterInConfig(motionConfig, "ParamBreath", "ParamAngleX"))

        val swingConfig = buildJsonObject {
            put("id", "sw1")
            put("name", "Hair Swing")
            putJsonArray("targets") { add("hair_front") }
            putJsonArray("motions") {
                addJsonObject {
                    put("kind", "lateral")
                    putJsonArray("parameters") { add("ParamCustomX"); add("ParamCustomX2") }
                }
            }
        }
        val reboundSwing = assertNotNull(ModifierController.rebindParameterInConfig(swingConfig, "ParamCustomX", "ParamAngleX"))
        assertEquals(
            listOf("ParamAngleX", "ParamCustomX2"),
            reboundSwing.getValue("motions").jsonArray[0].jsonObject.getValue("parameters").jsonArray.map { it.jsonPrimitive.content },
        )
        assertNull(ModifierController.rebindParameterInConfig(swingConfig, "ParamCustomX", "ParamCustomX2"))
    }

    @Test
    fun rebindParameterInConfigSupportsPluginParameterFieldsWithoutMutatingUnrelatedKeys() {
        val pluginConfig = buildJsonObject {
            put("name", "ParamAngleX")
            put("scaffold", "m1")
            put("driver", "ParamAngleX")
            put("strength", 0.75)
            putJsonObject("parameters") {
                put("primary", "ParamAngleX")
                put("secondary", "ParamAngleY")
            }
            putJsonArray("inputParameters") {
                add("ParamAngleX")
                add("ParamAngleY")
            }
        }

        assertTrue(ModifierController.canRebindParameterInConfig(pluginConfig, "ParamAngleX"))
        val updated = assertNotNull(ModifierController.rebindParameterInConfig(pluginConfig, "ParamAngleX", "ParamAngleZ"))
        assertEquals("ParamAngleZ", updated.getValue("driver").jsonPrimitive.content)
        assertEquals("ParamAngleZ", updated.getValue("parameters").jsonObject.getValue("primary").jsonPrimitive.content)
        assertEquals("ParamAngleY", updated.getValue("parameters").jsonObject.getValue("secondary").jsonPrimitive.content)
        assertEquals(listOf("ParamAngleZ", "ParamAngleY"), updated.getValue("inputParameters").jsonArray.map { it.jsonPrimitive.content })
        // Unrelated keys remain untouched even if their string value matched oldParamId.
        assertEquals("ParamAngleX", updated.getValue("name").jsonPrimitive.content)
        assertEquals("m1", updated.getValue("scaffold").jsonPrimitive.content)
        assertEquals(0.75, updated.getValue("strength").jsonPrimitive.double)

        // Derived/read-only config with no matching parameter slot returns false/null.
        val readOnlyConfig = buildJsonObject {
            put("scaffold", "m-scaffold")
            put("base", "m-eye")
            put("strength", 1.0)
        }
        assertFalse(ModifierController.canRebindParameterInConfig(readOnlyConfig, "ParamEyeLOpen"))
        assertNull(ModifierController.rebindParameterInConfig(readOnlyConfig, "ParamEyeLOpen", "ParamEyeROpen"))
    }

    @Test
    fun rebindParameterInputSubmitsModifierUpdateAndValidatesAgainstWorkspaceModifierEdits() = runBlocking {
        val project = SyntheticProject(temp.resolve("rebind-param"), 1, 64, 1)
        val baseDoc = project.tree.head().snapshot
        val baseModel = WorkspacePreviewBuilder().build(baseDoc)
        val meshId = baseModel.rig.puppet.drawables.single().id.raw
        val paramIds = baseModel.rig.puppet.parameters.map { it.id.raw }
        assertTrue(paramIds.size >= 2, "SyntheticProject should provide at least 2 parameters")
        val oldParam = paramIds[0]
        val newParam = paramIds[1]

        val motionConfig = MotionClips.toJson(
            MotionClip(
                id = "clip_1",
                name = "Test Clip",
                duration = 1f,
                fps = 30f,
                curves = listOf(
                    MotionCurve(
                        parameterId = oldParam,
                        keys = listOf(MotionKey(0f, 0f), MotionKey(1f, 0f)),
                    ),
                ),
            ),
        )
        val instance = RigModifierInstance(
            id = "m-motion",
            type = "motion",
            version = 1,
            targets = listOf(ModifierTarget("mesh", meshId)),
            config = motionConfig,
            plugin = BuiltinModifierPlugins.reference("motion", 1),
        )
        val stack = RigModifierStack(listOf(instance))
        val docWithStack = baseDoc.copy(rigEdits = baseDoc.rigEdits.copy(modifierStack = stack.toJson()))

        val submitted = mutableListOf<WorkspaceDocumentOperation>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = ModifierController(
                state = { PSD2LiveState() },
                readPort = { null },
                stateToken = { "tok-1" },
                selectedObjectTargets = { emptyList() },
                scope = scope,
                submit = { _, _, ops, done ->
                    submitted += ops
                    done(null)
                },
                reportError = {},
            )
            // No-op for non-rebindable parameter should not submit anything.
            var completedNoop = false
            controller.rebindParameterInput(instance, "ParamDoesNotExist", newParam) { completedNoop = true }
            assertTrue(completedNoop)
            assertTrue(submitted.isEmpty())

            // Build request and apply through WorkspaceModifierEdits to verify schema & pipeline acceptance.
            val request = assertNotNull(ModifierController.buildParameterRebindRequest(instance, oldParam, newParam))
            assertEquals("m-motion", request.getValue("id").jsonPrimitive.content)
            assertEquals("motion", request.getValue("type").jsonPrimitive.content)
            assertNotNull(request["plugin"])

            val updatedDoc = WorkspaceModifierEdits.apply(
                WorkspaceDocumentOperation("modifier_update", request),
                docWithStack,
                baseModel,
            )
            val updatedStack = RigModifierStack.fromJson(requireNotNull(updatedDoc.rigEdits.modifierStack))
            val reboundParam = updatedStack.instances.single().config
                .getValue("curves").jsonArray.single().jsonObject
                .getValue("parameter").jsonPrimitive.content
            assertEquals(newParam, reboundParam)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun orderHierarchyIndentsHostAddonsOnlyUnderActiveUpstreamHosts() {
        val scaffoldDef = RigModifierDefinition("rig.scaffold", 1, provides = setOf("rig.scaffold"), plugin = noopPlugin())
        val eyeDef = RigModifierDefinition("eye/fitted", 1, exclusiveFamily = "base:eye", requires = setOf("rig.scaffold"), provides = setOf("eye/fitted"), providers = RigLegacyBindings::providers, plugin = noopPlugin())
        val smileDef = RigModifierDefinition("eye.smile", 1, requires = setOf("rig.scaffold", "eye/fitted"), providers = RigLegacyBindings::providers, plugin = noopPlugin())
        val scaffoldOnlyAddonDef = RigModifierDefinition("custom/scaffold-addon", 1, requires = setOf("rig.scaffold"), plugin = noopPlugin())
        val swingDef = RigModifierDefinition("swing", 1, plugin = noopPlugin())
        val registry = RigModifierRegistry(listOf(scaffoldDef, eyeDef, smileDef, scaffoldOnlyAddonDef, swingDef))

        val normalStack = RigModifierStack(
            listOf(
                RigModifierInstance("m-scaffold", "rig.scaffold", 1, listOf(eyeTarget, hairTarget)),
                RigModifierInstance("m-eye", "eye/fitted", 1, listOf(eyeTarget), config = buildJsonObject { put("scaffold", "m-scaffold") }),
                RigModifierInstance("m-smile", "eye.smile", 1, listOf(eyeTarget), config = buildJsonObject {
                    put("scaffold", "m-scaffold")
                    put("base", "m-eye")
                }),
                RigModifierInstance("m-addon", "custom/scaffold-addon", 1, listOf(eyeTarget)),
                RigModifierInstance("m-swing", "swing", 1, listOf(hairTarget)),
                RigModifierInstance("m-manual", ModifierAuthorEdits.TYPE, 1, listOf(hairTarget)),
            ),
        )

        val normalHierarchy = ModifierOrderHierarchy.compute(normalStack, registry)
        assertEquals(ModifierRole.SCAFFOLD_AND_HOST, normalHierarchy.getValue("m-scaffold").role)
        assertFalse(normalHierarchy.getValue("m-scaffold").indentedUnderHost)
        assertNull(normalHierarchy.getValue("m-scaffold").activeUpstreamHostId)

        assertEquals(ModifierRole.SCAFFOLD_AND_HOST, normalHierarchy.getValue("m-eye").role)
        assertFalse(normalHierarchy.getValue("m-eye").indentedUnderHost)

        val smileMeta = normalHierarchy.getValue("m-smile")
        assertEquals(ModifierRole.HOST_ADDON, smileMeta.role)
        assertTrue(smileMeta.indentedUnderHost)
        assertEquals("m-eye", smileMeta.activeUpstreamHostId)

        val scaffoldAddonMeta = normalHierarchy.getValue("m-addon")
        assertEquals(ModifierRole.HOST_ADDON, scaffoldAddonMeta.role)
        assertTrue(scaffoldAddonMeta.indentedUnderHost)
        assertEquals("m-scaffold", scaffoldAddonMeta.activeUpstreamHostId)

        val swingMeta = normalHierarchy.getValue("m-swing")
        assertEquals(ModifierRole.EFFECT_MODIFIER, swingMeta.role)
        assertFalse(swingMeta.indentedUnderHost)
        assertNull(swingMeta.activeUpstreamHostId)

        val manualMeta = normalHierarchy.getValue("m-manual")
        assertEquals(ModifierRole.EFFECT_MODIFIER, manualMeta.role)
        assertFalse(manualMeta.indentedUnderHost)

        // When the upstream host is disabled or ordered after the add-on, add-on must NOT falsely indent.
        val disabledHostStack = RigModifierStack(
            listOf(
                RigModifierInstance("m-scaffold", "rig.scaffold", 1, listOf(eyeTarget)),
                RigModifierInstance("m-eye", "eye/fitted", 1, listOf(eyeTarget), enabled = false, config = buildJsonObject { put("scaffold", "m-scaffold") }),
                RigModifierInstance("m-smile", "eye.smile", 1, listOf(eyeTarget), config = buildJsonObject {
                    put("scaffold", "m-scaffold")
                    put("base", "m-eye")
                }),
            ),
        )
        val disabledHierarchy = ModifierOrderHierarchy.compute(disabledHostStack, registry)
        assertEquals(ModifierRole.HOST_ADDON, disabledHierarchy.getValue("m-smile").role)
        assertFalse(disabledHierarchy.getValue("m-smile").indentedUnderHost)
        assertNull(disabledHierarchy.getValue("m-smile").activeUpstreamHostId)

        val invertedStack = RigModifierStack(
            listOf(
                RigModifierInstance("m-scaffold", "rig.scaffold", 1, listOf(eyeTarget)),
                RigModifierInstance("m-smile", "eye.smile", 1, listOf(eyeTarget), config = buildJsonObject {
                    put("scaffold", "m-scaffold")
                    put("base", "m-eye")
                }),
                RigModifierInstance("m-eye", "eye/fitted", 1, listOf(eyeTarget), config = buildJsonObject { put("scaffold", "m-scaffold") }),
            ),
        )
        val invertedHierarchy = ModifierOrderHierarchy.compute(invertedStack, registry)
        assertFalse(invertedHierarchy.getValue("m-smile").indentedUnderHost)
        assertNull(invertedHierarchy.getValue("m-smile").activeUpstreamHostId)
    }
}
