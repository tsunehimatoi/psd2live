package io.github.psd2live.application

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.algorithms.swing.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.document.*
import io.github.psd2live.document.art.*
import io.github.psd2live.project.*
import io.github.psd2live.rig.model.RigDeformationEvaluator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.test.*

class LegacyMigrationAndManualStageTest {
    private fun legacyProject(withExtraChest: Boolean = true, withSeeThrough: Boolean = true, withUserMotion: Boolean = true): WorkspaceDocument {
        data class Shape(val id: String, val tag: SemanticTag, val side: Side, val x: Int, val y: Int, val w: Int, val h: Int, val visible: Boolean = true)
        val shapes = buildList {
            add(Shape("front", SemanticTag.FRONT_HAIR, Side.NONE, 14, 4, 36, 24))
            add(Shape("iris", SemanticTag.IRIDES, Side.LEFT, 37, 19, 5, 10))
            add(Shape("lash", SemanticTag.EYELASH, Side.LEFT, 34, 19, 12, 2))
            add(Shape("close", SemanticTag.EYE_CLOSE, Side.LEFT, 34, 25, 12, 2))
            add(Shape("white", SemanticTag.EYEWHITE, Side.LEFT, 34, 20, 12, 8))
            add(Shape("brow", SemanticTag.EYEBROW, Side.LEFT, 34, 14, 12, 2))
            add(Shape("mouth", SemanticTag.MOUTH, Side.NONE, 25, 35, 14, 6))
            add(Shape("face", SemanticTag.FACE, Side.NONE, 15, 8, 34, 40))
            add(Shape("back", SemanticTag.BACK_HAIR, Side.NONE, 12, 5, 40, 50))
            add(Shape("top", SemanticTag.TOPWEAR, Side.NONE, 12, 46, 40, 32))
            if (withExtraChest) {
                add(Shape("old-chest", SemanticTag.TOPWEAR, Side.NONE, 6, 44, 52, 34, visible = false))
            }
        }
        val source = WorkspaceSourceArt(64, 80, shapes.mapIndexed { index, shape ->
            val channels = byteArrayOf(0x80.toByte(), 0x90.toByte(), 0xa0.toByte(), 0xff.toByte())
            WorkspaceSourceLayer(
                LayerId(shape.id), shape.id, "", SourceLayerKind.Raster, shape.visible, shapes.lastIndex - index,
                LayerBounds(shape.x, shape.y, shape.w, shape.h), 1f, false, LayerBlend.Normal, ChannelMask.ALL,
                LayerRaster(shape.w, shape.h, ByteArray(shape.w * shape.h * 4) { channels[it % 4] }),
                null, null, false,
            )
        }, emptyList())
        val userClips = if (!withUserMotion) emptyList() else listOf(
            MotionClip("user_wave", "User Wave", duration = 1f, curves = listOf(
                MotionCurve("ParamAngleX", listOf(MotionKey(0f, 0f), MotionKey(1f, 20f))),
            )),
        )
        val config = PipelineConfig(
            atlasSize = 128,
            meshSpacing = 6,
            recipe = RigRecipe(
                true,
                bases = RigModules.areas.associate { area ->
                    area.id to if (area.id == "mouth") BaseChoice(RigModules.MOUTH_FITTED.id, RigModules.MOUTH_FITTED.version)
                    else BaseChoice(area.legacy.id, area.legacy.version)
                },
                modules = RigModules.modules.associate { it.id to ModuleChoice(false, it.version) },
            ),
            generateDeformers = true,
            generatePhysics = false,
            mouthOutlineEnabled = false,
            seeThroughEyes = withSeeThrough,
            seeThroughBrows = withSeeThrough,
            exportMoc3 = false,
            exportMotions = true,
            motionBasic = true,
            motionIdle = true,
            motionBlink = true,
            motionNod = false,
            motionShake = false,
            rigEdits = RigEditOverlay(motionClips = userClips),
        )
        return WorkspaceDocument(
            source = source,
            layerVisibility = mapOf("old-chest" to false),
            deletedLayerIds = emptySet(),
            layerOverrides = shapes.associate { it.id to LayerClassificationOverride(LayerType.PRESET, it.tag, it.side) },
            parentOverrides = emptyMap(),
            rigEdits = config.rigEdits,
            settings = WorkspaceSettingsCodec.encode(config),
        )
    }

    @Test fun bakeModeFreezesLegacyRigSoDeletingUnusedLayersDoesNotMoveSurvivingDeformers(): Unit = runBlocking {
        val doc = legacyProject(withExtraChest = true, withSeeThrough = true, withUserMotion = true)
        val builder = WorkspacePreviewBuilder()
        val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { d, prev -> builder.build(d, prev) })
        val commands = WorkspaceDocumentCommands(runtime)
        val layerCommands = WorkspaceLayerCommands(runtime)
        runtime.install(runtime.state.value.state, "legacy", doc, builder.build(doc))

        val before = runtime.capture()
        val preview = WorkspaceModifierConversion.preview(before.document, before.model, WorkspaceModifierConversion.Mode.BAKE)
        assertTrue(preview.exactMatch, "Bake mode should match legacy IR exactly: fields=${preview.fields} objects=${preview.objects}")
        assertEquals(0, preview.modifierCount)

        commands.execute(
            before.projectId, before.state, "Freeze legacy",
            listOf(WorkspaceDocumentOperation("modifier_convert", buildJsonObject { put("mode", "bake") })),
            MutationAuthor.USER,
        )
        val frozen = runtime.capture()
        val stackJson = assertNotNull(frozen.document.rigEdits.modifierStack)
        assertTrue(RigModifierStack.fromJson(stackJson).instances.isEmpty())

        val evaluator = RigDeformationEvaluator()
        val extremePose = mapOf(
            StandardParameters.ANGLE_X to 30f,
            StandardParameters.ANGLE_Y to -20f,
            StandardParameters.BODY_X to 10f,
            StandardParameters.MOUTH_OPEN to 0.5f,
        )
        val beforePositions = evaluator.evaluate(frozen.model.rig.puppet, extremePose).worldPositions

        layerCommands.execute(
            frozen.projectId, frozen.state,
            WorkspaceDocumentOperation(WorkspaceLayerEdits.DELETE, buildJsonObject { put("layer_id", "old-chest") }),
            "Delete unused chest", MutationAuthor.USER,
        )
        val afterDelete = runtime.capture()
        assertFalse(afterDelete.document.source.layers.any { it.id.raw == "old-chest" })
        val afterPositions = evaluator.evaluate(afterDelete.model.rig.puppet, extremePose).worldPositions
        for ((id, points) in afterPositions) {
            val prev = assertNotNull(beforePositions[id], "Surviving mesh $id must exist before deletion")
            val maxDiff = points.indices.maxOf { abs(points[it] - prev[it]) }
            assertTrue(maxDiff < 1e-4f, "Surviving mesh ${id.raw} moved by $maxDiff px after deleting unused layer")
        }
    }

    @Test fun stackConversionWithFittedMouthPreservesRestPoseAndReportsStructuredDifferences(): Unit = runBlocking {
        val doc = legacyProject(withExtraChest = false, withSeeThrough = false, withUserMotion = false)
        val builder = WorkspacePreviewBuilder()
        val model = builder.build(doc)
        val preview = WorkspaceModifierConversion.preview(doc, model, WorkspaceModifierConversion.Mode.STACK)
        val builtCandidate = PSD2LivePipeline().buildPreview(preview.candidate.source, preview.candidate.config())
        assertTrue(preview.modifierCount > 0)
        assertTrue(
            builtCandidate.modifierEvaluation?.entries.orEmpty().all { it.status == ModifierStatus.ACTIVE },
            "Every converted modifier must evaluate cleanly: ${builtCandidate.modifierEvaluation?.entries?.map { "${it.instance.id}:${it.instance.type}=${it.status}(${it.error})" }}",
        )
        assertFalse("restPose" in preview.fields, "Fitted mouth conversion must preserve restPose: fields=${preview.fields}")
        assertFalse("clips" in preview.fields, "Built-in motions without user clips must match: fields=${preview.fields}")
        assertEquals(mapOf("ParamMouthOpenY" to 1f), builtCandidate.rig.modifierOutput?.restPose)

        // When differences exist (e.g. user motions + built-in stack order or v2 algorithm deltas),
        // conversion refuses by default with structured diff details and commits when accept_differences=true.
        val withUserClip = legacyProject(withExtraChest = false, withSeeThrough = false, withUserMotion = true)
        val modelWithClip = builder.build(withUserClip)
        val clipPreview = WorkspaceModifierConversion.preview(withUserClip, modelWithClip, WorkspaceModifierConversion.Mode.STACK)
        assertFalse("restPose" in clipPreview.fields)
        assertFalse(clipPreview.exactMatch)
        assertTrue("clips" in clipPreview.fields)
        assertEquals(true, clipPreview.objects["motion"]?.jsonObject?.get("order_changed")?.jsonPrimitive?.booleanOrNull)
        assertFailsWith<WorkspaceModifierConversionMismatch> {
            WorkspaceModifierConversion.convert(withUserClip, modelWithClip, buildJsonObject { put("mode", "stack") })
        }
        val accepted = WorkspaceModifierConversion.convert(withUserClip, modelWithClip, buildJsonObject {
            put("mode", "stack")
            put("accept_differences", true)
        })
        assertNotNull(accepted.rigEdits.modifierStack)
    }

    @Test fun explicitAuthorAdjustmentsNodeCanBeAddedReorderedToggledAndRemoved(): Unit = runBlocking {
        val doc = legacyProject(withExtraChest = false, withSeeThrough = false, withUserMotion = false)
        val builder = WorkspacePreviewBuilder()
        val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { d, prev -> builder.build(d, prev) })
        val commands = WorkspaceDocumentCommands(runtime)
        runtime.install(runtime.state.value.state, "manual", doc, builder.build(doc))
        commands.execute(
            runtime.capture().projectId, runtime.capture().state, "Freeze",
            listOf(WorkspaceDocumentOperation("modifier_convert", buildJsonObject { put("mode", "bake") })),
            MutationAuthor.USER,
        )
        val meshId = runtime.capture().model.rig.puppet.drawables.first { it.mesh != null }.id.raw
        val swing = RigSwingEdit.single("sw", "Swing", SwingKind.LATERAL, listOf(meshId), listOf("ParamSw"))
        commands.execute(
            runtime.capture().projectId, runtime.capture().state, "Add swing and manual stage",
            listOf(
                WorkspaceDocumentOperation("modifier_add", buildJsonObject {
                    put("type", "swing"); put("id", "sw1"); put("config", swing.toJson())
                    putJsonArray("targets") { addJsonObject { put("kind", "mesh"); put("id", meshId) } }
                }),
                WorkspaceDocumentOperation("modifier_add", buildJsonObject {
                    put("type", ModifierAuthorEdits.TYPE); put("id", "manual1"); putJsonObject("config") { put("name", "Fix Face") }
                    putJsonArray("targets") { addJsonObject { put("kind", "mesh"); put("id", meshId) } }
                }),
            ),
            MutationAuthor.USER,
        )
        var stack = RigModifierStack.fromJson(runtime.capture().document.rigEdits.modifierStack!!)
        assertEquals(listOf("sw1", "manual1"), stack.instances.map { it.id })
        assertFalse(stack.isLockedApplied("manual1"))

        commands.execute(
            runtime.capture().projectId, runtime.capture().state, "Move manual stage before swing",
            listOf(WorkspaceDocumentOperation("modifier_move", buildJsonObject { put("id", "manual1"); put("index", 0) })),
            MutationAuthor.USER,
        )
        stack = RigModifierStack.fromJson(runtime.capture().document.rigEdits.modifierStack!!)
        assertEquals(listOf("manual1", "sw1"), stack.instances.map { it.id })

        commands.execute(
            runtime.capture().projectId, runtime.capture().state, "Disable manual stage",
            listOf(WorkspaceDocumentOperation("modifier_enable", buildJsonObject { put("id", "manual1"); put("enabled", false) })),
            MutationAuthor.USER,
        )
        stack = RigModifierStack.fromJson(runtime.capture().document.rigEdits.modifierStack!!)
        assertFalse(stack.instances.first { it.id == "manual1" }.enabled)

        commands.execute(
            runtime.capture().projectId, runtime.capture().state, "Remove manual stage",
            listOf(WorkspaceDocumentOperation("modifier_remove", buildJsonObject { put("id", "manual1") })),
            MutationAuthor.USER,
        )
        stack = RigModifierStack.fromJson(runtime.capture().document.rigEdits.modifierStack!!)
        assertEquals(listOf("sw1"), stack.instances.map { it.id })
    }

    @Test fun exportServiceAppliesHiddenVisibilityDefaultsToP2lrtAndWebTargets() {
        val config = PipelineConfig(exportHiddenParts = false, exportHiddenDrawables = false, exportGuideImageParts = false)
        val registry = ExportService.registry(config)
        for (targetId in listOf("p2lrt", "web", "moc3", "vtube-studio")) {
            val opts = ExportService.options(registry[targetId], "hero", config)
            assertEquals("false", opts.settings["hidden_parts"], "$targetId hidden_parts default")
            assertEquals("false", opts.settings["hidden_meshes"], "$targetId hidden_meshes default")
            assertEquals("false", opts.settings["guide_parts"], "$targetId guide_parts default")
        }
    }

    @Test fun bakeModeReportsDifferenceWhenLegacyProjectHasLiveSimulations(): Unit = runBlocking {
        val baseDoc = legacyProject(withExtraChest = false, withSeeThrough = false, withUserMotion = false)
        val builder = WorkspacePreviewBuilder()
        val baseModel = builder.build(baseDoc)
        val meshId = baseModel.rig.puppet.drawables.first { it.mesh != null }.id.raw
        val simEdit = RigSimEdit(id = "sim_hair", name = "Hair Sim", kind = SimKind.HAIR, targets = listOf(meshId))
        val docWithSim = baseDoc.copy(rigEdits = baseDoc.rigEdits.copy(simEdits = listOf(simEdit)))
        val modelWithSim = builder.build(docWithSim)

        val preview = WorkspaceModifierConversion.preview(docWithSim, modelWithSim, WorkspaceModifierConversion.Mode.BAKE)
        assertFalse(preview.exactMatch, "Bake mode drops live simulations and must not claim exact_match=true")
        assertTrue("advanced" in preview.fields, "Expected advanced simulation diff in preview.fields=${preview.fields}")
        assertFailsWith<WorkspaceModifierConversionMismatch> {
            WorkspaceModifierConversion.convert(docWithSim, modelWithSim, buildJsonObject { put("mode", "bake") })
        }
    }

    @Test fun bakeModeClearsStaleLegacySkeletonAndMatchesCompiledIr(): Unit = runBlocking {
        val baseDoc = legacyProject(withExtraChest = false, withSeeThrough = false, withUserMotion = false)
        val builder = WorkspacePreviewBuilder()
        val baseModel = builder.build(baseDoc)
        val topMeshId = baseModel.rig.puppet.drawables.first { it.mesh != null }.id.raw
        val spec = SkeletonSpec(
            enabled = true,
            bones = listOf(
                SkeletonBone(
                    id = "arm_l",
                    name = "Left Arm",
                    parentId = null,
                    role = BoneRole.CUSTOM,
                    side = Side.LEFT,
                    headX = 20f,
                    headY = 50f,
                    tailX = 20f,
                    tailY = 72f,
                    drawableIds = listOf(topMeshId),
                ),
            ),
        )
        val docWithSkeleton = baseDoc.copy(rigEdits = baseDoc.rigEdits.copy(skeleton = spec))
        val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { d, prev -> builder.build(d, prev) })
        val commands = WorkspaceDocumentCommands(runtime)
        runtime.install(runtime.state.value.state, "legacy-skel", docWithSkeleton, builder.build(docWithSkeleton))

        val before = runtime.capture()
        assertNotNull(before.document.rigEdits.skeleton)
        val preview = WorkspaceModifierConversion.preview(before.document, before.model, WorkspaceModifierConversion.Mode.BAKE)
        assertNull(preview.candidate.rigEdits.skeleton, "Bake mode must clear stale legacy skeleton from RigEditOverlay")
        assertTrue(preview.exactMatch, "Bake mode with legacy skeleton should match IR exactly: fields=${preview.fields} objects=${preview.objects}")

        commands.execute(
            before.projectId, before.state, "Freeze legacy with skeleton",
            listOf(WorkspaceDocumentOperation("modifier_convert", buildJsonObject { put("mode", "bake") })),
            MutationAuthor.USER,
        )
        val frozen = runtime.capture()
        assertNull(frozen.document.rigEdits.skeleton, "Committed baked document must not retain stale legacy skeleton")
        assertNotNull(frozen.document.rigEdits.modifierStack)
    }

    @Test fun bakeModePreservesUserMotionsAndFinalStageHandlesChannelOnlyAndPartEdits(): Unit = runBlocking {
        val doc = legacyProject(withExtraChest = false, withSeeThrough = false, withUserMotion = true)
        val builder = WorkspacePreviewBuilder()
        val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { d, prev -> builder.build(d, prev) })
        val commands = WorkspaceDocumentCommands(runtime)
        runtime.install(runtime.state.value.state, "legacy-user-motion", doc, builder.build(doc))

        val before = runtime.capture()
        val preview = WorkspaceModifierConversion.preview(before.document, before.model, WorkspaceModifierConversion.Mode.BAKE)
        assertTrue(preview.exactMatch, "Bake mode must preserve user motions and match IR exactly: fields=${preview.fields}")
        assertTrue(preview.candidate.rigEdits.motionClips.any { it.id == "user_wave" }, "User motion clip must be preserved by bake mode")

        commands.execute(
            before.projectId, before.state, "Bake legacy",
            listOf(WorkspaceDocumentOperation("modifier_convert", buildJsonObject { put("mode", "bake") })),
            MutationAuthor.USER,
        )
        val meshId = runtime.capture().model.rig.puppet.drawables.first { it.mesh != null }.id.raw
        val paramId = runtime.capture().model.rig.puppet.parameters.first().id.raw
        val partId = runtime.capture().model.rig.puppet.parts.first().id.raw
        val swing = RigSwingEdit.single("sw_final", "Swing Final", SwingKind.LATERAL, listOf(meshId), listOf("ParamSwFinal"))
        commands.execute(
            runtime.capture().projectId, runtime.capture().state, "Add swing",
            listOf(
                WorkspaceDocumentOperation("modifier_add", buildJsonObject {
                    put("type", "swing"); put("id", "sw_final"); put("config", swing.toJson())
                    putJsonArray("targets") { addJsonObject { put("kind", "mesh"); put("id", meshId) } }
                }),
            ),
            MutationAuthor.USER,
        )

        // Channel-only set and part edits at edit_stage="final" must not fail with empty targets.
        val snap = runtime.capture()
        val afterMeshSetDoc = WorkspaceDocumentEdits.journal(
            snap.document,
            snap.model,
            buildJsonArray {
                addJsonObject {
                    put("op", "set")
                    put("edit_stage", "final")
                    put("target", "mesh:$meshId")
                    putJsonObject("key") { put(paramId, 0f) }
                    putJsonObject("channels") { put("opacity", 0.5f) }
                }
            },
        )
        val stackAfterMesh = RigModifierStack.fromJson(afterMeshSetDoc.rigEdits.modifierStack!!)
        assertTrue(stackAfterMesh.instances.any { it.type == ModifierAuthorEdits.TYPE && it.targets.isNotEmpty() })

        // Part-level edit at edit_stage="final" also succeeds cleanly.
        val afterPartSetDoc = WorkspaceDocumentEdits.journal(
            afterMeshSetDoc,
            builder.build(afterMeshSetDoc),
            buildJsonArray {
                addJsonObject {
                    put("op", "set")
                    put("edit_stage", "final")
                    put("target", "part:$partId")
                    putJsonObject("key") { put(paramId, 0f) }
                    putJsonObject("channels") { put("opacity", 0.8f) }
                }
            },
        )
        val stackAfterPart = RigModifierStack.fromJson(afterPartSetDoc.rigEdits.modifierStack!!)
        assertTrue(stackAfterPart.instances.any { it.type == ModifierAuthorEdits.TYPE && it.targets.any { t -> t.kind == "part" && t.id == partId } })
    }
}
