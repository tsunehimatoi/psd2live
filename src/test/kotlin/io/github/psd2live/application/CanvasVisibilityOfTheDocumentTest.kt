/** Verifies that whole-canvas visibility actions start from the visibility the document gives a layer, as the canvas does. */
package io.github.psd2live.application

import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CanvasVisibilityOfTheDocumentTest {
	@TempDir lateinit var temp: Path

	@Test
	fun invertShowsALayerTheDocumentHides() = hiddenReferenceLayer { vm, _, layer ->
		val before = vm.state.value.effectiveVisibleLayerIds
		val all = vm.state.value.analysis!!.layers.map { it.source.id.raw }.toSet()
		assertEquals(all - layer, before, "the canvas hides the layer")
		onEdt { vm.invertLayerVisibility() }
		assertEquals(setOf(layer), vm.state.value.effectiveVisibleLayerIds, "inverted")
		onEdt { vm.invertLayerVisibility() }
		assertEquals(before, vm.state.value.effectiveVisibleLayerIds, "inverted twice")
	}

	/** Without a workspace attached the editor applies the action to its own state. */
	@Test
	fun invertShowsALayerTheDocumentHidesWithoutAWorkspace() = hiddenReferenceLayer { vm, _, layer ->
		PSD2LiveViewModel().use { alone ->
			val shown = vm.state.value
			onEdt {
				alone.setStateForTest(alone.state.value.copy(previewModel = shown.previewModel, analysis = shown.analysis, documentLayerVisibility = shown.documentLayerVisibility))
				alone.invertLayerVisibility()
			}
			assertEquals(setOf(layer), alone.state.value.effectiveVisibleLayerIds)
		}
	}

	@Test
	fun theHiddenLayersOfACanvasIncludeOneTheDocumentHides() = hiddenReferenceLayer { vm, workspace, layer ->
		WorkspaceOperations(workspace.host).use { operations ->
			suspend fun hidden() = operations.registry.invoke("canvas_visibility_get", buildJsonObject {
				put("workspace_id", vm.state.value.activeWorkspace.id); put("canvas_id", vm.state.value.activeCanvas.id); put("mode", "edit")
			}, WorkspaceOperationContext(MutationAuthor.AGENT)).data.getValue("items").jsonArray.single().jsonObject
				.getValue("hidden_layer_ids").jsonArray.map { it.jsonPrimitive.content }
			assertEquals(listOf(layer), hidden())
			onEdt { vm.setLayerVisibility(layer, true) }
			assertEquals(emptyList(), hidden())
		}
	}

	/** A hidden reference image moved into the layer stack: its file shows the layer, the document hides it. */
	private fun hiddenReferenceLayer(check: suspend (PSD2LiveViewModel, DesktopWorkspace, String) -> Unit) = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt { vm.setStateForTest(vm.state.value.copy(atlasSize = 256, exportMoc3 = false, generatePhysics = false)) }
			DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(Characters.headPsd(temp).toString(), true)
				suspend fun edit(operation: String, fields: JsonObjectBuilder.() -> Unit) = workspace.applyDocumentEdits(
					assertNotNull(workspace.stateToken()), operation, listOf(WorkspaceDocumentOperation(operation, JsonObject(buildJsonObject(fields)))), MutationAuthor.USER)
				val image = Characters.disc(Files.createDirectories(temp.resolve("material")))
				edit(WorkspaceMaterialEdits.ADD) { putJsonArray("paths") { add(image.toAbsolutePath().toString()) } }
				val material = vm.state.value.assets.userAssets().single { it.name.startsWith("disc") }.id.raw
				edit(WorkspaceMaterialEdits.ADD_REFERENCE) { put("material_id", material); put("visible", false) }
				edit(WorkspaceReferenceModes.OP) { put("reference_id", vm.state.value.scene.references.single().id); put("mode", "layer") }
				val layer = vm.state.value.layout.referenceLayerIds.single()
				assertTrue(vm.state.value.analysis!!.layers.single { it.source.id.raw == layer }.source.visible, "the layer is visible in its file")
				assertEquals(false, vm.state.value.documentLayerVisibility[layer], "and hidden by the document")
				check(vm, workspace, layer)
			}
		}
	}
}
