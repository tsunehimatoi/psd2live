/**
 * Verifies modifier deformation ownership, override caching, auto-deform routing,
 * simulation fast-path checks, and parameter keyframe mark/stage consistency.
 */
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
import io.github.psd2live.format.model.*
import io.github.psd2live.ui.parameterKeyMarks
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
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
        val initialConfig = PipelineConfig(atlasSize = 64, meshSpacing = 8, rigEdits = RigEditOverlay(
            modifierStack = RigModifierStack().toJson()))
        val initialDoc = project.tree.head().snapshot.copy(settings = WorkspaceSettingsCodec.encode(initialConfig), rigEdits = initialConfig.rigEdits)
        val builder = WorkspacePreviewBuilder()
        val initialOriginal = builder.build(initialDoc)
        val id = initialOriginal.rig.puppet.drawables.single().id.raw
        val paramCmd = buildJsonObject {
            put("op", "structure")
            putJsonArray("edits") {
                add(buildJsonObject {
                    put("action", "create"); put("kind", "parameter")
                    put("id", parameter); put("name", "Input")
                    put("min", -1f); put("max", 1f); put("default", 0f)
                    put("parameter_kind", "NORMAL"); put("repeat", false)
                })
            }
        }
        val seedStack = ModifierAuthorEdits.insert(RigModifierStack(), listOf(ModifierTarget("mesh", id)), id = "seed_param")
            .withOverrides("seed_param", listOf(paramCmd))
        val config = initialConfig.copy(rigEdits = RigEditOverlay(modifierStack = seedStack.toJson()))
        val document = initialDoc.copy(settings = WorkspaceSettingsCodec.encode(config), rigEdits = config.rigEdits)
        val original = builder.build(document)
        val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { doc, previous -> builder.build(doc, previous) })
        runtime.install(runtime.state.value.state, SyntheticProject.PROJECT, document, original)
        val commands = WorkspaceDocumentCommands(runtime)

        val plan = WorkspaceModifierPlan.prepare(runtime.capture(), buildJsonObject {
            put("type", BendAlgorithmPlugin.TYPE)
            putJsonArray("targets") { addJsonObject { put("kind", "mesh"); put("id", id) } }
        })
        val addEntry = plan.getValue("entries").jsonArray.single().jsonObject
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
        assertEquals(document.scene, after.document.scene,
            "Auto deform on a modifier-bent mesh must not fall back into the base scene")
        val afterOverrides = RigModifierStack.fromJson(after.document.rigEdits.modifierStack!!).overrides.keys - "seed_param"
        assertTrue(afterOverrides.isNotEmpty(), "Auto deform must route into modifier overrides")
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

    @Test fun parameterKeyMarksAndPointValuesKeepBoundKeysAddedAfterExplicitParameterStops() {
        val paramId = io.github.psd2live.rig.model.ParameterId("ParamEyeLOpen")
        val mesh = io.github.psd2live.rig.model.DrawableMesh(
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
            intArrayOf(0, 1, 2),
        )
        val grid = io.github.psd2live.rig.model.KeyformGrid(
            listOf(io.github.psd2live.rig.model.KeyformAxis(paramId, floatArrayOf(0f, 0.55f, 1f, 2f))),
            listOf(0, 1, 2, 3).map { idx ->
                io.github.psd2live.rig.model.KeyformCell(intArrayOf(idx), io.github.psd2live.rig.model.MeshDeltaForm(FloatArray(6)))
            },
        )
        val drawable = io.github.psd2live.rig.model.Drawable(
            io.github.psd2live.rig.model.DrawableId("lash_l"),
            "Lash L",
            null,
            io.github.psd2live.rig.model.BlendMode.Normal,
            emptyList(),
            mesh,
            grid,
            texturePage = 0,
        )
        // Explicit parameter.keys only carries manually added stop 0.45f, not the later Add-Key stop 0.55f.
        val model = io.github.psd2live.rig.model.PuppetModel(
            parameters = listOf(io.github.psd2live.rig.model.Parameter(paramId, "Left Eye Open", 0f, 2f, 1f, keys = listOf(0f, 0.45f, 1f, 2f))),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = listOf(drawable),
            rootChildren = listOf(io.github.psd2live.rig.model.OrgChild.Drawable(drawable.id)),
            rootPartId = null,
        )
        val allMarks = model.parameterKeyMarks().getValue(paramId).gridKeys
        assertEquals(listOf(0f, 0.45f, 0.55f, 1f, 2f), allMarks,
            "Parameter track marks must retain Add-Key bound keys even after parameter.keys becomes explicit")
        assertEquals(listOf(0f, 0.45f, 0.55f, 1f, 2f), ParameterKeyEdits.pointValues(model, paramId),
            "ParameterKeyEdits.pointValues must include bound Add-Key stops so they can be moved or deleted")
        val moved = ParameterKeyEdits.apply(model, buildJsonObject {
            put("op", "parameter_keys"); put("parameter", paramId.raw); put("action", "move")
            put("from", 0.55f); put("values", JsonArray(listOf(JsonPrimitive(0.65f))))
        })
        assertEquals(listOf(0f, 0.45f, 0.65f, 1f, 2f), moved.parameterKeyMarks().getValue(paramId).gridKeys)
        assertContentEquals(floatArrayOf(0f, 0.65f, 1f, 2f), moved.drawables.single().geometryGrid!!.axes.single().keys)
    }

    @Test fun stageMatchesOverrideRejectsNarrowerParameterRangeAndPreMoveKeyCoordinates() {
        val open = io.github.psd2live.rig.model.ParameterId("ParamEyeLOpen")
        val geom = MeshGeometry(Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2))
        val iris = Mesh("iris_l", "Iris L", null, geometry = geom, offsets = null)
        val lashNarrow = Mesh(
            "lash_l", "Lash L", null, geometry = geom,
            offsets = KeyGrid(listOf(KeyAxis(open.raw, Floats.values(0f, 1f))), listOf(
                KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
                KeyCell(Ints.values(1), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
            )),
        )
        val lashWide = lashNarrow.copy(
            offsets = KeyGrid(listOf(KeyAxis(open.raw, Floats.values(0f, 0.6f, 2f))), listOf(
                KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
                KeyCell(Ints.values(1), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
                KeyCell(Ints.values(2), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
            )),
        )
        val narrowIr = RigIR(Canvas(100f, 100f), listOf(Parameter(open.raw, "Open", 0f, 1f, 1f)), meshes = listOf(iris, lashNarrow))
        val wideIr = RigIR(Canvas(100f, 100f), listOf(Parameter(open.raw, "Open", 0f, 2f, 1f)), meshes = listOf(iris, lashWide))
        val narrowPuppet = io.github.psd2live.rig.model.RigIrMapper.fromIr(narrowIr)
        val widePuppet = io.github.psd2live.rig.model.RigIrMapper.fromIr(wideIr)

        val bindIrisCmd = buildJsonObject {
            put("op", GeneratedOverrides.OP); put("generator", "modifier:eye_fitted"); put("target", "mesh:iris_l")
            put("insert_keys", true); put("source_axes", JsonArray(emptyList()))
            put("merge_mode", "delta"); put("geometry_binding", GeneratedOverrides.geometryBinding(widePuppet, "mesh", "iris_l"))
            putJsonObject("key") { put(open.raw, 1f) }
            put("base", JsonArray(List(6) { JsonPrimitive(0f) }))
            put("points", JsonArray(List(6) { JsonPrimitive(0.1f) }))
        }
        assertFalse(GeneratedOverrides.stageMatchesOverride(narrowPuppet, narrowIr, widePuppet, wideIr, bindIrisCmd),
            "Stage with 0..1 parameter range must not accept an override binding an axis that final widens to 0..2")
        assertTrue(GeneratedOverrides.stageMatchesOverride(widePuppet, wideIr, widePuppet, wideIr, bindIrisCmd))

        val movedKeyCmd = buildJsonObject {
            put("op", GeneratedOverrides.OP); put("generator", "modifier:eye_wide"); put("target", "mesh:lash_l")
            put("merge_mode", "delta"); put("geometry_binding", GeneratedOverrides.geometryBinding(widePuppet, "mesh", "lash_l"))
            putJsonObject("key") { put(open.raw, 0.6f) }
            put("base", JsonArray(List(6) { JsonPrimitive(0f) }))
            put("points", JsonArray(List(6) { JsonPrimitive(0.1f) }))
        }
        assertFalse(GeneratedOverrides.stageMatchesOverride(narrowPuppet, narrowIr, widePuppet, wideIr, movedKeyCmd),
            "Stage lacking the moved 0.6 keyform must not accept an override captured at 0.6")
        assertTrue(GeneratedOverrides.stageMatchesOverride(widePuppet, wideIr, widePuppet, wideIr, movedKeyCmd))
    }
}
