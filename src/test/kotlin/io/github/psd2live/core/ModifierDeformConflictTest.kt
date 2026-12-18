package io.github.psd2live.core

import io.github.psd2live.application.WorkspaceDocumentCommands
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceModifierPlan
import io.github.psd2live.application.WorkspaceModifierSimulation
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRuntime
import io.github.psd2live.core.modifier.*
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigParameterEdit
import io.github.psd2live.format.model.*
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.document.WorkspaceSettingsCodec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class ModifierDeformConflictTest {
    @TempDir lateinit var temp: Path

    @Test fun ownedKeyformsRecordsExistingAxisRewritesAlongsideNewlyAddedAxes() {
        val baseMesh = Mesh(
            "mesh",
            "Mesh",
            null,
            geometry = MeshGeometry(Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2)),
            offsets = KeyGrid(
                listOf(KeyAxis("x", Floats.values(0f, 1f))),
                listOf(
                    KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
                    KeyCell(Ints.values(1), MeshOffsets(Floats.values(1f, 0f, 0f, 0f, 0f, 0f))),
                ),
            ),
        )
        val rewrittenMesh = baseMesh.copy(
            offsets = KeyGrid(
                listOf(KeyAxis("x", Floats.values(0f, 1f)), KeyAxis("y", Floats.values(0f, 2f))),
                listOf(
                    KeyCell(Ints.values(0, 0), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
                    KeyCell(Ints.values(1, 0), MeshOffsets(Floats.values(3f, 0f, 0f, 0f, 0f, 0f))),
                    KeyCell(Ints.values(0, 1), MeshOffsets(Floats.values(0f, 2f, 0f, 0f, 0f, 0f))),
                    KeyCell(Ints.values(1, 1), MeshOffsets(Floats.values(3f, 2f, 0f, 0f, 0f, 0f))),
                ),
            ),
        )
        val def = RigModifierDefinition("multi", 1, composableKinds = setOf("mesh"),
            plugin = ModifierAlgorithmPlugin { rig, _, _ -> rig.copy(meshes = listOf(rewrittenMesh)) })
        val authored = RigIR(
            Canvas(100f, 100f),
            listOf(Parameter("x", "X", 0f, 1f, 0f), Parameter("y", "Y", 0f, 2f, 0f)),
            meshes = listOf(baseMesh),
        )
        val stack = RigModifierStack(listOf(RigModifierInstance("m1", "multi", 1, listOf(ModifierTarget("mesh", "mesh")))))
        val result = RigModifierEvaluator(RigModifierRegistry(listOf(def))).evaluate(authored, stack)
        assertEquals(
            listOf(
                ModifierKeyform("mesh", "mesh", "y"),
                ModifierKeyform("mesh", "mesh", "x", key = mapOf("x" to 1f, "y" to 0f)),
            ),
            result.entries.single().ownedKeyforms,
        )
    }

    @Test fun modifiedGeometryOwnershipIgnoresChannelOnlyAndMaskOnlyModifiers() {
        val baseMesh = Mesh(
            "mesh",
            "Mesh",
            null,
            geometry = MeshGeometry(Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2)),
            offsets = null,
        )
        val maskMesh = baseMesh.copy(id = "mask", name = "Mask")
        val geomWriter = RigModifierDefinition("geom", 1, composableKinds = setOf("mesh"),
            plugin = ModifierAlgorithmPlugin { rig, _, _ ->
                rig.copy(meshes = rig.meshes.map { m ->
                    if (m.id != "mesh") m else {
                        val src = m.geometry!!.positions
                        val pts = FloatArray(src.size) { i -> src[i] + if (i % 2 == 0) 0.5f else 0f }
                        m.copy(geometry = m.geometry!!.copy(positions = Floats.values(*pts)))
                    }
                })
            })
        val opacityWriter = RigModifierDefinition("fade", 1, composableKinds = setOf("mesh"),
            plugin = ModifierAlgorithmPlugin { rig, _, _ ->
                rig.copy(meshes = rig.meshes.map { m ->
                    if (m.id != "mesh") m else m.copy(channels = mapOf(
                        Channel.OPACITY to KeyGrid(listOf(KeyAxis("fade", Floats.values(0f, 1f))), listOf(
                            KeyCell(Ints.values(0), ChannelValue.Scalar(1f)),
                            KeyCell(Ints.values(1), ChannelValue.Scalar(0.2f)),
                        )),
                    ))
                })
            })
        val clipWriter = RigModifierDefinition("clip", 1, composableKinds = setOf("mesh"),
            plugin = ModifierAlgorithmPlugin { rig, _, _ ->
                rig.copy(meshes = rig.meshes.map { m -> if (m.id != "mesh") m else m.copy(maskedBy = listOf("mask")) })
            })
        val authored = RigIR(
            Canvas(100f, 100f),
            listOf(Parameter("fade", "Fade", 0f, 1f, 0f)),
            meshes = listOf(baseMesh, maskMesh),
        )
        val target = listOf(ModifierTarget("mesh", "mesh"))
        val stack = RigModifierStack(listOf(
            RigModifierInstance("m1", "geom", 1, target),
            RigModifierInstance("m2", "fade", 1, target),
            RigModifierInstance("m3", "clip", 1, target),
        ))
        val engine = RigModifierEvaluator(RigModifierRegistry(listOf(geomWriter, opacityWriter, clipWriter)))
        val result = engine.evaluate(authored, stack)
        val graph = DocumentGenerators.graph(RigEditOverlay(), modifierReport = result.report())
        assertEquals("modifier:m1", DocumentGenerators.owner(graph, DocumentGenerators.modifiedGeometry("mesh", "mesh"))?.id)

        val stackWithSecondGeom = stack.copy(instances = stack.instances + RigModifierInstance("m4", "geom", 1, target))
        val result2 = engine.evaluate(authored, stackWithSecondGeom)
        val graph2 = DocumentGenerators.graph(RigEditOverlay(), modifierReport = result2.report())
        assertEquals("modifier:m4", DocumentGenerators.owner(graph2, DocumentGenerators.modifiedGeometry("mesh", "mesh"))?.id)
    }

    @Test fun preOverrideSnapshotCacheSkipsReEvaluatingAlgorithmWhenOnlyOverridesChange() {
        val invocations = AtomicInteger(0)
        val mesh = Mesh(
            "mesh",
            "Mesh",
            null,
            geometry = MeshGeometry(Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2)),
            offsets = KeyGrid.single(MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
        )
        val heavySourceDef = RigModifierDefinition("heavy", 1, composableKinds = setOf("mesh"), cacheReads = null,
            plugin = ModifierAlgorithmPlugin { rig, _, _ ->
                invocations.incrementAndGet()
                rig.copy(meshes = rig.meshes.map { m ->
                    m.copy(offsets = KeyGrid.single(MeshOffsets(Floats.values(1f, 0f, 0f, 0f, 0f, 0f))))
                })
            })
        val engine = RigModifierEvaluator(RigModifierRegistry(listOf(heavySourceDef))) { rig, _, edits ->
            val shift = edits.size * 0.25f
            ModifierOverrideResult(rig.copy(meshes = rig.meshes.map { m ->
                val cur = m.offsets!!.cells.single().form.deltas
                m.copy(offsets = KeyGrid.single(MeshOffsets(Floats.values(cur[0] + shift, cur[1], cur[2], cur[3], cur[4], cur[5]))))
            }))
        }
        val authored = RigIR(Canvas(100f, 100f), emptyList(), meshes = listOf(mesh))
        val cache = RigModifierEvaluationCache()
        val stack = RigModifierStack(listOf(RigModifierInstance("m1", "heavy", 1, listOf(ModifierTarget("mesh", "mesh")))))

        val first = engine.evaluate(authored, stack, cache)
        assertEquals(1, invocations.get())
        assertEquals(1f, first.rig.meshes.single().offsets!!.cells.single().form.deltas[0])

        val overridden = stack.withOverrides("m1", listOf(buildJsonObject { put("op", "generated_override") }))
        val second = engine.evaluate(authored, overridden, cache)
        assertEquals(1, invocations.get(), "Adding an override must reuse pre-override generated output without re-running the plugin")
        assertEquals(1.25f, second.rig.meshes.single().offsets!!.cells.single().form.deltas[0])
    }

    @Test fun autoDeformOnBentMeshRoutesToModifierOverridesWithoutTouchingBaseJournal(): Unit = runBlocking {
        val parameter = "ParamInput"
        val project = SyntheticProject(temp.resolve("auto-bend"), 1, 12, 1)
        val config = PipelineConfig(atlasSize = 64, meshSpacing = 8, rigEdits = RigEditOverlay(
            parameterEdits = listOf(RigParameterEdit(parameter, "Input", -1f, 1f, 0f, created = true)),
            modifierStack = RigModifierStack().toJson()))
        val document = project.tree.head().snapshot.copy(settings = WorkspaceSettingsCodec.encode(config), rigEdits = config.rigEdits)
        val builder = WorkspacePreviewBuilder()
        val original = builder.build(document)
        val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { doc, previous -> builder.build(doc, previous) })
        runtime.install(runtime.state.value.state, SyntheticProject.PROJECT, document, original)
        val commands = WorkspaceDocumentCommands(runtime)

        val id = original.rig.puppet.drawables.single().id.raw
        val plan = WorkspaceModifierPlan.prepare(runtime.capture(), buildJsonObject {
            put("type", BendAlgorithmPlugin.TYPE)
            putJsonArray("targets") { addJsonObject { put("kind", "mesh"); put("id", id) } }
        })
        val addEntry = plan.getValue("entries").jsonArray.single().jsonObject
        val modifierId = addEntry.getValue("id").jsonPrimitive.content
        val beforeAdd = runtime.capture()
        commands.execute(beforeAdd.projectId, beforeAdd.state, "modifier_add",
            listOf(WorkspaceDocumentOperation("modifier_add", addEntry)), MutationAuthor.USER)

        val generated = runtime.capture()
        val key = mapOf(parameter to 1f)
        val points = RigGeometryTools.geometry(generated.model.rig.puppet, "mesh", id, key).points
        val deformed = points.copyOf().apply { this[0] += 0.5f }
        val autoEdit = buildJsonObject {
            put("op", "canvas_geometry")
            put("kind", "mesh")
            put("id", id)
            put("edit_stage", "auto")
            put("correction_mode", "delta")
            put("preserve_image", false)
            putJsonObject("key") { put(parameter, 1f) }
            put("points", JsonArray(deformed.map(::JsonPrimitive)))
        }
        commands.executeJournal(generated.projectId, generated.state, "Auto deform on bent mesh",
            JsonArray(listOf(autoEdit)), MutationAuthor.USER)
        val after = runtime.capture()
        assertEquals(document.rigEdits.authoringJournal, after.document.rigEdits.authoringJournal,
            "Auto deform on a modifier-bent mesh must not fall back into the base authoringJournal")
        assertEquals(setOf(modifierId), RigModifierStack.fromJson(after.document.rigEdits.modifierStack!!).overrides.keys)
        val actual = RigGeometryTools.geometry(after.model.rig.puppet, "mesh", id, key).points
        deformed.indices.forEach { i -> assertEquals(deformed[i], actual[i], 0.0001f, "component $i") }
    }

    @Test fun simulationInputsUnchangedSkipsOverridesAtOrAfterLastActiveSimulation() {
        val project = SyntheticProject(temp.resolve("sim-fast-path"), 1, 12, 1)
        val target = listOf(ModifierTarget("mesh", "m"))
        val stack = RigModifierStack(listOf(
            RigModifierInstance("m1", "face", 1, target),
            RigModifierInstance("m2", "simulation", 1, target),
            RigModifierInstance("m3", "physics", 1, target),
        ))
        val baseDoc = project.tree.head().snapshot.copy(rigEdits = RigEditOverlay(modifierStack = stack.toJson()))
        val overrideCmd = listOf(buildJsonObject { put("op", "generated_override") })

        val onPhysics = baseDoc.copy(rigEdits = RigEditOverlay(modifierStack = stack.withOverrides("m3", overrideCmd).toJson()))
        assertTrue(WorkspaceModifierSimulation.inputsUnchanged(baseDoc, onPhysics))

        val onSimItself = baseDoc.copy(rigEdits = RigEditOverlay(modifierStack = stack.withOverrides("m2", overrideCmd).toJson()))
        assertTrue(WorkspaceModifierSimulation.inputsUnchanged(baseDoc, onSimItself))

        val upstreamOfSim = baseDoc.copy(rigEdits = RigEditOverlay(modifierStack = stack.withOverrides("m1", overrideCmd).toJson()))
        assertFalse(WorkspaceModifierSimulation.inputsUnchanged(baseDoc, upstreamOfSim))
    }
}
