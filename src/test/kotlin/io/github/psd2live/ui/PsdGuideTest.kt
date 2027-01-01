/**
 * Integration tests for the PSD import guide workflow, including step routing,
 * split/mesh/binding/preset/face previews, camera interactions, and project persistence.
 */
package io.github.psd2live.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.PsdGuideBindings
import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.application.WorkspacePartitionEdits
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.ProjectRepository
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
import io.github.psd2live.ui.views.BindingGuideControls
import io.github.psd2live.ui.views.BindingGuidePreview
import io.github.psd2live.ui.views.GUIDE_DIMMED_ALPHA
import io.github.psd2live.ui.views.GUIDE_HOVERED_ALPHA
import io.github.psd2live.ui.views.GuideViewport
import io.github.psd2live.ui.views.MaterialThumbnails
import io.github.psd2live.ui.views.MeshBudgetCodec
import io.github.psd2live.ui.views.MeshGuidePreview
import io.github.psd2live.ui.views.ModifierCountTier
import io.github.psd2live.ui.views.ModifierPresetCategory
import io.github.psd2live.ui.views.ModifierPresetSelection
import io.github.psd2live.ui.views.ModifierSimulationMode
import io.github.psd2live.ui.views.hitTestMeshLayers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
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

@Tag("integration")
class PsdGuideTest {
	@TempDir lateinit var temp: Path

	@Test fun recentAndDropOpenAnIsolatedGuideAndDiscardKeepsTheOriginal() = PsdGuideTestFixtures.editor(temp) { vm, workspace ->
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
		PsdGuideTestFixtures.settled(guide)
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
		PsdGuideTestFixtures.settled(guide)
		assertEquals(second, guide.path)
		assertOriginal()
		assertEquals(0, confirmations)
	}

	@Test fun splitPresetFaceShuffleAndAppliedStyleInstallInOneNodeAndSurviveArchiveAndExport() = PsdGuideTestFixtures.editor(temp) { vm, workspace ->
		val path = Characters.eyesPsd(temp)
		vm.openExternalFile(path.toString())
		val guide = vm.psdGuide
		PsdGuideTestFixtures.settled(guide)
		if (guide.step == PsdGuideStep.MODE) guide.go(PsdGuideStep.SPLIT)
		if (!guide.splitScanned) { guide.scan(); PsdGuideTestFixtures.settled(guide) }
		val original = assertNotNull(guide.splitItems.singleOrNull())
		guide.showSplitPreview(original.offer.layerId)
		assertEquals(original.offer.layerId, guide.splitFocus)
		guide.showSplitPreview(null)
		guide.split(listOf(original))
		PsdGuideTestFixtures.settled(guide)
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
		PsdGuideTestFixtures.settled(guide)
		guide.go(PsdGuideStep.SPLIT)
		guide.go(PsdGuideStep.MESH)
		guide.go(PsdGuideStep.BINDING)
		assertEquals(correction, guide.bindings?.manual?.get(layer.source.id.raw))

		guide.go(PsdGuideStep.PRESET)
		PsdGuideTestFixtures.settled(guide)
		guide.selectPreset(
			ModifierPresetSelection(
				ModifierPresetCategory.MODERN,
				ModifierSimulationMode.NONE,
				ModifierCountTier.STANDARD,
				null,
			),
		)
		PsdGuideTestFixtures.settled(guide)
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

		val option = guide.batch.first()
		val preview = draft.prepareStyle(candidate, turn, option.values)
		PsdGuideTestFixtures.verifyTrackingOnCanvas(preview, turn.x.id, turn.x.min)

		guide.selectedStyle = option
		guide.applyStyle()
		PsdGuideTestFixtures.settled(guide)
		assertEquals(option, guide.appliedStyle)
		assertNull(workspace.snapshot().projectId)

		vm.createPsdGuideProject()
		PsdGuideTestFixtures.settled(guide)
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

	@Test fun skipOnceAppliesDefaultsAndDisableBypassesGuideOnSubsequentOpens() = PsdGuideTestFixtures.editor(temp) { vm, workspace ->
		val previousShowGuide = AppSettings.showPsdImportGuide
		try {
			val first = Characters.eyesPsd(Files.createDirectory(temp.resolve("first"))).toAbsolutePath().normalize()
			val second = Characters.eyesPsd(Files.createDirectory(temp.resolve("second"))).toAbsolutePath().normalize()
			vm.confirmUnsavedChanges = { 1 }

			vm.openExternalFile(first.toString())
			val guide = vm.psdGuide
			PsdGuideTestFixtures.settled(guide)
			assertEquals(AppPage.PSD_GUIDE, vm.activePage)
			val eyesLayerId = assertNotNull(guide.source).model.analysis.layers.single { it.source.name == "eyes" }.source.id.raw

			vm.skipPsdGuideOnce()
			PsdGuideTestFixtures.settled(guide)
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

			vm.openExternalFile(first.toString())
			PsdGuideTestFixtures.settled(guide)
			assertEquals(AppPage.PSD_GUIDE, vm.activePage)
			vm.disablePsdGuideAndImport()
			PsdGuideTestFixtures.settled(guide)
			assertFalse(vm.state.value.showPsdImportGuide)
			assertTrue(AppPrompt.PSD_IMPORT_GUIDE in vm.state.value.mutedPrompts)
			assertFalse(AppSettings.showPsdImportGuide)
			assertNull(vm.activePage)
			assertEquals(first.toString(), vm.state.value.inputPath)

			vm.openExternalFile(second.toString())
			PsdGuideTestFixtures.settled(guide)
			assertNull(guide.path)
			assertNull(vm.activePage)
			assertFalse(AppPage.PSD_GUIDE in vm.openPages)
			assertEquals(second.toString(), vm.state.value.inputPath)
			assertEquals(1, workspace.host.history().nodes.size)
		} finally {
			AppSettings.setPromptEnabled(AppPrompt.PSD_IMPORT_GUIDE, previousShowGuide)
		}
	}

	@Test fun manualModeSkipsAutoStepsAndInstallsCleanEmptyRig() = PsdGuideTestFixtures.editor(temp) { vm, workspace ->
		val previousMode = AppSettings.psdImportMode
		try {
			val path = Characters.eyesPsd(temp)
			vm.openExternalFile(path.toString())
			val guide = vm.psdGuide
			PsdGuideTestFixtures.settled(guide)
			assertEquals(PsdGuideStep.MODE, guide.step)

			guide.selectImportMode(PsdImportMode.MANUAL)
			assertEquals(listOf(PsdGuideStep.MODE, PsdGuideStep.SPLIT, PsdGuideStep.MESH), guide.steps)
			assertFalse(PsdGuideStep.BINDING in guide.steps)

			guide.go(PsdGuideStep.SPLIT)
			assertEquals(PsdGuideStep.MESH, guide.nextStep)
			guide.splitItems.forEach { it.isSelected = false }
			guide.advanceFromSplit()
			PsdGuideTestFixtures.settled(guide)
			assertEquals(PsdGuideStep.MESH, guide.step)
			assertNull(guide.nextStep)
			assertNotNull(guide.finalCandidate)
			vm.createPsdGuideProject()
			PsdGuideTestFixtures.settled(guide)

			assertNull(vm.activePage)
			assertEquals(1, workspace.host.history().nodes.size)
			val stackRaw = vm.state.value.rigEdits.modifierStack
			assertTrue(stackRaw == null || RigModifierStack.fromJson(stackRaw).instances.isEmpty())
		} finally {
			AppSettings.psdImportMode = previousMode
		}
	}

	@Test fun meshStepBudgetsOverridesResetPreservationAcrossSplitAndPersistence() = PsdGuideTestFixtures.editor(temp) { vm, workspace ->
		val path = Characters.eyesPsd(temp)
		vm.openExternalFile(path.toString())
		val guide = vm.psdGuide
		PsdGuideTestFixtures.settled(guide)

		guide.go(PsdGuideStep.SPLIT)
		if (!guide.splitScanned) { guide.scan(); PsdGuideTestFixtures.settled(guide) }
		guide.splitItems.forEach { it.isSelected = false }
		guide.advanceFromSplit()
		PsdGuideTestFixtures.settled(guide)
		assertEquals(PsdGuideStep.MESH, guide.step)

		val draft = assertNotNull(guide.guide)
		val initial = assertNotNull(guide.source)
		val initialGlobal = draft.globalMeshSettings(initial)
		assertFalse(guide.hasCustomMeshSettings)
		assertEquals(0, guide.meshOverrideCount)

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
		PsdGuideTestFixtures.settled(guide)
		guide.applyLayerMesh(
			topId,
			topInitial.copy(
				maxEdgeDistance = MeshBudgetCodec.maxEdgeDistance(100),
				interiorDensity = MeshBudgetCodec.interiorDensity(100),
			),
		)
		PsdGuideTestFixtures.settled(guide)
		val afterRoundTrip = meshOf(assertNotNull(guide.source))
		assertContentEquals(beforeMesh.positions, afterRoundTrip.positions)
		assertContentEquals(beforeMesh.indices, afterRoundTrip.indices)

		val updatedGlobal = initialGlobal.copy(
			mesh = initialGlobal.mesh.copy(maxEdgeDistance = 18f, interiorDensity = 64f),
			alphaCoverage = !initialGlobal.alphaCoverage,
		)
		guide.applyGlobalMesh(updatedGlobal)
		PsdGuideTestFixtures.settled(guide)
		val faceId = assertNotNull(guide.source).model.analysis.layers.first { it.source.name == "face" }.source.id.raw
		guide.selectMeshLayer(faceId)
		assertEquals(faceId, guide.meshFocus)
		val layerSettings = draft.layerMeshSettings(assertNotNull(guide.source), faceId).copy(maxEdgeDistance = 10f, interiorDensity = 24f)
		guide.applyLayerMesh(faceId, layerSettings)
		PsdGuideTestFixtures.settled(guide)
		assertTrue(guide.hasCustomMeshSettings)
		assertEquals(2, guide.meshOverrideCount)

		guide.resetAllMesh()
		PsdGuideTestFixtures.settled(guide)
		assertFalse(guide.hasCustomMeshSettings)
		assertEquals(0, guide.meshOverrideCount)
		assertEquals(initialGlobal, draft.globalMeshSettings(assertNotNull(guide.source)))

		guide.applyGlobalMesh(updatedGlobal)
		PsdGuideTestFixtures.settled(guide)
		guide.applyLayerMesh(faceId, layerSettings)
		PsdGuideTestFixtures.settled(guide)
		assertEquals(1, guide.meshOverrideCount)

		guide.go(PsdGuideStep.SPLIT)
		guide.splitItems.single().isSelected = true
		guide.advanceFromSplit()
		PsdGuideTestFixtures.settled(guide)
		assertEquals(PsdGuideStep.MESH, guide.step)
		val afterSplit = assertNotNull(guide.source)
		assertEquals(updatedGlobal, draft.globalMeshSettings(afterSplit))
		assertEquals(layerSettings, afterSplit.document.meshOverrides[faceId])

		guide.resetLayerMesh(faceId)
		PsdGuideTestFixtures.settled(guide)
		assertEquals(0, guide.meshOverrideCount)
		assertTrue(guide.hasCustomMeshSettings)

		guide.applyLayerMesh(faceId, layerSettings)
		PsdGuideTestFixtures.settled(guide)
		if (PsdGuideStep.BINDING in guide.steps) guide.go(PsdGuideStep.BINDING)
		guide.go(PsdGuideStep.PRESET)
		PsdGuideTestFixtures.settled(guide)
		assertEquals(layerSettings, guide.preset?.document?.meshOverrides?.get(faceId))

		vm.createPsdGuideProject()
		PsdGuideTestFixtures.settled(guide)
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
			val autoPath = PsdGuideTestFixtures.eyeWhitePsd(temp, Characters.eyed().source, setOf("white_r", "white_l"), "eye-auto.psd")
			PsdGuideTestFixtures.withMutedModeGuide(temp, autoPath) { guide ->
				val report = assertNotNull(guide.bindings)
				assertEquals(setOf(Side.LEFT, Side.RIGHT), report.automatic.values.map { it.side }.toSet())
				assertTrue(report.findings.all { it.kind == PsdGuideBindings.Kind.MISSING })
				assertFalse(PsdGuideStep.BINDING in guide.steps)
				guide.go(PsdGuideStep.MESH)
				assertEquals(PsdGuideStep.PRESET, guide.nextStep)
				guide.go(PsdGuideStep.PRESET)
				PsdGuideTestFixtures.settled(guide)
				val overrides = assertNotNull(guide.preset).document.layerOverrides
				report.automatic.forEach { (id, correction) -> assertEquals(correction, overrides[id]) }
				guide.reviewAutomaticBindings()
				assertEquals(PsdGuideStep.BINDING, guide.step)
			}

			val eyesPath = Characters.eyesPsd(temp)
			val ambigPath = PsdGuideTestFixtures.eyeWhitePsdFromEyes(temp, eyesPath, setOf("eyes"), "eye-ambig.psd")
			PsdGuideTestFixtures.withMutedModeGuide(temp, ambigPath) { guide ->
				if (!guide.splitScanned) { guide.scan(); PsdGuideTestFixtures.settled(guide) }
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
				PsdGuideTestFixtures.settled(guide)
				assertEquals(PsdGuideStep.MESH, guide.step)
				assertFalse(PsdGuideStep.BINDING in guide.steps)

				guide.go(PsdGuideStep.SPLIT)
				guide.splitItems.single().isSelected = false
				guide.advanceFromSplit()
				PsdGuideTestFixtures.settled(guide)
				assertTrue(PsdGuideStep.BINDING in guide.steps)
				assertFalse(guide.splitItems.single().isSelected)
			}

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
						PsdGuideTestFixtures.settled(vm.psdGuide)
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

	@Test fun bindingStepShowsTheFocusedLayerItself() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		vm.openExternalFile(Characters.figurePsd(temp).toString())
		val guide = vm.psdGuide
		PsdGuideTestFixtures.settled(guide)
		val source = assertNotNull(guide.source)
		fun focus(vararg names: String) { guide.bindingFocus = names.map { PsdGuideTestFixtures.layer(guide, it).source.id.raw } }

		PsdGuideTestFixtures.SceneProbe(420, 420, currentCoroutineContext()) { BindingGuidePreview(guide, source, vm.state.value.keymap) }.use { probe ->
			val covered = 210 to 100
			val aside = 210 to 270
			val face = PsdGuideTestFixtures.pixel(PsdGuideTestFixtures.layer(guide, "face"), covered)
			val hair = PsdGuideTestFixtures.pixel(PsdGuideTestFixtures.layer(guide, "back_hair"), covered)
			val skirt = PsdGuideTestFixtures.pixel(PsdGuideTestFixtures.layer(guide, "skirt"), aside)
			assertEquals(listOf(face, skirt), probe.pixels(covered, aside))

			focus("back_hair")
			probe.until("The focused layer must show through the layers above it") { probe.pixels(covered).single() == hair }
			val dimmed = probe.pixels(aside).single()
			guide.bindingOtherLayersMode = GuideOtherLayersMode.HIDE
			val (alone, background) = probe.pixels(covered, aside)
			assertEquals(hair, alone)
			assertTrue(background in PsdGuideTestFixtures.checkerBackgroundArgb(), "The other layers must be gone")
			PsdGuideTestFixtures.assertMix(skirt, background, GUIDE_DIMMED_ALPHA, dimmed)

			probe.move(Offset(60f, 270f))
			probe.move(Offset(aside.first.toFloat(), aside.second.toFloat()))
			probe.until("The hovered layer must show") { probe.pixels(aside).single() != background }
			PsdGuideTestFixtures.assertMix(skirt, background, GUIDE_HOVERED_ALPHA, probe.pixels(aside).single())
			probe.move(Offset(60f, 270f))
			assertEquals(background, probe.pixels(aside).single())

			focus("face", "back_hair", "skirt")
			probe.until("All focused layers must show") { probe.pixels(covered, aside) == listOf(face, skirt) }

			focus("back_hair")
			guide.bindingOtherLayersMode = GuideOtherLayersMode.SHOW
			assertEquals(skirt, probe.pixels(aside).single())
		}
	}

	@Test fun bindingFocusClearsBesideTheLayersAndOnASecondClickInTheList() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		vm.openExternalFile(Characters.figurePsd(temp).toString())
		val guide = vm.psdGuide
		PsdGuideTestFixtures.settled(guide)
		val source = assertNotNull(guide.source)
		PsdGuideTestFixtures.SceneProbe(420, 420, currentCoroutineContext()) { BindingGuidePreview(guide, source, vm.state.value.keymap) }.use { probe ->
			probe.pixels()
			probe.click(Offset(210f, 270f))
			assertEquals(listOf(PsdGuideTestFixtures.layer(guide, "skirt").source.id.raw), guide.bindingFocus)
			probe.pixels()
			probe.click(Offset(60f, 270f))
			assertEquals(emptyList(), guide.bindingFocus)
		}
		PsdGuideTestFixtures.SceneProbe(420, 1200, currentCoroutineContext()) { BindingGuideControls(guide) }.use { probe ->
			probe.click("back_hair")
			assertEquals(listOf(PsdGuideTestFixtures.layer(guide, "back_hair").source.id.raw), guide.bindingFocus)
			probe.click("front_hair")
			assertEquals(listOf(PsdGuideTestFixtures.layer(guide, "front_hair").source.id.raw), guide.bindingFocus)
			probe.click("front_hair")
			assertEquals(emptyList(), guide.bindingFocus)
		}
	}

	@Test fun everyCanvasOfTheGuideZoomsAndPansUnderTheMouse() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		for (step in PsdGuideTestFixtures.canvasSteps(temp, vm)) PsdGuideTestFixtures.SceneProbe(840, 600, currentCoroutineContext(), step.preview).use { probe ->
			fun onArtwork(by: Offset) = listOf(Offset(0f, -40f), Offset(20f, 60f), Offset(-30f, 250f))
				.map { step.middle + it + by }.map { it.x.toInt() to it.y.toInt() }.toTypedArray()
			val artwork = probe.pixels(*onArtwork(Offset.Zero))
			val background = PsdGuideTestFixtures.checkerBackgroundArgb()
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
			probe.move(step.middle + Offset(250f, -200f))
			probe.key(Key.MoveHome)
			probe.until("${step.name} must show everything again") { probe.pixels(*onArtwork(Offset.Zero)) == artwork }
		}
	}

	@Test fun onlyTheSplitStepDropsASelectionThatLeavesTheView() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		for (step in PsdGuideTestFixtures.canvasSteps(temp, vm)) PsdGuideTestFixtures.SceneProbe(840, 600, currentCoroutineContext(), step.preview).use { probe ->
			probe.pixels()
			step.select()
			repeat(3) { probe.pixels() }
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
			if (step.name != "Binding") {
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

	@Test fun theSplitStepKeepsItsSelectionCloseToTheView() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		val split = PsdGuideTestFixtures.canvasSteps(temp, vm).first()
		var size by mutableStateOf(DpSize(840.dp, 600.dp))
		PsdGuideTestFixtures.SceneProbe(840, 600, currentCoroutineContext()) { Box(Modifier.fillMaxSize()) { Box(Modifier.size(size)) { split.preview() } } }.use { probe ->
			fun select() {
				split.select()
				repeat(3) { probe.pixels() }
				assertTrue(split.hasSelection())
			}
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
			dropsAfter(4, "Zooming out") { probe.wheel(split.middle, 1f) }
			dropsAfter(6, "Zooming in") { probe.wheel(split.middle, -1f) }
			dropsAfter(4, "Dragging up") { probe.drag(split.middle, Offset(0f, -60f)) }
			dropsAfter(4, "Dragging down") { probe.drag(split.middle, Offset(0f, 60f)) }
			dropsAfter(6, "Dragging to the side") { probe.drag(split.middle, Offset(60f, 0f)) }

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

	@Test fun escapeAndHomeDropTheSelectionAsEachStepDoes() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		for (step in PsdGuideTestFixtures.canvasSteps(temp, vm)) PsdGuideTestFixtures.SceneProbe(840, 600, currentCoroutineContext(), step.preview).use { probe ->
			probe.drag(step.middle, Offset(20f, 0f))
			for ((key, keeps) in listOf(Key.Escape to false, Key.MoveHome to (step.name == "Binding"))) {
				step.select()
				probe.pixels()
				probe.key(key)
				probe.pixels()
				assertEquals(keeps, step.hasSelection(), "${step.name}, $key")
			}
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

	@Test fun aSecondClickOnTheOnlyLayerThereClearsTheMeshFocus() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		val mesh = PsdGuideTestFixtures.canvasSteps(temp, vm)[1]
		val guide = vm.psdGuide
		PsdGuideTestFixtures.SceneProbe(840, 600, currentCoroutineContext(), mesh.preview).use { probe ->
			probe.pixels()
			probe.click(mesh.middle + Offset(-30f, 250f))
			assertNotNull(guide.meshFocus)
			repeat(3) { probe.pixels() }
			probe.click(mesh.middle)
			assertNull(guide.meshFocus)
		}
	}

	@Test fun theMeshCameraStaysOnAFramedLayerWhoseBoundsChange() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		vm.openExternalFile(PsdGuideTestFixtures.glowPsd(temp, width = 130, height = 100, withOpaqueRightStrip = true).toString())
		val guide = vm.psdGuide
		PsdGuideTestFixtures.settled(guide)
		fun source() = assertNotNull(guide.source)
		for (width in listOf(600, 840)) {
			guide.applyGlobalMesh(assertNotNull(guide.guide).globalMeshSettings(source()).copy(alphaThreshold = 1))
			PsdGuideTestFixtures.settled(guide)
			guide.selectMeshLayer(source().model.analysis.layers.single { it.source.name == "glow" }.source.id.raw)
			PsdGuideTestFixtures.SceneProbe(width, 600, currentCoroutineContext()) { MeshGuidePreview(guide, source(), vm.state.value.keymap) }.use { probe ->
				val middle = (width + 220) / 2
				val around = (-100..100 step 4).flatMap { listOf(middle + it to 300, middle to 300 + it) }.toTypedArray()
				probe.pixels()
				guide.applyGlobalMesh(assertNotNull(guide.guide).globalMeshSettings(source()).copy(alphaThreshold = 30))
				PsdGuideTestFixtures.settled(guide)
				repeat(4) { probe.pixels() }
				val followed = probe.pixels(*around)
				probe.click(tr("psdGuide.mesh.fitView"))
				repeat(3) { probe.pixels() }
				assertEquals(probe.pixels(*around), followed, "On a canvas in $width pixels")
			}
		}
	}

	@Test fun theBindingStepNamesOnlyLayersInView() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		val binding = PsdGuideTestFixtures.canvasSteps(temp, vm).last()
		PsdGuideTestFixtures.SceneProbe(840, 600, currentCoroutineContext(), binding.preview).use { probe ->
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

	@Test fun theBarOfTheBindingStepFitsANarrowCanvas() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		val binding = PsdGuideTestFixtures.canvasSteps(temp, vm).last()
		PsdGuideTestFixtures.SceneProbe(200, 400, currentCoroutineContext(), binding.preview).use { probe ->
			binding.select()
			repeat(3) { probe.pixels() }
			val chips = listOf(
				"psdGuide.binding.zoomAll", "psdGuide.binding.zoomFocus", "psdGuide.mesh.others.dim",
				"psdGuide.mesh.others.hide", "psdGuide.mesh.others.show",
			).map { probe.bounds(tr(it)) }
			for (chip in chips) assertTrue(chip.left >= 0f && chip.right <= 200f && chip.width > 20f, "$chips")
			for ((index, chip) in chips.withIndex()) assertTrue(chips.drop(index + 1).none { it.overlaps(chip) }, "$chips")
		}
	}

	@Test fun tuningTheMeshLeavesAMovedViewAlone() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		vm.openExternalFile(PsdGuideTestFixtures.glowPsd(temp, width = 40, height = 40, withOpaqueRightStrip = false).toString())
		val guide = vm.psdGuide
		PsdGuideTestFixtures.settled(guide)
		fun source() = assertNotNull(guide.source)
		PsdGuideTestFixtures.SceneProbe(840, 600, currentCoroutineContext()) { MeshGuidePreview(guide, source(), vm.state.value.keymap) }.use { probe ->
			probe.pixels()
			probe.drag(Offset(530f, 300f), Offset(70f, -30f))
			probe.wheel(Offset(530f, 300f), -2f)
			probe.move(Offset(800f, 560f))
			val artwork = arrayOf(600 to 230, 620 to 330, 570 to 520)
			val before = probe.pixels(*artwork)

			val character = source().model.analysis.anchors.character
			guide.applyGlobalMesh(assertNotNull(guide.guide).globalMeshSettings(source()).copy(alphaThreshold = 30))
			PsdGuideTestFixtures.settled(guide)
			assertNotEquals(character, source().model.analysis.anchors.character, "What the overview shows must have changed")
			repeat(3) { probe.pixels() }
			assertEquals(before, probe.pixels(*artwork))
		}
	}

	@Test fun theBindingCameraFollowsTheSelectionOnRequest() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		vm.openExternalFile(Characters.figurePsd(temp).toString())
		val guide = vm.psdGuide
		PsdGuideTestFixtures.settled(guide)
		val source = assertNotNull(guide.source)
		val focusChip = tr("psdGuide.binding.zoomFocus")
		val allChip = tr("psdGuide.binding.zoomAll")
		fun focus(vararg names: String) { guide.bindingFocus = names.map { PsdGuideTestFixtures.layer(guide, it).source.id.raw } }

		PsdGuideTestFixtures.SceneProbe(420, 420, currentCoroutineContext()) { BindingGuidePreview(guide, source, vm.state.value.keymap) }.use { probe ->
			suspend fun shows(layer: String, from: Pair<Int, Int>, at: Pair<Int, Int>, message: String) {
				val expected = PsdGuideTestFixtures.pixel(PsdGuideTestFixtures.layer(guide, layer), from)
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
			probe.click(allChipAt)
			assertEquals(GuideOtherLayersMode.HIDE, guide.bindingOtherLayersMode)
			assertEquals(listOf(PsdGuideTestFixtures.layer(guide, "face").source.id.raw), guide.bindingFocus)
			shows("face", 190 to 100, 190 to 100, "Everything must show again")
			guide.bindingOtherLayersMode = GuideOtherLayersMode.DIM

			probe.drag(Offset(210f, 330f), Offset(40f, 20f))
			focus("skirt")
			shows("skirt", 210 to 270, 250 to 290, "Selecting a layer must leave a moved view alone")
			focus()
			shows("skirt", 210 to 270, 250 to 290, "Deselecting it must as well")
			assertFalse(probe.has(focusChip))
			probe.click(allChip)
			shows("skirt", 210 to 270, 210 to 270, "Everything must show again")

			probe.click(Offset(210f, 270f))
			shows("skirt", 210 to 270, 210 to 270, "Clicking a layer must leave the view alone")
			probe.key(Key.F)
			shows("skirt", 210 to 267, middle, "The skirt must move into the middle")
			probe.key(Key.Escape)
			assertEquals(emptyList(), guide.bindingFocus)
			shows("skirt", 210 to 270, 210 to 270, "Everything must show again")
		}
	}

	@Test fun everyTabOfTheBindingStepShowsLayerThumbnails() = PsdGuideTestFixtures.editor(temp) { vm, _ ->
		vm.openExternalFile(PsdGuideTestFixtures.eyedWithRenamedEyeWhitesPsd(temp, "tabs.psd").toString())
		val guide = vm.psdGuide
		PsdGuideTestFixtures.settled(guide)
		val report = assertNotNull(guide.bindings)
		val review = report.findings.flatMap { it.layers }.toSet()
		assertTrue(review.isNotEmpty() && report.automatic.size == 2)

		MaterialThumbnails.clear()
		PsdGuideTestFixtures.SceneProbe(420, 1200, currentCoroutineContext()) { BindingGuideControls(guide) }.use { probe ->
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
		val horizontal = WorkspacePsdGuide.defaultSplit("eyes-id", "eyes", PsdGuideTestFixtures.planFor(90f to 20f, 10f to 25f))
		assertEquals(listOf("eyes-l", "eyes-r"), horizontal.names)
		assertEquals(listOf(Side.LEFT, Side.RIGHT), horizontal.sides)
		val vertical = WorkspacePsdGuide.defaultSplit("mouth-id", "mouth", PsdGuideTestFixtures.planFor(50f to 80f, 52f to 10f))
		assertEquals(listOf("mouth-b", "mouth-t"), vertical.names)
		val threePart = WorkspacePsdGuide.defaultSplit("hair-id", "hair", PsdGuideTestFixtures.planFor(90f to 10f, 10f to 20f, 50f to 30f))
		assertEquals(listOf("hair-1", "hair-2", "hair-3"), threePart.names)

		assertEquals(listOf("eyelash-l-1", "eyelash-l-2"), WorkspacePsdGuide.defaultSplit("lash-l", "eyelash-l", PsdGuideTestFixtures.planAt(100, 0, 10), sourceSide = Side.LEFT, midlineX = 50f).names)
		assertEquals(listOf("eyelash-1", "eyelash-2"), WorkspacePsdGuide.defaultSplit("lash-none", "eyelash", PsdGuideTestFixtures.planAt(100, 0, 10), sourceSide = Side.NONE, midlineX = 50f).names)
		assertEquals(listOf("eyes-r", "eyes-l"), WorkspacePsdGuide.defaultSplit("eyes-none", "eyes", PsdGuideTestFixtures.planAt(0, 10, 90), sourceSide = Side.NONE, midlineX = 50f).names)

		for (pct in listOf(20, 35, 65, 100, 150, 200, 300, 400)) {
			assertEquals(pct, MeshBudgetCodec.contourPercent(MeshBudgetCodec.maxEdgeDistance(pct)))
			assertEquals(pct, MeshBudgetCodec.interiorPercent(MeshBudgetCodec.interiorDensity(pct)))
		}

		val state = PsdGuideState(CoroutineScope(Dispatchers.Unconfined))
		assertEquals(GuideOtherLayersMode.DIM, state.meshOtherLayersMode)
		state.meshHoveredLayerId = "layer-1"
		state.meshOtherLayersMode = GuideOtherLayersMode.HIDE
		state.bindingOtherLayersMode = GuideOtherLayersMode.SHOW
		state.clear()
		assertNull(state.meshHoveredLayerId)
		assertEquals(GuideOtherLayersMode.DIM, state.meshOtherLayersMode)
		assertEquals(GuideOtherLayersMode.DIM, state.bindingOtherLayersMode)

		val backSmall = PsdGuideTestFixtures.makeQuadLayer("back", order = 1, left = 40f, top = 40f, w = 80, h = 80) { _, _ -> true }
		val frontArch = PsdGuideTestFixtures.makeQuadLayer("front", order = 5, left = 10f, top = 10f, w = 140, h = 140) { x, y -> y < 40 || x < 35 || x >= 105 }
		val layers = listOf(backSmall, frontArch)
		val vp = GuideViewport(IntSize(800, 600), centerX = 100f, centerY = 90f, scale = 0.45f)
		assertEquals(listOf("back"), hitTestMeshLayers(vp.toCanvas(80f, 80f), vp, layers).map { it.layerId })
		assertEquals(listOf("front", "back"), hitTestMeshLayers(vp.toCanvas(42f, 45f), vp, layers).map { it.layerId })
		assertTrue(hitTestMeshLayers(vp.toCanvas(5f, 5f), vp, layers).isEmpty())
	}
}
