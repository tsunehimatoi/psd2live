/** Verifies that canvases show the meshes of an imported CMO3, which have no source layer. */
package io.github.psd2live.application

import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.import.Cmo3ImportMode
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ImportedMeshVisibilityTest {
	@TempDir lateinit var temp: Path

	@Test
	fun theCanvasDrawsTheMeshesOfAnImportedModel() = imported { vm, _ ->
		assertEquals(listOf("Back", "Face", "Nose"), vm.state.value.drawnOnCanvas(), "right after the import")
		vm.packAtlas()
		assertEquals(listOf("Back", "Face", "Nose"), vm.state.value.drawnOnCanvas(), "with its atlas packed")
	}

	@Test
	fun theEyesOfTheHierarchyReachImportedMeshes() = imported { vm, _ ->
		onEdt { vm.setLayerVisibility("Nose", false) }
		assertEquals(listOf("Back", "Face"), vm.state.value.drawnOnCanvas(), "one mesh hidden")
		onEdt { vm.setLayerVisibility("Nose", true) }
		onEdt { vm.setDeformerVisibility("Head", false) }
		assertEquals(listOf("Back"), vm.state.value.drawnOnCanvas(), "the deformer above two of them hidden")
		onEdt { vm.setDeformerVisibility("Head", true) }

		onEdt { vm.isolateLayer("Face") }
		assertEquals(listOf("Face"), vm.state.value.drawnOnCanvas(), "one mesh alone")
		onEdt { vm.setAllLayersVisibility(false) }
		assertEquals(emptyList(), vm.state.value.drawnOnCanvas(), "all hidden")
		onEdt { vm.setLayerVisibility("Face", true) }
		onEdt { vm.invertLayerVisibility() }
		assertEquals(listOf("Back", "Hidden", "Nose"), vm.state.value.drawnOnCanvas(), "inverted")
		onEdt { vm.setAllLayersVisibility(true) }
		assertEquals(listOf("Back", "Face", "Hidden", "Nose"), vm.state.value.drawnOnCanvas(), "all shown")
	}

	@Test
	fun anEditKeepsImportedMeshesSelected() = imported { vm, _ ->
		onEdt { vm.selectLayers(listOf("Back", "Face")) }
		val before = vm.state.value.previewModel
		vm.packAtlas()
		assertEquals(false, vm.state.value.previewModel === before, "the edit published no new model")
		assertEquals(setOf("Back", "Face"), vm.state.value.selectedLayerIds)
		assertEquals("Face", vm.state.value.selectedLayerId)
	}

	private fun imported(check: suspend (PSD2LiveViewModel, DesktopWorkspace) -> Unit) = runBlocking {
		val file = writeModel(temp.resolve("model.cmo3"))
		PSD2LiveViewModel().use { vm ->
			DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importCmo3(file, Cmo3ImportMode.NEW)
				check(vm, workspace)
			}
		}
	}

	private suspend fun PSD2LiveViewModel.packAtlas() {
		commitTextureEditNow(assertNotNull(textureSnapshot()).state, WorkspaceTextureEdit.SetBudget(pageSize = 1024))
		onEdt { arrangeAtlas(assertNotNull(textureSnapshot())) }
		withTimeout(30_000) { awaitTextureEdits() }
		assertEquals(false, assertNotNull(textureSnapshot()).atlas.auto)
		assertEquals(null, state.value.textureWorkspace.error)
	}

	/** What both canvas painters draw with the layers the state shows, by mesh. */
	private fun PSD2LiveState.drawnOnCanvas(): List<String> {
		val model = assertNotNull(previewModel)
		return ArtworkDrawList.build(model.rig.puppet.drawables, model.rig.layerIdByDrawableId, model.rig.pageByDrawableId, model.referenceLayerIds,
			{ it.drawOrder }, RigCanvasSupport.evaluateExact(model), ArtworkOptions(visibleLayerIds = effectiveVisibleLayerIds))
			.map { it.drawableId.raw }.sorted()
	}

	/** Four quads on one page: one on its own, two under a deformer, and one the model hides. */
	private fun writeModel(path: Path): Path {
		val pixels = ByteArray(64 * 64 * 4) { if (it % 4 == 3) -1 else 120 }
		val head = DeformerId("Head")
		fun quad(id: String, x: Float, y: Float, parent: DeformerId? = null, visible: Boolean = true) = Drawable(
			DrawableId(id), id, parent, BlendMode.Normal, emptyList(),
			DrawableMesh(floatArrayOf(x, y, x + 16f, y, x + 16f, y + 16f, x, y + 16f),
				floatArrayOf(.125f, .125f, .375f, .125f, .375f, .375f, .125f, .375f), intArrayOf(0, 1, 2, 0, 2, 3)),
			null, texturePage = 0, isVisible = visible)
		val drawables = listOf(quad("Back", 8f, 8f), quad("Face", 0f, 0f, head), quad("Nose", 8f, 8f, head), quad("Hidden", 40f, 40f, visible = false))
		val puppet = PuppetModel(
			parameters = emptyList(), parts = emptyList(),
			deformers = listOf(Deformer.Rotation(head, "Head", null, null, 0f,
				KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(32f, 32f, 0f, 1f)))))),
			drawables = drawables, rootChildren = drawables.map { OrgChild.Drawable(it.id) }, rootPartId = null,
			canvasWidth = 64f, canvasHeight = 64f,
		)
		val page = Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(64, 64, pixels)), 64, 64)
		val converted = Cmo3Conversion.freshCmo3(RigIrMapper.toIr(puppet), listOf(page), drawables.associate { it.id.raw to 0 }, "Visibility", 0L, 0)
		Files.write(path, Cmo3.write(converted.model))
		return path
	}
}
