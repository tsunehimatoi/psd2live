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

	@Test
	fun unhidingAndShowAllPruneRedundantVisibilityEntriesAndPreserveNativePreviewEligibility() = hiddenReferenceLayer { vm, _, hiddenRefLayer ->
		val model = assertNotNull(vm.state.value.previewModel)
		val visibleLayer = vm.state.value.analysis!!.layers.first { it.source.id.raw != hiddenRefLayer && it.source.visible }.source.id.raw
		val expectedDrawableId = model.rig.ownLayerIdByDrawableId.entries.first { it.value == visibleLayer }.key

		// Initially clean: zero visibility overrides, default native preview projection.
		assertEquals(emptyMap(), vm.state.value.layerVisibility)
		assertEquals(emptyMap(), vm.state.value.deformerVisibility)
		assertEquals(io.github.psd2live.ui.state.NativePreviewVisibility.Default, vm.state.value.nativePreviewVisibility)

		// Hiding a visible part records only the hidden entry and exposes its drawable ID to the native runtime
		// without setting revealsDocumentHidden (so Preview stays on the native GPU hole).
		onEdt { vm.toggleLayerVisibility(visibleLayer) }
		assertEquals(mapOf(visibleLayer to false), vm.state.value.layerVisibility)
		val whileHidden = vm.state.value.nativePreviewVisibility
		assertTrue(expectedDrawableId in whileHidden.hiddenDrawableIds)
		assertTrue(!whileHidden.revealsDocumentHidden)

		// Unhiding prunes back to an empty map instead of leaving a stale {visibleLayer: true} entry.
		onEdt { vm.toggleLayerVisibility(visibleLayer) }
		assertEquals(emptyMap(), vm.state.value.layerVisibility)
		assertEquals(io.github.psd2live.ui.state.NativePreviewVisibility.Default, vm.state.value.nativePreviewVisibility)

		// Deformer hide -> unhide also prunes back to emptyMap().
		val deformerId = model.rig.puppet.deformers.firstOrNull()?.id?.raw
		if (deformerId != null) {
			onEdt { vm.setDeformerVisibility(deformerId, false) }
			assertEquals(mapOf(deformerId to false), vm.state.value.deformerVisibility)
			onEdt { vm.setDeformerVisibility(deformerId, true) }
			assertEquals(emptyMap(), vm.state.value.deformerVisibility)
		}

		// Show All keeps ONLY genuine overrides over document-hidden layers (not every visible layer mapped to true).
		onEdt { vm.setAllLayersVisibility(true) }
		assertEquals(mapOf(hiddenRefLayer to true), vm.state.value.layerVisibility)

		// Legacy saved records containing redundant {visibleLayer: true} normalize cleanly to emptyMap().
		val scope = CanvasVisibilityScope.of(model, vm.state.value.documentLayerVisibility)
		val legacyNormalized = CanvasVisibilityProcessor.normalize(
			CanvasVisibility(layers = mapOf(visibleLayer to true), deformers = mapOf("any-deformer" to true)),
			scope,
		)
		assertEquals(CanvasVisibility(), legacyNormalized)
	}

	@Test
	fun drawOrderOverridesProjectOntoNativePreviewVisibilityWithLayerPrecedenceAndFiniteFiltering() = hiddenReferenceLayer { vm, _, _ ->
		val model = assertNotNull(vm.state.value.previewModel)
		val drawableEntry = model.rig.ownLayerIdByDrawableId.entries.first { (dId, lId) ->
			lId !in model.referenceLayerIds && model.rig.puppet.drawables.any { it.id.raw == dId && it.mesh != null }
		}
		val layerId = drawableEntry.value
		val drawableId = drawableEntry.key

		// Initially clean.
		assertEquals(emptyMap(), vm.state.value.nativePreviewVisibility.drawableDrawOrders)

		// Override by drawableId alone.
		onEdt { vm.setStateForTest(vm.state.value.copy(drawOrderOverrides = mapOf(drawableId to 250f))) }
		assertEquals(mapOf(drawableId to 250f), vm.state.value.nativePreviewVisibility.drawableDrawOrders)

		// Override by sourceLayerId takes precedence over drawableId (matching RigCanvasSupport.displayOrder).
		onEdt { vm.setStateForTest(vm.state.value.copy(drawOrderOverrides = mapOf(drawableId to 250f, layerId to 750f))) }
		assertEquals(mapOf(drawableId to 750f), vm.state.value.nativePreviewVisibility.drawableDrawOrders)

		// Non-finite overrides (NaN, Infinity) are filtered out and return Default when no other overrides exist.
		onEdt { vm.setStateForTest(vm.state.value.copy(drawOrderOverrides = mapOf(layerId to Float.NaN))) }
		assertEquals(io.github.psd2live.ui.state.NativePreviewVisibility.Default, vm.state.value.nativePreviewVisibility)
		onEdt { vm.setStateForTest(vm.state.value.copy(drawOrderOverrides = mapOf(drawableId to Float.POSITIVE_INFINITY))) }
		assertEquals(io.github.psd2live.ui.state.NativePreviewVisibility.Default, vm.state.value.nativePreviewVisibility)

		// Clearing restores Default.
		onEdt { vm.setStateForTest(vm.state.value.copy(drawOrderOverrides = emptyMap())) }
		assertEquals(io.github.psd2live.ui.state.NativePreviewVisibility.Default, vm.state.value.nativePreviewVisibility)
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
