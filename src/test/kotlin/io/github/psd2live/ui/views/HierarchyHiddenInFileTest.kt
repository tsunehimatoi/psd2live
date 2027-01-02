/** Verifies that the hierarchy's eye starts from the visibility an item has in its own file: one click shows a hidden one. */
package io.github.psd2live.ui.views

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdReader
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.import.Cmo3ImportMode
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.SkiaShelfAtlas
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
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.theme.ToolColors
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HierarchyHiddenInFileTest {
	@TempDir lateinit var temp: Path

	@Test
	fun oneClickShowsAMeshTheModelHides() = importedModel { vm -> vm.assertOneClickShows("Hidden") }

	@Test
	fun oneClickShowsALayerThePsdHides() = importedPsd { vm, hidden -> vm.assertOneClickShows(hidden) }

	@Test
	fun theMenuShowsAMeshTheModelHides() = importedModel { vm -> vm.assertTheMenuShows("Hidden") }

	@Test
	fun theMenuShowsALayerThePsdHides() = importedPsd { vm, hidden -> vm.assertTheMenuShows(hidden) }

	@Test
	fun draggingAcrossEyesShowsAMeshTheModelHides() = importedModel { vm -> vm.assertADragShows("Hidden") }

	@Test
	fun draggingAcrossEyesShowsALayerThePsdHides() = importedPsd { vm, hidden -> vm.assertADragShows(hidden) }

	@Test
	fun theEyeOfAMeshTheModelHidesIsDrawnHidden() = importedModel { vm -> vm.assertTheEyeIsDrawnHidden("Hidden") }

	@Test
	fun theEyeOfALayerThePsdHidesIsDrawnHidden() = importedPsd { vm, hidden -> vm.assertTheEyeIsDrawnHidden(hidden) }

	@Test
	fun aReferenceRowStartsFromTheVisibilityInTheFile() = importedPsd { vm, hidden ->
		val row = referenceLayerRow(vm.state.value, hidden, "reference")
		assertFalse(row.visible, "the row of a layer hidden in the PSD")
		onEdt { vm.setReferenceVisible(row.target, true) }
		assertTrue(hidden in vm.state.value.effectiveVisibleLayerIds, "shown once")
		assertTrue(referenceLayerRow(vm.state.value, hidden, "reference").visible)
	}

	@Test
	fun theEyesAgreeWithTheCanvasThroughWholeCanvasActions() = importedModel { vm ->
		vm.assertEyesMatchTheCanvas(setOf("Back", "Face", "Nose"), "after the import")
		onEdt { vm.isolateLayer("Face") }
		vm.assertEyesMatchTheCanvas(setOf("Face"), "one mesh alone")
		onEdt { vm.isolateLayer("Face") }
		vm.assertEyesMatchTheCanvas(setOf("Back", "Face", "Nose"), "no longer alone")
		onEdt { vm.isolateLayer("Hidden") }
		vm.assertEyesMatchTheCanvas(setOf("Hidden"), "the hidden mesh alone")
		onEdt { vm.isolateLayer("Hidden") }
		vm.assertEyesMatchTheCanvas(setOf("Back", "Face", "Nose"), "hidden again")
		onEdt { vm.invertLayerVisibility() }
		vm.assertEyesMatchTheCanvas(setOf("Hidden"), "inverted")
		onEdt { vm.setAllLayersVisibility(true) }
		vm.assertEyesMatchTheCanvas(setOf("Back", "Face", "Hidden", "Nose"), "all shown")
		onEdt { vm.setAllLayersVisibility(false) }
		vm.assertEyesMatchTheCanvas(emptySet(), "all hidden")
	}

	@Test
	fun aHiddenDeformerLeavesTheEyesOfItsMeshesOn() = importedModel { vm ->
		onEdt { vm.setDeformerVisibility("Head", false) }
		assertEquals(setOf("Back"), vm.state.value.effectiveVisibleLayerIds)
		assertEquals(mapOf("Back" to true, "Face" to true, "Hidden" to false, "Nose" to true), vm.eyes())
		vm.click("Face")
		assertEquals(false, vm.eyes()["Face"], "one click on a visible mesh hides it")
		onEdt { vm.setDeformerVisibility("Head", true) }
		vm.assertEyesMatchTheCanvas(setOf("Back", "Nose"), "the deformer shown again")
	}

	/**
	 * The flag a file gives a deformer hides the deformer alone: Cubism Core, the preview and every export draw the meshes
	 * below it. Only an entry of the canvas hides those, and one click sets it.
	 */
	@Test
	fun theMenuOfADeformerHiddenInItsFileAgreesWithTheCanvas() = importedModel(headVisible = false) { vm ->
		assertFalse(vm.head().isVisible, "the file hides the deformer")
		vm.assertEyesMatchTheCanvas(setOf("Back", "Face", "Nose"), "after the import")
		assertTrue(vm.headEye())
		vm.pressTheMenu("canvas.hierarchy.action.hide")
		assertEquals(setOf("Back"), vm.state.value.effectiveVisibleLayerIds, "the canvas after one use of the menu")
		assertFalse(vm.headEye())
		vm.pressTheMenu("canvas.hierarchy.action.show")
		assertEquals(setOf("Back", "Face", "Nose"), vm.state.value.effectiveVisibleLayerIds, "the canvas after the second")
		assertTrue(vm.headEye())
	}

	@Test
	fun aDeformerHiddenInItsFileIsEditedOnTheCanvas() = importedModel(headVisible = false) { vm ->
		fun target() = onEdt { vm.canvasEditor.target(deformerId = "Head") }
		assertNotNull(target(), "its eye is on")
		onEdt { vm.setDeformerVisibility("Head", false) }
		assertNull(target(), "its eye is off")
		onEdt { vm.setDeformerVisibility("Head", true) }
		assertNotNull(target(), "its eye is on again")
	}

	/** A half has its own mesh in the model and, until it is toggled itself, the canvas entry of the layer it came from. */
	@Test
	fun aMirroredHalfInheritsItsLayersEntryBeforeTheVisibilityInTheFile() = importedModel { vm ->
		val model = assertNotNull(vm.state.value.previewModel)
		val halves = model.rig.layerIdByDrawableId + mapOf("Hidden" to "brow:l", "Back" to "brow:r")
		val state = vm.state.value.copy(previewModel = model.copy(rig = model.rig.copy(layerIdByDrawableId = halves)))
		fun shown(state: PSD2LiveState) = listOf("brow:l", "brow:r").filter { state.isLayerVisible(it) }
			.also { eyes -> assertEquals(eyes, listOf("brow:l", "brow:r").filter { it in state.effectiveVisibleLayerIds }) }
		assertEquals(listOf("brow:r"), shown(state), "no entry")
		assertEquals(listOf("brow:l", "brow:r"), shown(state.copy(layerVisibility = mapOf("brow" to true))), "the layer shown")
		assertEquals(emptyList(), shown(state.copy(layerVisibility = mapOf("brow" to false))), "the layer hidden")
		assertEquals(listOf("brow:l"), shown(state.copy(layerVisibility = mapOf("brow" to false, "brow:l" to true))), "one half shown")
		assertEquals(listOf("brow:l", "brow:r"), shown(state.copy(documentLayerVisibility = mapOf("brow" to true))), "shown by the document")
	}

	private fun PSD2LiveViewModel.head() = model().rig.puppet.deformers.single()

	private fun PSD2LiveViewModel.headEye() = assertNotNull(currentHierarchyRowVisibility(HierarchyDisplayRow.DeformerItem("warp:Head",
		HierarchyFlatRow.DeformerRow("warp:Head", CompactedDeformerChain(listOf(head())), depth = 0, isExpanded = true, hasChildren = true,
			isLastChild = true, ancestorHasNextSibling = emptyList(), ancestorPathActive = emptyList(), hasSelectedSiblingBelow = false)),
		model(), state.value))

	/** Opens the context menu of the deformer and presses the button named by [key], which it must have. */
	@OptIn(ExperimentalComposeUiApi::class)
	private fun PSD2LiveViewModel.pressTheMenu(key: String) = onEdt {
		val scene = ImageComposeScene(width = 600, height = 600, density = Density(1f)) {
			CompactToolTheme {
				DeformerMenu(head(), listOf("Head"), state.value, this, close = {}, expandBranch = {}, collapseBranch = {}, onRequestCreate = null)
			}
		}
		try {
			scene.render(0L).close()
			fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
			val button = scene.semanticsOwners.flatMap { nodes(it.rootSemanticsNode) }
				.firstOrNull { tr(key) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
			assertNotNull(assertNotNull(button, "the menu has no \"${tr(key)}\"").config.getOrNull(SemanticsActions.OnClick)?.action).invoke()
		} finally {
			scene.close()
		}
	}

	private fun PSD2LiveViewModel.assertOneClickShows(id: String) {
		assertFalse(id in state.value.effectiveVisibleLayerIds, "the canvas hides it")
		assertEquals(false, eyes()[id], "its eye before the click")
		click(id)
		assertTrue(id in state.value.effectiveVisibleLayerIds, "the canvas after one click")
		assertEquals(true, eyes()[id], "its eye after one click")
		click(id)
		assertFalse(id in state.value.effectiveVisibleLayerIds, "the canvas after a second click")
		assertEquals(false, eyes()[id], "its eye after a second click")
	}

	private fun PSD2LiveViewModel.assertTheMenuShows(id: String) {
		assertFalse(state.value.isLayerVisible(id), "the menu offers to show it")
		onEdt { toggleLayerVisibility(id) }
		assertTrue(id in state.value.effectiveVisibleLayerIds, "the canvas after one use")
		assertTrue(state.value.isLayerVisible(id), "the menu offers to hide it")
	}

	/** Showing by a drag that reaches the item, and hiding by one that has nothing to do there. */
	private fun PSD2LiveViewModel.assertADragShows(id: String) {
		val rows = rows()
		onEdt { applyHierarchyRowsVisibilityBatch(rows, false, model(), state.value, this) }
		assertFalse(id in state.value.layerVisibility, "a drag that hides leaves what is hidden alone")
		assertEquals(emptySet(), state.value.effectiveVisibleLayerIds)
		onEdt { applyHierarchyRowsVisibilityBatch(rows, true, model(), state.value, this) }
		assertTrue(id in state.value.effectiveVisibleLayerIds, "a drag that shows")
		assertEquals(rows.size, state.value.effectiveVisibleLayerIds.size)
	}

	private fun PSD2LiveViewModel.assertTheEyeIsDrawnHidden(id: String) {
		val other = eyes().keys.first { it != id && it in state.value.effectiveVisibleLayerIds }
		EyePainter().use { painter ->
			fun eye(target: String, entry: Boolean?) =
				painter.eye(rows().single { it.layerId(model()) == target }, model(), state.value.copy(layerVisibility = if (entry == null) emptyMap() else mapOf(target to entry)))
			val shown = eye(id, true)
			val hidden = eye(id, false)
			assertNotEquals(shown, hidden)
			assertEquals(hidden, eye(id, null), "the eye of an item its file hides")
			assertEquals(eye(other, true), eye(other, null), "the eye of an item its file shows")
		}
	}

	private fun PSD2LiveViewModel.assertEyesMatchTheCanvas(shown: Set<String>, moment: String) {
		assertEquals(shown, state.value.effectiveVisibleLayerIds, "the canvas: $moment")
		assertEquals(shown, eyes().filterValues { it == true }.keys, "the eyes: $moment")
	}

	private fun PSD2LiveViewModel.model() = assertNotNull(state.value.previewModel)

	private fun PSD2LiveViewModel.rows(): List<HierarchyDisplayRow.DrawableItem> = model().rig.puppet.drawables.map { drawable ->
		HierarchyDisplayRow.DrawableItem("draw:${drawable.id.raw}", HierarchyFlatRow.DrawableRow("draw:${drawable.id.raw}", drawable,
			depth = 0, isLastChild = true, ancestorHasNextSibling = emptyList(), ancestorPathActive = emptyList(), hasSelectedSiblingBelow = false))
	}

	private fun HierarchyDisplayRow.DrawableItem.layerId(model: RigPreviewModel) =
		model.rig.ownLayerIdByDrawableId[row.drawable.id.raw]

	private fun PSD2LiveViewModel.eyes(): Map<String, Boolean?> =
		rows().associate { assertNotNull(it.layerId(model())) to currentHierarchyRowVisibility(it, model(), state.value) }

	/** What pressing the eye of [id]'s row does. */
	private fun PSD2LiveViewModel.click(id: String) = onEdt {
		val row = rows().single { it.layerId(model()) == id }
		val visible = assertNotNull(currentHierarchyRowVisibility(row, model(), state.value))
		applyHierarchyRowsVisibilityBatch(listOf(row), !visible, model(), state.value, this)
	}

	/** Draws rows through one row cache, so a row whose cache key misses a change of its eye shows the old one. */
	private class EyePainter : AutoCloseable {
		private val painter = HierarchySkiaPainter()
		private val atlas = SkiaShelfAtlas(pageWidth = 1024, pageHeight = 512, maxPages = 1)
		private val surface = Surface.makeRasterN32Premul(320, 64)

		fun eye(row: HierarchyDisplayRow, model: RigPreviewModel, state: PSD2LiveState): List<Int> {
			painter.drawViewport(
				canvas = surface.canvas, width = 320f, height = 64f, density = 1f, fontScale = 1f, gpu = null, fillBackground = true,
				colors = ToolColors.Dark, displayModel = HierarchyDisplayModel(listOf(row), emptyMap()), scrollOffsetPx = 0f,
				model = model, state = state,
				searchFilter = HierarchySearchFilter(active = false, query = "", matchedIds = emptySet(), visibleIds = emptySet(), expandIds = emptySet()),
				selectedAncestorDeformerIds = emptySet(), selectedDescendantLabelByAncestor = emptyMap(), skeletonOwnerByDrawableId = emptyMap(),
				treeDragState = TreeDragState(), fileDrop = null, hoveredRowIndex = -1, hoveredSegmentId = null, thumbGen = 0,
				onThumbBatchReady = {}, atlasOverride = atlas,
			)
			val metrics = assertNotNull(painter.hitMetricsOf(row.key))
			return Bitmap().use { bitmap ->
				bitmap.allocPixels(ImageInfo.makeN32Premul(320, 64))
				check(surface.readPixels(bitmap, 0, 0))
				(0 until 64).flatMap { y -> (metrics.eyeLeft.roundToInt() until metrics.eyeRight.roundToInt()).map { x -> bitmap.getColor(x, y) } }
			}
		}

		override fun close() {
			painter.close()
			atlas.close(releaseGpuResources = true)
			surface.close()
		}
	}

	private fun workspace(check: suspend (PSD2LiveViewModel, DesktopWorkspace) -> Unit) = runBlocking {
		PSD2LiveViewModel().use { vm ->
			onEdt { vm.setStateForTest(vm.state.value.copy(atlasSize = 256, exportMoc3 = false, generatePhysics = false)) }
			DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				check(vm, workspace)
			}
		}
	}

	private fun importedModel(headVisible: Boolean = true, check: suspend (PSD2LiveViewModel) -> Unit) = workspace { vm, workspace ->
		workspace.importCmo3(writeModel(temp.resolve("model.cmo3"), headVisible), Cmo3ImportMode.NEW)
		check(vm)
	}

	/** The head drawing with its first layer hidden, and the id of that layer. */
	private fun importedPsd(check: suspend (PSD2LiveViewModel, String) -> Unit) = workspace { vm, workspace ->
		val psd = Characters.headPsd(temp)
		val art = PsdReader.read(Files.readAllBytes(psd))
		val hidden = art.layers.first().id
		val layers = art.layers.map { if (it.id == hidden) (WorkspaceSourceLayer.copyOf(it, it.order) as WorkspaceSourceLayer).copy(visible = false) else it }
		Files.write(psd, PsdWriter.write(art.widthPx, art.heightPx, layers, art.groups))
		workspace.importPsd(psd.toString(), true)
		check(vm, hidden.raw)
	}

	/** Four quads on one page: one on its own, two under a deformer, and one the model hides. */
	private fun writeModel(path: Path, headVisible: Boolean): Path {
		val head = DeformerId("Head")
		fun quad(id: String, x: Float, parent: DeformerId? = null, visible: Boolean = true) = Drawable(
			DrawableId(id), id, parent, BlendMode.Normal, emptyList(),
			DrawableMesh(floatArrayOf(x, 8f, x + 16f, 8f, x + 16f, 24f, x, 24f),
				floatArrayOf(.125f, .125f, .375f, .125f, .375f, .375f, .125f, .375f), intArrayOf(0, 1, 2, 0, 2, 3)),
			null, texturePage = 0, isVisible = visible)
		val drawables = listOf(quad("Back", 8f), quad("Face", 0f, head), quad("Nose", 8f, head), quad("Hidden", 40f, visible = false))
		val puppet = PuppetModel(
			parameters = emptyList(), parts = emptyList(),
			deformers = listOf(Deformer.Rotation(head, "Head", null, null, 0f,
				KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(32f, 32f, 0f, 1f)))), isVisible = headVisible)),
			drawables = drawables, rootChildren = drawables.map { OrgChild.Drawable(it.id) }, rootPartId = null,
			canvasWidth = 64f, canvasHeight = 64f,
		)
		val pixels = ByteArray(64 * 64 * 4) { if (it % 4 == 3) -1 else 120 }
		val page = Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(64, 64, pixels)), 64, 64)
		val converted = Cmo3Conversion.freshCmo3(RigIrMapper.toIr(puppet), listOf(page), drawables.associate { it.id.raw to 0 }, "Hidden in file", 0L, 0)
		Files.write(path, Cmo3.write(converted.model))
		return path
	}
}
