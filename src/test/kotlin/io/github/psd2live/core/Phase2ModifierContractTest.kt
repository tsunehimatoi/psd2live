/**
 * Verifies modifier taxonomy, dependency relation and move validation, diagnostics and
 * one-click fixes, apply-plan schema compliance, and override pruning.
 */
package io.github.psd2live.core

import io.github.psd2live.application.WorkspaceModifierEdits
import io.github.psd2live.application.WorkspaceModifierSchemas
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.validateOperationSchema
import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.model.*
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.ui.state.ModifierController
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class Phase2ModifierContractTest {
    @TempDir lateinit var temp: Path
    private val eyeTarget = ModifierTarget("mesh", "eye_l")
    private val hairTarget = ModifierTarget("mesh", "hair_front")

    private fun noopPlugin() = ModifierAlgorithmPlugin { rig, _, _ -> rig }

    @Test
    fun taxonomyClassifiesBuiltinsIntoHostAddonAndEffect() {
        val registry = RigModifierAlgorithms.registry
        assertEquals(ModifierRole.SCAFFOLD_AND_HOST, registry.defaultDefinition("rig.scaffold")?.role)
        for (host in listOf("eye", "brow", "mouth", "face", "body", "hair", "eye/fitted", "mouth/fitted", "skeleton.skin")) {
            val def = registry.defaultDefinition(host) ?: continue
            assertEquals(ModifierRole.SCAFFOLD_AND_HOST, def.role, "Expected SCAFFOLD_AND_HOST for $host")
        }
        for (addon in listOf("eye.smile", "eye.wide", "brow.shape", "brow.lid-coupling", "brow.spring", "mouth.vowel")) {
            val def = registry.defaultDefinition(addon)
            assertNotNull(def, "Missing builtin addon definition $addon")
            assertEquals(ModifierRole.HOST_ADDON, def.role, "Expected HOST_ADDON for $addon")
        }
        for (effect in listOf("physics", "simulation", "swing", "motion", "geometry.bend", "shadow.world", "shadow.cast", "shadow.form")) {
            val def = registry.defaultDefinition(effect)
            assertNotNull(def, "Missing builtin effect definition $effect")
            assertEquals(ModifierRole.EFFECT_MODIFIER, def.role, "Expected EFFECT_MODIFIER for $effect")
        }
        val authorInst = RigModifierInstance("adj-1", ModifierAuthorEdits.TYPE, 1, listOf(eyeTarget))
        assertEquals(ModifierRole.EFFECT_MODIFIER, ModifierRole.forInstance(authorInst))
    }

    @Test
    fun relationsAndMoveValidationEnforceDependencyEdgesWhileAllowingFreeEffectOrder() {
        val scaffoldDef = RigModifierDefinition("rig.scaffold", 1, provides = setOf("rig.scaffold"), plugin = noopPlugin())
        val eyeDef = RigModifierDefinition("eye/fitted", 1, exclusiveFamily = "eye.base", requires = setOf("rig.scaffold"), provides = setOf("eye.base"), plugin = noopPlugin())
        val smileDef = RigModifierDefinition("eye.smile", 1, requires = setOf("rig.scaffold", "eye.base"), plugin = noopPlugin())
        val bendDef = RigModifierDefinition("geometry.bend", 1, plugin = noopPlugin())
        val swingDef = RigModifierDefinition("swing", 1, plugin = noopPlugin())
        val registry = RigModifierRegistry(listOf(scaffoldDef, eyeDef, smileDef, bendDef, swingDef))

        val stack = RigModifierStack(
            listOf(
                RigModifierInstance("m-scaffold", "rig.scaffold", 1, listOf(eyeTarget, hairTarget)),
                RigModifierInstance("m-eye", "eye/fitted", 1, listOf(eyeTarget), config = buildJsonObject { put("scaffold", "m-scaffold") }),
                RigModifierInstance("m-smile", "eye.smile", 1, listOf(eyeTarget), config = buildJsonObject {
                    put("scaffold", "m-scaffold")
                    put("base", "m-eye")
                }),
                RigModifierInstance("m-bend", "geometry.bend", 1, listOf(hairTarget)),
                RigModifierInstance("m-swing", "swing", 1, listOf(hairTarget)),
            ),
        )
        val reports = stack.instances.associate { inst ->
            inst.id to buildJsonObject {
                put("id", inst.id)
                put("status", "active")
                putJsonArray("contributions") {
                    if (inst.id == "m-eye") {
                        addJsonObject {
                            put("kind", "parameter")
                            put("id", "ParamEyeLOpen")
                            put("change", "added")
                        }
                    }
                }
                putJsonArray("owned_keyforms") {
                    if (inst.id == "m-smile") {
                        addJsonObject {
                            put("kind", "warp")
                            put("id", "DeformEyeSmileL")
                            put("parameter", "ParamEyeLSmile")
                        }
                    }
                }
            }
        }

        val eyeContract = ModifierContractAnalysis.inspect(stack, "m-eye", reports, registry)
        assertNotNull(eyeContract)
        assertEquals(ModifierRole.SCAFFOLD_AND_HOST, eyeContract.role)
        assertEquals(setOf("m-scaffold"), eyeContract.relations.upstreamProviders)
        assertEquals(setOf("m-smile"), eyeContract.relations.downstreamConsumers)
        assertTrue(eyeContract.inputs.usesLandmarks)
        assertEquals(1, eyeContract.outputs.parameters.size)

        val smileContract = ModifierContractAnalysis.inspect(stack, "m-smile", reports, registry)
        assertNotNull(smileContract)
        assertEquals(ModifierRole.HOST_ADDON, smileContract.role)
        assertEquals(setOf("m-scaffold", "m-eye"), smileContract.relations.upstreamProviders)
        assertEquals(1, smileContract.outputs.ownedKeyformsCount)

        // Illegal move: consumer before provider
        val beforeProvider = ModifierContractAnalysis.validateMove(stack, "m-smile", 1, reports, registry)
        assertNotNull(beforeProvider)
        assertEquals(ModifierMoveViolationKind.CONSUMER_BEFORE_PROVIDER, beforeProvider.kind)
        assertEquals("m-eye", beforeProvider.relatedId)

        // Illegal move: provider after consumer
        val afterConsumer = ModifierContractAnalysis.validateMove(stack, "m-eye", 2, reports, registry)
        assertNotNull(afterConsumer)
        assertEquals(ModifierMoveViolationKind.PROVIDER_AFTER_CONSUMER, afterConsumer.kind)
        assertEquals("m-smile", afterConsumer.relatedId)

        // Legal move: free effect modifiers can reorder freely
        assertNull(ModifierContractAnalysis.validateMove(stack, "m-swing", 3, reports, registry))
        assertNull(ModifierContractAnalysis.validateMove(stack, "m-bend", 4, reports, registry))
    }

    @Test
    fun diagnosticsProduceOneClickFixesAndSanitizeRawExceptions() {
        val scaffoldDef = RigModifierDefinition("rig.scaffold", 1, provides = setOf("rig.scaffold"), plugin = noopPlugin())
        val eyeDef = RigModifierDefinition("eye/fitted", 1, exclusiveFamily = "base:eye", requires = setOf("rig.scaffold"), provides = setOf("eye/legacy"), providers = RigLegacyBindings::providers, plugin = noopPlugin())
        val smileDef = RigModifierDefinition("eye.smile", 1, requires = setOf("rig.scaffold", "eye/fitted"), providers = RigLegacyBindings::providers, plugin = noopPlugin())
        val registry = RigModifierRegistry(listOf(scaffoldDef, eyeDef, smileDef))

        // Case 1: Inverted order + disabled upstream
        val invertedStack = RigModifierStack(
            listOf(
                RigModifierInstance("m-scaffold", "rig.scaffold", 1, listOf(eyeTarget)),
                RigModifierInstance("m-smile", "eye.smile", 1, listOf(eyeTarget), config = buildJsonObject {
                    put("scaffold", "m-scaffold")
                    put("base", "m-eye")
                }),
                RigModifierInstance("m-eye", "eye/fitted", 1, listOf(eyeTarget), enabled = false, config = buildJsonObject {
                    put("scaffold", "m-scaffold")
                }),
            ),
        )
        val invertedReports = invertedStack.instances.associate { inst ->
            inst.id to buildJsonObject {
                put("id", inst.id)
                put("status", if (inst.id == "m-smile") "missing_dependency" else if (inst.enabled) "active" else "disabled")
                if (inst.id == "m-smile") {
                    putJsonArray("missing_dependencies") { add("eye/fitted") }
                }
            }
        }
        val invertedSnap = ModifierContractAnalysis.inspect(invertedStack, "m-smile", invertedReports, registry)
        assertNotNull(invertedSnap)
        val invertedDiag = invertedSnap.diagnostics.firstOrNull { it.kind == ModifierDiagnosticKind.INVERTED_ORDER }
        assertNotNull(invertedDiag)
        val enableFix = invertedDiag.fixes.filterIsInstance<ModifierFixAction.EnableUpstream>().single()
        assertEquals(listOf("m-eye"), enableFix.providerIds)
        assertEquals("m-smile", enableFix.moveInstanceId)
        assertEquals(2, enableFix.moveDestinationIndex)
        val reordered = invertedStack.move(enableFix.moveInstanceId!!, enableFix.moveDestinationIndex!!)
        assertEquals(listOf("m-scaffold", "m-eye", "m-smile"), reordered.instances.map { it.id })

        // Case 1b: Properly ordered but disabled upstream -> DISABLED_UPSTREAM diagnostic
        val disabledSnap = ModifierContractAnalysis.inspect(reordered, "m-smile", invertedReports, registry)
        assertNotNull(disabledSnap)
        val disabledDiag = disabledSnap.diagnostics.firstOrNull { it.kind == ModifierDiagnosticKind.DISABLED_UPSTREAM }
        assertNotNull(disabledDiag)
        val enableOnlyFix = disabledDiag.fixes.filterIsInstance<ModifierFixAction.EnableUpstream>().single()
        assertEquals(listOf("m-eye"), enableOnlyFix.providerIds)
        assertNull(enableOnlyFix.moveInstanceId)

        // Case 2: Stale provider binding + orphaned override, plus clean runtime failure with raw Kotlin exception
        val staleStack = RigModifierStack(
            instances = listOf(
                RigModifierInstance("m-scaffold", "rig.scaffold", 1, listOf(eyeTarget)),
                RigModifierInstance("m-eye-new", "eye/fitted", 1, listOf(eyeTarget), config = buildJsonObject {
                    put("scaffold", "m-scaffold")
                }),
                RigModifierInstance("m-smile", "eye.smile", 1, listOf(eyeTarget), config = buildJsonObject {
                    put("scaffold", "m-scaffold")
                    put("base", "m-eye-deleted")
                }),
            ),
            overrides = mapOf(
                "m-smile" to listOf(
                    buildJsonObject {
                        put("op", "delete")
                        put("generator", "modifier:m-smile")
                        put("target", "mesh:eye_l")
                        put("parameter", "ParamEyeLSmile")
                    },
                ),
            ),
        )
        val staleReports = mapOf(
            "m-eye-new" to buildJsonObject {
                put("id", "m-eye-new")
                put("status", "failed")
                put("error", "java.lang.IllegalArgumentException: Mesh vertex count mismatch\n\tat io.github.psd2live.core.Foo.bar(Foo.kt:42)")
            },
            "m-smile" to buildJsonObject {
                put("id", "m-smile")
                put("status", "missing_dependency")
                putJsonArray("missing_dependencies") { add("eye/fitted") }
                putJsonArray("override_issues") {
                    addJsonObject {
                        put("kind", "orphaned")
                        put("target", "mesh:eye_l")
                        putJsonObject("key") {}
                        put("points", 4)
                        put("total", 4)
                    }
                }
            },
        )
        val staleSnap = ModifierContractAnalysis.inspect(staleStack, "m-smile", staleReports, registry)
        assertNotNull(staleSnap)
        val rebindFix = staleSnap.diagnostics
            .first { it.kind == ModifierDiagnosticKind.STALE_PROVIDER_BINDING }
            .fixes.filterIsInstance<ModifierFixAction.RebindProviders>()
            .single()
        assertEquals("m-eye-new", rebindFix.updatedConfig.getValue("base").jsonPrimitive.content)

        val pruneFix = staleSnap.diagnostics
            .first { it.kind == ModifierDiagnosticKind.ORPHANED_OVERRIDES }
            .fixes.filterIsInstance<ModifierFixAction.PruneOrphanedOverrides>()
            .single()
        assertEquals(1, pruneFix.orphanedCount)

        val failedSnap = ModifierContractAnalysis.inspect(staleStack, "m-eye-new", staleReports, registry)
        assertNotNull(failedSnap)
        val failedDiag = failedSnap.diagnostics.first { it.kind == ModifierDiagnosticKind.EVALUATION_FAILED }
        assertEquals("Mesh vertex count mismatch", failedDiag.sanitizedDetail)
        assertFalse(failedDiag.sanitizedDetail.orEmpty().contains("java.lang."))
        assertFalse(failedDiag.sanitizedDetail.orEmpty().contains("Foo.kt"))
    }

    @Test
    fun applyPlanEmitsConsumedRolesAndRetiredPluginsAndValidatesSchema() {
        val extPluginA = ModifierPluginReference("com.example.cloth", "1.2.0", "sha256:aaaa")
        val extPluginB = ModifierPluginReference("com.example.sparkle", "0.9.0", "sha256:bbbb")
        val defA = RigModifierDefinition("com.example/cloth", 1, plugin = noopPlugin(), pluginReference = extPluginA)
        val defB = RigModifierDefinition("com.example/sparkle", 1, plugin = noopPlugin(), pluginReference = extPluginB)
        val registry = RigModifierRegistry(listOf(defA, defB))

        val stack = RigModifierStack(
            listOf(
                RigModifierInstance("m1", "com.example/cloth", 1, listOf(hairTarget), plugin = extPluginA),
                RigModifierInstance("m2", "com.example/sparkle", 1, listOf(hairTarget), plugin = extPluginB),
                RigModifierInstance("m3", "com.example/sparkle", 1, listOf(eyeTarget), plugin = extPluginB),
            ),
        )
        val reports = stack.instances.associate { inst ->
            inst.id to buildJsonObject {
                put("status", "active")
                putJsonArray("override_issues") {}
            }
        }
        val plan = ModifierApplyPlan.prepare(stack, "m2", reports, registry, scope = "prefix")
        val consumedEntries = plan.getValue("consumed_entries").jsonArray.map { it.jsonObject }
        assertEquals(listOf("m1", "m2"), consumedEntries.map { it.getValue("id").jsonPrimitive.content })
        assertTrue(consumedEntries.all { it.getValue("role").jsonPrimitive.content == ModifierRole.EFFECT_MODIFIER.wire })

        val retired = plan.getValue("retired_plugins").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("com.example.cloth@1.2.0"), retired)

        val response = JsonObject(
            plan + buildJsonObject {
                put("state", "s1")
                put("project_id", "proj")
                put("history_node_id", "head")
                put("revision", "rev1")
            },
        )
        validateOperationSchema(response, WorkspaceModifierSchemas.applyPlan, "result")
    }

    @Test
    fun filterValidOverridesDropsOrphanedCommandsAndRetainsValidOnes() {
        val ir = RigIR(
            Canvas(100f, 100f),
            emptyList(),
            parts = listOf(Part("part_ok", "Part OK", emptyList())),
        )
        val instance = RigModifierInstance("m1", "eye/fitted", 1, listOf(ModifierTarget("part", "part_ok")))

        val validRename = buildJsonObject {
            put("op", "structure")
            put("generator", "modifier:m1")
            putJsonArray("edits") {
                addJsonObject {
                    put("kind", "part")
                    put("action", "rename")
                    put("id", "part_ok")
                    put("name", "Part Renamed")
                }
            }
        }
        val orphanedStructureUpdate = buildJsonObject {
            put("op", "structure")
            put("generator", "modifier:m1")
            putJsonArray("edits") {
                addJsonObject {
                    put("kind", "part")
                    put("action", "rename")
                    put("id", "part_deleted")
                    put("name", "Orphaned")
                }
            }
        }
        val orphanedDeleteKey = buildJsonObject {
            put("op", "delete")
            put("generator", "modifier:m1")
            put("target", "part:non_existent_part")
            put("parameter", "ParamMissing")
            put("value", 1.0f)
        }

        val filtered = RigModifierAlgorithms.filterValidOverrides(
            rig = ir,
            instance = instance,
            commands = listOf(validRename, orphanedStructureUpdate, orphanedDeleteKey),
        )
        assertEquals(listOf(validRename), filtered)
    }

    @Test
    fun enableAndReorderFixBatchAppliesCleanlyThroughWorkspaceModifierEdits() = runBlocking {
        val project = SyntheticProject(temp.resolve("fix-batch"), 1, 64, 1)
        val baseDoc = project.tree.head().snapshot
        val baseModel = WorkspacePreviewBuilder().build(baseDoc)
        val meshId = baseModel.rig.puppet.drawables.single().id.raw
        val target = ModifierTarget("mesh", meshId)

        val invertedStack = RigModifierStack(
            listOf(
                RigModifierInstance("m-scaffold", "rig.scaffold", 1, listOf(target)),
                RigModifierInstance(
                    "m-smile",
                    "eye.smile",
                    1,
                    listOf(target),
                    config = buildJsonObject {
                        put("scaffold", "m-scaffold")
                        put("base", "m-eye")
                    },
                ),
                RigModifierInstance(
                    "m-eye",
                    "eye/fitted",
                    1,
                    listOf(target),
                    enabled = false,
                    config = buildJsonObject {
                        put("scaffold", "m-scaffold")
                    },
                ),
            ),
        )
        val invertedReports = mapOf(
            "m-scaffold" to buildJsonObject { put("id", "m-scaffold"); put("status", "active") },
            "m-smile" to buildJsonObject {
                put("id", "m-smile")
                put("status", "missing_dependency")
                putJsonArray("missing_dependencies") { add("eye/fitted") }
            },
            "m-eye" to buildJsonObject { put("id", "m-eye"); put("status", "disabled") },
        )
        val snap = assertNotNull(ModifierContractAnalysis.inspect(invertedStack, "m-smile", invertedReports))
        val fix = snap.diagnostics
            .first { it.kind == ModifierDiagnosticKind.INVERTED_ORDER }
            .fixes.filterIsInstance<ModifierFixAction.EnableUpstream>()
            .single()

        val ops = ModifierController.buildModifierFixOperations(fix, invertedStack)
        assertEquals(listOf("modifier_move", "modifier_enable"), ops.map { it.operation })

        var doc = baseDoc.copy(rigEdits = baseDoc.rigEdits.copy(modifierStack = invertedStack.toJson()))
        for (op in ops) {
            doc = WorkspaceModifierEdits.apply(op, doc, baseModel)
        }
        val fixedStack = RigModifierStack.fromJson(requireNotNull(doc.rigEdits.modifierStack))
        assertEquals(listOf("m-scaffold", "m-eye", "m-smile"), fixedStack.instances.map { it.id })
        assertTrue(fixedStack.instances.all { it.enabled })
    }

    @Test
    fun parameterUpstreamLinkSurvivesDownstreamParameterModification() {
        val m1Def = RigModifierDefinition("custom/source", 1, plugin = noopPlugin())
        val swingDef = RigModifierDefinition("swing", 1, plugin = noopPlugin())
        val m3Def = RigModifierDefinition("custom/post", 1, plugin = noopPlugin())
        val registry = RigModifierRegistry(listOf(m1Def, swingDef, m3Def))

        val swingConfig = buildJsonObject {
            put("id", "sw1")
            put("name", "Hair Swing")
            putJsonArray("targets") { add("hair_front") }
            putJsonArray("motions") {
                addJsonObject {
                    put("kind", "lateral")
                    putJsonArray("parameters") { add("ParamCustomX") }
                }
            }
        }
        val stack = RigModifierStack(
            listOf(
                RigModifierInstance("m1", "custom/source", 1, listOf(hairTarget)),
                RigModifierInstance("m2", "swing", 1, listOf(hairTarget), config = swingConfig),
                RigModifierInstance("m3", "custom/post", 1, listOf(hairTarget)),
            ),
        )
        val reports = mapOf(
            "m1" to buildJsonObject {
                put("id", "m1")
                put("status", "active")
                putJsonArray("contributions") {
                    addJsonObject {
                        put("kind", "parameter")
                        put("id", "ParamCustomX")
                        put("change", "added")
                    }
                }
            },
            "m2" to buildJsonObject {
                put("id", "m2")
                put("status", "active")
                putJsonArray("contributions") {}
            },
            "m3" to buildJsonObject {
                put("id", "m3")
                put("status", "active")
                putJsonArray("contributions") {
                    addJsonObject {
                        put("kind", "parameter")
                        put("id", "ParamCustomX")
                        put("change", "modified")
                    }
                }
            },
        )

        val m2Contract = assertNotNull(ModifierContractAnalysis.inspect(stack, "m2", reports, registry))
        assertEquals(setOf("m1"), m2Contract.relations.upstreamProviders)
        val paramInput = m2Contract.inputs.inputParameters.single { it.parameterId == "ParamCustomX" }
        assertEquals("m1", paramInput.providerId)

        val m1Contract = assertNotNull(ModifierContractAnalysis.inspect(stack, "m1", reports, registry))
        assertEquals(setOf("m2"), m1Contract.relations.downstreamConsumers)
    }

    @Test
    fun modifierReportResolvesRoleUsingPassedStackAndRegistry() {
        val customAddonPlugin = ModifierPluginReference("com.example.addon", "1.0.0", "sha256:1111")
        val addonDef = RigModifierDefinition(
            type = "com.example/addon",
            version = 1,
            requires = setOf("rig.scaffold"),
            plugin = noopPlugin(),
            pluginReference = customAddonPlugin,
        )
        val registry = RigModifierRegistry(listOf(addonDef))
        val instance = RigModifierInstance("m-addon", "com.example/addon", 1, listOf(eyeTarget), plugin = customAddonPlugin)
        val stack = RigModifierStack(listOf(instance))
        val result = RigModifierResult(
            rig = RigIR(Canvas(100f, 100f), emptyList()),
            entries = listOf(ModifierEvaluation(instance, ModifierStatus.ACTIVE)),
        )

        val report = result.report(stack = stack, registry = registry)
        val roleWire = report.getValue("entries").jsonArray.single().jsonObject.getValue("role").jsonPrimitive.content
        assertEquals(ModifierRole.HOST_ADDON.wire, roleWire)
    }
}
