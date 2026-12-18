package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.components.CanvasPieMenuKind
import io.github.psd2live.ui.components.PIE_DEADZONE_DP
import io.github.psd2live.ui.components.PieMenuController
import io.github.psd2live.ui.components.clampPieCenter
import io.github.psd2live.ui.components.hitTestPieSlice
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.CanvasRailEntry
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.KeymapPreset
import io.github.psd2live.ui.state.MeshWireframeScope
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.TabViewOptions
import io.github.psd2live.ui.state.WorkspaceStateCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanvasMultiSelectAndPieTest {

	@TempDir
	lateinit var temp: Path

	private suspend fun withHeadEditor(
		block: suspend (PSD2LiveViewModel, CanvasEditor, CanvasViewport) -> Unit,
	) {
		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				DesktopWorkspace(vm, temp.resolve("store-${System.nanoTime()}")).use { workspace ->
					vm.attachWorkspace(workspace)
					val path = Characters.headPsd(temp)
					workspace.importPsd(path.toString(), discardUnsaved = true)
					withTimeout(30_000L) {
						while (vm.state.value.previewModel == null || vm.state.value.isBusy) delay(10L)
					}
					val preview = requireNotNull(vm.state.value.previewModel)
					val editor = vm.canvasEditorFor(vm.state.value.activeCanvas.id)
					val viewport = CanvasViewport(
						scale = 1.0,
						offsetX = 400.0,
						offsetY = 400.0,
						canvasWidth = preview.analysis.source.widthPx.toFloat(),
						canvasHeight = preview.analysis.source.heightPx.toFloat(),
					)
					editor.viewport = viewport
					block(vm, editor, viewport)
				}
			}
		}
	}

	private fun meshScreenInfo(
		editor: CanvasEditor,
		viewport: CanvasViewport,
	): List<Triple<String, Offset, List<Offset>>> {
		val preview = requireNotNull(editor.state.previewModel)
		return editor.state.effectiveVisibleLayerIds.mapNotNull { layerId ->
			val t = editor.target(preview.rig.puppet, layerId, null) ?: return@mapNotNull null
			if (t.kind != "mesh") return@mapNotNull null
			val pts = editor.screen(t.geometry.points, t, viewport)
			if (pts.isEmpty()) return@mapNotNull null
			val center = Offset(pts.map { it.x }.average().toFloat(), pts.map { it.y }.average().toFloat())
			Triple(layerId, center, pts)
		}
	}

	/** Finds two distinct ArtMeshes and screen positions that deterministically pick each one. */
	private fun findTwoDistinctPickableMeshes(
		editor: CanvasEditor,
		viewport: CanvasViewport,
	): Pair<Pair<String, Offset>, Pair<String, Offset>>? {
		val meshes = meshScreenInfo(editor, viewport)
		val pickedById = LinkedHashMap<String, Offset>()
		for ((_, center, pts) in meshes) {
			for (probe in listOf(center) + pts) {
				val top = editor.layerCandidates(probe, viewport).firstOrNull() ?: continue
				if (top !in pickedById) {
					pickedById[top] = probe
					if (pickedById.size >= 2) {
						val entries = pickedById.entries.toList()
						return (entries[0].key to entries[0].value) to (entries[1].key to entries[1].value)
					}
				}
			}
		}
		return null
	}

	@Test
	fun directDeformerPickingWorksWithoutSelectingArtMeshFirst() = runBlocking {
		withHeadEditor { vm, editor, viewport ->
			val preview = requireNotNull(editor.state.previewModel)
			val warp = preview.rig.puppet.deformers.filterIsInstance<Deformer.Warp>().firstOrNull()
			assertNotNull(warp, "Head fixture should contain at least one Warp deformer")

			// Clear any selection so NOTHING is selected.
			editor.objects = emptySet()
			editor.selectLayer(null)
			assertNull(editor.state.selectedLayerId)
			assertNull(editor.state.selectedDeformerId)

			val warpTarget = requireNotNull(editor.target(preview.rig.puppet, null, warp.id.raw))
			val screenPts = editor.screen(warpTarget.geometry.points, warpTarget, viewport)
			assertTrue(screenPts.size >= 2)
			// Midpoint of the first top perimeter segment of the warp outline.
			val outlinePoint = Offset(
				(screenPts[0].x + screenPts[1].x) * 0.5f,
				(screenPts[0].y + screenPts[1].y) * 0.5f,
			)

			// When deformers are hidden, deformerHitAt must return null.
			val canvasId = vm.state.value.activeCanvas.id
			vm.setCanvasViewOptions(
				canvasId,
				editor.state.activeTabView.copy(showWarp = false, showRotation = false),
				CanvasMode.EDIT,
			)
			assertNull(editor.deformerHitAt(outlinePoint, viewport), "Hidden deformer must not be picked")

			// When showWarp is ON (even with nothing selected), clicking the visible warp outline selects it directly!
			vm.setCanvasViewOptions(
				canvasId,
				editor.state.activeTabView.copy(showWarp = true),
				CanvasMode.EDIT,
			)
			val hitId = editor.deformerHitAt(outlinePoint, viewport)
			assertNotNull(hitId, "Visible warp deformer outline should be directly pickable with nothing selected")
			val pick = editor.objectPick(outlinePoint, viewport, ctrl = false)
			assertNotNull(pick)
			assertEquals(hitId, pick.deformerId)

			editor.press(outlinePoint, viewport, shift = false, alt = false, ctrl = false)
			editor.release()
			assertEquals(hitId, editor.state.selectedDeformerId)
		}
	}

	@Test
	fun objectFocusShiftClickTogglesAndSyncsViewModelAndUnionTransformBox() = runBlocking {
		withHeadEditor { _, editor, viewport ->
			val pair = findTwoDistinctPickableMeshes(editor, viewport)
			assertNotNull(pair, "Expected at least two pickable ArtMeshes in head fixture")
			val (firstId, firstPos) = pair.first
			val (secondId, secondPos) = pair.second

			// Disable deformers so probes hit ArtMeshes cleanly.
			editor.viewModel.setCanvasViewOptions(
				editor.viewModel.state.value.activeCanvas.id,
				editor.state.activeTabView.copy(showWarp = false, showRotation = false),
				CanvasMode.EDIT,
			)

			// Plain click selects first ArtMesh.
			editor.press(firstPos, viewport, shift = false, alt = false, ctrl = false)
			editor.release()
			assertEquals(setOf(firstId), editor.objects)
			assertEquals(setOf(firstId), editor.state.selectedLayerIds)

			// Shift + Left Click on second ArtMesh adds it to multi-selection and syncs ViewModel.
			editor.press(secondPos, viewport, shift = true, alt = false, ctrl = false)
			editor.release()
			assertEquals(setOf(firstId, secondId), editor.objects)
			assertEquals(setOf(firstId, secondId), editor.state.selectedLayerIds)

			// Multi-object TransformBox must compute union bounds of BOTH selected objects.
			val targets = editor.transformTargets(requireNotNull(editor.state.previewModel).rig.puppet)
			assertEquals(2, targets.size)
			val allPts = targets.flatMap { editor.screen(it.geometry.points, it, viewport) }
			val frame = editor.transformFrame(viewport)
			assertNotNull(frame, "Union TransformBox frame should exist for multi-selection")
			assertEquals(allPts.minOf { it.x }, frame.bounds.minX, 1e-2f)
			assertEquals(allPts.maxOf { it.x }, frame.bounds.maxX, 1e-2f)
			assertEquals(allPts.minOf { it.y }, frame.bounds.minY, 1e-2f)
			assertEquals(allPts.maxOf { it.y }, frame.bounds.maxY, 1e-2f)

			// Shift + Left Click on second ArtMesh again toggles it OFF cleanly.
			editor.press(secondPos, viewport, shift = true, alt = false, ctrl = false)
			editor.release()
			assertEquals(setOf(firstId), editor.objects)
			assertEquals(setOf(firstId), editor.state.selectedLayerIds)
			assertEquals(firstId, editor.state.selectedLayerId)
		}
	}

	@Test
	fun objectFocusMarqueeBoxShiftAddAltSubtractAndCtrlA() = runBlocking {
		withHeadEditor { _, editor, viewport ->
			val meshes = meshScreenInfo(editor, viewport)
			assertTrue(meshes.size >= 2, "Expected at least 2 visible meshes")

			// Compute a full-canvas marquee starting from empty space far outside all meshes.
			val allPts = meshes.flatMap { it.third }
			val startEmpty = Offset(allPts.minOf { it.x } - 80f, allPts.minOf { it.y } - 80f)
			val endAll = Offset(allPts.maxOf { it.x } + 80f, allPts.maxOf { it.y } + 80f)

			// Plain Left Drag box marquee selects all intersecting ArtMeshes.
			editor.selectionStyle = SelectionStyle.BOX
			editor.press(startEmpty, viewport, shift = false, alt = false, ctrl = false)
			editor.move(endAll, viewport, shift = false, alt = false, ctrl = false)
			editor.finishSelection(viewport)
			editor.release()
			assertEquals(meshes.map { it.first }.toSet(), editor.objects)

			// Alt + Drag on empty canvas subtracts intersecting ArtMeshes from objects (not swallowed by empty PickMenu).
			val firstMeshPts = meshes.first().third
			val altStart = Offset(startEmpty.x, startEmpty.y)
			val altEnd = Offset(firstMeshPts.maxOf { it.x } + 2f, firstMeshPts.maxOf { it.y } + 2f)
			val beforeAltCount = editor.objects.size
			editor.press(altStart, viewport, shift = false, alt = true, ctrl = false)
			assertNull(editor.pickMenu, "Alt+Press on empty canvas must not open PickMenu")
			editor.move(altEnd, viewport, shift = false, alt = true, ctrl = false)
			editor.finishSelection(viewport)
			editor.release()
			assertTrue(editor.objects.size < beforeAltCount, "Alt+Drag marquee should subtract intersecting objects")
			assertFalse(meshes.first().first in editor.objects)

			// Shift + Drag adds back the subtracted objects.
			editor.press(altStart, viewport, shift = true, alt = false, ctrl = false)
			editor.move(endAll, viewport, shift = true, alt = false, ctrl = false)
			editor.finishSelection(viewport)
			editor.release()
			assertEquals(meshes.map { it.first }.toSet(), editor.objects)

			// Ctrl+A in Object Focus selects all visible objects.
			editor.objects = emptySet()
			editor.selectAll()
			assertEquals(meshes.map { it.first }.toSet(), editor.objects)
		}
	}

	@Test
	fun elementFocusShiftAltVerticesMarqueeAndCtrlA() = runBlocking {
		withHeadEditor { _, editor, viewport ->
			val meshes = meshScreenInfo(editor, viewport)
			assertTrue(meshes.isNotEmpty())
			val (layerId, _, pts) = meshes.first()
			assertTrue(pts.size >= 3)

			editor.objects = setOf(layerId)
			editor.selectLayer(layerId)
			assertTrue(editor.enterElementFocus())
			assertTrue(editor.inElementFocus)

			// Plain click vertex 0 selects vertex 0.
			editor.press(pts[0], viewport, shift = false, alt = false, ctrl = false)
			editor.release()
			assertEquals(setOf(0), editor.vertices)

			// Shift+Click vertex 1 adds vertex 1.
			editor.press(pts[1], viewport, shift = true, alt = false, ctrl = false)
			editor.release()
			assertEquals(setOf(0, 1), editor.vertices)

			// Shift+Click vertex 1 again toggles vertex 1 OFF cleanly.
			editor.press(pts[1], viewport, shift = true, alt = false, ctrl = false)
			editor.release()
			assertEquals(setOf(0), editor.vertices)

			// Ctrl+A in Element Focus selects all vertices of focused object.
			editor.selectAll()
			assertEquals((0 until pts.size).toSet(), editor.vertices)

			// Alt+Click vertex 0 subtracts vertex 0.
			editor.press(pts[0], viewport, shift = false, alt = true, ctrl = false)
			editor.release()
			assertFalse(0 in editor.vertices)
			assertEquals(pts.size - 1, editor.vertices.size)

			// Alt+Marquee starting from empty space outside TransformBox subtracts vertices inside box.
			val v1 = pts[1]
			val meshMinX = pts.minOf { it.x }
			val meshMinY = pts.minOf { it.y }
			val marqueeStart = Offset(meshMinX - 60f, meshMinY - 60f)
			val marqueeEnd = Offset(v1.x + 5f, v1.y + 5f)
			editor.selectionStyle = SelectionStyle.BOX
			editor.press(marqueeStart, viewport, shift = false, alt = true, ctrl = false)
			editor.move(marqueeEnd, viewport, shift = false, alt = true, ctrl = false)
			editor.finishSelection(viewport)
			editor.release()
			assertFalse(1 in editor.vertices)

			// Shift+Marquee adds vertices inside box back.
			editor.press(marqueeStart, viewport, shift = true, alt = false, ctrl = false)
			editor.move(marqueeEnd, viewport, shift = true, alt = false, ctrl = false)
			editor.finishSelection(viewport)
			editor.release()
			assertTrue(1 in editor.vertices)
		}
	}

	@Test
	fun elementFocusNeverGetsStuckOnNullTargetModeSwitchOrEmptyDoubleClick() = runBlocking {
		withHeadEditor { _, editor, viewport ->
			val meshes = meshScreenInfo(editor, viewport)
			assertTrue(meshes.isNotEmpty())
			val layerId = meshes.first().first

			editor.objects = setOf(layerId)
			editor.selectLayer(layerId)
			assertTrue(editor.enterElementFocus())
			assertTrue(editor.inElementFocus)

			// 1. Clearing selection auto-resets focusLevel to OBJECT.
			editor.selectLayer(null)
			assertEquals(CanvasFocusLevel.OBJECT, editor.focusLevel)
			assertFalse(editor.inElementFocus)

			// 2. Switching mode to PAINT resets focusLevel to OBJECT.
			editor.objects = setOf(layerId)
			editor.selectLayer(layerId)
			assertTrue(editor.enterElementFocus())
			editor.setHierarchyMode(EditHierarchyMode.PAINT)
			assertEquals(CanvasFocusLevel.OBJECT, editor.focusLevel)

			// 3. Switching mode to SKELETON resets focusLevel to OBJECT.
			editor.setHierarchyMode(EditHierarchyMode.DEFORM)
			editor.objects = setOf(layerId)
			editor.selectLayer(layerId)
			assertTrue(editor.enterElementFocus())
			editor.setHierarchyMode(EditHierarchyMode.SKELETON)
			assertEquals(CanvasFocusLevel.OBJECT, editor.focusLevel)

			// 4. Double-clicking empty space in ELEMENT calls exitElementFocus().
			editor.setHierarchyMode(EditHierarchyMode.DEFORM)
			editor.objects = setOf(layerId)
			editor.selectLayer(layerId)
			assertTrue(editor.enterElementFocus())
			editor.vertices = setOf(0, 1)
			assertTrue(editor.doubleClick(Offset(-2000f, -2000f), viewport))
			assertEquals(CanvasFocusLevel.OBJECT, editor.focusLevel)
			assertTrue(editor.vertices.isEmpty())
		}
	}

	@Test
	fun pieMenuRadialSliceHitTestingCoversAllSixSlicesAndDeadzone() {
		val center = Offset(500f, 400f)
		// Inside deadzone returns -1.
		assertEquals(-1, hitTestPieSlice(center, center, 6, PIE_DEADZONE_DP))
		assertEquals(-1, hitTestPieSlice(center, center + Offset(10f, -10f), 6, PIE_DEADZONE_DP))

		// 6 slices clockwise starting from -90 deg (Top / 12 o'clock): -90, -30, +30, +90, +150, -150.
		val expectedCentersDeg = listOf(-90.0, -30.0, 30.0, 90.0, 150.0, -150.0)
		for ((index, deg) in expectedCentersDeg.withIndex()) {
			val rad = deg * PI / 180.0
			// Both mid-ring (80px) and far flick (350px) must map to the exact same slice.
			val nearPtr = center + Offset((cos(rad) * 80.0).toFloat(), (sin(rad) * 80.0).toFloat())
			val farPtr = center + Offset((cos(rad) * 350.0).toFloat(), (sin(rad) * 350.0).toFloat())
			assertEquals(index, hitTestPieSlice(center, nearPtr, 6, PIE_DEADZONE_DP), "Near hit failed for slice $index")
			assertEquals(index, hitTestPieSlice(center, farPtr, 6, PIE_DEADZONE_DP), "Far flick failed for slice $index")
		}
	}

	@Test
	fun pieMenuStateMachineSupportsHoldFlickReleaseAndTapClick() {
		val controller = PieMenuController(holdThresholdMs = 200L)
		val center = Offset(300f, 300f)

		// 1. Hold-flick-release: open, flick to Top (slice 0), release quickly -> activates slice 0 and closes.
		assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.MODE_FOCUS, center, nowMs = 1000L))
		// Repeated KeyDown while held is ignored.
		assertFalse(controller.onTriggerKeyDown(CanvasPieMenuKind.MODE_FOCUS, center, nowMs = 1040L))
		controller.onPointerMove(center + Offset(0f, -80f), sliceCount = 6, deadzoneRadius = 24f)
		assertEquals(0, controller.active?.hoveredIndex)
		assertEquals(0, controller.onTriggerKeyUp(nowMs = 1120L))
		assertNull(controller.active)

		// 2. Long hold in deadzone + release -> cancels cleanly with null.
		assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.VIEW_OVERLAY, center, nowMs = 2000L))
		assertNull(controller.onTriggerKeyUp(nowMs = 2300L))
		assertNull(controller.active)

		// 3. Short tap in deadzone -> latches open for tap-and-click.
		assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.MODE_FOCUS, center, nowMs = 3000L))
		assertNull(controller.onTriggerKeyUp(nowMs = 3080L))
		assertNotNull(controller.active)
		assertTrue(controller.active!!.latchedOpen)

		// Move to Bottom (slice 3) and left-click -> activates slice 3 and closes.
		val bottomPos = center + Offset(0f, 90f)
		controller.onPointerMove(bottomPos, sliceCount = 6, deadzoneRadius = 24f)
		assertEquals(3, controller.active?.hoveredIndex)
		assertEquals(3, controller.onPrimaryClick(bottomPos, sliceCount = 6, deadzoneRadius = 24f))
		assertNull(controller.active)

		// 4. Tap open, then pressing trigger key again toggles closed.
		assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.VIEW_OVERLAY, center, nowMs = 4000L))
		assertNull(controller.onTriggerKeyUp(nowMs = 4050L))
		assertNotNull(controller.active)
		assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.VIEW_OVERLAY, center, nowMs = 4200L))
		assertNull(controller.active)

		// 5. Viewport clamping keeps menu away from edges.
		val clamped = clampPieCenter(Offset(10f, 5f), IntSize(800, 600), marginPx = 120f)
		assertEquals(Offset(120f, 120f), clamped)
	}

	@Test
	fun pieMenuShortcutsRegisteredWithoutCollisionsAcrossAllPresets() {
		for (preset in KeymapPreset.entries) {
			val keymap = Keymap.of(preset)
			assertEquals("Ctrl+Tab", keymap.labelFor(ShortcutAction.PIE_MODE_MENU), "$preset PIE_MODE_MENU")
			assertEquals("Shift+Z", keymap.labelFor(ShortcutAction.PIE_VIEW_MENU), "$preset PIE_VIEW_MENU")
			for (action in listOf(ShortcutAction.PIE_MODE_MENU, ShortcutAction.PIE_VIEW_MENU)) {
				for (binding in keymap.bindingsFor(action)) {
					assertEquals(emptyList(), keymap.conflictsFor(action, binding), "$preset $action collision")
				}
			}
		}
	}

	@Test
	fun multiSelectObjectTransformBoxMovesBothArtMeshesInOneEdit() = runBlocking {
		withHeadEditor { vm, editor, viewport ->
			val pair = findTwoDistinctPickableMeshes(editor, viewport)
			assertNotNull(pair, "Expected at least two pickable ArtMeshes in head fixture")
			val firstId = pair.first.first
			val secondId = pair.second.first

			editor.viewModel.setCanvasViewOptions(
				vm.state.value.activeCanvas.id,
				editor.state.activeTabView.copy(showWarp = false, showRotation = false),
				CanvasMode.EDIT,
			)
			editor.objects = setOf(firstId, secondId)
			editor.selectLayer(secondId)
			assertEquals(setOf(firstId, secondId), editor.objects)

			val beforePuppet = requireNotNull(editor.state.previewModel).rig.puppet
			val beforeTargets = editor.transformTargets(beforePuppet)
			assertEquals(2, beforeTargets.size)
			val beforeScreen = beforeTargets.associate { it.id to editor.screen(it.geometry.points, it, viewport) }
			val historyBefore = vm.state.value.historySnapshot?.nodes?.size ?: 0

			val frame = requireNotNull(editor.transformFrame(viewport))
			val dragStart = frame.pivot
			val dragEnd = dragStart + Offset(28f, -18f)

			editor.press(dragStart, viewport, shift = false, alt = false, ctrl = false)
			editor.move(dragEnd, viewport, shift = false, alt = false, ctrl = false)
			editor.release()

			withTimeout(10_000L) {
				while (editor.busy || vm.state.value.workspaceEditBusy) delay(10L)
			}

			val afterPuppet = requireNotNull(editor.state.previewModel).rig.puppet
			val afterTargets = editor.transformTargets(afterPuppet)
			assertEquals(2, afterTargets.size)
			for (t in afterTargets) {
				val before = requireNotNull(beforeScreen[t.id])
				val after = editor.screen(t.geometry.points, t, viewport)
				val maxDelta = before.indices.maxOf { (after[it] - before[it]).getDistance() }
				assertTrue(maxDelta > 10f, "Expected selected mesh ${t.id} to move during multi-select TransformBox drag, delta=$maxDelta")
			}
			val historyAfter = vm.state.value.historySnapshot?.nodes?.size ?: 0
			assertEquals(historyBefore + 1, historyAfter, "Multi-select TransformBox drag must commit as one undoable edit")
		}
	}

	@Test
	fun multiSelectDeformBrushDeformsBothArtMeshesSimultaneously() = runBlocking {
		withHeadEditor { vm, editor, viewport ->
			val meshes = meshScreenInfo(editor, viewport)
			assertTrue(meshes.size >= 2, "Expected at least 2 visible meshes")
			val firstId = meshes[0].first
			val secondId = meshes[1].first

			editor.objects = setOf(firstId, secondId)
			editor.selectLayer(secondId)
			editor.activateTool(CanvasTool.BRUSH)
			editor.radius = 600f
			editor.strength = 1f

			val beforePuppet = requireNotNull(editor.state.previewModel).rig.puppet
			val brushTargets = editor.deformBrushTargets(beforePuppet)
			assertEquals(2, brushTargets.size, "deformBrushTargets must include all selected meshes")

			val centerA = meshes[0].second
			val centerB = meshes[1].second
			val midpoint = Offset((centerA.x + centerB.x) * 0.5f, (centerA.y + centerB.y) * 0.5f)
			editor.cursor = midpoint
			val hoverWeights = editor.brushPreviewWeights(viewport)
			for (t in brushTargets) {
				val w = hoverWeights[t.id]
				assertNotNull(w, "brushPreviewWeights should include hover weights for ${t.id}")
				assertTrue(w.any { it > 0f }, "brushPreviewWeights should have non-zero reach on ${t.id}")
			}

			val beforePoints = brushTargets.associate { it.id to it.geometry.points.copyOf() }
			val historyBefore = vm.state.value.historySnapshot?.nodes?.size ?: 0

			editor.press(midpoint, viewport, shift = false, alt = false, ctrl = false)
			editor.move(midpoint + Offset(24f, 16f), viewport, shift = false, alt = false, ctrl = false)
			editor.release()

			withTimeout(10_000L) {
				while (editor.busy || vm.state.value.workspaceEditBusy) delay(10L)
			}

			val afterPuppet = requireNotNull(editor.state.previewModel).rig.puppet
			val afterTargets = editor.deformBrushTargets(afterPuppet)
			for (t in afterTargets) {
				val before = requireNotNull(beforePoints[t.id])
				val after = t.geometry.points
				val maxDelta = before.indices.maxOf { kotlin.math.abs(after[it] - before[it]) }
				assertTrue(maxDelta > 0.1f, "Expected deform brush to deform mesh ${t.id}, delta=$maxDelta")
			}
			val historyAfter = vm.state.value.historySnapshot?.nodes?.size ?: 0
			assertEquals(historyBefore + 1, historyAfter, "Multi-select deform brush stroke must commit as one undoable edit")
		}
	}

	@Test
	fun multiSelectElementFocusEditsVerticesAcrossAllSelectedMeshes() = runBlocking {
		withHeadEditor { vm, editor, viewport ->
			val meshes = meshScreenInfo(editor, viewport)
			assertTrue(meshes.size >= 2, "Expected at least 2 visible meshes")
			val firstId = meshes[0].first
			val secondId = meshes[1].first

			editor.objects = setOf(firstId, secondId)
			editor.selectLayer(secondId)
			assertTrue(editor.enterElementFocus())
			assertTrue(editor.inElementFocus)

			val targets = editor.editMeshTargets()
			assertEquals(2, targets.size, "editMeshTargets() in Element Focus must return all selected ArtMeshes")
			assertTrue(editor.editsMeshes(), "editsMeshes() must be true in multi-mesh Element Focus")

			editor.selectAll()
			for (t in targets) {
				assertTrue(editor.selection[t.id].orEmpty().isNotEmpty(), "selectAll() must select vertices on ${t.id}")
			}
			val xformTargets = editor.transformTargets(requireNotNull(editor.state.previewModel).rig.puppet)
			assertEquals(2, xformTargets.size, "transformTargets() in multi-mesh Element Focus must include all meshes with selected vertices")

			val beforeScreen = xformTargets.associate { it.id to editor.screen(it.geometry.points, it, viewport) }
			val frame = requireNotNull(editor.transformFrame(viewport))
			editor.press(frame.pivot, viewport, shift = false, alt = false, ctrl = false)
			editor.move(frame.pivot + Offset(20f, 12f), viewport, shift = false, alt = false, ctrl = false)
			editor.release()

			withTimeout(10_000L) {
				while (editor.busy || vm.state.value.workspaceEditBusy) delay(10L)
			}

			val afterPuppet = requireNotNull(editor.state.previewModel).rig.puppet
			for (t in editor.editMeshTargets(afterPuppet)) {
				val before = requireNotNull(beforeScreen[t.id])
				val after = editor.screen(t.geometry.points, t, viewport)
				val maxDelta = before.indices.maxOf { (after[it] - before[it]).getDistance() }
				assertTrue(maxDelta > 5f, "Expected Element Focus transform to move vertices on ${t.id}, delta=$maxDelta")
			}
		}
	}

	@Test
	fun viewOptionsDefaultsCodecAndLeanQuickBar() {
		val defaults = TabViewOptions.Default
		assertEquals(MeshWireframeScope.ELEMENT_AND_EDIT, defaults.meshWireframeScope)
		assertFalse(defaults.showBreadcrumb, "Breadcrumb bar must be hidden by default")

		assertEquals(
			setOf(
				CanvasRailEntry.TEXTURE,
				CanvasRailEntry.MESH,
				CanvasRailEntry.WARP,
				CanvasRailEntry.SELECTED_ONLY,
				CanvasRailEntry.GUIDES,
			),
			CanvasRailEntry.Defaults,
			"Bottom-right quick bar default pinned items should be the 5 essentials",
		)

		// Round-trip non-default MeshWireframeScope and showBreadcrumb through WorkspaceStateCodec.
		val customView = defaults.copy(
			meshWireframeScope = MeshWireframeScope.ALWAYS,
			showBreadcrumb = true,
		)
		val state = PSD2LiveState().let { s ->
			s.updateCanvas(s.activeCanvas.id) { canvas ->
				canvas.updateSession(CanvasMode.EDIT) { it.copy(view = customView) }
			}
		}
		val encoded = WorkspaceStateCodec.encode(state, includeLogs = false)
		val decoded = WorkspaceStateCodec.decode(encoded)
		assertEquals(MeshWireframeScope.ALWAYS, decoded.activeTabView.meshWireframeScope)
		assertTrue(decoded.activeTabView.showBreadcrumb)

		// Verify OFF scope round-trips cleanly too.
		val offState = PSD2LiveState().let { s ->
			s.updateCanvas(s.activeCanvas.id) { canvas ->
				canvas.updateSession(CanvasMode.EDIT) { it.copy(view = defaults.copy(meshWireframeScope = MeshWireframeScope.OFF)) }
			}
		}
		val decodedOff = WorkspaceStateCodec.decode(WorkspaceStateCodec.encode(offState, includeLogs = false))
		assertEquals(MeshWireframeScope.OFF, decodedOff.activeTabView.meshWireframeScope)
		assertFalse(decodedOff.activeTabView.showBreadcrumb)

		// Backward compatibility: legacy encoded state without meshWireframeScope or showBreadcrumb decodes to defaults.
		val defaultEncoded = WorkspaceStateCodec.encode(PSD2LiveState(), includeLogs = false)
		val editViewObj = defaultEncoded["workspaces"]!!.jsonArray[0].jsonObject["canvases"]!!.jsonArray[0]
			.jsonObject["editSession"]!!.jsonObject["view"]!!.jsonObject
		assertFalse("meshWireframeScope" in editViewObj, "Default meshWireframeScope should be omitted for backward-compatible bytes")
		assertFalse("showBreadcrumb" in editViewObj, "Default showBreadcrumb=false should be omitted for backward-compatible bytes")
		val decodedLegacy = WorkspaceStateCodec.decode(JsonObject(defaultEncoded))
		assertEquals(MeshWireframeScope.ELEMENT_AND_EDIT, decodedLegacy.activeTabView.meshWireframeScope)
		assertFalse(decodedLegacy.activeTabView.showBreadcrumb)
	}
}
