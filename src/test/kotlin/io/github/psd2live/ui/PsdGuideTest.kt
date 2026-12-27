package io.github.psd2live.ui

import io.github.psd2live.application.PsdGuideBindings
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.core.MeshComponentSplit
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.I18n
import io.github.psd2live.i18n.tr
import io.github.psd2live.tools.output
import io.github.psd2live.tools.renderPng
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.PsdGuidePage
import io.github.psd2live.ui.views.FaceGrid
import io.github.psd2live.ui.views.GuideRigRenderers
import io.github.psd2live.ui.views.guideRigFrame
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import io.github.psd2live.ui.views.GuideRigCanvas
import io.github.psd2live.ui.views.guidePointer
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.state.*
import io.github.psd2live.ui.views.ModifierCountTier
import io.github.psd2live.ui.views.ModifierPresetCategory
import io.github.psd2live.ui.views.ModifierPresetSelection
import io.github.psd2live.ui.views.ModifierSimulationMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class PsdGuideTest {
    @TempDir lateinit var temp: Path

    @Test fun recentAndDropOpenAnIsolatedGuideAndDiscardKeepsTheOriginal() = editor { vm, workspace ->
        val first = Characters.headPsd(temp)
        val second = Characters.eyesPsd(temp)
        workspace.host.importPsd(first.toString(), discardUnsaved = false, modifiers = io.github.psd2live.application.WorkspaceInitialModifiers.EMPTY)
        val original = workspace.snapshot()
        fun assertOriginal() {
            val current = workspace.snapshot()
            assertEquals(original.projectId, current.projectId)
            assertEquals(original.state, current.state)
            assertEquals(original.historyHeadNodeId, current.historyHeadNodeId)
            assertEquals(original.projectDirty, current.projectDirty)
        }
        var confirmations = 0
        vm.confirmUnsavedChanges = { confirmations++; 2 }

        vm.openRecentFile(second.toString())
        val guide = vm.psdGuide
        assertEquals(TaskProgress(tr("psdGuide.reading")),
            taskProgress(vm.state.value, null, guide = guide.taskProgress))
        settled(guide)
        assertEquals(AppPage.PSD_GUIDE, vm.activePage)
        assertEquals(PsdGuideStep.MODE, guide.step)
        assertOriginal()
        assertEquals(0, confirmations)
        guide.go(PsdGuideStep.SPLIT)
        guide.go(PsdGuideStep.MESH)
        guide.go(PsdGuideStep.BINDING)
        vm.openSettings()
        assertEquals(AppPage.START, vm.activePage)
        assertEquals(StartSection.SETTINGS, vm.startSection)
        vm.showPage(AppPage.PSD_GUIDE)
        assertEquals(PsdGuideStep.BINDING, guide.step)
        vm.closePage(AppPage.PSD_GUIDE)
        assertTrue(guide.confirmDiscard)
        vm.discardPsdGuide()
        assertNull(vm.activePage)
        assertOriginal()

        vm.dropFiles(listOf(second.toFile()), null, null)
        settled(guide)
        assertEquals(second, guide.path)
        assertOriginal()
        assertEquals(0, confirmations)
    }

    @Test fun splitPresetAndAppliedStyleInstallInOneNodeAndSurviveArchiveAndExport() = editor { vm, workspace ->
        val path = Characters.eyesPsd(temp)
        vm.openExternalFile(path.toString())
        val guide = vm.psdGuide
        settled(guide)
        if (guide.step == PsdGuideStep.MODE) guide.go(PsdGuideStep.SPLIT)
        if (!guide.splitScanned) { guide.scan(); settled(guide) }
        captureGuide(vm, "split")
        val original = assertNotNull(guide.splitItems.singleOrNull())
        guide.showSplitPreview(original.offer.layerId)
        captureGuide(vm, "split-focused")
        guide.showSplitPreview(null)
        guide.split(listOf(original))
        settled(guide)
        assertNull(workspace.snapshot().projectId)
        guide.go(PsdGuideStep.MESH)
        captureGuide(vm, "mesh")
        guide.go(PsdGuideStep.BINDING)
        captureGuide(vm, "binding")
        val report = assertNotNull(guide.bindings)
        assertEquals(setOf(Side.LEFT, Side.RIGHT),
            report.layers.filter { it.source.name.startsWith(original.offer.layerName + "-") }.map { it.semantic.side }.toSet())
        val layer = report.layers.single { it.source.name == "top" }
        val correction = PsdGuideBindings.classification(layer).copy(tag = SemanticTag.TOPWEAR)
        guide.classify(layer.source.id.raw, correction)
        settled(guide)
        guide.go(PsdGuideStep.SPLIT)
        guide.go(PsdGuideStep.MESH)
        guide.go(PsdGuideStep.BINDING)
        assertEquals(correction, guide.bindings?.manual?.get(layer.source.id.raw))
        guide.go(PsdGuideStep.PRESET)
        settled(guide)
        guide.selectPreset(ModifierPresetSelection(ModifierPresetCategory.MODERN, ModifierSimulationMode.NONE,
            ModifierCountTier.STANDARD, null))
        settled(guide)
        assertNotNull(guide.preset)
        captureGuide(vm, "preset")
        guide.go(PsdGuideStep.FACE)
        captureGuide(vm, "face")
        val draft = assertNotNull(guide.guide)
        val candidate = assertNotNull(guide.preset)
        val turn = assertNotNull(draft.turn(candidate))
        assertEquals(9, guide.batch.size)
        val previousLoader = Any()
        val loader = Any()
        guide.trackStyleProgress(previousLoader, guide.batch, 0)
        guide.trackStyleProgress(loader, guide.batch, 3)
        guide.clearStyleProgress(previousLoader)
        assertEquals(3f / 9f, taskProgress(vm.state.value, null, guide = guide.taskProgress)?.fraction)
        guide.trackStyleProgress(loader, guide.batch, 9)
        assertNull(guide.taskProgress)
        val option = guide.batch.first()
        val previews = coroutineScope {
            guide.batch.map { style -> async { draft.prepareStyle(candidate, turn, style.values) } }.awaitAll()
        }
        verifyTrackingOnCanvas(previews.first(), turn.x.id, turn.x.min)
        if (System.getenv("PSD2LIVE_TOOLS") == "1") {
            val frames = previews.mapIndexed { index, preview ->
                index to guideRigFrame(preview, mapOf(turn.x.id to turn.x.max))
            }.toMap()
            GuideRigRenderers().use { renderers ->
                renderPng(output("psd-guide").resolve("face-grid-live.png"), 1080, 660, frames = 0) {
                    FaceGrid(guide.batch, frames, emptySet(), option, true, renderers, false, {}, {})
                }
            }
        }
        guide.selectedStyle = option
        guide.applyStyle()
        settled(guide)
        assertEquals(option, guide.appliedStyle)
        assertNull(workspace.snapshot().projectId)

        vm.createPsdGuideProject()
        settled(guide)
        assertEquals(1, workspace.host.history().nodes.size)
        assertEquals(WorkspacePreset.EDIT, vm.state.value.activeWorkspace.preset)
        assertTrue(path.toString() in vm.state.value.recentFiles)
        val parsedStack = RigModifierStack.fromJson(assertNotNull(vm.state.value.rigEdits.modifierStack))
        assertTrue(parsedStack.instances.all { it.presetGroup == "modern-light" })
        val config = parsedStack.instances.single { it.id == turn.instance.id }.config
        val generatedValues = config.getValue("values").jsonObject
        assertEquals(option.values, option.values.keys.associateWith { generatedValues.getValue(it).jsonPrimitive.float })

        val saved = temp.resolve("guided.psd2live")
        vm.saveProjectNow(saved)
        ProjectRepository().open(saved).use { reopened ->
            val document = reopened.history.head().snapshot
            assertEquals(vm.state.value.rigEdits.modifierStack, document.rigEdits.modifierStack)
            assertEquals(vm.state.value.layerOverrides, document.layerOverrides)
            assertTrue(original.offer.layerId in document.deletedLayerIds)
            assertEquals(correction, document.layerOverrides[layer.source.id.raw])
        }
        val output = Files.createDirectory(temp.resolve("export"))
        workspace.host.exportModel(assertNotNull(workspace.host.stateToken()), output.toString())
        Files.walk(output).use { files ->
            val binary = files.filter { it.extension == "moc3" }.findFirst().orElseThrow()
            val exported = io.github.psd2live.targets.cubism.moc3.import.Moc3Import.toIr(Moc3.read(Files.readAllBytes(binary)))
            assertTrue(exported.parameters.any { it.id == StandardParameters.ANGLE_X.raw })
        }
    }

    @Test fun defaultSplitMatchesHorizontalVerticalAndMultiPartNamingRules() {
        fun planFor(vararg centers: Pair<Float, Float>): MeshComponentSplit.Plan {
            val width = centers.size
            val rgba = ByteArray(width * 4) { index -> if (index % 4 == 3) (-1).toByte() else 0 }
            val source = WorkspaceSourceLayer(
                id = LayerId("layer"),
                name = "layer",
                groupPath = "",
                kind = SourceLayerKind.Raster,
                visible = true,
                order = 0,
                bounds = LayerBounds(0, 0, width, 1),
                opacity = 1f,
                clipped = false,
                blend = LayerBlend.Normal,
                channelMask = ChannelMask.ALL,
                raster = LayerRaster(width, 1, rgba),
                sourceAssetId = null,
                sourceSpatialReferenceId = null,
                derived = false,
            )
            val components = centers.map { (x, y) -> MeshComponentSplit.Component(x, y) }
            return MeshComponentSplit.Plan(components, IntArray(width) { it }, source)
        }

        val horizontal = WorkspacePsdGuide.defaultSplit("eyes-id", "eyes", planFor(90f to 20f, 10f to 25f))
        assertEquals("eyes-id", horizontal.id)
        assertEquals(listOf("eyes-l", "eyes-r"), horizontal.names)
        assertEquals(listOf(Side.LEFT, Side.RIGHT), horizontal.sides)

        val vertical = WorkspacePsdGuide.defaultSplit("mouth-id", "mouth", planFor(50f to 80f, 52f to 10f))
        assertEquals("mouth-id", vertical.id)
        assertEquals(listOf("mouth-b", "mouth-t"), vertical.names)
        assertEquals(listOf(Side.NONE, Side.NONE), vertical.sides)

        val threePart = WorkspacePsdGuide.defaultSplit("hair-id", "hair", planFor(90f to 10f, 10f to 20f, 50f to 30f))
        assertEquals("hair-id", threePart.id)
        assertEquals(listOf("hair-1", "hair-2", "hair-3"), threePart.names)
        assertEquals(listOf(Side.NONE, Side.NONE, Side.NONE), threePart.sides)
    }

    @Test fun defaultSplitDoesNotAssignLeftRightToSingleSideOrNonMidlineSplits() {
        fun planAt(offsetX: Int, vararg xs: Int): MeshComponentSplit.Plan {
            val width = (xs.maxOrNull() ?: 0) + 2
            val rgba = ByteArray(width * 4)
            val owners = IntArray(width)
            xs.forEachIndexed { idx, x ->
                rgba[x * 4 + 3] = (-1).toByte()
                owners[x] = idx
            }
            val source = WorkspaceSourceLayer(
                id = LayerId("lash"),
                name = "lash",
                groupPath = "",
                kind = SourceLayerKind.Raster,
                visible = true,
                order = 0,
                bounds = LayerBounds(offsetX, 0, width, 1),
                opacity = 1f,
                clipped = false,
                blend = LayerBlend.Normal,
                channelMask = ChannelMask.ALL,
                raster = LayerRaster(width, 1, rgba),
                sourceAssetId = null,
                sourceSpatialReferenceId = null,
                derived = false,
            )
            val components = xs.map { x -> MeshComponentSplit.Component(x + 0.5f, 0.5f) }
            return MeshComponentSplit.Plan(components, owners, source)
        }

        // An already-sided horizontal two-piece eyelash (e.g. crease + lash) stays numbered, not L/R.
        val alreadySided = WorkspacePsdGuide.defaultSplit(
            "lash-l",
            "eyelash-l",
            planAt(100, 0, 10),
            sourceSide = Side.LEFT,
            midlineX = 50f,
        )
        assertEquals(listOf("eyelash-l-1", "eyelash-l-2"), alreadySided.names)
        assertEquals(listOf(Side.NONE, Side.NONE), alreadySided.sides)

        // Even with Side.NONE, two pieces wholly on one side of faceCenterX do not become L/R.
        val oneSide = WorkspacePsdGuide.defaultSplit(
            "lash-none",
            "eyelash",
            planAt(100, 0, 10),
            sourceSide = Side.NONE,
            midlineX = 50f,
        )
        assertEquals(listOf("eyelash-1", "eyelash-2"), oneSide.names)
        assertEquals(listOf(Side.NONE, Side.NONE), oneSide.sides)

        // Two pieces straddling faceCenterX with Side.NONE still default to mirrored R/L.
        val straddling = WorkspacePsdGuide.defaultSplit(
            "eyes-none",
            "eyes",
            planAt(0, 10, 90),
            sourceSide = Side.NONE,
            midlineX = 50f,
        )
        assertEquals(listOf("eyes-r", "eyes-l"), straddling.names)
        assertEquals(listOf(Side.RIGHT, Side.LEFT), straddling.sides)
    }

    @Test fun skipPsdGuideOnceAppliesDefaultsAndKeepsGuideEnabled() = editor { vm, workspace ->
        val path = Characters.eyesPsd(temp)
        vm.openExternalFile(path.toString())
        val guide = vm.psdGuide
        settled(guide)
        assertEquals(AppPage.PSD_GUIDE, vm.activePage)
        val eyesLayerId = assertNotNull(guide.source).model.analysis.layers.single { it.source.name == "eyes" }.source.id.raw

        vm.skipPsdGuideOnce()
        settled(guide)
        assertFalse(guide.saving)
        assertNull(vm.activePage)
        assertFalse(AppPage.PSD_GUIDE in vm.openPages)
        assertTrue(vm.state.value.showPsdImportGuide)
        assertEquals(WorkspacePreset.EDIT, vm.state.value.activeWorkspace.preset)
        assertEquals(1, workspace.host.history().nodes.size)
        val layers = assertNotNull(vm.state.value.analysis).source.layers
        val splitLayers = layers.filter { it.name.startsWith("eyes-") }
        assertEquals(setOf("eyes-r", "eyes-l"), splitLayers.map { it.name }.toSet())
        assertEquals(
            mapOf("eyes-r" to Side.RIGHT, "eyes-l" to Side.LEFT),
            splitLayers.associate { it.name to vm.state.value.layerOverrides[it.id.raw]?.side },
        )
        assertTrue(eyesLayerId in vm.state.value.deletedLayerIds)
        val stack = RigModifierStack.fromJson(assertNotNull(vm.state.value.rigEdits.modifierStack))
        assertTrue(stack.instances.isNotEmpty())
        assertTrue(stack.instances.all { it.presetGroup == "modern" })
    }

    @Test fun disablePsdGuideAndImportBypassesGuideOnSubsequentOpens() = editor { vm, workspace ->
        val previousShowGuide = AppSettings.showPsdImportGuide
        try {
            val first = Characters.eyesPsd(Files.createDirectory(temp.resolve("first"))).toAbsolutePath().normalize()
            val second = Characters.eyesPsd(Files.createDirectory(temp.resolve("second"))).toAbsolutePath().normalize()
            vm.confirmUnsavedChanges = { 1 }

            vm.openExternalFile(first.toString())
            val guide = vm.psdGuide
            settled(guide)
            assertEquals(AppPage.PSD_GUIDE, vm.activePage)

            vm.disablePsdGuideAndImport()
            settled(guide)
            assertFalse(guide.saving)
            assertFalse(vm.state.value.showPsdImportGuide)
            assertTrue(AppPrompt.PSD_IMPORT_GUIDE in vm.state.value.mutedPrompts)
            assertFalse(AppSettings.showPsdImportGuide)
            assertNull(vm.activePage)
            assertFalse(AppPage.PSD_GUIDE in vm.openPages)
            assertEquals(WorkspacePreset.EDIT, vm.state.value.activeWorkspace.preset)
            assertEquals(1, workspace.host.history().nodes.size)
            assertEquals(first.toString(), vm.state.value.inputPath)
            val firstSplitLayers = assertNotNull(vm.state.value.analysis).source.layers.filter { it.name.startsWith("eyes-") }
            assertEquals(setOf("eyes-r", "eyes-l"), firstSplitLayers.map { it.name }.toSet())
            val firstStack = RigModifierStack.fromJson(assertNotNull(vm.state.value.rigEdits.modifierStack))
            assertTrue(firstStack.instances.isNotEmpty())
            assertTrue(firstStack.instances.all { it.presetGroup == "modern" })

            vm.openExternalFile(second.toString())
            settled(guide)
            assertFalse(guide.saving)
            assertNull(guide.path)
            assertNull(vm.activePage)
            assertFalse(AppPage.PSD_GUIDE in vm.openPages)
            assertEquals(second.toString(), vm.state.value.inputPath)
            assertEquals(1, workspace.host.history().nodes.size)
            val secondSplitLayers = assertNotNull(vm.state.value.analysis).source.layers.filter { it.name.startsWith("eyes-") }
            assertEquals(setOf("eyes-r", "eyes-l"), secondSplitLayers.map { it.name }.toSet())
            val secondStack = RigModifierStack.fromJson(assertNotNull(vm.state.value.rigEdits.modifierStack))
            assertTrue(secondStack.instances.isNotEmpty())
            assertTrue(secondStack.instances.all { it.presetGroup == "modern" })

            vm.openRecentFile(first.toString())
            settled(guide)
            assertFalse(guide.saving)
            assertNull(guide.path)
            assertNull(vm.activePage)
            assertFalse(AppPage.PSD_GUIDE in vm.openPages)
            assertEquals(first.toString(), vm.state.value.inputPath)
            assertEquals(1, workspace.host.history().nodes.size)
            val recentSplitLayers = assertNotNull(vm.state.value.analysis).source.layers.filter { it.name.startsWith("eyes-") }
            assertEquals(setOf("eyes-r", "eyes-l"), recentSplitLayers.map { it.name }.toSet())
        } finally {
            AppSettings.setPromptEnabled(AppPrompt.PSD_IMPORT_GUIDE, previousShowGuide)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private suspend fun verifyTrackingOnCanvas(preview: io.github.psd2live.application.WorkspacePsdGuide.Preview,
                                                axis: io.github.psd2live.rig.model.ParameterId, padValue: Float) {
        val pose = mapOf(axis to padValue)
        io.github.psd2live.core.NativePreview.evaluate(preview.model, pose, allowSchedule = true)
        io.github.psd2live.core.NativePreview.awaitIdle()
        var cursor by mutableStateOf<Offset?>(null)
        GuideRigRenderers().use { renderers ->
            val scene = ImageComposeScene(320, 220, density = Density(1f), coroutineContext = currentCoroutineContext()) {
                GuideRigCanvas(guideRigFrame(preview, pose, cursor), renderers,
                    Modifier.fillMaxSize().guidePointer(true) { cursor = it })
            }
            try {
                fun snapshot(time: Long): ByteArray = scene.render(time).use { image ->
                    requireNotNull(image.encodeToData()).use { it.bytes }
                }
                val base = snapshot(0)
                scene.sendPointerEvent(PointerEventType.Move, Offset(300f, 110f))
                val tracked = snapshot(16_000_000)
                assertNotNull(cursor)
                assertFalse(base.contentEquals(tracked), "Pointer tracking must move the rendered rig")
                scene.sendPointerEvent(PointerEventType.Exit, Offset(321f, 110f))
                val restored = snapshot(32_000_000)
                assertNull(cursor)
                assertContentEquals(base, restored, "Leaving the canvas must restore the pad's pose")
            } finally {
                scene.close()
            }
        }
    }

    @Test fun manualModeSkipsAutoStepsAndInstallsCleanEmptyRig() = editor { vm, workspace ->
        val previousMode = AppSettings.psdImportMode
        try {
            val path = Characters.eyesPsd(temp)
            vm.openExternalFile(path.toString())
            val guide = vm.psdGuide
            settled(guide)
            assertEquals(PsdGuideStep.MODE, guide.step)

            guide.selectImportMode(PsdImportMode.MANUAL)
            assertEquals(listOf(PsdGuideStep.MODE, PsdGuideStep.SPLIT, PsdGuideStep.MESH), guide.steps)
            assertFalse(PsdGuideStep.BINDING in guide.steps)
            assertFalse(PsdGuideStep.PRESET in guide.steps)
            assertFalse(PsdGuideStep.FACE in guide.steps)

            guide.go(PsdGuideStep.SPLIT)
            assertEquals(PsdGuideStep.SPLIT, guide.step)
            assertEquals(PsdGuideStep.MESH, guide.nextStep)
            assertNotNull(guide.finalCandidate)

            // Uncheck split and advance through the Mesh step before creating the manual project.
            guide.splitItems.forEach { it.isSelected = false }
            guide.advanceFromSplit()
            settled(guide)
            assertEquals(PsdGuideStep.MESH, guide.step)
            assertNull(guide.nextStep)
            assertNotNull(guide.finalCandidate)
            vm.createPsdGuideProject()
            settled(guide)

            assertNull(vm.activePage)
            assertEquals(1, workspace.host.history().nodes.size)
            val stackRaw = vm.state.value.rigEdits.modifierStack
            assertTrue(stackRaw == null || RigModifierStack.fromJson(stackRaw).instances.isEmpty())

            // Skipping the guide while manual mode is selected must also keep an empty manual rig.
            vm.confirmUnsavedChanges = { 1 }
            vm.openExternalFile(path.toString())
            settled(guide)
            assertEquals(PsdImportMode.MANUAL, guide.importMode)
            vm.skipPsdGuideOnce()
            settled(guide)
            assertNull(vm.activePage)
            val skippedStack = vm.state.value.rigEdits.modifierStack
            assertTrue(skippedStack == null || RigModifierStack.fromJson(skippedStack).instances.isEmpty())
        } finally {
            AppSettings.psdImportMode = previousMode
        }
    }

    @Test fun meshStepAdjustsGlobalAndLayerMeshesPreservesAcrossSplitAndPersistsToProject() = editor { vm, workspace ->
        val path = Characters.eyesPsd(temp)
        vm.openExternalFile(path.toString())
        val guide = vm.psdGuide
        settled(guide)

        guide.go(PsdGuideStep.SPLIT)
        if (!guide.splitScanned) { guide.scan(); settled(guide) }
        guide.splitItems.forEach { it.isSelected = false }
        guide.advanceFromSplit()
        settled(guide)
        assertEquals(PsdGuideStep.MESH, guide.step)

        val draft = assertNotNull(guide.guide)
        val initialSource = assertNotNull(guide.source)
        val initialGlobal = draft.globalMeshSettings(initialSource)
        assertFalse(guide.hasCustomMeshSettings)
        assertEquals(0, guide.meshOverrideCount)

        // Adjust global mesh settings and verify live rebuild + custom state.
        val updatedGlobal = initialGlobal.copy(
            mesh = initialGlobal.mesh.copy(maxEdgeDistance = 18f, interiorDensity = 64f),
            alphaCoverage = !initialGlobal.alphaCoverage,
        )
        guide.applyGlobalMesh(updatedGlobal)
        settled(guide)
        assertTrue(guide.hasCustomMeshSettings)
        val afterGlobal = assertNotNull(guide.source)
        assertEquals(updatedGlobal, draft.globalMeshSettings(afterGlobal))

        // Focus a layer, apply a per-layer mesh override, and render the Mesh guide UI headless.
        val targetLayer = afterGlobal.model.analysis.layers.first { it.source.name == "face" }
        val targetId = targetLayer.source.id.raw
        guide.selectMeshLayer(targetId)
        assertEquals(targetId, guide.meshFocus)
        val layerSettings = draft.layerMeshSettings(afterGlobal, targetId).copy(
            maxEdgeDistance = 10f,
            interiorDensity = 24f,
        )
        guide.applyLayerMesh(targetId, layerSettings)
        settled(guide)
        assertEquals(1, guide.meshOverrideCount)
        assertEquals(layerSettings, assertNotNull(guide.source).document.meshOverrides[targetId])

        ImageComposeScene(width = 960, height = 600, density = Density(1f)) {
            PsdGuidePage(vm)
        }.also { scene ->
            try {
                scene.render(0L)
            } finally {
                scene.close()
            }
        }
        captureGuide(vm, "mesh-focused")

        // Returning to Split and toggling a split must preserve global mesh settings and untouched layer overrides.
        guide.go(PsdGuideStep.SPLIT)
        guide.splitItems.single().isSelected = true
        guide.advanceFromSplit()
        settled(guide)
        assertEquals(PsdGuideStep.MESH, guide.step)
        val afterSplit = assertNotNull(guide.source)
        assertEquals(updatedGlobal, draft.globalMeshSettings(afterSplit))
        assertEquals(layerSettings, afterSplit.document.meshOverrides[targetId])

        // Resetting a single layer override removes only that layer override; global remains customized.
        guide.resetLayerMesh(targetId)
        settled(guide)
        assertEquals(0, guide.meshOverrideCount)
        assertTrue(guide.hasCustomMeshSettings)

        // Re-apply layer override, proceed through Preset, create the project, and verify save/reopen persistence.
        guide.applyLayerMesh(targetId, layerSettings)
        settled(guide)
        assertEquals(1, guide.meshOverrideCount)
        if (PsdGuideStep.BINDING in guide.steps) {
            guide.go(PsdGuideStep.BINDING)
        }
        guide.go(PsdGuideStep.PRESET)
        settled(guide)
        assertNotNull(guide.preset)
        assertEquals(layerSettings, guide.preset?.document?.meshOverrides?.get(targetId))

        vm.createPsdGuideProject()
        settled(guide)
        assertEquals(1, workspace.host.history().nodes.size)
        assertEquals(18f, vm.state.value.meshMaxEdgeDistance)
        assertEquals(64f, vm.state.value.meshInteriorDensity)
        assertEquals(layerSettings, vm.state.value.meshOverrides[targetId])

        val saved = temp.resolve("guided-mesh.psd2live")
        vm.saveProjectNow(saved)
        ProjectRepository().open(saved).use { reopened ->
            val doc = reopened.history.head().snapshot
            assertEquals(layerSettings, doc.meshOverrides[targetId])
            assertEquals(18f, doc.settings["meshMaxEdgeDistance"]?.jsonPrimitive?.float)
            assertEquals(64f, doc.settings["meshInteriorDensity"]?.jsonPrimitive?.float)
        }
    }

    @Test fun meshStepResetAllRestoresInitialDefaults() = editor { vm, _ ->
        val path = Characters.eyesPsd(temp)
        vm.openExternalFile(path.toString())
        val guide = vm.psdGuide
        settled(guide)
        guide.go(PsdGuideStep.SPLIT)
        guide.go(PsdGuideStep.MESH)

        val draft = assertNotNull(guide.guide)
        val initialGlobal = draft.globalMeshSettings(assertNotNull(guide.source))
        val targetId = assertNotNull(guide.source).model.analysis.layers.first().source.id.raw

        guide.applyGlobalMesh(initialGlobal.copy(mesh = initialGlobal.mesh.copy(maxEdgeDistance = 20f)))
        settled(guide)
        guide.applyLayerMesh(targetId, draft.layerMeshSettings(assertNotNull(guide.source), targetId).copy(interiorDensity = 16f))
        settled(guide)
        assertTrue(guide.hasCustomMeshSettings)
        assertEquals(1, guide.meshOverrideCount)

        guide.resetAllMesh()
        settled(guide)
        assertFalse(guide.hasCustomMeshSettings)
        assertEquals(0, guide.meshOverrideCount)
        assertEquals(initialGlobal, draft.globalMeshSettings(assertNotNull(guide.source)))
    }

    @Test fun meshStepDefaultBudgetsAre100PercentAndRoundTripProducesIdenticalMesh() = editor { vm, _ ->
        val path = Characters.eyesPsd(temp)
        vm.openExternalFile(path.toString())
        val guide = vm.psdGuide
        settled(guide)
        guide.go(PsdGuideStep.SPLIT)
        guide.go(PsdGuideStep.MESH)

        val draft = assertNotNull(guide.guide)
        val initial = assertNotNull(guide.source)
        val topLayer = initial.model.analysis.layers.first { it.source.name == "top" }
        val topId = topLayer.source.id.raw
        val initialSettings = draft.layerMeshSettings(initial, topId)
        assertEquals(100, io.github.psd2live.ui.views.MeshBudgetCodec.contourPercent(initialSettings.maxEdgeDistance))
        assertEquals(100, io.github.psd2live.ui.views.MeshBudgetCodec.interiorPercent(initialSettings.interiorDensity))

        fun meshOf(candidate: WorkspacePsdGuide.Candidate) =
            requireNotNull(io.github.psd2live.application.WorkspacePartitionEdits.authoredDrawable(candidate.model, topId)?.second?.mesh)
        val beforeMesh = meshOf(initial)

        // Adjust contour & interior budgets away from default, then return to exact 100% / 100%.
        guide.applyLayerMesh(
            topId,
            initialSettings.copy(
                maxEdgeDistance = io.github.psd2live.ui.views.MeshBudgetCodec.maxEdgeDistance(150),
                interiorDensity = io.github.psd2live.ui.views.MeshBudgetCodec.interiorDensity(150),
            ),
        )
        settled(guide)
        guide.applyLayerMesh(
            topId,
            initialSettings.copy(
                maxEdgeDistance = io.github.psd2live.ui.views.MeshBudgetCodec.maxEdgeDistance(100),
                interiorDensity = io.github.psd2live.ui.views.MeshBudgetCodec.interiorDensity(100),
            ),
        )
        settled(guide)
        val afterRoundTrip = meshOf(assertNotNull(guide.source))
        assertContentEquals(beforeMesh.positions, afterRoundTrip.positions, "Adjusting budget away and back to 100% must reproduce exact vertex positions")
        assertContentEquals(beforeMesh.indices, afterRoundTrip.indices, "Adjusting budget away and back to 100% must reproduce exact triangles")
    }

    @Test fun meshStepHitTestingMatchesVisiblePixelsMeshAndRenderOrder() {
        fun makeQuadLayer(
            id: String,
            order: Int,
            left: Float,
            top: Float,
            w: Int,
            h: Int,
            opaque: (Int, Int) -> Boolean,
        ): io.github.psd2live.ui.views.MeshGuideLayerGeometry {
            val rgba = ByteArray(w * h * 4)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    if (opaque(x, y)) {
                        val o = (y * w + x) * 4
                        rgba[o] = 200.toByte(); rgba[o + 1] = 200.toByte(); rgba[o + 2] = 200.toByte(); rgba[o + 3] = 255.toByte()
                    }
                }
            }
            val right = left + w; val bottom = top + h
            val coords = floatArrayOf(left, top, right, top, right, bottom, left, bottom)
            val indices = intArrayOf(0, 1, 2, 0, 2, 3)
            return io.github.psd2live.ui.views.MeshGuideLayerGeometry(
                layerId = id,
                name = id,
                groupPath = "",
                bounds = io.github.psd2live.document.Bounds(left, top, right, bottom),
                renderOrder = order,
                vertexCount = 4,
                boundaryVertexCount = 4,
                interiorVertexCount = 0,
                triangleCount = 2,
                overridden = false,
                visible = true,
                canvasCoords = coords,
                triangleIndices = indices,
                raster = LayerRaster(w, h, rgba),
                rasterLeft = left,
                rasterTop = top,
                rasterWidth = w.toFloat(),
                rasterHeight = h.toFloat(),
                boundaryVertices = FloatArray(0),
                structureVertices = FloatArray(0),
                fillVertices = FloatArray(0),
                boundaryEdges = FloatArray(0),
                structureEdges = FloatArray(0),
                fillEdges = FloatArray(0),
            )
        }

        // Small background layer sits BEHIND a large foreground arch layer whose center is transparent.
        val backSmall = makeQuadLayer("back", order = 1, left = 40f, top = 40f, w = 80, h = 80) { _, _ -> true }
        val frontArch = makeQuadLayer("front", order = 5, left = 10f, top = 10f, w = 140, h = 140) { x, y ->
            // Hollow arch: top bar (y < 40) and left/right columns (x < 35 || x >= 105) opaque; center transparent.
            y < 40 || x < 35 || x >= 105
        }
        val layers = listOf(backSmall, frontArch)
        val vp = io.github.psd2live.ui.views.MeshGuideViewport(
            canvasSize = androidx.compose.ui.unit.IntSize(800, 600),
            centerX = 100f,
            centerY = 90f,
            scale = 0.45f,
        )

        // 1) Inside frontArch's transparent arch opening (canvas 80, 80): hits ONLY backSmall, NOT frontArch!
        val centerHits = io.github.psd2live.ui.views.hitTestMeshLayers(vp.toCanvas(80f, 80f), vp, layers)
        assertEquals(listOf("back"), centerHits.map { it.layerId }, "Transparent foreground area must not intercept clicks")

        // 2) On overlapping opaque region (canvas 42, 45: frontArch top-left overlaps backSmall): front-most comes FIRST!
        val overlapHits = io.github.psd2live.ui.views.hitTestMeshLayers(vp.toCanvas(42f, 45f), vp, layers)
        assertEquals(listOf("front", "back"), overlapHits.map { it.layerId }, "Overlapping opaque layers must order front-to-back")

        // 3) Outside all opaque/mesh bounds: hits nothing.
        val emptyHits = io.github.psd2live.ui.views.hitTestMeshLayers(vp.toCanvas(5f, 5f), vp, layers)
        assertTrue(emptyHits.isEmpty(), "Empty canvas should hit nothing")
    }

    @Test fun meshOtherLayersModeDefaultsToDimAndSwitchesCleanly() {
        val state = PsdGuideState(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        assertEquals(io.github.psd2live.ui.state.MeshOtherLayersMode.DIM, state.meshOtherLayersMode)
        assertNull(state.meshHoveredLayerId)
        state.meshHoveredLayerId = "layer-1"
        assertEquals("layer-1", state.meshHoveredLayerId)
        state.meshOtherLayersMode = io.github.psd2live.ui.state.MeshOtherLayersMode.HIDE
        assertEquals(io.github.psd2live.ui.state.MeshOtherLayersMode.HIDE, state.meshOtherLayersMode)
        state.meshOtherLayersMode = io.github.psd2live.ui.state.MeshOtherLayersMode.SHOW
        assertEquals(io.github.psd2live.ui.state.MeshOtherLayersMode.SHOW, state.meshOtherLayersMode)
        state.clear()
        assertNull(state.meshHoveredLayerId)
        assertEquals(io.github.psd2live.ui.state.MeshOtherLayersMode.DIM, state.meshOtherLayersMode)
    }

    @Test fun meshBudgetCodecSupportsWideRangeRoundTrip() {
        for (pct in listOf(20, 35, 65, 100, 150, 200, 300, 400)) {
            val edgeDist = io.github.psd2live.ui.views.MeshBudgetCodec.maxEdgeDistance(pct)
            val intDens = io.github.psd2live.ui.views.MeshBudgetCodec.interiorDensity(pct)
            assertEquals(pct, io.github.psd2live.ui.views.MeshBudgetCodec.contourPercent(edgeDist),
                "Backbone budget $pct% -> $edgeDist must round-trip losslessly")
            assertEquals(pct, io.github.psd2live.ui.views.MeshBudgetCodec.interiorPercent(intDens),
                "Fill budget $pct% -> $intDens must round-trip losslessly")
        }
    }

    private fun editor(body: suspend (PSD2LiveViewModel, DesktopWorkspace) -> Unit) = runBlocking<Unit> {
        val previousMode = AppSettings.psdImportMode
        AppSettings.psdImportMode = PsdImportMode.AUTO
        try {
            withContext(Dispatchers.Main) {
                PSD2LiveViewModel().use { vm ->
                    vm.setStateForTest(
                        vm.state.value.copy(
                            atlasSize = 512,
                            exportCmo3 = false,
                            exportMoc3 = true,
                            mutedPrompts = vm.state.value.mutedPrompts - AppPrompt.PSD_IMPORT_GUIDE -
                                AppPrompt.PSD_GUIDE_MODE_STEP - AppPrompt.PSD_GUIDE_STEP_SPLIT -
                                AppPrompt.PSD_GUIDE_STEP_MESH - AppPrompt.PSD_GUIDE_STEP_BINDING -
                                AppPrompt.PSD_GUIDE_STEP_PRESET -
                                AppPrompt.PSD_GUIDE_STEP_FACE - AppPrompt.MESH_SPLITS_ON_IMPORT,
                        ),
                    )
                    DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
                        vm.attachWorkspace(workspace)
                        body(vm, workspace)
                    }
                }
            }
        } finally {
            AppSettings.psdImportMode = previousMode
        }
    }

    private fun captureGuide(vm: PSD2LiveViewModel, step: String) {
        if (System.getenv("PSD2LIVE_TOOLS") != "1") return
        val language = I18n.currentLanguage
        val directory = output("psd-guide")
        try {
            AppLanguage.entries.forEachIndexed { index, locale ->
                val narrow = index % 2 == 1
                I18n.setLanguage(locale, persist = false)
                renderPng(directory.resolve("$step-${locale.tag}.png"), if (narrow) 620 else 1120,
                    630, colors = if (narrow) ToolColors.Light else ToolColors.Dark,
                    fontScale = if (narrow) 1.2f else 1f, frames = 0) { PsdGuidePage(vm) }
            }
        } finally {
            I18n.setLanguage(language, persist = false)
        }
    }

    private suspend fun settled(guide: PsdGuideState) {
        withTimeout(50_000) { guide.awaitIdle() }
        assertFalse(guide.busy)
        assertNull(guide.taskProgress)
        assertNull(guide.error)
    }
}
