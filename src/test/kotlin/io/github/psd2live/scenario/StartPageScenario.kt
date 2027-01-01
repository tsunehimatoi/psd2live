/**
 * Integration tests verifying start page navigation, preset application on PSD import,
 * and automatic or manual mesh-split prompts.
 */
package io.github.psd2live.scenario

import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.ui.state.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

/** The start page: it opens the app, applies start presets & mesh-split prompts on import, and returns on request. */
@org.junit.jupiter.api.Tag("integration")
class StartPageScenario {
	@TempDir lateinit var temp: Path

	/** The start page's presets are the user's preferences; each test puts back what it found. */
	private fun editor(body: suspend (PSD2LiveViewModel) -> Unit) = runBlocking {
		val choices = AppSettings.startChoices
		val splitPrompt = AppSettings.autoDetectMeshSplitsOnImport
		try {
			PSD2LiveViewModel().use { vm ->
				vm.setStateForTest(vm.state.value.copy(atlasSize = 256, exportMoc3 = false, generatePhysics = false))
				DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
					vm.attachWorkspace(workspace)
					body(vm)
				}
			}
		} finally {
			AppSettings.startChoices = choices
			AppSettings.autoDetectMeshSplitsOnImport = splitPrompt
		}
	}

	private suspend fun until(what: String, condition: () -> Boolean) {
		withTimeoutOrNull(120_000) { while (!condition()) delay(20) } ?: fail("Timed out waiting for $what")
	}

	@Test fun aPsdImportOffersMeshSplitsBeforeApplyingItsPreset() = editor { vm ->
		assertTrue(vm.startPageShown, "The app opens on the start page")
		assertEquals(StartSection.RECENT, vm.startSection, "It opens on the recent files")
		vm.setAutoDetectMeshSplitsOnImport(true)
		vm.setStartChoices(StartQuickPreset.MINIMAL.choices)
		vm.setInputPath(Characters.eyesPsd(temp, scale = 0.5f).toString())
		vm.analyze(discardUnsaved = true)

		until("the import split offer") { vm.pendingMeshSplit != null || vm.state.value.errorMessage != null }
		assertNull(vm.state.value.errorMessage)
		val offer = assertNotNull(vm.pendingMeshSplit)
		assertTrue(offer.fromImport)
		assertEquals(2, offer.plan.components.size)
		assertTrue(vm.state.value.rigEdits.modifierStack?.let { RigModifierStack.fromJson(it).instances.isEmpty() } ?: true)
		vm.dismissMeshSplit()
		until("the preset after keeping the layer") {
			vm.state.value.errorMessage != null || vm.state.value.rigEdits.modifierStack?.let {
				RigModifierStack.fromJson(it).instances.isNotEmpty()
			} == true
		}
		assertNull(vm.state.value.errorMessage)
		assertNull(vm.pendingMeshSplit)
		assertEquals(WorkspacePreset.EDIT, vm.state.value.activeWorkspace.preset)
		assertFalse(vm.state.value.mouthOutlineEnabled)
		assertNotNull(vm.state.value.analysis?.source?.layers?.firstOrNull { it.id.raw == offer.layerId })
	}

	@Test fun mutedImportPromptAppliesPresetAndAllowsManualMeshSplitChecks() = editor { vm ->
		vm.setAutoDetectMeshSplitsOnImport(false)
		vm.setStartChoices(StartQuickPreset.MINIMAL.choices)
		vm.setInputPath(Characters.eyesPsd(temp, scale = 0.5f).toString())
		vm.analyze(discardUnsaved = true)

		until("the preset with import checks disabled") {
			vm.state.value.errorMessage != null || vm.state.value.rigEdits.modifierStack?.let {
				RigModifierStack.fromJson(it).instances.isNotEmpty()
			} == true
		}
		assertNull(vm.state.value.errorMessage)
		assertFalse(vm.startPageShown)
		assertNull(vm.pendingMeshSplit)
		assertNull(vm.pendingMeshSplitBatch)
		vm.requestMeshSplitScan()
		until("the manual split offer") { vm.pendingMeshSplit != null || vm.state.value.errorMessage != null }
		assertNull(vm.state.value.errorMessage)
		assertFalse(assertNotNull(vm.pendingMeshSplit).fromImport)
	}

	@Test fun theStartPageComesBackOnRequestAndGoesWithAnyWorkspace() = editor { vm ->
		vm.leaveStartPage()
		vm.showStartPage(StartSection.HELP)
		assertTrue(vm.startPageShown)
		assertEquals(StartSection.HELP, vm.startSection)
		assertEquals(HelpTab.MANUAL, vm.helpTab)
		assertEquals(Manual.FIRST_MANUAL, vm.helpPage)
		vm.setActiveWorkspace(vm.state.value.activeWorkspace.id)
		assertFalse(vm.startPageShown)
		vm.showStartPage()
		vm.addCanvas(CanvasMode.PREVIEW)
		assertFalse(vm.startPageShown)
	}
}
