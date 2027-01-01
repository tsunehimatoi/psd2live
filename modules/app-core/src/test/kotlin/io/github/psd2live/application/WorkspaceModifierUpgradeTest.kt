/** Verifies modifier plugin upgrade detection, strict schemas, atomic single/all upgrades, undo/redo, and freeze behavior. */
package io.github.psd2live.application

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionKey
import io.github.psd2live.algorithms.physics.PhysicsInput
import io.github.psd2live.algorithms.physics.PhysicsOutput
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.project.WorkspaceCreateParameterRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class WorkspaceModifierUpgradeTest {
    @TempDir lateinit var temp: Path

    private class Fixture(
        val runtime: WorkspaceRuntime<RigPreviewModel>,
        val builder: WorkspacePreviewBuilder,
        val target: ModifierTarget,
    ) {
        val commands = WorkspaceDocumentCommands(runtime)
        val now get() = runtime.capture()
        suspend fun edit(operation: String, request: JsonObject): WorkspaceCommit<RigPreviewModel> = now.let {
            commands.execute(it.projectId, it.state, operation, listOf(WorkspaceDocumentOperation(operation, request)), MutationAuthor.USER)
        }
    }

    companion object {
        private val sharedBase: Triple<io.github.psd2live.project.WorkspaceDocument, RigPreviewModel, ModifierTarget> by lazy {
            val root = java.nio.file.Files.createTempDirectory("mod-upgrade-shared-")
            root.toFile().deleteOnExit()
            val source = SyntheticProject(root.resolve("source"), 1, 12, 1).tree.head().snapshot
            val config = PipelineConfig(
                atlasSize = 64,
                meshSpacing = 8,
                rigEdits = RigEditOverlay(
                    modifierStack = RigModifierStack().toJson(),
                ),
            )
            val document = source.copy(settings = WorkspaceSettingsCodec.encode(config), rigEdits = config.rigEdits)
            val model = runBlocking { WorkspacePreviewBuilder().build(document) }
            Triple(document, model, ModifierTarget("mesh", model.rig.puppet.drawables.single().id.raw))
        }
    }

    private suspend fun fixture(): Fixture {
        val (document, model, target) = sharedBase
        val builder = WorkspacePreviewBuilder()
        val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { doc, previous -> builder.build(doc, previous) })
        runtime.install(runtime.state.value.state, "project", document, model)
        return Fixture(runtime, builder, target)
    }

    private fun seedParamsStack(target: ModifierTarget): RigModifierStack {
        val paramCmd = buildJsonObject {
            put("op", "structure")
            put("edits", kotlinx.serialization.json.buildJsonArray {
                for ((id, name) in listOf("ParamInput" to "Input", "ParamOutput" to "Output")) {
                    add(buildJsonObject {
                        put("action", "create"); put("kind", "parameter")
                        put("id", id); put("name", name)
                        put("min", -1f); put("max", 1f); put("default", 0f)
                        put("parameter_kind", "NORMAL"); put("repeat", false)
                    })
                }
            })
        }
        return io.github.psd2live.core.modifier.ModifierAuthorEdits.insert(
            RigModifierStack(),
            listOf(target),
            id = "seed_params",
        ).withOverrides("seed_params", listOf(paramCmd))
    }

    private fun outdatedStack(target: ModifierTarget): Triple<RigModifierStack, ModifierPluginReference, ModifierPluginReference> {
        val latestMotion = requireNotNull(BuiltinModifierPlugins.reference("motion", 1))
        val latestPhysics = requireNotNull(BuiltinModifierPlugins.reference("physics", 1))
        val oldMotion = latestMotion.copy(version = "0.0.1", digest = "a".repeat(64))
        val oldPhysics = latestPhysics.copy(version = "0.0.1", digest = "b".repeat(64))
        val clip = MotionClip(
            id = "m-clip",
            name = "Motion",
            duration = 1f,
            curves = listOf(MotionCurve("ParamInput", listOf(MotionKey(0f, 0f), MotionKey(1f, 1f)))),
        )
        val physics = RigPhysicsEdit(
            id = "p-rule",
            name = "Physics",
            inputs = listOf(PhysicsInput("ParamInput")),
            outputs = listOf(PhysicsOutput("ParamOutput")),
        )
        val stack = seedParamsStack(target)
            .add("motion", 1, listOf(target), MotionClips.toJson(clip), id = "m1", plugin = oldMotion)
            .add("physics", 1, listOf(target), physics.toJson(), id = "m2", plugin = oldPhysics)
        return Triple(stack, latestMotion, latestPhysics)
    }

    @Test
    fun modifierUpgradeSchemasAreStrictAndRegistered() {
        val reqSchema = WorkspaceModifierSchemas.request(WorkspaceModifierUpgrade.OPERATION)
        checkOperationSchema(reqSchema)
        val jobResultSchema = WorkspaceJobResultSchemas.result(WorkspaceModifierUpgrade.OPERATION)
        checkOperationSchema(jobResultSchema)
        val outputSchema = assertNotNull(WorkspaceJobResultSchemas.operationOutput(WorkspaceModifierUpgrade.OPERATION))
        checkOperationSchema(outputSchema)

        validateOperationSchema(
            buildJsonObject {
                put("state", "s1")
                put("instance_id", "m1")
            },
            reqSchema,
        )
        validateOperationSchema(
            buildJsonObject {
                put("state", "s1")
                put("instance_id", "m1")
                put("target_version", "1.0.69")
            },
            reqSchema,
        )
        validateOperationSchema(
            buildJsonObject {
                put("state", "s1")
                put("upgrade_all", true)
            },
            reqSchema,
        )

        // Reject invalid combinations and extra fields
        assertFailsWith<WorkspaceValidationException> {
            validateOperationSchema(buildJsonObject { put("state", "s1") }, reqSchema)
        }
        assertFailsWith<WorkspaceValidationException> {
            validateOperationSchema(
                buildJsonObject {
                    put("state", "s1")
                    put("instance_id", "m1")
                    put("upgrade_all", true)
                },
                reqSchema,
            )
        }
        assertFailsWith<WorkspaceValidationException> {
            validateOperationSchema(
                buildJsonObject {
                    put("state", "s1")
                    put("upgrade_all", false)
                },
                reqSchema,
            )
        }
        assertFailsWith<WorkspaceValidationException> {
            validateOperationSchema(
                buildJsonObject {
                    put("state", "s1")
                    put("instance_id", "m1")
                    put("unknown_field", JsonPrimitive(1))
                },
                reqSchema,
            )
        }
    }

    @Test
    fun singleUpgradeTargetVersionAndNoOpWhenAlreadyLatest(): Unit = runBlocking {
        val f = fixture()
        val (initialStack, latestMotion, latestPhysics) = outdatedStack(f.target)
        val oldMotion = initialStack.instances.first { it.id == "m1" }.plugin!!
        val oldPhysics = initialStack.instances.first { it.id == "m2" }.plugin!!
        val doc = f.now.document.copy(rigEdits = f.now.document.rigEdits.copy(modifierStack = initialStack.toJson()))
        f.runtime.install(f.now.state, "upgrade-single", doc, f.builder.build(doc))

        val detected = WorkspaceModifierUpgrade.detect(initialStack)
        assertEquals(2, detected.size)
        assertEquals(ModifierUpgradeCandidate("m1", "motion", oldMotion, latestMotion), detected[0])
        assertEquals(ModifierUpgradeCandidate("m2", "physics", oldPhysics, latestPhysics), detected[1])

        // Upgrade single instance m1
        val headBefore = f.now.historyHead
        val commit = f.edit(WorkspaceModifierUpgrade.OPERATION, buildJsonObject {
            put("instance_id", "m1")
            put("target_version", latestMotion.version)
        })
        assertTrue(commit.applied)
        assertNotEquals(headBefore, f.now.historyHead)

        val afterSingle = RigModifierStack.fromJson(requireNotNull(f.now.document.rigEdits.modifierStack))
        assertEquals(latestMotion, afterSingle.instances.first { it.id == "m1" }.plugin)
        assertEquals(oldPhysics, afterSingle.instances.first { it.id == "m2" }.plugin)
        assertEquals(
            ModifierStatus.ACTIVE,
            f.now.model.modifierEvaluation?.entries?.firstOrNull { it.instance.id == "m1" }?.status,
        )

        // No-op when m1 is already at latest
        val headAfterSingle = f.now.historyHead
        val noop = f.edit(WorkspaceModifierUpgrade.OPERATION, buildJsonObject {
            put("instance_id", "m1")
        })
        assertFalse(noop.applied)
        assertEquals(headAfterSingle, f.now.historyHead)

        // Unknown target_version fails without modifying document
        assertFailsWith<WorkspaceBatchEditException> {
            f.edit(WorkspaceModifierUpgrade.OPERATION, buildJsonObject {
                put("instance_id", "m2")
                put("target_version", "99.99.99")
            })
        }
        assertEquals(headAfterSingle, f.now.historyHead)
    }

    @Test
    fun upgradeAllIsAtomicAndReversibleViaUndoRedo(): Unit = runBlocking {
        val f = fixture()
        val (initialStack, latestMotion, latestPhysics) = outdatedStack(f.target)
        val oldMotion = initialStack.instances.first { it.id == "m1" }.plugin!!
        val oldPhysics = initialStack.instances.first { it.id == "m2" }.plugin!!
        val doc = f.now.document.copy(rigEdits = f.now.document.rigEdits.copy(modifierStack = initialStack.toJson()))
        f.runtime.install(f.now.state, "upgrade-all", doc, f.builder.build(doc))

        val beforeHead = f.now.historyHead
        val commit = f.edit(WorkspaceModifierUpgrade.OPERATION, buildJsonObject {
            put("upgrade_all", true)
        })
        assertTrue(commit.applied)
        val upgradedHead = f.now.historyHead
        assertNotEquals(beforeHead, upgradedHead)

        val upgradedStack = RigModifierStack.fromJson(requireNotNull(f.now.document.rigEdits.modifierStack))
        assertEquals(latestMotion, upgradedStack.instances.first { it.id == "m1" }.plugin)
        assertEquals(latestPhysics, upgradedStack.instances.first { it.id == "m2" }.plugin)
        assertTrue(WorkspaceModifierUpgrade.detect(upgradedStack).isEmpty())

        // No-op when all instances are already latest
        val noop = f.edit(WorkspaceModifierUpgrade.OPERATION, buildJsonObject {
            put("upgrade_all", true)
        })
        assertFalse(noop.applied)
        assertEquals(upgradedHead, f.now.historyHead)

        // Undo (checkout previous history node) rolls back both instances to their old pinned plugin versions
        f.runtime.checkout(f.now.projectId, f.now.state, beforeHead)
        val rolledBackStack = RigModifierStack.fromJson(requireNotNull(f.now.document.rigEdits.modifierStack))
        assertEquals(oldMotion, rolledBackStack.instances.first { it.id == "m1" }.plugin)
        assertEquals(oldPhysics, rolledBackStack.instances.first { it.id == "m2" }.plugin)
        assertEquals(2, WorkspaceModifierUpgrade.detect(rolledBackStack).size)

        // Redo (checkout upgraded node) restores both upgraded plugin versions
        f.runtime.checkout(f.now.projectId, f.now.state, upgradedHead)
        val redoneStack = RigModifierStack.fromJson(requireNotNull(f.now.document.rigEdits.modifierStack))
        assertEquals(latestMotion, redoneStack.instances.first { it.id == "m1" }.plugin)
        assertEquals(latestPhysics, redoneStack.instances.first { it.id == "m2" }.plugin)
    }

    @Test
    fun workspaceHostExposesUpgradeDetectionAndExplicitUpgrades(): Unit = runBlocking {
        WorkspaceHost(HeadlessPresentation(), storeRoot = temp.resolve("store")).use { host ->
            WorkspaceOperations(host).use { ops ->
                val def = ops.registry.definition(WorkspaceModifierUpgrade.OPERATION)
                assertTrue(def.jobBacked)
                assertNotNull(def.jobResultSchema)
                checkOperationSchema(def.requestSchema)
                checkOperationSchema(def.resultSchema)
            }

            val pngPath = temp.resolve("layer.png")
            val img = java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            for (y in 0 until 16) for (x in 0 until 16) img.setRGB(x, y, 0xFF88AAFF.toInt())
            javax.imageio.ImageIO.write(img, "png", pngPath.toFile())

            val created = host.createArtwork(buildJsonObject {
                put("width", 16)
                put("height", 16)
                put("discard_unsaved", true)
                put("layers", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
                    put("name", "body")
                    put("path", pngPath.toAbsolutePath().toString())
                    put("x", 0)
                    put("y", 0)
                })))
            })
            var state = requireNotNull(created.state)
            state = requireNotNull(
                host.createParameter(
                    WorkspaceCreateParameterRequest(
                        id = "ParamInput",
                        expectedState = state,
                        name = "Input",
                        min = -1f,
                        max = 1f,
                        default = 0f,
                    ),
                ).state,
            )
            state = requireNotNull(
                host.createParameter(
                    WorkspaceCreateParameterRequest(
                        id = "ParamOutput",
                        expectedState = state,
                        name = "Output",
                        min = -1f,
                        max = 1f,
                        default = 0f,
                    ),
                ).state,
            )
            val meshId = (host.listRigObjectSummaries()
                .first { (it["kind"] as? JsonPrimitive)?.content == "mesh" }
                .getValue("id") as JsonPrimitive).content
            val target = ModifierTarget("mesh", meshId)
            val (initialStack, latestMotion, latestPhysics) = outdatedStack(target)
            val oldMotion = initialStack.instances.first { it.id == "m1" }.plugin!!
            val oldPhysics = initialStack.instances.first { it.id == "m2" }.plugin!!

            val m1Config = initialStack.instances.first { it.id == "m1" }.config
            val m2Config = initialStack.instances.first { it.id == "m2" }.config
            val added = host.applyDocumentEdits(
                state = state,
                summary = "Add test modifiers",
                edits = listOf(
                    WorkspaceDocumentOperation(
                        "modifier_add",
                        buildJsonObject {
                            put("id", "upg-m1")
                            put("type", "motion")
                            put("config", m1Config)
                            put("targets", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
                                put("kind", "mesh"); put("id", meshId)
                            })))
                        },
                    ),
                    WorkspaceDocumentOperation(
                        "modifier_add",
                        buildJsonObject {
                            put("id", "upg-m2")
                            put("type", "physics")
                            put("config", m2Config)
                            put("targets", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
                                put("kind", "mesh"); put("id", meshId)
                            })))
                        },
                    ),
                ),
                author = MutationAuthor.USER,
            )
            val pinned = host.applyDocumentEdits(
                state = requireNotNull(added.state),
                summary = "Pin older plugin versions",
                edits = listOf(
                    WorkspaceDocumentOperation(
                        "modifier_rebind",
                        buildJsonObject {
                            put("id", "upg-m1")
                            put("plugin", kotlinx.serialization.json.Json.encodeToJsonElement(ModifierPluginReference.serializer(), oldMotion))
                        },
                    ),
                    WorkspaceDocumentOperation(
                        "modifier_rebind",
                        buildJsonObject {
                            put("id", "upg-m2")
                            put("plugin", kotlinx.serialization.json.Json.encodeToJsonElement(ModifierPluginReference.serializer(), oldPhysics))
                        },
                    ),
                ),
                author = MutationAuthor.USER,
            )
            assertTrue(pinned.applied)
            assertEquals(listOf("upg-m1", "upg-m2"), host.availableModifierUpgrades().map { it.instanceId })

            val single = host.upgradeModifier("upg-m1")
            assertTrue(single.applied)
            assertEquals(listOf("upg-m2"), host.availableModifierUpgrades().map { it.instanceId })

            val all = host.upgradeAllModifiers()
            assertTrue(all.applied)
            assertTrue(host.availableModifierUpgrades().isEmpty())

            val entries = host.modifierStack().getValue("entries") as kotlinx.serialization.json.JsonArray
            val byId = entries.associate {
                val obj = it as JsonObject
                (obj.getValue("id") as JsonPrimitive).content to obj.getValue("plugin")
            }
            assertEquals(
                kotlinx.serialization.json.Json.encodeToJsonElement(ModifierPluginReference.serializer(), latestMotion),
                byId["upg-m1"],
            )
            assertEquals(
                kotlinx.serialization.json.Json.encodeToJsonElement(ModifierPluginReference.serializer(), latestPhysics),
                byId["upg-m2"],
            )
        }
    }

    @Test
    fun sameVersionDifferentBuildDigestDoesNotTriggerUpgradeAndResolvesNatively(): Unit = runBlocking {
        val f = fixture()
        val (initialStack, latestMotion, latestPhysics) = outdatedStack(f.target)
        val rebuiltMotion = latestMotion.copy(digest = "c".repeat(64))
        val rebuiltPhysics = latestPhysics.copy(digest = "d".repeat(64))
        val sameVersionStack = initialStack
            .rebind("m1", rebuiltMotion, 1)
            .rebind("m2", rebuiltPhysics, 1)
        val doc = f.now.document.copy(rigEdits = f.now.document.rigEdits.copy(modifierStack = sameVersionStack.toJson()))
        val built = f.builder.build(doc)

        assertTrue(
            WorkspaceModifierUpgrade.detect(sameVersionStack).isEmpty(),
            "Same semantic version with only a different build digest must not trigger fake upgrades",
        )
        assertTrue(
            built.modifierEvaluation?.entries.orEmpty().all { it.status == ModifierStatus.ACTIVE },
            "Same-version builtins with shifted build digests must evaluate natively without MISSING_PLUGIN",
        )
    }

    @Test
    fun rebindClearsInitializationFailuresAndUpgradeAllToleratesPreExistingFailures(): Unit = runBlocking {
        val f = fixture()
        val (initialStack, latestMotion, latestPhysics) = outdatedStack(f.target)
        val withFailure = initialStack.copy(initializationFailures = mapOf("m1" to "stale init failure"))
        val rebound = withFailure.rebind("m1", latestMotion, 1)
        assertFalse("m1" in rebound.initializationFailures, "rebind must clear stale initializationFailures")

        // m2 is broken because it targets a nonexistent parameter, yet upgrade_all must still upgrade m1 & m2 without vetoing on pre-existing failure.
        val brokenPhysics = RigPhysicsEdit(
            id = "p-broken",
            name = "Broken Physics",
            inputs = listOf(PhysicsInput("NonExistentParam")),
            outputs = listOf(PhysicsOutput("ParamOutput")),
        )
        val m1 = initialStack.instances.first { it.id == "m1" }
        val m2 = initialStack.instances.first { it.id == "m2" }
        val mixedStack = seedParamsStack(f.target)
            .add("motion", 1, listOf(f.target), m1.config, id = "m1", plugin = m1.plugin)
            .add("physics", 1, listOf(f.target), brokenPhysics.toJson(), id = "m2", plugin = m2.plugin)
        val doc = f.now.document.copy(rigEdits = f.now.document.rigEdits.copy(modifierStack = mixedStack.toJson()))
        f.runtime.install(f.now.state, "upgrade-mixed", doc, f.builder.build(doc))

        val commit = f.edit(WorkspaceModifierUpgrade.OPERATION, buildJsonObject { put("upgrade_all", true) })
        assertTrue(commit.applied)
        val after = RigModifierStack.fromJson(requireNotNull(f.now.document.rigEdits.modifierStack))
        assertEquals(latestMotion, after.instances.first { it.id == "m1" }.plugin)
        assertEquals(latestPhysics, after.instances.first { it.id == "m2" }.plugin)
        assertEquals(ModifierStatus.ACTIVE, f.now.model.modifierEvaluation?.entries?.first { it.instance.id == "m1" }?.status)
    }

    @Test
    fun freezeEvaluatedIrClearsStackWithMissingPluginAndIsUndoable(): Unit = runBlocking {
        val f = fixture()
        val (initialStack, _, _) = outdatedStack(f.target)
        val missingRef = ModifierPluginReference("com.example.missing", "1.0.0", "f".repeat(64))
        val stackWithMissing = initialStack.rebind("m1", missingRef, 1)
        val doc = f.now.document.copy(rigEdits = f.now.document.rigEdits.copy(modifierStack = stackWithMissing.toJson()))
        f.runtime.install(f.now.state, "freeze-ir", doc, f.builder.build(doc))
        val beforeHead = f.now.historyHead

        val frozen = f.edit("modifier_freeze_ir", buildJsonObject {})
        assertTrue(frozen.applied)
        val frozenStack = RigModifierStack.fromJson(requireNotNull(f.now.document.rigEdits.modifierStack))
        assertTrue(frozenStack.instances.isEmpty(), "modifier_freeze_ir must clear the modifier stack")

        // Undo restores the original stack cleanly
        f.runtime.checkout(f.now.projectId, f.now.state, beforeHead)
        val restored = RigModifierStack.fromJson(requireNotNull(f.now.document.rigEdits.modifierStack))
        assertEquals(initialStack.instances.size, restored.instances.size)
        assertEquals(missingRef, restored.instances.first { it.id == "m1" }.plugin)
    }

    @Test
    fun upstreamUpgradePreservesDownstreamManualBakeSimulation(): Unit = runBlocking {
        val f = fixture()
        val (initialStack, latestMotion, _) = outdatedStack(f.target)
        val motionInst = initialStack.instances.first { it.id == "m1" }
        val simEdit = io.github.psd2live.algorithms.simulation.RigSimEdit(
            id = "cloth_sim",
            name = "Cloth",
            kind = io.github.psd2live.algorithms.simulation.SimKind.CLOTH,
            targets = listOf(f.target.id),
            inputs = listOf(PhysicsInput("ParamInput")),
            autoBake = true,
        )
        val baseStack = seedParamsStack(f.target)
            .add("motion", 1, listOf(f.target), motionInst.config, id = "m1", plugin = latestMotion)
            .add("simulation", 1, listOf(f.target), simEdit.toJson(), id = "sim1")
        val docWithSim = f.now.document.copy(rigEdits = f.now.document.rigEdits.copy(modifierStack = baseStack.toJson()))
        val bakedStack = WorkspaceModifierSimulation.prepare(docWithSim, baseStack, WorkspaceRasterWork.Direct)
        val bakedSimInst = bakedStack.instances.first { it.id == "sim1" }
        val bakedSimEdit = io.github.psd2live.algorithms.simulation.RigSimEdit.fromJson(bakedSimInst.config)
        assertNotNull(bakedSimEdit.bake, "Simulation must have an initial bake")

        // Turn off autoBake on the downstream simulation, simulate an outdated upstream motion plugin and mismatched fingerprint.
        val manualBakeSimConfig = kotlinx.serialization.json.JsonObject(
            bakedSimInst.config + bakedSimEdit.copy(autoBake = false).toJson(),
        )
        val staleStack = bakedStack
            .rebind("m1", requireNotNull(motionInst.plugin), 1)
            .update("sim1") { it.copy(config = manualBakeSimConfig, inputFingerprint = "stale-upstream-fingerprint") }
        val staleDoc = docWithSim.copy(rigEdits = docWithSim.rigEdits.copy(modifierStack = staleStack.toJson()))
        f.runtime.install(f.now.state, "sim-manual-bake-upgrade", staleDoc, f.builder.build(staleDoc))

        val commit = f.edit(WorkspaceModifierUpgrade.OPERATION, buildJsonObject { put("instance_id", "m1") })
        assertTrue(commit.applied)
        val after = RigModifierStack.fromJson(requireNotNull(f.now.document.rigEdits.modifierStack))
        assertEquals(latestMotion, after.instances.first { it.id == "m1" }.plugin)
        val simAfter = after.instances.first { it.id == "sim1" }
        assertTrue(simAfter.enabled, "Downstream autoBake=false simulation must remain enabled after upstream upgrade")
        assertFalse("sim1" in after.initializationFailures, "Downstream simulation must not record an initialization failure")
        assertEquals(
            ModifierStatus.ACTIVE,
            f.now.model.modifierEvaluation?.entries?.first { it.instance.id == "sim1" }?.status,
        )
    }
}
