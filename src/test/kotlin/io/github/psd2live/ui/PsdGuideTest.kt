/**
 * Integration tests for the PSD import guide workflow, including step routing,
 * split/mesh/binding/preset/face previews, camera interactions, and project persistence.
 */
package io.github.psd2live.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import io.github.psd2live.application.PsdGuideBindings
import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.application.WorkspacePartitionEdits
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.codec.psd.PsdReader
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.MeshComponentSplit
import io.github.psd2live.core.NativePreview
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import io.github.psd2live.ui.components.SplitNamesMode
import io.github.psd2live.ui.state.AppPage
import io.github.psd2live.ui.state.AppPrompt
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.GuideOtherLayersMode
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.state.PsdGuideStep
import io.github.psd2live.ui.state.PsdImportMode
import io.github.psd2live.ui.state.StartSection
import io.github.psd2live.ui.state.TaskProgress
import io.github.psd2live.ui.state.WorkspacePreset
import io.github.psd2live.ui.state.taskProgress
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.BindingGuideControls
import io.github.psd2live.ui.views.BindingGuidePreview
import io.github.psd2live.ui.views.GUIDE_DIMMED_ALPHA
import io.github.psd2live.ui.views.GUIDE_HOVERED_ALPHA
import io.github.psd2live.ui.views.GuideRigCanvas
import io.github.psd2live.ui.views.GuideRigRenderers
import io.github.psd2live.ui.views.GuideViewport
import io.github.psd2live.ui.views.MaterialThumbnails
import io.github.psd2live.ui.views.MeshBudgetCodec
import io.github.psd2live.ui.views.MeshGuideLayerGeometry
import io.github.psd2live.ui.views.MeshGuidePreview
import io.github.psd2live.ui.views.ModifierCountTier
import io.github.psd2live.ui.views.ModifierPresetCategory
import io.github.psd2live.ui.views.ModifierPresetSelection
import io.github.psd2live.ui.views.ModifierSimulationMode
import io.github.psd2live.ui.views.SplitGuidePreview
import io.github.psd2live.ui.views.guidePointer
import io.github.psd2live.ui.views.guideRigFrame
import io.github.psd2live.ui.views.hitTestMeshLayers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.skia.Bitmap
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.extension
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

@Tag("integration")
class PsdGuideTest {
	@TempDir lateinit var temp: Path

	@Test fun recentAndDropOpenAnIsolatedGuideAndDiscardKeepsTheOriginal() = editor { vm, workspace ->
		val first = Characters.headPsd(temp)
		val second = Characters.eyesPsd(temp)
		workspace.host.importPsd(first.toString(), discardUnsaved = false, modifiers = WorkspaceInitialModifiers.EMPTY)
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
		assertEquals(TaskProgress(tr("psdGuide.reading")), taskProgress(vm.state.value, null, guide = guide.taskProgress))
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

	@Test fun splitPresetFaceShuffleAndAppliedStyleInstallInOneNodeAndSurviveArchiveAndExport() = editor { vm, workspace ->
		val path = Characters.eyesPsd(temp)
		vm.openExternalFile(path.toString())
		val guide = vm.psdGuide
		settled(guide)
		if (guide.step == PsdGuideStep.MODE) guide.go(PsdGuideStep.SPLIT)
		if (!guide.splitScanned) { guide.scan(); settled(guide) }
		val original = assertNotNull(guide.splitItems.singleOrNull())
		guide.showSplitPreview(original.offer.layerId)
		assertEquals(original.offer.layerId, guide.splitFocus)
		guide.showSplitPreview(null)
		guide.split(listOf(original))
		settled(guide)
		assertNull(workspace.snapshot().projectId)
		guide.go(PsdGuideStep.MESH)
		guide.go(PsdGuideStep.BINDING)
		val report = assertNotNull(guide.bindings)
		assertEquals(
			setOf(Side.LEFT, Side.RIGHT),
			report.layers.filter { it.source.name.startsWith(original.offer.layerName + "-") }.map { it.semantic.side }.toSet(),
		)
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
		guide.selectPreset(
			ModifierPresetSelection(
				ModifierPresetCategory.MODERN,
				ModifierSimulationMode.NONE,
				ModifierCountTier.STANDARD,
				null,
			),
		)
		settled(guide)
		assertNotNull(guide.preset)

		guide.go(PsdGuideStep.FACE)
		val draft = assertNotNull(guide.guide)
		val candidate = assertNotNull(guide.preset)
		val turn = assertNotNull(draft.turn(candidate))
		assertEquals(9, guide.batch.size)
		assertEquals(draft.turnValues(turn), guide.batch.first().values)
		assertEquals(guide.batch.first(), guide.selectedStyle)
		assertEquals(0, guide.faceFlipGeneration)
		assertNull(guide.faceFlipKeepIndex)

		// Nearby shuffle keeps anchor slot in place; in-place edits do not flip; full shuffle flips all.
		val anchor = guide.batch[2]
		guide.selectedStyle = anchor
		guide.newStyles(nearby = true)
		assertEquals(1, guide.faceFlipGeneration)
		assertEquals(2, guide.faceFlipKeepIndex)
		assertEquals(anchor.values, guide.batch[2].values)
		guide.updateFaceStyleValue("turn", 72f)
		assertEquals(1, guide.faceFlipGeneration)
		assertEquals(72f, guide.batch[2].values["turn"])
		guide.updateFaceStylePreset(1)
		assertEquals(1f, guide.batch[2].values["style"])
		guide.newStyles(nearby = false)
		assertEquals(2, guide.faceFlipGeneration)
		assertNull(guide.faceFlipKeepIndex)
		assertNull(guide.selectedStyle)

		val previousLoader = Any()
		val loader = Any()
		guide.trackStyleProgress(previousLoader, guide.batch, 0)
		guide.trackStyleProgress(loader, guide.batch, 3)
		guide.clearStyleProgress(previousLoader)
		assertEquals(3f / 9f, taskProgress(vm.state.value, null, guide = guide.taskProgress)?.fraction)
		guide.trackStyleProgress(loader, guide.batch, 9)
		assertNull(guide.taskProgress)

		// Prepare only the selected style preview (not all 9) and verify pointer tracking on a compact canvas.
		val option = guide.batch.first()
		val preview = draft.prepareStyle(candidate, turn, option.values)
		verifyTrackingOnCanvas(preview, turn.x.id, turn.x.min)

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
			assertTrue(document.source.layers.none { it.id.raw == original.offer.layerId })
			assertEquals(correction, document.layerOverrides[layer.source.id.raw])
		}
		val exportDir = Files.createDirectory(temp.resolve("export"))
		workspace.host.exportModel(assertNotNull(workspace.host.stateToken()), exportDir.toString())
		Files.walk(exportDir).use { files ->
			val binary = files.filter { it.extension == "moc3" }.findFirst().orElseThrow()
			val exported = Moc3Import.toIr(Moc3.read(Files.readAllBytes(binary)))
			assertTrue(exported.parameters.any { it.id == StandardParameters.ANGLE_X.raw })
		}
	}

	@Test fun skipOnceAppliesDefaultsAndDisableBypassesGuideOnSubsequentOpens() = editor { vm, workspace ->
		val previousShowGuide = AppSettings.showPsdImportGuide
		try {
			val first = Characters.eyesPsd(Files.createDirectory(temp.resolve("first"))).toAbsolutePath().normalize()
			val second = Characters.eyesPsd(Files.createDirectory(temp.resolve("second"))).toAbsolutePath().normalize()
			vm.confirmUnsavedChanges = { 1 }

			// 1. Skip once: applies default split + modern preset while keeping guide enabled.
			vm.openExternalFile(first.toString())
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
			val splitLayers = assertNotNull(vm.state.value.analysis).source.layers.filter { it.name.startsWith("eyes-") }
			assertEquals(setOf("eyes-r", "eyes-l"), splitLayers.map { it.name }.toSet())
			assertEquals(
				mapOf("eyes-r" to Side.RIGHT, "eyes-l" to Side.LEFT),
				splitLayers.associate { it.name to vm.state.value.layerOverrides[it.id.raw]?.side },
			)
			assertTrue(assertNotNull(vm.state.value.analysis).source.layers.none { it.id.raw == eyesLayerId })
			val stack = RigModifierStack.fromJson(assertNotNull(vm.state.value.rigEdits.modifierStack))
			assertTrue(stack.instances.isNotEmpty() && stack.instances.all { it.presetGroup == "modern" })

			// 2. Disable guide and import: mutes prompt and bypasses guide on subsequent opens.
			vm.openExternalFile(first.toString())
			settled(guide)
			assertEquals(AppPage.PSD_GUIDE, vm.activePage)
			vm.disablePsdGuideAndImport()
			settled(guide)
			assertFalse(vm.state.value.showPsdImportGuide)
			assertTrue(AppPrompt.PSD_IMPORT_GUIDE in vm.state.value.mutedPrompts)
			assertFalse(AppSettings.showPsdImportGuide)
			assertNull(vm.activePage)
			assertEquals(first.toString(), vm.state.value.inputPath)

			vm.openExternalFile(second.toString())
			settled(guide)
			assertNull(guide.path)
			assertNull(vm.activePage)
			assertFalse(AppPage.PSD_GUIDE in vm.openPages)
			assertEquals(second.toString(), vm.state.value.inputPath)
			assertEquals(1, workspace.host.history().nodes.size)
		} finally {
			AppSettings.setPromptEnabled(AppPrompt.PSD_IMPORT_GUIDE, previousShowGuide)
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

			guide.go(PsdGuideStep.SPLIT)
			assertEquals(PsdGuideStep.MESH, guide.nextStep)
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
		} finally {
			AppSettings.psdImportMode = previousMode
		}
	}

	@Test fun meshStepBudgetsOverridesResetPreservationAcrossSplitAndPersistence() = editor { vm, workspace ->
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
		val initial = assertNotNull(guide.source)
		val initialGlobal = draft.globalMeshSettings(initial)
		assertFalse(guide.hasCustomMeshSettings)
		assertEquals(0, guide.meshOverrideCount)

		// Default budgets are 100% and adjusting away and back reproduces the exact mesh.
		val topId = initial.model.analysis.layers.first { it.source.name == "top" }.source.id.raw
		val topInitial = draft.layerMeshSettings(initial, topId)
		assertEquals(100, MeshBudgetCodec.contourPercent(topInitial.maxEdgeDistance))
		assertEquals(100, MeshBudgetCodec.interiorPercent(topInitial.interiorDensity))
		fun meshOf(candidate: WorkspacePsdGuide.Candidate) =
			requireNotNull(WorkspacePartitionEdits.authoredDrawable(candidate.model, topId)?.second?.mesh)
		val beforeMesh = meshOf(initial)

		guide.applyLayerMesh(
			topId,
			topInitial.copy(
				maxEdgeDistance = MeshBudgetCodec.maxEdgeDistance(150),
				interiorDensity = MeshBudgetCodec.interiorDensity(150),
			),
		)
		settled(guide)
		guide.applyLayerMesh(
			topId,
			topInitial.copy(
				maxEdgeDistance = MeshBudgetCodec.maxEdgeDistance(100),
				interiorDensity = MeshBudgetCodec.interiorDensity(100),
			),
		)
		settled(guide)
		val afterRoundTrip = meshOf(assertNotNull(guide.source))
		assertContentEquals(beforeMesh.positions, afterRoundTrip.positions)
		assertContentEquals(beforeMesh.indices, afterRoundTrip.indices)

		// Reset all clears global and per-layer overrides cleanly.
		val updatedGlobal = initialGlobal.copy(
			mesh = initialGlobal.mesh.copy(maxEdgeDistance = 18f, interiorDensity = 64f),
			alphaCoverage = !initialGlobal.alphaCoverage,
		)
		guide.applyGlobalMesh(updatedGlobal)
		settled(guide)
		val faceId = assertNotNull(guide.source).model.analysis.layers.first { it.source.name == "face" }.source.id.raw
		guide.selectMeshLayer(faceId)
		assertEquals(faceId, guide.meshFocus)
		val layerSettings = draft.layerMeshSettings(assertNotNull(guide.source), faceId).copy(maxEdgeDistance = 10f, interiorDensity = 24f)
		guide.applyLayerMesh(faceId, layerSettings)
		settled(guide)
		assertTrue(guide.hasCustomMeshSettings)
		assertEquals(2, guide.meshOverrideCount)

		guide.resetAllMesh()
		settled(guide)
		assertFalse(guide.hasCustomMeshSettings)
		assertEquals(0, guide.meshOverrideCount)
		assertEquals(initialGlobal, draft.globalMeshSettings(assertNotNull(guide.source)))

		// Re-apply global + face override, verify split preserves them, single-layer reset works, and archive persists.
		guide.applyGlobalMesh(updatedGlobal)
		settled(guide)
		guide.applyLayerMesh(faceId, layerSettings)
		settled(guide)
		assertEquals(1, guide.meshOverrideCount)

		guide.go(PsdGuideStep.SPLIT)
		guide.splitItems.single().isSelected = true
		guide.advanceFromSplit()
		settled(guide)
		assertEquals(PsdGuideStep.MESH, guide.step)
		val afterSplit = assertNotNull(guide.source)
		assertEquals(updatedGlobal, draft.globalMeshSettings(afterSplit))
		assertEquals(layerSettings, afterSplit.document.meshOverrides[faceId])

		guide.resetLayerMesh(faceId)
		settled(guide)
		assertEquals(0, guide.meshOverrideCount)
		assertTrue(guide.hasCustomMeshSettings)

		guide.applyLayerMesh(faceId, layerSettings)
		settled(guide)
		if (PsdGuideStep.BINDING in guide.steps) guide.go(PsdGuideStep.BINDING)
		guide.go(PsdGuideStep.PRESET)
		settled(guide)
		assertEquals(layerSettings, guide.preset?.document?.meshOverrides?.get(faceId))

		vm.createPsdGuideProject()
		settled(guide)
		assertEquals(1, workspace.host.history().nodes.size)
		assertEquals(18f, vm.state.value.meshMaxEdgeDistance)
		assertEquals(64f, vm.state.value.meshInteriorDensity)
		assertEquals(layerSettings, vm.state.value.meshOverrides[faceId])

		val saved = temp.resolve("guided-mesh.psd2live")
		vm.saveProjectNow(saved)
		ProjectRepository().open(saved).use { reopened ->
			val doc = reopened.history.head().snapshot
			assertEquals(layerSettings, doc.meshOverrides[faceId])
			assertEquals(18f, doc.settings["meshMaxEdgeDistance"]?.jsonPrimitive?.float)
			assertEquals(64f, doc.settings["meshInteriorDensity"]?.jsonPrimitive?.float)
		}
	}

	@Test fun guideRouteSkipsAutomaticBindingsRechecksOnSplitAndHonorsMutedSteps() = runBlocking<Unit> {
		val previousMode = AppSettings.psdImportMode
		AppSettings.psdImportMode = PsdImportMode.AUTO
		try {
			// 1. Automatic binding correction skips BINDING step and preserves automatic overrides.
			val autoPath = eyeWhitePsd(Characters.eyed().source, setOf("white_r", "white_l"), "eye-auto.psd")
			withMutedModeGuide(autoPath) { guide ->
				val report = assertNotNull(guide.bindings)
				assertEquals(setOf(Side.LEFT, Side.RIGHT), report.automatic.values.map { it.side }.toSet())
				assertTrue(report.findings.all { it.kind == PsdGuideBindings.Kind.MISSING })
				assertFalse(PsdGuideStep.BINDING in guide.steps)
				guide.go(PsdGuideStep.MESH)
				assertEquals(PsdGuideStep.PRESET, guide.nextStep)
				guide.go(PsdGuideStep.PRESET)
				settled(guide)
				val overrides = assertNotNull(guide.preset).document.layerOverrides
				report.automatic.forEach { (id, correction) -> assertEquals(correction, overrides[id]) }
				guide.reviewAutomaticBindings()
				assertEquals(PsdGuideStep.BINDING, guide.step)
			}

			// 2. Ambiguous binding route updates when splitting / unchecking, and custom split validates duplicate names.
			val eyesPath = Characters.eyesPsd(temp)
			val ambigPath = eyeWhitePsd(PsdReader.read(Files.readAllBytes(eyesPath)), setOf("eyes"), "eye-ambig.psd")
			withMutedModeGuide(ambigPath) { guide ->
				if (!guide.splitScanned) { guide.scan(); settled(guide) }
				val item = guide.splitItems.single()
				assertTrue(PsdGuideStep.BINDING in guide.steps)
				item.mode = SplitNamesMode.CUSTOM
				assertEquals(setOf(Side.LEFT, Side.RIGHT), item.generatedNamesAndSides().second.toSet())
				item.customNames = listOf("eye_a", "eye_a")
				assertFalse(guide.splitDraftValid)
				guide.advanceFromSplit()
				assertEquals(PsdGuideStep.SPLIT, guide.step)

				item.mode = SplitNamesMode.LR
				assertTrue(guide.splitDraftValid)
				guide.advanceFromSplit()
				settled(guide)
				assertEquals(PsdGuideStep.MESH, guide.step)
				assertFalse(PsdGuideStep.BINDING in guide.steps)

				guide.go(PsdGuideStep.SPLIT)
				guide.splitItems.single().isSelected = false
				guide.advanceFromSplit()
				settled(guide)
				assertTrue(PsdGuideStep.BINDING in guide.steps)
				assertFalse(guide.splitItems.single().isSelected)
			}

			// 3. Muting MODE/SPLIT/MESH/BINDING jumps straight to PRESET and prepares finalCandidate.
			withContext(Dispatchers.Main) {
				PSD2LiveViewModel().use { vm ->
					vm.setStateForTest(
						vm.state.value.copy(
							atlasSize = 512,
							mutedPrompts = setOf(
								AppPrompt.PSD_GUIDE_MODE_STEP,
								AppPrompt.PSD_GUIDE_STEP_SPLIT,
								AppPrompt.PSD_GUIDE_STEP_MESH,
								AppPrompt.PSD_GUIDE_STEP_BINDING,
							),
						),
					)
					DesktopWorkspace(vm, temp.resolve("store-muted")).use { workspace ->
						vm.attachWorkspace(workspace)
						vm.openPsdGuide(eyesPath)
						settled(vm.psdGuide)
						assertEquals(PsdGuideStep.PRESET, vm.psdGuide.step)
						assertEquals(listOf(PsdGuideStep.PRESET, PsdGuideStep.FACE), vm.psdGuide.steps)
						assertNotNull(vm.psdGuide.preset)
						assertNotNull(vm.psdGuide.finalCandidate)
					}
				}
			}
		} finally {
			AppSettings.psdImportMode = previousMode
		}
	}

	@Test fun bindingStepShowsTheFocusedLayerItself() = editor { vm, _ ->
		vm.openExternalFile(Characters.figurePsd(temp).toString())
		val guide = vm.psdGuide
		settled(guide)
		val source = assertNotNull(guide.source)
		fun focus(vararg names: String) { guide.bindingFocus = names.map { guide.layer(it).source.id.raw } }

		// The scene has the PSD's size, so its pixels are the canvas's.
		SceneProbe(420, 420, currentCoroutineContext()) { BindingGuidePreview(guide, source, vm.state.value.keymap) }.use { probe ->
			val covered = 210 to 100 // The face lies over the back hair here.
			val aside = 210 to 270 // Only the skirt.
			val face = guide.layer("face").pixel(covered)
			val hair = guide.layer("back_hair").pixel(covered)
			val skirt = guide.layer("skirt").pixel(aside)
			assertEquals(listOf(face, skirt), probe.pixels(covered, aside))

			focus("back_hair")
			probe.until("The focused layer must show through the layers above it") { probe.pixels(covered).single() == hair }
			val dimmed = probe.pixels(aside).single()
			guide.bindingOtherLayersMode = GuideOtherLayersMode.HIDE
			val (alone, background) = probe.pixels(covered, aside)
			assertEquals(hair, alone)
			assertTrue(background in setOf(ToolColors.Dark.checkerLight.toArgb(), ToolColors.Dark.checkerDark.toArgb()), "The other layers must be gone")
			assertMix(skirt, background, GUIDE_DIMMED_ALPHA, dimmed)

			// A hidden layer under the pointer shows itself, not an empty frame.
			probe.move(Offset(60f, 270f)) // The first event only enters the canvas.
			probe.move(Offset(aside.first.toFloat(), aside.second.toFloat()))
			probe.until("The hovered layer must show") { probe.pixels(aside).single() != background }
			assertMix(skirt, background, GUIDE_HOVERED_ALPHA, probe.pixels(aside).single())
			probe.move(Offset(60f, 270f))
			assertEquals(background, probe.pixels(aside).single())

			// Several focused layers, as a duplicate finding selects them, keep the PSD's stacking.
			focus("face", "back_hair", "skirt")
			probe.until("All focused layers must show") { probe.pixels(covered, aside) == listOf(face, skirt) }

			focus("back_hair")
			guide.bindingOtherLayersMode = GuideOtherLayersMode.SHOW
			assertEquals(skirt, probe.pixels(aside).single())
		}
	}

	@Test fun bindingFocusClearsBesideTheLayersAndOnASecondClickInTheList() = editor { vm, _ ->
		vm.openExternalFile(Characters.figurePsd(temp).toString())
		val guide = vm.psdGuide
		settled(guide)
		val source = assertNotNull(guide.source)
		SceneProbe(420, 420, currentCoroutineContext()) { BindingGuidePreview(guide, source, vm.state.value.keymap) }.use { probe ->
			probe.pixels()
			probe.click(Offset(210f, 270f))
			assertEquals(listOf(guide.layer("skirt").source.id.raw), guide.bindingFocus)
			probe.pixels()
			probe.click(Offset(60f, 270f))
			assertEquals(emptyList(), guide.bindingFocus)
		}
		SceneProbe(420, 1200, currentCoroutineContext()) { BindingGuideControls(guide) }.use { probe ->
			probe.click("back_hair")
			assertEquals(listOf(guide.layer("back_hair").source.id.raw), guide.bindingFocus)
			probe.click("front_hair")
			assertEquals(listOf(guide.layer("front_hair").source.id.raw), guide.bindingFocus)
			probe.click("front_hair")
			assertEquals(emptyList(), guide.bindingFocus)
		}
	}

	/** The canvases of the steps that pick layers, around [middle] of a scene of 840 by 600, and the eyes as their selection. */
	private class CanvasStep(
		val name: String,
		val middle: Offset,
		val preview: @Composable () -> Unit,
		val select: () -> Unit,
		val hasSelection: () -> Boolean,
		val clear: () -> Unit,
	)

	private suspend fun canvasSteps(vm: PSD2LiveViewModel): List<CanvasStep> {
		vm.openExternalFile(Characters.eyesPsd(temp).toString())
		val guide = vm.psdGuide
		settled(guide)
		if (!guide.splitScanned) { guide.scan(); settled(guide) }
		val source = assertNotNull(guide.source)
		val keymap = vm.state.value.keymap
		val eyes = guide.splitItems.single().offer.layerId
		return listOf(
			CanvasStep("Split", Offset(420f, 300f), { SplitGuidePreview(guide, source, keymap) },
				{ guide.showSplitPreview(eyes) }, { guide.splitFocus == eyes }, { guide.showSplitPreview(null) }),
			// Right of its layer list.
			CanvasStep("Mesh", Offset(530f, 300f), { MeshGuidePreview(guide, source, keymap) },
				{ guide.selectMeshLayer(eyes) }, { guide.meshFocus == eyes }, { guide.selectMeshLayer(null) }),
			CanvasStep("Binding", Offset(420f, 300f), { BindingGuidePreview(guide, source, keymap) },
				{ guide.bindingFocus = listOf(eyes) }, { guide.bindingFocus == listOf(eyes) }, { guide.bindingFocus = emptyList() }),
		)
	}

	@Test fun everyCanvasOfTheGuideZoomsAndPansUnderTheMouse() = editor { vm, _ ->
		for (step in canvasSteps(vm)) SceneProbe(840, 600, currentCoroutineContext(), step.preview).use { probe ->
			// On the top, the skirt and the end of a leg, clear of the eyes the steps mark.
			fun onArtwork(by: Offset) = listOf(Offset(0f, -40f), Offset(20f, 60f), Offset(-30f, 250f))
				.map { step.middle + it + by }.map { it.x.toInt() to it.y.toInt() }.toTypedArray()
			val artwork = probe.pixels(*onArtwork(Offset.Zero))
			val background = setOf(ToolColors.Dark.checkerLight.toArgb(), ToolColors.Dark.checkerDark.toArgb())
			assertTrue(artwork.none { it in background }, step.name)

			val by = Offset(70f, -30f)
			for (button in listOf(PointerButton.Primary, PointerButton.Tertiary)) {
				probe.drag(step.middle, by, button)
				assertEquals(artwork, probe.pixels(*onArtwork(by)), "${step.name}, $button")
				probe.drag(step.middle, -by, button)
				assertEquals(artwork, probe.pixels(*onArtwork(Offset.Zero)), "${step.name}, $button")
			}
			assertFalse(step.hasSelection(), "A drag in ${step.name} must not select")

			probe.wheel(step.middle, 3f)
			assertTrue(probe.pixels(*onArtwork(Offset.Zero)).last() in background, "${step.name} must zoom out")
			probe.move(step.middle + Offset(250f, -200f)) // Beside the artwork, where nothing lights up.
			probe.key(Key.MoveHome)
			probe.until("${step.name} must show everything again") { probe.pixels(*onArtwork(Offset.Zero)) == artwork }
		}
	}

	@Test fun onlyTheSplitStepDropsASelectionThatLeavesTheView() = editor { vm, _ ->
		for (step in canvasSteps(vm)) SceneProbe(840, 600, currentCoroutineContext(), step.preview).use { probe ->
			probe.pixels()
			step.select()
			repeat(3) { probe.pixels() } // The camera glides to the eyes where the step frames its selection.
			fun belowTheEyes(draggedBy: Int) = 420 + draggedBy to 450
			val face = probe.pixels(belowTheEyes(0))
			if (step.name != "Binding") {
				step.clear()
				repeat(3) { probe.pixels() }
				probe.drag(step.middle, Offset(90f, 40f))
				step.select()
				probe.until("${step.name} must frame a selection wherever the view was moved") { probe.pixels(belowTheEyes(0)) == face }
			}

			probe.drag(step.middle, Offset(-220f, 0f))
			probe.pixels()
			assertTrue(step.hasSelection(), step.name)
			if (step.name != "Binding") { // Which frames a selection only on request.
				probe.key(Key.F)
				probe.until("${step.name} must frame the selection again") { probe.pixels(belowTheEyes(0)) == face }
				probe.drag(step.middle, Offset(-220f, 0f))
			}
			probe.drag(step.middle, Offset(-170f, 0f))
			repeat(3) { probe.pixels() }
			if (step.name == "Split") {
				assertFalse(step.hasSelection())
				assertEquals(face, probe.pixels(belowTheEyes(-390)), "The view must stay where it was dragged")
			} else {
				assertTrue(step.hasSelection(), step.name)
			}
		}
	}

	@Test fun theSplitStepKeepsItsSelectionCloseToTheView() = editor { vm, _ ->
		val split = canvasSteps(vm).first()
		var size by mutableStateOf(DpSize(840.dp, 600.dp))
		SceneProbe(840, 600, currentCoroutineContext()) { Box(Modifier.fillMaxSize()) { Box(Modifier.size(size)) { split.preview() } } }.use { probe ->
			fun select() {
				split.select()
				repeat(3) { probe.pixels() }
				assertTrue(split.hasSelection())
			}
			/** [move] keeps the selection as often as [times] says, and drops it once more. */
			fun dropsAfter(times: Int, what: String, move: () -> Unit) {
				select()
				repeat(times) { move() }
				probe.pixels()
				assertTrue(split.hasSelection(), "$what, $times times")
				move()
				probe.pixels()
				assertFalse(split.hasSelection(), "$what, once more")
			}
			probe.pixels()
			// 1.15 to the 4th is 1.75 times farther away, to the 5th 2.01 times: the limit is at 1 / 0.55.
			dropsAfter(4, "Zooming out") { probe.wheel(split.middle, 1f) }
			// And 2.31 and 2.66 times closer: here it is at 2.6.
			dropsAfter(6, "Zooming in") { probe.wheel(split.middle, -1f) }
			// 44% of the canvas are 264 pixels down and 369 across.
			dropsAfter(4, "Dragging up") { probe.drag(split.middle, Offset(0f, -60f)) }
			dropsAfter(4, "Dragging down") { probe.drag(split.middle, Offset(0f, 60f)) }
			dropsAfter(6, "Dragging to the side") { probe.drag(split.middle, Offset(60f, 0f)) }

			// Another size of the canvas is neither: the focused layer is as much in the middle as it was.
			for ((from, to) in listOf(DpSize(420.dp, 300.dp) to DpSize(840.dp, 600.dp), DpSize(840.dp, 600.dp) to DpSize(420.dp, 300.dp))) {
				size = from
				select()
				val middle = Offset(from.width.value / 2, from.height.value / 2)
				probe.drag(middle, Offset(12f, 0f))
				probe.wheel(middle, if (from.width < to.width) 1f else -1f)
				size = to
				repeat(3) { probe.pixels() }
				probe.drag(Offset(to.width.value / 2, to.height.value / 2), Offset(8f, 0f))
				probe.pixels()
				assertTrue(split.hasSelection(), "$from to $to")
				split.clear()
				repeat(3) { probe.pixels() }
			}
		}
	}

	@Test fun escapeAndHomeDropTheSelectionAsEachStepDoes() = editor { vm, _ ->
		for (step in canvasSteps(vm)) SceneProbe(840, 600, currentCoroutineContext(), step.preview).use { probe ->
			probe.drag(step.middle, Offset(20f, 0f)) // Which gives the canvas the keys.
			for ((key, keeps) in listOf(Key.Escape to false, Key.MoveHome to (step.name == "Binding"))) {
				step.select()
				probe.pixels()
				probe.key(key)
				probe.pixels()
				assertEquals(keeps, step.hasSelection(), "${step.name}, $key")
			}
			// A chip of the bar leaves the keys to the canvas.
			val chip = when (step.name) {
				"Mesh" -> tr("psdGuide.mesh.fitView")
				"Binding" -> tr("psdGuide.binding.zoomAll")
				else -> continue
			}
			step.select()
			probe.click(chip)
			probe.pixels()
			assertTrue(step.hasSelection(), step.name)
			probe.key(Key.Escape)
			assertFalse(step.hasSelection(), "${step.name} after a click on '$chip'")
		}
	}

	@Test fun aSecondClickOnTheOnlyLayerThereClearsTheMeshFocus() = editor { vm, _ ->
		val mesh = canvasSteps(vm)[1]
		val guide = vm.psdGuide
		SceneProbe(840, 600, currentCoroutineContext(), mesh.preview).use { probe ->
			probe.pixels()
			probe.click(mesh.middle + Offset(-30f, 250f)) // The end of a leg.
			assertNotNull(guide.meshFocus)
			repeat(3) { probe.pixels() } // The camera brings it into the middle.
			probe.click(mesh.middle)
			assertNull(guide.meshFocus)
		}
	}

	@Test fun theMeshCameraStaysOnAFramedLayerWhoseBoundsChange() = editor { vm, _ ->
		// A higher alpha threshold leaves nothing of this layer but a strip at its right end, and narrows the character.
		val figure = Characters.figure().source
		val glow = WorkspaceSourceLayer(LayerId("glow"), "glow", "", SourceLayerKind.Raster, true, 9, LayerBounds(10, 300, 130, 100), 1f,
			false, LayerBlend.Normal, ChannelMask.ALL,
			LayerRaster(130, 100, ByteArray(130 * 100 * 4) { if (it % 4 != 3) 90 else if (it / 4 % 130 > 100) -1 else 20 }), null, null, false)
		val psd = PsdWriter.write(figure.widthPx, figure.heightPx, figure.layers + glow, figure.groups)
		vm.openExternalFile(Files.write(temp.resolve("glow.psd"), psd).toString())
		val guide = vm.psdGuide
		settled(guide)
		fun source() = assertNotNull(guide.source)
		for (width in listOf(600, 840)) {
			guide.applyGlobalMesh(assertNotNull(guide.guide).globalMeshSettings(source()).copy(alphaThreshold = 1))
			settled(guide)
			guide.selectMeshLayer(source().model.analysis.layers.single { it.source.name == "glow" }.source.id.raw)
			SceneProbe(width, 600, currentCoroutineContext()) { MeshGuidePreview(guide, source(), vm.state.value.keymap) }.use { probe ->
				val middle = (width + 220) / 2
				val around = (-100..100 step 4).flatMap { listOf(middle + it to 300, middle to 300 + it) }.toTypedArray()
				probe.pixels()
				guide.applyGlobalMesh(assertNotNull(guide.guide).globalMeshSettings(source()).copy(alphaThreshold = 30))
				settled(guide)
				repeat(4) { probe.pixels() }
				val followed = probe.pixels(*around)
				probe.click(tr("psdGuide.mesh.fitView"))
				repeat(3) { probe.pixels() }
				assertEquals(probe.pixels(*around), followed, "On a canvas in $width pixels")
			}
		}
	}

	@Test fun theBindingStepNamesOnlyLayersInView() = editor { vm, _ ->
		val binding = canvasSteps(vm).last()
		SceneProbe(840, 600, currentCoroutineContext(), binding.preview).use { probe ->
			vm.psdGuide.bindingOtherLayersMode = GuideOtherLayersMode.SHOW
			val edge = (60..540 step 2).map { 825 to it }.toTypedArray()
			probe.drag(binding.middle, Offset(400f, 0f))
			probe.drag(Offset(100f, 300f), Offset(400f, 0f))
			probe.move(Offset(100f, 300f))
			val empty = probe.pixels(*edge)
			binding.select()
			probe.pixels()
			assertEquals(empty, probe.pixels(*edge))
		}
	}

	@Test fun theBarOfTheBindingStepFitsANarrowCanvas() = editor { vm, _ ->
		val binding = canvasSteps(vm).last()
		SceneProbe(200, 400, currentCoroutineContext(), binding.preview).use { probe ->
			binding.select()
			repeat(3) { probe.pixels() }
			val chips = listOf("psdGuide.binding.zoomAll", "psdGuide.binding.zoomFocus", "psdGuide.mesh.others.dim",
				"psdGuide.mesh.others.hide", "psdGuide.mesh.others.show").map { probe.bounds(tr(it)) }
			for (chip in chips) assertTrue(chip.left >= 0f && chip.right <= 200f && chip.width > 20f, "$chips")
			for ((index, chip) in chips.withIndex()) assertTrue(chips.drop(index + 1).none { it.overlaps(chip) }, "$chips")
		}
	}

	@Test fun tuningTheMeshLeavesAMovedViewAlone() = editor { vm, _ ->
		// A glow beside the figure that only a low alpha threshold counts as artwork.
		val figure = Characters.figure().source
		val glow = WorkspaceSourceLayer(LayerId("glow"), "glow", "", SourceLayerKind.Raster, true, 9, LayerBounds(10, 300, 40, 40), 1f,
			false, LayerBlend.Normal, ChannelMask.ALL, LayerRaster(40, 40, ByteArray(40 * 40 * 4) { if (it % 4 == 3) 20 else 90 }), null, null, false)
		val psd = PsdWriter.write(figure.widthPx, figure.heightPx, figure.layers + glow, figure.groups)
		vm.openExternalFile(Files.write(temp.resolve("glow.psd"), psd).toString())
		val guide = vm.psdGuide
		settled(guide)
		fun source() = assertNotNull(guide.source)
		SceneProbe(840, 600, currentCoroutineContext()) { MeshGuidePreview(guide, source(), vm.state.value.keymap) }.use { probe ->
			probe.pixels()
			probe.drag(Offset(530f, 300f), Offset(70f, -30f))
			probe.wheel(Offset(530f, 300f), -2f)
			probe.move(Offset(800f, 560f)) // Beside the artwork, where nothing lights up.
			val artwork = arrayOf(600 to 230, 620 to 330, 570 to 520)
			val before = probe.pixels(*artwork)

			val character = source().model.analysis.anchors.character
			guide.applyGlobalMesh(assertNotNull(guide.guide).globalMeshSettings(source()).copy(alphaThreshold = 30))
			settled(guide)
			assertNotEquals(character, source().model.analysis.anchors.character, "What the overview shows must have changed")
			repeat(3) { probe.pixels() }
			assertEquals(before, probe.pixels(*artwork))
		}
	}

	@Test fun theBindingCameraFollowsTheSelectionOnRequest() = editor { vm, _ ->
		vm.openExternalFile(Characters.figurePsd(temp).toString())
		val guide = vm.psdGuide
		settled(guide)
		val source = assertNotNull(guide.source)
		val focusChip = tr("psdGuide.binding.zoomFocus")
		val allChip = tr("psdGuide.binding.zoomAll")
		fun focus(vararg names: String) { guide.bindingFocus = names.map { guide.layer(it).source.id.raw } }

		// The scene has the PSD's size, so its pixels are the canvas's while everything shows.
		SceneProbe(420, 420, currentCoroutineContext()) { BindingGuidePreview(guide, source, vm.state.value.keymap) }.use { probe ->
			/** Waits until [layer] shows its pixel [from] at [at], off by what magnifying it blends in. */
			suspend fun shows(layer: String, from: Pair<Int, Int>, at: Pair<Int, Int>, message: String) {
				val expected = guide.layer(layer).pixel(from)
				probe.until("$message: the $layer's $from must show at $at") {
					val actual = probe.pixels(at).single()
					listOf(16, 8, 0).all { abs((expected shr it and 0xff) - (actual shr it and 0xff)) <= 2 }
				}
			}
			val middle = 210 to 210
			probe.pixels()
			assertFalse(probe.has(focusChip))
			val allChipAt = probe.at(allChip)

			focus("face")
			shows("face", 190 to 100, 190 to 100, "Selecting a layer must leave the view alone")
			assertTrue(probe.has(focusChip))
			focus("skirt")
			shows("skirt", 210 to 270, 210 to 270, "As must selecting another one")
			probe.click(focusChip)
			shows("skirt", 210 to 267, middle, "The skirt must move into the middle")
			shows("skirt", 181 to 267, 130 to 210, "The skirt must fill the view")
			focus("face")
			shows("face", 210 to 70, middle, "The camera must go on to the next layer")
			guide.bindingOtherLayersMode = GuideOtherLayersMode.HIDE
			assertEquals(allChipAt, probe.at(allChip), "The chip must not move, whatever is selected and shown")
			probe.click(allChipAt)
			repeat(3) { probe.pixels() }
			probe.click(allChipAt) // The second half of a double click.
			assertEquals(GuideOtherLayersMode.HIDE, guide.bindingOtherLayersMode)
			assertEquals(listOf(guide.layer("face").source.id.raw), guide.bindingFocus)
			shows("face", 190 to 100, 190 to 100, "Everything must show again")
			guide.bindingOtherLayersMode = GuideOtherLayersMode.DIM

			// A view moved by hand stays there whatever is selected, until it is asked for everything.
			probe.drag(Offset(210f, 330f), Offset(40f, 20f))
			focus("skirt")
			shows("skirt", 210 to 270, 250 to 290, "Selecting a layer must leave a moved view alone")
			focus()
			shows("skirt", 210 to 270, 250 to 290, "Deselecting it must as well")
			assertFalse(probe.has(focusChip))
			probe.click(allChip)
			shows("skirt", 210 to 270, 210 to 270, "Everything must show again")

			// The keys do the same, and without a selection to follow the camera shows everything.
			probe.click(Offset(210f, 270f))
			shows("skirt", 210 to 270, 210 to 270, "Clicking a layer must leave the view alone")
			probe.key(Key.F)
			shows("skirt", 210 to 267, middle, "The skirt must move into the middle")
			probe.key(Key.Escape)
			assertEquals(emptyList(), guide.bindingFocus)
			shows("skirt", 210 to 270, 210 to 270, "Everything must show again")
		}
	}

	@Test fun everyTabOfTheBindingStepShowsLayerThumbnails() = editor { vm, _ ->
		// The two eye whites get their sides by themselves; the hair, legs and closed eyes are left to review.
		val eyed = Characters.eyed().source
		val layers = eyed.layers.map { layer ->
			if (layer.name in setOf("white_r", "white_l")) object : SourceLayer by layer { override val name = "eyewhite" } else layer
		}
		vm.openExternalFile(Files.write(temp.resolve("tabs.psd"), PsdWriter.write(eyed.widthPx, eyed.heightPx, layers, eyed.groups)).toString())
		val guide = vm.psdGuide
		settled(guide)
		val report = assertNotNull(guide.bindings)
		val review = report.findings.flatMap { it.layers }.toSet()
		assertTrue(review.isNotEmpty() && report.automatic.size == 2)

		MaterialThumbnails.clear()
		// Tall enough for every row to be composed.
		SceneProbe(420, 1200, currentCoroutineContext()) { BindingGuideControls(guide) }.use { probe ->
			suspend fun assertThumbnails(tab: String, ids: Set<String>) {
				val rasters = report.layers.filter { it.source.id.raw in ids }.associate { it.source.name to it.source.textureLayer.raster }
				probe.until("Layers without a thumbnail in $tab: ${rasters.keys}") { rasters.values.all { MaterialThumbnails.cached(it, 24) != null } }
			}
			assertThumbnails("Review", review)
			for ((tab, ids) in listOf(
				tr("psdGuide.binding.tab.auto", report.automatic.size) to report.automatic.keys,
				tr("psdGuide.binding.tab.all", report.layers.size) to report.layers.map { it.source.id.raw }.toSet(),
			)) {
				MaterialThumbnails.clear()
				probe.click(tab)
				assertThumbnails(tab, ids)
			}
		}
	}

	@Test fun defaultSplitNamingMidlineAndMeshGuidePureHelpers() {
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
			return MeshComponentSplit.Plan(centers.map { (x, y) -> MeshComponentSplit.Component(x, y) }, IntArray(width) { it }, source)
		}

		val horizontal = WorkspacePsdGuide.defaultSplit("eyes-id", "eyes", planFor(90f to 20f, 10f to 25f))
		assertEquals(listOf("eyes-l", "eyes-r"), horizontal.names)
		assertEquals(listOf(Side.LEFT, Side.RIGHT), horizontal.sides)
		val vertical = WorkspacePsdGuide.defaultSplit("mouth-id", "mouth", planFor(50f to 80f, 52f to 10f))
		assertEquals(listOf("mouth-b", "mouth-t"), vertical.names)
		val threePart = WorkspacePsdGuide.defaultSplit("hair-id", "hair", planFor(90f to 10f, 10f to 20f, 50f to 30f))
		assertEquals(listOf("hair-1", "hair-2", "hair-3"), threePart.names)

		// Single-side / already-sided splits stay numbered instead of L/R.
		fun planAt(offsetX: Int, vararg xs: Int): MeshComponentSplit.Plan {
			val width = (xs.maxOrNull() ?: 0) + 2
			val rgba = ByteArray(width * 4)
			val owners = IntArray(width)
			xs.forEachIndexed { idx, x -> rgba[x * 4 + 3] = (-1).toByte(); owners[x] = idx }
			val source = WorkspaceSourceLayer(
				id = LayerId("lash"), name = "lash", groupPath = "", kind = SourceLayerKind.Raster,
				visible = true, order = 0, bounds = LayerBounds(offsetX, 0, width, 1), opacity = 1f,
				clipped = false, blend = LayerBlend.Normal, channelMask = ChannelMask.ALL,
				raster = LayerRaster(width, 1, rgba), sourceAssetId = null, sourceSpatialReferenceId = null, derived = false,
			)
			return MeshComponentSplit.Plan(xs.map { x -> MeshComponentSplit.Component(x + 0.5f, 0.5f) }, owners, source)
		}
		assertEquals(listOf("eyelash-l-1", "eyelash-l-2"), WorkspacePsdGuide.defaultSplit("lash-l", "eyelash-l", planAt(100, 0, 10), sourceSide = Side.LEFT, midlineX = 50f).names)
		assertEquals(listOf("eyelash-1", "eyelash-2"), WorkspacePsdGuide.defaultSplit("lash-none", "eyelash", planAt(100, 0, 10), sourceSide = Side.NONE, midlineX = 50f).names)
		assertEquals(listOf("eyes-r", "eyes-l"), WorkspacePsdGuide.defaultSplit("eyes-none", "eyes", planAt(0, 10, 90), sourceSide = Side.NONE, midlineX = 50f).names)

		// Mesh budget codec lossless round-trip across wide percentage range.
		for (pct in listOf(20, 35, 65, 100, 150, 200, 300, 400)) {
			assertEquals(pct, MeshBudgetCodec.contourPercent(MeshBudgetCodec.maxEdgeDistance(pct)))
			assertEquals(pct, MeshBudgetCodec.interiorPercent(MeshBudgetCodec.interiorDensity(pct)))
		}

		// GuideOtherLayersMode state defaults and clear.
		val state = PsdGuideState(CoroutineScope(Dispatchers.Unconfined))
		assertEquals(GuideOtherLayersMode.DIM, state.meshOtherLayersMode)
		state.meshHoveredLayerId = "layer-1"
		state.meshOtherLayersMode = GuideOtherLayersMode.HIDE
		state.bindingOtherLayersMode = GuideOtherLayersMode.SHOW
		state.clear()
		assertNull(state.meshHoveredLayerId)
		assertEquals(GuideOtherLayersMode.DIM, state.meshOtherLayersMode)
		assertEquals(GuideOtherLayersMode.DIM, state.bindingOtherLayersMode)

		// Hit testing respects transparent cutouts and front-to-back render order.
		fun makeQuadLayer(id: String, order: Int, left: Float, top: Float, w: Int, h: Int, opaque: (Int, Int) -> Boolean): MeshGuideLayerGeometry {
			val rgba = ByteArray(w * h * 4)
			for (y in 0 until h) for (x in 0 until w) if (opaque(x, y)) {
				val o = (y * w + x) * 4
				rgba[o] = 200.toByte(); rgba[o + 1] = 200.toByte(); rgba[o + 2] = 200.toByte(); rgba[o + 3] = 255.toByte()
			}
			val right = left + w; val bottom = top + h
			return MeshGuideLayerGeometry(
				layerId = id, name = id, groupPath = "", bounds = Bounds(left, top, right, bottom),
				renderOrder = order, vertexCount = 4, boundaryVertexCount = 4, interiorVertexCount = 0,
				triangleCount = 2, overridden = false, visible = true,
				canvasCoords = floatArrayOf(left, top, right, top, right, bottom, left, bottom),
				triangleIndices = intArrayOf(0, 1, 2, 0, 2, 3), raster = LayerRaster(w, h, rgba),
				rasterLeft = left, rasterTop = top, rasterWidth = w.toFloat(), rasterHeight = h.toFloat(),
				boundaryVertices = FloatArray(0), structureVertices = FloatArray(0), fillVertices = FloatArray(0),
				boundaryEdges = FloatArray(0), structureEdges = FloatArray(0), fillEdges = FloatArray(0),
			)
		}
		val backSmall = makeQuadLayer("back", order = 1, left = 40f, top = 40f, w = 80, h = 80) { _, _ -> true }
		val frontArch = makeQuadLayer("front", order = 5, left = 10f, top = 10f, w = 140, h = 140) { x, y -> y < 40 || x < 35 || x >= 105 }
		val layers = listOf(backSmall, frontArch)
		val vp = GuideViewport(androidx.compose.ui.unit.IntSize(800, 600), centerX = 100f, centerY = 90f, scale = 0.45f)
		assertEquals(listOf("back"), hitTestMeshLayers(vp.toCanvas(80f, 80f), vp, layers).map { it.layerId })
		assertEquals(listOf("front", "back"), hitTestMeshLayers(vp.toCanvas(42f, 45f), vp, layers).map { it.layerId })
		assertTrue(hitTestMeshLayers(vp.toCanvas(5f, 5f), vp, layers).isEmpty())
	}

	@OptIn(ExperimentalComposeUiApi::class)
	private suspend fun verifyTrackingOnCanvas(
		preview: WorkspacePsdGuide.Preview,
		axis: ParameterId,
		padValue: Float,
	) {
		val pose = mapOf(axis to padValue)
		NativePreview.evaluate(preview.model, pose, allowSchedule = true)
		NativePreview.awaitIdle()
		var cursor by mutableStateOf<Offset?>(null)
		GuideRigRenderers().use { renderers ->
			val scene = ImageComposeScene(96, 64, density = Density(1f), coroutineContext = currentCoroutineContext()) {
				GuideRigCanvas(
					guideRigFrame(preview, pose, cursor),
					renderers,
					Modifier.fillMaxSize().guidePointer(true) { cursor = it },
				)
			}
			try {
				fun snapshot(time: Long): ByteArray = scene.render(time).use { image ->
					Bitmap().use { bmp ->
						bmp.allocN32Pixels(image.width, image.height)
						image.readPixels(bmp, 0, 0)
						requireNotNull(bmp.readPixels())
					}
				}
				val base = snapshot(0)
				scene.sendPointerEvent(PointerEventType.Move, Offset(90f, 32f))
				val tracked = snapshot(16_000_000)
				assertNotNull(cursor)
				assertFalse(base.contentEquals(tracked), "Pointer tracking must move the rendered rig")
				scene.sendPointerEvent(PointerEventType.Exit, Offset(97f, 32f))
				val restored = snapshot(32_000_000)
				assertNull(cursor)
				assertContentEquals(base, restored, "Leaving the canvas must restore the pad's pose")
			} finally {
				scene.close()
			}
		}
	}

	private fun PsdGuideState.layer(name: String): ClassifiedLayer = assertNotNull(bindings).layers.single { it.source.name == name }

	/** The layer's own colour at a canvas point, as Compose packs it. */
	private fun ClassifiedLayer.pixel(point: Pair<Int, Int>): Int = source.textureLayer.let { texture ->
		val o = ((point.second - texture.bounds.top) * texture.raster.width + point.first - texture.bounds.left) * 4
		fun channel(i: Int) = texture.raster.rgba[o + i].toInt() and 0xff
		(channel(3) shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
	}

	/** [actual] is [top] drawn with [alpha] over [bottom], give or take the rounding. */
	private fun assertMix(top: Int, bottom: Int, alpha: Float, actual: Int) {
		for (shift in listOf(16, 8, 0)) {
			fun channel(color: Int) = color shr shift and 0xff
			val expected = channel(top) * alpha + channel(bottom) * (1 - alpha)
			assertEquals(expected, channel(actual).toFloat(), 2f, "%08x with %.2f over %08x, but got %08x".format(top, alpha, bottom, actual))
		}
	}

	/** Guide views rendered headless: reads pixels, and finds what to click by its text. */
	@OptIn(ExperimentalComposeUiApi::class)
	private class SceneProbe(width: Int, height: Int, context: CoroutineContext, content: @Composable () -> Unit) : AutoCloseable {
		private val scene = ImageComposeScene(width, height, density = Density(1f), coroutineContext = context) {
			CompactToolTheme { content() }
		}
		private var time = 0L

		fun pixels(vararg points: Pair<Int, Int>): List<Int> {
			Snapshot.sendApplyNotifications()
			time += 1_000_000_000 // Every animation ends between two frames.
			return scene.render(time).use { image ->
				Bitmap().use { bmp ->
					bmp.allocN32Pixels(image.width, image.height)
					image.readPixels(bmp, 0, 0)
					points.map { (x, y) -> bmp.getColor(x, y) }
				}
			}
		}

		/** Renders until [done], as work in the background reaches the scene between frames. */
		suspend fun until(failure: String, done: () -> Boolean) {
			repeat(500) {
				pixels()
				if (done()) return
				delay(10)
			}
			fail(failure)
		}

		fun move(point: Offset) = scene.sendPointerEvent(PointerEventType.Move, point)

		fun click(point: Offset) {
			move(point)
			scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
			scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
		}

		/** Drags from [from] by [by], in steps as a hand does. */
		fun drag(from: Offset, by: Offset, button: PointerButton = PointerButton.Primary) {
			move(from)
			scene.sendPointerEvent(PointerEventType.Press, from, button = button)
			for (step in 1..10) move(from + by * (step / 10f))
			scene.sendPointerEvent(PointerEventType.Release, from + by, button = button)
		}

		/** Turns the wheel by [notches], positive ones towards the user. */
		fun wheel(at: Offset, notches: Float) {
			move(at)
			scene.sendPointerEvent(PointerEventType.Scroll, at, scrollDelta = Offset(0f, notches))
		}

		@OptIn(InternalComposeUiApi::class)
		fun key(key: Key) {
			scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
			scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
		}

		private fun find(text: String): SemanticsNode? {
			fun find(node: SemanticsNode): SemanticsNode? =
				if (node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }) node
				else node.children.firstNotNullOfOrNull(::find)
			pixels()
			return scene.semanticsOwners.firstNotNullOfOrNull { find(it.rootSemanticsNode) }
		}

		fun has(text: String): Boolean = find(text) != null

		/** Where [text] is laid out, whether or not anything clips it. */
		fun bounds(text: String): Rect = assertNotNull(find(text), "No '$text' there").let { Rect(it.positionInRoot, it.size.toSize()) }

		fun at(text: String): Offset = bounds(text).center

		fun click(text: String) = click(at(text))

		override fun close() = scene.close()
	}

	private fun eyeWhitePsd(source: SourceArt, names: Set<String>, fileName: String): Path {
		val layers = source.layers.mapNotNull { layer ->
			when (layer.name) {
				"face" -> layer
				in names -> object : SourceLayer by layer { override val name = "eyewhite" }
				else -> null
			}
		}
		return Files.write(temp.resolve(fileName), PsdWriter.write(source.widthPx, source.heightPx, layers, source.groups))
	}

	private suspend fun withMutedModeGuide(path: Path, test: suspend (PsdGuideState) -> Unit) {
		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				vm.setStateForTest(
					vm.state.value.copy(
						atlasSize = 512,
						mutedPrompts = (vm.state.value.mutedPrompts - AppPrompt.PSD_IMPORT_GUIDE -
							AppPrompt.PSD_GUIDE_STEP_SPLIT - AppPrompt.PSD_GUIDE_STEP_MESH -
							AppPrompt.PSD_GUIDE_STEP_BINDING -
							AppPrompt.PSD_GUIDE_STEP_PRESET - AppPrompt.PSD_GUIDE_STEP_FACE -
							AppPrompt.MESH_SPLITS_ON_IMPORT) + AppPrompt.PSD_GUIDE_MODE_STEP,
					),
				)
				DesktopWorkspace(vm, temp.resolve("store-${System.nanoTime()}")).use { workspace ->
					vm.attachWorkspace(workspace)
					vm.openPsdGuide(path)
					settled(vm.psdGuide)
					test(vm.psdGuide)
				}
			}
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

	private suspend fun settled(guide: PsdGuideState) {
		withTimeout(30_000) { guide.awaitIdle() }
		assertNull(guide.error)
	}
}
