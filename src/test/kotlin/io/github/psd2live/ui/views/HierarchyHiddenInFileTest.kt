/** Verifies that the hierarchy starts from the visibility an item has in its own file: one click, drag or use of the menu shows a hidden one. */
package io.github.psd2live.ui.views

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import io.github.psd2live.application.CanvasVisibility
import io.github.psd2live.application.CanvasVisibilityProcessor
import io.github.psd2live.application.CanvasVisibilityScope
import io.github.psd2live.application.WorkspaceOperationContext
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdReader
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.NativePreview
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.import.Cmo3ImportMode
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceSourceGroup
import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkOptions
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
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.visibleDrawableIds
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.build
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.theme.ToolColors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.putJsonArray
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
	fun aMeshInAPartTheModelHidesStartsHidden() = importedModel(partVisible = false) { vm ->
		assertTrue(vm.model().rig.puppet.drawables.single { it.id.raw == "Back" }.isVisible, "its own flag")
		vm.assertEyesMatchTheCanvas(setOf("Face", "Nose"), "after the import")
		vm.assertTheCanvasMatchesThePreview()
		vm.assertOneClickShows("Back")
		vm.assertTheMenuShows("Back")
	}

	@Test
	fun aLayerInAFolderThePsdHidesStartsHidden() = importedPsd(inHiddenFolder = true) { vm, hidden ->
		assertTrue(vm.model().analysis.layers.single { it.source.id.raw == hidden }.source.visible, "its own flag")
		vm.assertEyesMatchTheCanvas(vm.eyes().keys - hidden, "after the import")
		vm.assertTheCanvasMatchesThePreview()
		vm.assertOneClickShows(hidden)
		vm.assertTheMenuShows(hidden)
	}

	@Test
	fun reloadingAPsdShowsTheLayersOfAFolderThatIsNoLongerHidden() = workspace { vm, workspace ->
		val psd = Characters.headPsd(temp)
		val hidden = hideFirstLayer(psd, inHiddenFolder = true)
		workspace.importPsd(psd.toString(), true)
		assertFalse(hidden in vm.state.value.effectiveVisibleLayerIds)
		val art = PsdReader.read(Files.readAllBytes(psd))
		val shown = art.groups.map { WorkspaceSourceGroup(it.path, it.name, true, it.opacity, it.clipped, it.blend, it.passThrough) }
		Files.write(psd, PsdWriter.write(art.widthPx, art.heightPx, art.layers, shown))
		assertTrue(workspace.reloadPsd(workspace.snapshot().state, psd.toString()).applied)
		vm.assertEyesMatchTheCanvas(vm.eyes().keys.filterNotNull().toSet(), "after the reload")
		vm.assertTheCanvasMatchesThePreview()
	}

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
	 * The flag a file gives a deformer hides the deformer alone: Cubism Core and the runtime draw the meshes below it. Only an entry of the canvas hides those, and one click sets it.
	 */
	@Test
	fun theMenuOfADeformerHiddenInItsFileAgreesWithTheCanvas() = importedModel(headVisible = false) { vm ->
		assertFalse(vm.head().isVisible, "the file hides the deformer")
		vm.assertEyesMatchTheCanvas(setOf("Back", "Face", "Nose"), "after the import")
		assertTrue(vm.headEye())
		vm.pressTheMenuOfTheDeformer("canvas.hierarchy.action.hide")
		assertEquals(setOf("Back"), vm.state.value.effectiveVisibleLayerIds, "the canvas after one use of the menu")
		assertFalse(vm.headEye())
		vm.pressTheMenuOfTheDeformer("canvas.hierarchy.action.show")
		assertEquals(setOf("Back", "Face", "Nose"), vm.state.value.effectiveVisibleLayerIds, "the canvas after the second")
		assertTrue(vm.headEye())
	}

	@Test
	fun aRotationHiddenInItsFileCanBePickedOnTheCanvas() = importedModel(headVisible = false) { vm -> vm.assertTheEyeDecidesPicking("rotation") }

	@Test
	fun aWarpHiddenInItsFileCanBePickedOnTheCanvas() = importedModel(headVisible = false, warp = true) { vm -> vm.assertTheEyeDecidesPicking("warp") }

	@Test
	fun agentsFindADeformerHiddenInItsFileWhereTheCanvasPicksIt() = importedModel(headVisible = false) { vm, workspace ->
		WorkspaceOperations(workspace.host).use { operations ->
			val bounds = assertNotNull(RigCanvasSupport.boundsByDrawable(RigCanvasSupport.evaluateExact(vm.model()))["Face"])
			val found = operations.registry.invoke("workspace_spatial_query", buildJsonObject {
				putJsonArray("point") { add((bounds.left + bounds.right) / 2); add((bounds.top + bounds.bottom) / 2) }
			}, WorkspaceOperationContext(MutationAuthor.AGENT)).data
			assertEquals(listOf("Head"), found.getValue("deformers").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content })
		}
	}

	/** A half has its own mesh in the model and, until it is toggled itself, the canvas entry of the layer it came from. */
	@Test
	fun aMirroredHalfInheritsItsLayersEntryBeforeTheVisibilityInTheFile() = importedModel { vm ->
		val model = assertNotNull(vm.state.value.previewModel)
		val halves = model.rig.layerIdByDrawableId + mapOf("Hidden" to "brow:l", "Back" to "brow:r")
		val state = vm.state.value.copy(previewModel = model.copy(rig = model.rig.copy(layerIdByDrawableId = halves)))
		val both = listOf("brow:l", "brow:r")
		fun shown(state: PSD2LiveState) = both.filter { state.isLayerVisible(it) }.also { eyes ->
			assertEquals(eyes, both.filter { it in state.effectiveVisibleLayerIds }, "the canvas")
			val scope = CanvasVisibilityScope.of(assertNotNull(state.previewModel), state.documentLayerVisibility)
			assertEquals(both - eyes, CanvasVisibilityProcessor.hiddenLayerIds(CanvasVisibility(state.layerVisibility), scope).filter { it in both }, "whole-canvas actions")
		}
		assertEquals(listOf("brow:r"), shown(state), "no entry")
		assertEquals(listOf("brow:l", "brow:r"), shown(state.copy(layerVisibility = mapOf("brow" to true))), "the layer shown")
		assertEquals(emptyList(), shown(state.copy(layerVisibility = mapOf("brow" to false))), "the layer hidden")
		assertEquals(listOf("brow:l"), shown(state.copy(layerVisibility = mapOf("brow" to false, "brow:l" to true))), "one half shown")
		assertEquals(listOf("brow:l", "brow:r"), shown(state.copy(documentLayerVisibility = mapOf("brow" to true))), "shown by the document")
		assertEquals(emptyList(), shown(state.copy(documentLayerVisibility = mapOf("brow" to false))), "hidden by the document")
		assertEquals(listOf("brow:r"), shown(state.copy(documentLayerVisibility = mapOf("brow" to false, "brow:r" to true))), "one half shown by the document")
	}

	private fun PSD2LiveViewModel.head() = model().rig.puppet.deformers.single()

	private fun PSD2LiveViewModel.headEye() = assertNotNull(currentHierarchyRowVisibility(HierarchyDisplayRow.DeformerItem("warp:Head",
		HierarchyFlatRow.DeformerRow("warp:Head", CompactedDeformerChain(listOf(head())), depth = 0, isExpanded = true, hasChildren = true,
			isLastChild = true, ancestorHasNextSibling = emptyList(), ancestorPathActive = emptyList(), hasSelectedSiblingBelow = false)),
		model(), state.value))

	private fun PSD2LiveViewModel.pressTheMenuOfTheDeformer(key: String) = pressTheMenu(key) {
		DeformerMenu(head(), listOf("Head"), state.value, this, close = {}, expandBranch = {}, collapseBranch = {}, onRequestCreate = null)
	}

	private fun PSD2LiveViewModel.pressTheMenuOf(id: String, key: String) = pressTheMenu(key) {
		val drawable = rows().single { it.layerId(model()) == id }.row.drawable
		ArtMeshMenu(drawable, id, drawable.parentDeformerId?.raw, state.value, this, close = {})
	}

	/** Opens [menu] and presses the button named by [key], which it must have. */
	@OptIn(ExperimentalComposeUiApi::class)
	private fun pressTheMenu(key: String, menu: @Composable () -> Unit) = onEdt {
		val scene = ImageComposeScene(width = 600, height = 900, density = Density(1f)) { CompactToolTheme { menu() } }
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

	private fun PSD2LiveViewModel.assertTheEyeDecidesPicking(kind: String) {
		fun picked() = onEdt { canvasEditor.target(deformerId = "Head")?.kind }
		assertEquals(kind, picked(), "its eye is on")
		onEdt { setDeformerVisibility("Head", false) }
		assertNull(picked(), "its eye is off")
		onEdt { setDeformerVisibility("Head", true) }
		assertEquals(kind, picked(), "its eye is on again")
	}

	private fun PSD2LiveViewModel.assertOneClickShows(id: String) {
		assertFalse(id in state.value.effectiveVisibleLayerIds, "the canvas hides it")
		assertEquals(false, eyes()[id], "its eye before the click")
		click(id)
		assertTrue(id in state.value.effectiveVisibleLayerIds, "the canvas after one click")
		assertTrue(id in drawnOnCanvas(), "drawn after one click")
		assertEquals(true, eyes()[id], "its eye after one click")
		click(id)
		assertFalse(id in state.value.effectiveVisibleLayerIds, "the canvas after a second click")
		assertEquals(false, eyes()[id], "its eye after a second click")
	}

	private fun PSD2LiveViewModel.assertTheMenuShows(id: String) {
		pressTheMenuOf(id, "canvas.hierarchy.showLayer")
		assertTrue(id in state.value.effectiveVisibleLayerIds, "the canvas after one use")
		pressTheMenuOf(id, "canvas.hierarchy.hideLayer")
		assertFalse(id in state.value.effectiveVisibleLayerIds, "the canvas after the second")
	}

	/** Showing by a drag that reaches the item, and hiding by one that has nothing to do there. */
	private fun PSD2LiveViewModel.assertADragShows(id: String) {
		val ids = eyes().keys
		val other = ids.first { it != id }
		overTheEyes { press(other); move(ids.first()); move(ids.last()); release() }
		assertFalse(id in state.value.layerVisibility, "a drag that hides leaves what is hidden alone")
		assertEquals(emptySet(), state.value.effectiveVisibleLayerIds)
		overTheEyes { press(other); move(ids.first()); move(ids.last()); release() }
		assertEquals(ids, state.value.effectiveVisibleLayerIds, "a drag that shows")
	}

	/** Painted on its own, and through a row cache that holds the row with its eye on: the key must tell the two apart. */
	private fun PSD2LiveViewModel.assertTheEyeIsDrawnHidden(id: String) {
		val other = eyes().keys.first { it != id && it in state.value.effectiveVisibleLayerIds }
		fun EyePainter.eye(target: String, entry: Boolean?) = eye(rows().single { it.layerId(model()) == target }, model(),
			state.value.copy(layerVisibility = if (entry == null) emptyMap() else mapOf(target to entry)))
		fun painted(target: String, entry: Boolean?) = EyePainter().use { it.eye(target, entry) }
		val hidden = painted(id, false)
		assertNotEquals(painted(id, true), hidden)
		assertEquals(hidden, painted(id, null), "the eye of an item its file hides")
		assertEquals(painted(other, true), painted(other, null), "the eye of an item its file shows")
		EyePainter().use { cached ->
			assertNotEquals(hidden, cached.eye(id, true))
			assertEquals(hidden, cached.eye(id, null), "the eye from the row cache")
		}
	}

	/** What the preview and the exports show of the model when no canvas changes it. */
	private fun PSD2LiveViewModel.assertTheCanvasMatchesThePreview() = assertEquals(
		model().rig.puppet.visibleDrawableIds().mapTo(HashSet()) { model().rig.ownLayerIdByDrawableId[it.raw] }, state.value.effectiveVisibleLayerIds as Set<String?>)

	/** The layers the canvas draws, posed by the engine or, once it has compiled the model, by the runtime: both the same. */
	private fun PSD2LiveViewModel.drawnOnCanvas(): Set<String> {
		NativePreview.evaluate(model(), emptyMap())
		NativePreview.awaitIdle()
		return listOfNotNull(RigCanvasSupport.evaluateExact(model()), NativePreview.evaluate(model(), emptyMap(), allowSchedule = false)).map { geometry ->
			ArtworkDrawList.build(model(), geometry, ArtworkOptions(visibleLayerIds = state.value.effectiveVisibleLayerIds))
				.mapTo(HashSet()) { model().rig.ownLayerIdByDrawableId.getValue(it.drawableId.raw) }
		}.distinct().single()
	}

	private fun PSD2LiveViewModel.assertEyesMatchTheCanvas(shown: Set<String>, moment: String) {
		assertEquals(shown, state.value.effectiveVisibleLayerIds, "the canvas: $moment")
		assertEquals(shown, drawnOnCanvas(), "drawn: $moment")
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

	private fun PSD2LiveViewModel.click(id: String) = overTheEyes { press(id); release() }

	/** The mouse over the hierarchy itself, which shows one row per mesh. */
	private class EyePointer(private val rows: List<String>, private val send: (PointerEventType, Offset, Boolean) -> Unit) {
		private var at = Offset.Zero
		private fun to(id: String) { at = Offset(EYE_X, HIERARCHY_TOP_PAD_DP + (rows.indexOf(id) + .5f) * TREE_ROW_HEIGHT_DP) }
		fun press(id: String) { to(id); send(PointerEventType.Press, at, true) }
		fun move(id: String) { to(id); send(PointerEventType.Move, at, true) }
		fun release() = send(PointerEventType.Release, at, false)
	}

	@OptIn(ExperimentalComposeUiApi::class)
	private fun PSD2LiveViewModel.overTheEyes(play: EyePointer.() -> Unit) = onEdt {
		val rows = rows()
		val drawables = model().rig.puppet.drawables.associateBy { it.id.raw }
		val relations = HierarchyRelationIndex.build(model())
		val none = HierarchySearchFilter(active = false, query = "", matchedIds = emptySet(), visibleIds = emptySet(), expandIds = emptySet())
		val drag = TreeDragState()
		val scroll = HierarchyScrollController()
		val scene = ImageComposeScene(width = WIDTH, height = 240, density = Density(1f)) {
			val shown by state.collectAsState()
			CompactToolTheme {
				HierarchyTreeSkiaViewport(
					displayModel = HierarchyDisplayModel(rows, emptyMap()),
					flatHierarchy = HierarchyFlatData(rows.map { it.row }, emptyList(), emptyList(), emptyMap(), 0),
					model = model(), state = shown, viewModel = this, expandedMap = HashMap(), deformerChildrenMap = emptyMap(), deformerById = emptyMap(),
					drawableById = drawables, deformerNameById = emptyMap(), treeDragState = drag, relations = relations,
					relationUi = HierarchyRelationUiContext(false, relations, RelationHighlight(), emptySet(), emptySet(), HashMap(), emptyList(), drawables, emptyMap()) {},
					searchFilter = none, selectedDrawableIds = emptySet(), selectedAncestorDeformerIds = emptySet(), selectedDescendantLabelByAncestor = emptyMap(),
					scrollController = scroll, treeDrop = null, treeDropZone = Modifier, onRequestOpenDeformPaths = null, onRequestCreate = null, onPendingClipDrop = {},
				)
			}
		}
		try {
			var time = 0L
			fun frame() { Snapshot.sendApplyNotifications(); scene.render(time).close(); time += 16_000_000L }
			frame()
			EyePointer(rows.map { assertNotNull(it.layerId(model())) }) { type, at, pressed ->
				scene.sendPointerEvent(type, at, buttons = PointerButtons(isPrimaryPressed = pressed),
					button = PointerButton.Primary.takeIf { type != PointerEventType.Move })
				frame()
			}.play()
		} finally {
			scene.close()
		}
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

	private fun importedModel(headVisible: Boolean = true, partVisible: Boolean = true, warp: Boolean = false, check: suspend (PSD2LiveViewModel, DesktopWorkspace) -> Unit) =
		workspace { vm, workspace ->
			workspace.importCmo3(writeModel(temp.resolve("model.cmo3"), headVisible, partVisible, warp), Cmo3ImportMode.NEW)
			check(vm, workspace)
		}

	private fun importedModel(headVisible: Boolean = true, partVisible: Boolean = true, warp: Boolean = false, check: suspend (PSD2LiveViewModel) -> Unit) =
		importedModel(headVisible, partVisible, warp) { vm, _ -> check(vm) }

	/** The head drawing with its first layer hidden, by its own eye or that of its folder, and the id of that layer. */
	private fun importedPsd(inHiddenFolder: Boolean = false, check: suspend (PSD2LiveViewModel, String) -> Unit) = workspace { vm, workspace ->
		val psd = Characters.headPsd(temp)
		val hidden = hideFirstLayer(psd, inHiddenFolder)
		workspace.importPsd(psd.toString(), true)
		check(vm, hidden)
	}

	private fun hideFirstLayer(psd: Path, inHiddenFolder: Boolean): String {
		val art = PsdReader.read(Files.readAllBytes(psd))
		val hidden = art.layers.first().id
		val layers = art.layers.map { layer ->
			if (layer.id != hidden) return@map layer
			val copy = WorkspaceSourceLayer.copyOf(layer, layer.order) as WorkspaceSourceLayer
			if (inHiddenFolder) copy.copy(groupPath = "Folder/Inner") else copy.copy(visible = false)
		}
		val folders = if (inHiddenFolder) listOf("Folder" to false, "Folder/Inner" to true).map { (path, visible) ->
			WorkspaceSourceGroup(path, path.substringAfterLast('/'), visible, 1f, false, LayerBlend.Normal, true)
		} else emptyList()
		Files.write(psd, PsdWriter.write(art.widthPx, art.heightPx, layers, art.groups + folders))
		return hidden.raw
	}

	/** Four quads on one page: one in a part, two under a deformer, and one the model hides. */
	private fun writeModel(path: Path, headVisible: Boolean, partVisible: Boolean, warp: Boolean): Path {
		val head = DeformerId("Head")
		fun quad(id: String, x: Float, parent: DeformerId? = null, visible: Boolean = true) = Drawable(
			DrawableId(id), id, parent, BlendMode.Normal, emptyList(),
			DrawableMesh(floatArrayOf(x, 8f, x + 16f, 8f, x + 16f, 24f, x, 24f),
				floatArrayOf(.125f, .125f, .375f, .125f, .375f, .375f, .125f, .375f), intArrayOf(0, 1, 2, 0, 2, 3)),
			null, texturePage = 0, isVisible = visible)
		val drawables = listOf(quad("Back", 8f), quad("Face", 0f, head), quad("Nose", 8f, head), quad("Hidden", 40f, visible = false))
		fun <T> still(form: T) = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), form)))
		val lattice = FloatArray(18) { if (it % 2 == 0) (it / 2 % 3) * 32f else (it / 6) * 32f }
		val part = Part(PartId("Part"), "Part", listOf(OrgChild.Drawable(DrawableId("Back"))), isVisible = partVisible)
		val puppet = PuppetModel(
			parameters = emptyList(), parts = listOf(part),
			deformers = listOf(if (warp) Deformer.Warp(head, "Head", null, null, 2, 2, true, still(WarpLatticeForm(lattice)), isVisible = headVisible)
				else Deformer.Rotation(head, "Head", null, null, 0f, still(RotationPivotForm(32f, 32f, 0f, 1f)), isVisible = headVisible)),
			drawables = drawables, rootChildren = listOf(OrgChild.Part(part.id)) + drawables.drop(1).map { OrgChild.Drawable(it.id) }, rootPartId = null,
			canvasWidth = 64f, canvasHeight = 64f,
		)
		val pixels = ByteArray(64 * 64 * 4) { if (it % 4 == 3) -1 else 120 }
		val page = Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(64, 64, pixels)), 64, 64)
		val converted = Cmo3Conversion.freshCmo3(RigIrMapper.toIr(puppet), listOf(page), drawables.associate { it.id.raw to 0 }, "Hidden in file", 0L, 0)
		Files.write(path, Cmo3.write(converted.model))
		return path
	}

	private companion object {
		const val WIDTH = 320

		/** The viewport leaves 6 for its scrollbar; a row ends with 6 of padding and an eye 16 wide. */
		const val EYE_X = WIDTH - 6f - 6f - 8f
	}
}
