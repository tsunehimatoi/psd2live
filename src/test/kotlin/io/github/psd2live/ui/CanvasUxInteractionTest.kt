/**
 * Verifies canvas UX interactions against an imported PSD workspace fixture.
 */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.awaitState
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.TabViewOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CanvasUxInteractionTest {

    private lateinit var tempDir: Path
    private lateinit var vm: PSD2LiveViewModel
    private lateinit var workspace: DesktopWorkspace
    private lateinit var baseHeadNodeId: String

    @BeforeAll
    fun setUpFixture() = runBlocking {
        tempDir = Files.createTempDirectory("psd2live-ux-interact-")
        withContext(Dispatchers.Main) {
            vm = PSD2LiveViewModel()
            workspace = DesktopWorkspace(vm, tempDir.resolve("store"))
            vm.attachWorkspace(workspace)
            val path = Characters.headPsd(tempDir)
            workspace.importPsd(path.toString(), discardUnsaved = true)
            awaitState(
                description = "initial headPsd import",
                timeoutMs = 30_000L,
                failureMessage = { vm.state.value.errorMessage },
            ) { vm.state.value.previewModel != null && !vm.state.value.isBusy }
            baseHeadNodeId = workspace.history().headNodeId
        }
    }

    @AfterAll
    fun tearDownFixture() {
        runBlocking {
            withContext(Dispatchers.Main) {
                if (::workspace.isInitialized) workspace.close()
                if (::vm.isInitialized) vm.close()
            }
        }
        if (::tempDir.isInitialized) tempDir.toFile().deleteRecursively()
    }

    private suspend fun withHeadEditor(
        block: suspend (PSD2LiveViewModel, CanvasEditor, CanvasViewport) -> Unit,
    ) {
        withContext(Dispatchers.Main) {
            if (workspace.history().headNodeId != baseHeadNodeId) {
                workspace.checkoutHistory(baseHeadNodeId, MutationAuthor.USER)
                awaitState(
                    description = "checkout base head history",
                    timeoutMs = 15_000L,
                    failureMessage = { vm.state.value.errorMessage },
                ) { !vm.state.value.isBusy && vm.state.value.previewModel != null }
            }
            val canvasId = vm.state.value.activeCanvas.id
            vm.setCanvasViewOptions(canvasId, TabViewOptions.Default, CanvasMode.EDIT)
            vm.selectLayer(null)
            vm.selectDeformer(null)
            val preview = requireNotNull(vm.state.value.previewModel)
            val defaults = preview.rig.puppet.parameters.associate { it.id to it.default }
            if (vm.state.value.parameterValues != defaults) {
                vm.setParameterValues(defaults)
                awaitState(
                    description = "reset parameter values",
                    timeoutMs = 5_000L,
                    failureMessage = { vm.state.value.errorMessage },
                ) { !vm.state.value.poseCommitBusy && !vm.state.value.isBusy }
            }
            val editor = vm.canvasEditorFor(canvasId)
            editor.selectDeformationParameters(emptyList())
            editor.showTransformControls = true
            editor.transformCageDivisions = 2
            editor.resetTransformCage()
            editor.setHierarchyMode(EditHierarchyMode.DEFORM)
            editor.exitElementFocus()
            editor.activateTool(CanvasTool.SELECT)
            editor.selectionStyle = SelectionStyle.BOX
            editor.objects = emptySet()
            editor.vertices = emptySet()
            editor.marquee = emptyList()
            editor.dismissPickMenu()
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

    /** Finds a screen position that hits at least [minCount] overlapping ArtMeshes, or the first mesh center. */
    private fun findOverlappingScreenPoint(
        editor: CanvasEditor,
        viewport: CanvasViewport,
        minCount: Int = 2,
    ): Pair<Offset, List<String>> {
        val preview = requireNotNull(editor.state.previewModel)
        var bestPos = Offset(viewport.offsetX.toFloat(), viewport.offsetY.toFloat())
        var bestLayers = emptyList<String>()
        for (layerId in editor.state.effectiveVisibleLayerIds) {
            val target = editor.target(preview.rig.puppet, layerId, null) ?: continue
            if (target.kind != "mesh") continue
            val pts = editor.screen(target.geometry.points, target, viewport)
            if (pts.isEmpty()) continue
            val center = Offset(pts.map { it.x }.average().toFloat(), pts.map { it.y }.average().toFloat())
            val candidates = editor.layerCandidates(center, viewport)
            if (candidates.size > bestLayers.size) {
                bestLayers = candidates
                bestPos = center
            }
            if (bestLayers.size >= minCount) break
        }
        return bestPos to bestLayers
    }

    @Test
    fun doubleClickEntersAndExitsElementFocusWithoutHijackingEditModeOrCycling() = runBlocking {
        withHeadEditor { _, editor, viewport ->
            val (hitPos, layers) = findOverlappingScreenPoint(editor, viewport, minCount = 1)
            assertTrue(layers.isNotEmpty(), "Expected at least one pickable ArtMesh in head fixture")
            val topLayer = layers.first()

            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode)
            assertEquals(CanvasFocusLevel.OBJECT, editor.focusLevel)

            // Double-click ArtMesh in Object Focus -> enters Element Focus in DEFORM (NOT EDIT Rest topology!).
            assertTrue(editor.doubleClick(hitPos, viewport))
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode, "Double-click must NOT switch to Rest EDIT mode")
            assertEquals(CanvasFocusLevel.ELEMENT, editor.focusLevel)
            assertTrue(editor.inElementFocus)
            assertEquals(topLayer, editor.state.selectedLayerId)

            // Double-clicking on-object in Element Focus immediately exits back to Object Focus (and NEVER cycles to layers behind it).
            assertTrue(editor.doubleClick(hitPos, viewport))
            assertEquals(CanvasFocusLevel.OBJECT, editor.focusLevel)
            assertTrue(editor.inObjectFocus)
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode)
            assertEquals(topLayer, editor.state.selectedLayerId)

            // Re-enter Element Focus via double-click on ArtMesh, then double-click empty canvas -> also exits cleanly.
            assertTrue(editor.doubleClick(hitPos, viewport))
            assertEquals(CanvasFocusLevel.ELEMENT, editor.focusLevel)
            val emptyPos = Offset(-2000f, -2000f)
            assertTrue(editor.doubleClick(emptyPos, viewport))
            assertEquals(CanvasFocusLevel.OBJECT, editor.focusLevel)
            assertTrue(editor.inObjectFocus)
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode)

            // In EDIT (Mesh Topology) mode: double-clicking on-object OR empty space immediately exits to DEFORM + OBJECT.
            editor.setHierarchyMode(EditHierarchyMode.EDIT)
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode)
            assertTrue(editor.doubleClick(hitPos, viewport))
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode)
            assertEquals(CanvasFocusLevel.OBJECT, editor.focusLevel)

            editor.setHierarchyMode(EditHierarchyMode.EDIT)
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode)
            assertTrue(editor.doubleClick(emptyPos, viewport))
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode)
            assertEquals(CanvasFocusLevel.OBJECT, editor.focusLevel)
        }
    }

    @Test
    fun elementFocusEmptyClickExitsEditModeWhileActiveMeshClickClearsVertices() = runBlocking {
        withHeadEditor { _, editor, viewport ->
            val zoomedViewport = viewport.copy(scale = 2.5)
            editor.viewport = zoomedViewport
            val (hitPos, layers) = findOverlappingScreenPoint(editor, zoomedViewport, minCount = 1)
            assertTrue(layers.isNotEmpty())
            val topLayer = layers.first()
            val interiorProbe = findNonVertexProbeOnLayer(editor, zoomedViewport, topLayer, setOf(topLayer))
            assertNotNull(interiorProbe, "Expected non-vertex interior point on $topLayer")

            assertTrue(editor.doubleClick(hitPos, zoomedViewport))
            assertTrue(editor.inElementFocus)
            editor.vertices = setOf(0)
            assertEquals(setOf(0), editor.vertices)

            // Click inside the active ArtMesh (off vertices) -> clears vertex selection and stays in Element Focus.
            editor.press(interiorProbe, zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            assertTrue(editor.vertices.isEmpty(), "Clicking active ArtMesh interior should clear vertex selection")
            assertTrue(editor.inElementFocus, "Clicking active ArtMesh interior must stay in Element Focus")
            assertEquals(topLayer, editor.state.selectedLayerId)

            // With TransformBox turned OFF, even >=2 selected vertices no longer let a hidden TransformBox body swallow interior clicks.
            editor.showTransformControls = false
            editor.vertices = setOf(0, 1)
            editor.press(interiorProbe, zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            assertTrue(editor.vertices.isEmpty(), "With TransformBox off, clicking active ArtMesh interior clears multi-vertex selection")
            assertTrue(editor.inElementFocus)
            editor.showTransformControls = true

            // Single click on truly empty canvas in Element Focus -> exits Element Focus back to Level-1 Object Focus.
            val emptyPos = Offset(-2000f, -2000f)
            editor.press(emptyPos, zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            assertTrue(editor.inObjectFocus, "Single empty-canvas click in Element Focus must exit to Object Focus")
            assertEquals(topLayer, editor.state.selectedLayerId, "Exiting Element Focus keeps the Level-1 selected object")

            // Single click on empty canvas again in Object Focus -> cancels Level-1 selection.
            editor.press(emptyPos, zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            assertTrue(editor.objects.isEmpty(), "Empty-canvas click in Object Focus clears Level-1 selection")
            assertNull(editor.state.selectedLayerId)
        }
    }

    @Test
    fun altClickOpensPickMenuAndSelectsCandidateCleanly() = runBlocking {
        withHeadEditor { _, editor, viewport ->
            val (hitPos, layers) = findOverlappingScreenPoint(editor, viewport, minCount = 1)
            assertTrue(layers.isNotEmpty())
            assertTrue(editor.inObjectFocus)

            // Alt + Primary Click in Object Focus opens floating Pick Menu.
            editor.press(hitPos, viewport, shift = false, alt = true, ctrl = false)
            val menu = editor.pickMenu
            assertNotNull(menu, "Alt+Click over ArtMesh should open Pick Menu")
            assertTrue(menu.candidates.isNotEmpty())
            assertEquals(layers.first(), menu.candidates.first { it.kind == PickCandidateKind.MESH }.id)

            // Selecting a candidate picks it and dismisses the menu.
            val chosen = menu.candidates.last()
            editor.selectPickCandidate(chosen)
            assertNull(editor.pickMenu)
            if (chosen.pick.deformerId != null) {
                assertEquals(chosen.pick.deformerId, editor.state.selectedDeformerId)
            } else {
                assertEquals(chosen.pick.layerId, editor.state.selectedLayerId)
            }
        }
    }

    @Test
    fun ctrlClickPenetratesAndStepsThroughOverlappingCandidatesWithFeedback() = runBlocking {
        withHeadEditor { vm, editor, viewport ->
            val (hitPos, layers) = findOverlappingScreenPoint(editor, viewport, minCount = 2)
            assertTrue(layers.isNotEmpty())

            // Start from nothing or a parent deformer if available.
            val firstDeformer = editor.state.previewModel?.rig?.puppet?.deformers?.firstOrNull()
            if (firstDeformer != null) {
                vm.selectDeformer(firstDeformer.id.raw)
            }

            // First Ctrl+Click penetrates parent deformer directly to topmost ArtMesh.
            editor.press(hitPos, viewport, shift = false, alt = false, ctrl = true)
            assertNull(editor.state.selectedDeformerId)
            assertEquals(layers[0], editor.state.selectedLayerId)
            val fb1 = editor.transientFeedback
            assertNotNull(fb1)
            assertTrue(fb1.text.startsWith("1/${layers.size}:"), "Expected 1/${layers.size} feedback, got ${fb1.text}")

            if (layers.size >= 2) {
                // Second Ctrl+Click at same spot steps to candidate 2.
                editor.press(hitPos, viewport, shift = false, alt = false, ctrl = true)
                assertEquals(layers[1], editor.state.selectedLayerId)
                assertNotEquals(layers[0], editor.state.selectedLayerId)
                val fb2 = editor.transientFeedback
                assertNotNull(fb2)
                assertTrue(fb2.text.startsWith("2/${layers.size}:"), "Expected 2/${layers.size} feedback, got ${fb2.text}")
            }
        }
    }

    @Test
    fun tabTogglesObjectAndElementFocusAndFiveStageEscapeChainIsDeterministic() = runBlocking {
        withHeadEditor { vm, editor, viewport ->
            val (hitPos, layers) = findOverlappingScreenPoint(editor, viewport, minCount = 1)
            assertTrue(layers.isNotEmpty())
            val topLayer = layers.first()

            editor.objects = setOf(topLayer)
            vm.selectLayer(topLayer)
            assertTrue(editor.inObjectFocus)

            // Tab toggles Object -> Element -> Object in DEFORM mode.
            assertTrue(editor.toggleFocusLevel())
            assertTrue(editor.inElementFocus)
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode)

            assertTrue(editor.toggleFocusLevel())
            assertTrue(editor.inObjectFocus)

            // Enter Element Focus and set up state for all 5 Escape stages.
            assertTrue(editor.toggleFocusLevel())
            editor.vertices = setOf(0, 1)
            editor.marquee = listOf(Offset(0f, 0f), Offset(10f, 10f))

            // Stage 1: Cancel active gesture/marquee/pick menu.
            assertEquals(EscapeStage.CANCEL_GESTURE, editor.handleEscape())
            assertTrue(editor.marquee.isEmpty())
            assertEquals(setOf(0, 1), editor.vertices)

            // Stage 2: Clear vertex selection in Element Focus.
            assertEquals(EscapeStage.CLEAR_VERTICES, editor.handleEscape())
            assertTrue(editor.vertices.isEmpty())
            assertTrue(editor.inElementFocus)

            // Stage 3: Exit Element Focus back to Object Focus.
            assertEquals(EscapeStage.EXIT_ELEMENT_FOCUS, editor.handleEscape())
            assertTrue(editor.inObjectFocus)

            // Stage 4: Exit non-default mode (EDIT) back to DEFORM.
            editor.setHierarchyMode(EditHierarchyMode.EDIT)
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode)
            assertEquals(EscapeStage.EXIT_TO_DEFORM, editor.handleEscape())
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode)

            // Stage 5: Clear object selection.
            assertEquals(EscapeStage.CLEAR_OBJECTS, editor.handleEscape())
            assertTrue(editor.objects.isEmpty())
            assertNull(editor.state.selectedLayerId)
            assertNull(editor.state.selectedDeformerId)

            // Extra Esc when everything is clean is a safe no-op.
            assertEquals(EscapeStage.NONE, editor.handleEscape())
        }
    }

    @Test
    fun springLoadedToolLatchDistinguishesShortTapFromHold() {
        val latch = SpringLoadedToolLatch(thresholdMs = 220L)

        // Short tap (< 220ms) on B (Brush): switches permanently (returns null on KeyUp).
        assertTrue(latch.onKeyDown(ShortcutAction.TOOL_BRUSH, CanvasTool.SELECT, CanvasTool.BRUSH, nowMs = 1000L))
        // Key repeat while held is ignored.
        assertFalse(latch.onKeyDown(ShortcutAction.TOOL_BRUSH, CanvasTool.BRUSH, CanvasTool.BRUSH, nowMs = 1050L))
        assertNull(latch.onKeyUp(ShortcutAction.TOOL_BRUSH, nowMs = 1120L))

        // Hold (>= 220ms) on L (Lasso): restores previous tool (SELECT) on KeyUp.
        assertTrue(latch.onKeyDown(ShortcutAction.TOOL_LASSO_SELECT, CanvasTool.SELECT, CanvasTool.LASSO_SELECT, nowMs = 2000L))
        assertEquals(CanvasTool.SELECT, latch.onKeyUp(ShortcutAction.TOOL_LASSO_SELECT, nowMs = 2300L))

        // Used mid-hold on W (Brush Select) even if released quickly: restores previous tool.
        assertTrue(latch.onKeyDown(ShortcutAction.TOOL_BRUSH_SELECT, CanvasTool.SELECT, CanvasTool.BRUSH_SELECT, nowMs = 3000L))
        latch.markUsed()
        assertEquals(CanvasTool.SELECT, latch.onKeyUp(ShortcutAction.TOOL_BRUSH_SELECT, nowMs = 3100L))
    }

    @Test
    fun parameterSwitchScrubAndReconcilePreserveElementFocusAndEditMode() = runBlocking {
        withHeadEditor { vm, editor, viewport ->
            val (hitPos, layers) = findOverlappingScreenPoint(editor, viewport, minCount = 1)
            assertTrue(layers.isNotEmpty())
            val topLayer = layers.first()
            val params = requireNotNull(vm.state.value.previewModel).rig.puppet.parameters
            assertTrue(params.isNotEmpty(), "Expected at least one parameter in head fixture")
            val paramA = params.first()
            val paramB = params.last()

            // 1. Element Focus: switching/scrubbing parameters and reconciling with document must NEVER exit Element Focus.
            assertTrue(editor.doubleClick(hitPos, viewport))
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode)
            assertEquals(CanvasFocusLevel.ELEMENT, editor.focusLevel)
            editor.vertices = setOf(0, 1)

            vm.beginParameterScrub()
            vm.setParameterValueFromPanel(paramA.id, (paramA.min + paramA.max) * 0.5f + 0.1f)
            editor.reconcileWithDocument()
            assertEquals(CanvasFocusLevel.ELEMENT, editor.focusLevel, "Scrubbing parameter must preserve Element Focus")
            assertEquals(setOf(0, 1), editor.vertices, "Scrubbing parameter must preserve vertex selection")
            vm.endParameterScrub()
            editor.reconcileWithDocument()
            assertEquals(CanvasFocusLevel.ELEMENT, editor.focusLevel, "Ending parameter scrub must preserve Element Focus")
            assertEquals(topLayer, editor.state.selectedLayerId)

            vm.setParameterValueFromPanel(paramB.id, paramB.max)
            editor.reconcileWithDocument()
            assertEquals(CanvasFocusLevel.ELEMENT, editor.focusLevel, "Switching active parameter must preserve Element Focus")
            assertEquals(setOf(0, 1), editor.vertices)

            // 2. EDIT mode: switching/scrubbing parameters and reconciling must NEVER exit EDIT mode.
            editor.setHierarchyMode(EditHierarchyMode.EDIT)
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode)
            editor.vertices = setOf(0)

            vm.setParameterValueFromPanel(paramA.id, paramA.default)
            editor.reconcileWithDocument()
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode, "Parameter change must preserve EDIT mode")
            assertEquals(setOf(0), editor.vertices)
        }
    }

    @Test
    fun editRequiredToolsOutsideEditModeFallIntoObjectSelectionLogic() = runBlocking {
        withHeadEditor { _, editor, viewport ->
            val (hitPos, layers) = findOverlappingScreenPoint(editor, viewport, minCount = 1)
            assertTrue(layers.isNotEmpty())
            val topLayer = layers.first()

            val fallbackTools = listOf(
                CanvasTool.LASSO_SELECT,
                CanvasTool.BRUSH_SELECT,
                CanvasTool.SUBDIVIDE,
                CanvasTool.MESH_POINT,
                CanvasTool.ARTMESH_SPLIT,
                CanvasTool.CREATE_DEFORM_PATH,
                CanvasTool.GLUE,
                CanvasTool.WEIGHT_PAINT,
                CanvasTool.BRUSH,
            )
            for (t in fallbackTools) {
                editor.setHierarchyMode(EditHierarchyMode.DEFORM)
                editor.exitElementFocus()
                editor.objects = emptySet()
                editor.selectLayer(null)
                editor.tool = t

                assertTrue(editor.press(hitPos, viewport, shift = false, alt = false, ctrl = false))
                editor.release()

                assertEquals(
                    topLayer,
                    editor.state.selectedLayerId,
                    "Tool $t outside edit mode should fall into object selection and pick $topLayer",
                )
            }
        }
    }

    /** Finds a screen position on [layerId] that picks [layerId] on top and is away from vertices of [avoidLayers]. */
    private fun findNonVertexProbeOnLayer(
        editor: CanvasEditor,
        viewport: CanvasViewport,
        layerId: String,
        avoidLayers: Set<String>,
    ): Offset? {
        val preview = requireNotNull(editor.state.previewModel)
        val target = editor.target(preview.rig.puppet, layerId, null) ?: return null
        val pts = editor.screen(target.geometry.points, target, viewport)
        if (pts.isEmpty() || target.indices.size < 3) return null
        val avoidPts = avoidLayers.flatMap { id ->
            val t = editor.target(preview.rig.puppet, id, null) ?: return@flatMap emptyList()
            editor.screen(t.geometry.points, t, viewport)
        }
        val candidates = ArrayList<Offset>()
        for (face in 0 until target.indices.size / 3) {
            val a = pts[target.indices[face * 3]]
            val b = pts[target.indices[face * 3 + 1]]
            val c = pts[target.indices[face * 3 + 2]]
            candidates += Offset((a.x + b.x + c.x) / 3f, (a.y + b.y + c.y) / 3f)
        }
        candidates += Offset(pts.map { it.x }.average().toFloat(), pts.map { it.y }.average().toFloat())
        return candidates
            .filter { p -> editor.layerCandidates(p, viewport).firstOrNull() == layerId }
            .maxByOrNull { p -> avoidPts.minOfOrNull { (it - p).getDistance() } ?: Float.MAX_VALUE }
            ?.takeIf { p -> avoidPts.all { (it - p).getDistance() > 11f } }
    }

    @Test
    fun inEditArtMeshHoverShiftAddAltRemoveAndDirectSwitchInElementFocusAndEditMode() = runBlocking {
        withHeadEditor { vm, editor, viewport ->
            val preview = requireNotNull(editor.state.previewModel)
            // Hide deformers so ArtMesh picks are unambiguous.
            vm.setCanvasViewOptions(
                vm.state.value.activeCanvas.id,
                editor.state.activeTabView.copy(showWarp = false, showRotation = false),
                io.github.psd2live.ui.state.CanvasMode.EDIT,
            )
            // Use a larger viewport scale so triangle interiors are comfortably > 11px away from vertices.
            val zoomedViewport = viewport.copy(scale = 2.5)
            editor.viewport = zoomedViewport

            val meshLayers = editor.state.effectiveVisibleLayerIds.filter { id ->
                editor.target(preview.rig.puppet, id, null)?.kind == "mesh"
            }
            var pair: Pair<Pair<String, Offset>, Pair<String, Offset>>? = null
            outer@ for (a in meshLayers) {
                for (b in meshLayers) {
                    if (a == b) continue
                    val probeA = findNonVertexProbeOnLayer(editor, zoomedViewport, a, setOf(a, b)) ?: continue
                    val probeB = findNonVertexProbeOnLayer(editor, zoomedViewport, b, setOf(a, b)) ?: continue
                    pair = (a to probeA) to (b to probeB)
                    break@outer
                }
            }
            assertNotNull(pair, "Expected two distinct ArtMeshes with non-vertex interior probes")
            val (layerA, posA) = pair.first
            val (layerB, posB) = pair.second

            // 1. Element Focus (DEFORM + ELEMENT)
            editor.objects = setOf(layerA)
            assertTrue(editor.enterElementFocus())
            assertTrue(editor.inElementFocus)
            editor.tool = CanvasTool.SELECT

            // Hovering non-edited ArtMesh B highlights it.
            editor.updateHover(posB, zoomedViewport)
            assertEquals(layerB, editor.hoveredPick?.layerId, "Hovering non-edited ArtMesh in Element Focus should set hoveredPick")

            // Shift + Left Click on B adds B to active edit set in-place.
            editor.press(posB, zoomedViewport, shift = true, alt = false, ctrl = false)
            editor.release()
            assertTrue(editor.inElementFocus, "Shift+add must stay in Element Focus")
            assertEquals(setOf(layerA, layerB), editor.objects)
            assertEquals(setOf(layerA, layerB), editor.state.selectedLayerIds)

            // Alt + Left Click on B removes B from active edit set in-place (>1 mesh edited).
            editor.press(posB, zoomedViewport, shift = false, alt = true, ctrl = false)
            editor.release()
            assertTrue(editor.inElementFocus, "Alt+remove must stay in Element Focus")
            assertEquals(setOf(layerA), editor.objects)
            assertEquals(setOf(layerA), editor.state.selectedLayerIds)

            // Single Left Click on non-edited B switches active edited target to B WITHOUT exiting Element Focus.
            editor.vertices = setOf(0)
            editor.press(posB, zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            assertTrue(editor.inElementFocus, "Direct click on another ArtMesh must stay in Element Focus")
            assertEquals(setOf(layerB), editor.objects)
            assertEquals(layerB, editor.state.selectedLayerId)
            assertTrue(editor.vertices.isEmpty(), "Switching target clears previous vertex selection")

            // Single empty-canvas click exits Element Focus back to Object Focus on B (1-click exit).
            editor.vertices = setOf(0)
            editor.press(Offset(-2000f, -2000f), zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            assertTrue(editor.inObjectFocus, "Single empty-canvas click in Element Focus must exit to Object Focus")
            assertEquals(layerB, editor.state.selectedLayerId)
            assertTrue(editor.vertices.isEmpty())

            // 2. EDIT (Mesh Topology) mode
            editor.setHierarchyMode(EditHierarchyMode.EDIT)
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode)
            editor.tool = CanvasTool.SELECT

            // Hovering A highlights A.
            editor.updateHover(posA, zoomedViewport)
            assertEquals(layerA, editor.hoveredPick?.layerId, "Hovering non-edited ArtMesh in EDIT mode should set hoveredPick")

            // Shift + Left Click adds A in-place.
            editor.press(posA, zoomedViewport, shift = true, alt = false, ctrl = false)
            editor.release()
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode)
            assertEquals(setOf(layerB, layerA), editor.objects)

            // Alt + Left Click removes A in-place.
            editor.press(posA, zoomedViewport, shift = false, alt = true, ctrl = false)
            editor.release()
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode)
            assertEquals(setOf(layerB), editor.objects)

            // Single Left Click switches to A WITHOUT exiting EDIT mode.
            editor.press(posA, zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode)
            assertEquals(setOf(layerA), editor.objects)
            assertEquals(layerA, editor.state.selectedLayerId)

            // Single empty-canvas click in EDIT mode exits to DEFORM Object Focus!
            editor.press(Offset(-2000f, -2000f), zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode, "Single empty-canvas click in EDIT mode exits to DEFORM")
            assertTrue(editor.inObjectFocus)
        }
    }

    @Test
    fun editModeDragOverOtherArtMeshPerformsVertexMarqueeWhileClickSwitchesCleanly() = runBlocking {
        withHeadEditor { vm, editor, viewport ->
            val preview = requireNotNull(editor.state.previewModel)
            vm.setCanvasViewOptions(
                vm.state.value.activeCanvas.id,
                editor.state.activeTabView.copy(showWarp = false, showRotation = false),
                io.github.psd2live.ui.state.CanvasMode.EDIT,
            )
            val zoomedViewport = viewport.copy(scale = 2.5)
            editor.viewport = zoomedViewport

            val meshLayers = editor.state.effectiveVisibleLayerIds.filter { id ->
                editor.target(preview.rig.puppet, id, null)?.kind == "mesh"
            }
            var pair: Pair<Pair<String, Offset>, Pair<String, Offset>>? = null
            outer@ for (a in meshLayers) {
                for (b in meshLayers) {
                    if (a == b) continue
                    val probeA = findNonVertexProbeOnLayer(editor, zoomedViewport, a, setOf(a, b)) ?: continue
                    val probeB = findNonVertexProbeOnLayer(editor, zoomedViewport, b, setOf(a, b)) ?: continue
                    pair = (a to probeA) to (b to probeB)
                    break@outer
                }
            }
            assertNotNull(pair, "Expected two distinct ArtMeshes with non-vertex interior probes")
            val (layerA, _) = pair.first
            val (layerB, posB) = pair.second

            val targetA = requireNotNull(editor.target(preview.rig.puppet, layerA, null))
            val ptsA = editor.screen(targetA.geometry.points, targetA, zoomedViewport)
            assertTrue(ptsA.isNotEmpty())
            // Drag endpoint that spans from posB across all vertices of layerA (guaranteed > 5px drag).
            val farCorner = Offset(
                if (posB.x <= ptsA.maxOf { it.x }) ptsA.maxOf { it.x } + 40f else ptsA.minOf { it.x } - 40f,
                if (posB.y <= ptsA.maxOf { it.y }) ptsA.maxOf { it.y } + 40f else ptsA.minOf { it.y } - 40f,
            )

            // 1. Element Focus (DEFORM + ELEMENT):
            editor.objects = setOf(layerA)
            assertTrue(editor.enterElementFocus())
            editor.tool = CanvasTool.SELECT
            editor.selectionStyle = SelectionStyle.BOX
            editor.vertices = emptySet()

            // Press over layerB and drag > 5px -> MUST stay on layerA and marquee layerA's vertices!
            editor.press(posB, zoomedViewport, shift = false, alt = false, ctrl = false)
            assertEquals(setOf(layerA), editor.objects, "Pressing over another ArtMesh must NOT switch immediately")
            editor.move(farCorner, zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertTrue(editor.inElementFocus)
            assertEquals(setOf(layerA), editor.objects, "Dragging over another ArtMesh must NOT switch edited object")
            assertEquals(layerA, editor.state.selectedLayerId)
            assertTrue(editor.vertices.isNotEmpty(), "Drag marquee starting over another ArtMesh should select vertices of active mesh")

            // Shift+Drag starting over layerB (> 5px) must NOT add layerB to objects.
            editor.vertices = emptySet()
            editor.press(posB, zoomedViewport, shift = true, alt = false, ctrl = false)
            editor.move(farCorner, zoomedViewport, shift = true, alt = false, ctrl = false)
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(setOf(layerA), editor.objects, "Shift+Drag starting over another ArtMesh must NOT add it to objects")

            // Genuine Click (press + small <= 5px jitter + release) over layerB -> switches cleanly to layerB!
            editor.vertices = emptySet()
            editor.press(posB, zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.move(posB + Offset(3f, 2f), zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertTrue(editor.inElementFocus)
            assertEquals(setOf(layerB), editor.objects, "Genuine click on another ArtMesh should switch to it in-place")
            assertEquals(layerB, editor.state.selectedLayerId)

            // 2. EDIT (Mesh Topology) mode:
            editor.objects = setOf(layerA)
            editor.setHierarchyMode(EditHierarchyMode.EDIT)
            editor.tool = CanvasTool.SELECT
            editor.selectionStyle = SelectionStyle.BOX
            editor.vertices = emptySet()

            // Press over layerB and drag > 5px in EDIT mode -> vertex marquee on layerA, NO switch to layerB!
            editor.press(posB, zoomedViewport, shift = false, alt = false, ctrl = false)
            assertEquals(setOf(layerA), editor.objects)
            editor.move(farCorner, zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode)
            assertEquals(setOf(layerA), editor.objects, "Drag in EDIT mode over another ArtMesh must NOT switch object")
            assertTrue(editor.vertices.isNotEmpty(), "Drag marquee in EDIT mode should select vertices on active mesh")

            // Genuine Shift+Click on layerB adds layerB in-place, and Alt+Click removes it in-place.
            editor.vertices = emptySet()
            editor.press(posB, zoomedViewport, shift = true, alt = false, ctrl = false)
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(setOf(layerA, layerB), editor.objects)

            editor.press(posB, zoomedViewport, shift = false, alt = true, ctrl = false)
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(setOf(layerA), editor.objects)
        }
    }

    @Test
    fun meshDeleteProducesPersistentDashedAutomaticEdgesAcrossFullCommitAndModifiers() = runBlocking {
        withHeadEditor { vm, editor, _ ->
            val preview0 = requireNotNull(vm.state.value.previewModel)
            // Pick a mesh with at least one interior vertex (more vertices than outline vertices).
            val drawable = preview0.rig.puppet.drawables.first { d ->
                val m = d.mesh ?: return@first false
                m.vertexCount > io.github.psd2live.rig.edit.MeshManualOps.outlineVertices(m.indices).size
            }
            val layerId = preview0.rig.layerIdByDrawableId[drawable.id.raw] ?: drawable.id.raw
            val initialMesh = requireNotNull(drawable.mesh)
            val outline = io.github.psd2live.rig.edit.MeshManualOps.outlineVertices(initialMesh.indices)
            val interiorVertex = (0 until initialMesh.vertexCount).first { it !in outline }

            editor.objects = setOf(layerId)
            vm.selectLayer(layerId)
            editor.setHierarchyMode(EditHierarchyMode.EDIT)
            editor.activateTool(CanvasTool.MESH_DELETE)

            // Delete the interior vertex through the real canvas commit + modifier rebuild pipeline.
            val beforeHead = workspace.history().headNodeId
            editor.topology("delete", picked = setOf(interiorVertex))
            awaitState(
                description = "mesh delete commit and preview rebuild",
                timeoutMs = 15_000L,
                failureMessage = { editor.error ?: vm.state.value.errorMessage },
            ) {
                workspace.history().headNodeId != beforeHead &&
                    !editor.busy &&
                    !vm.state.value.isBusy &&
                    !vm.state.value.workspaceEditBusy
            }

            // Verify topologyFills (the unwanted blue color block) is never set.
            assertNull(editor.topologyFills, "topologyFills color block must not appear after deleting vertices")

            // Verify the rebuilt previewModel's DrawableMesh STILL carries MeshMeshing with persistent DASHED AUTOMATIC edges!
            val afterMesh = requireNotNull(
                vm.state.value.previewModel?.rig?.puppet?.drawables?.firstOrNull { it.id == drawable.id }?.mesh,
            )
            assertEquals(initialMesh.vertexCount - 1, afterMesh.vertexCount)
            assertNotNull(afterMesh.meshing, "DrawableMesh.meshing must persist after commit & modifier evaluation")
            val roles = io.github.psd2live.rig.edit.MeshMeshingOps.classifyEdges(afterMesh)
            assertTrue(
                roles.values.any { it == io.github.psd2live.rig.edit.MeshEdgeRole.AUTOMATIC },
                "Deleted cavity must persistently retain DASHED AUTOMATIC edges in previewModel",
            )
            assertTrue(
                roles.values.any { it == io.github.psd2live.rig.edit.MeshEdgeRole.BOUNDARY },
                "Outer contour must remain SOLID BOUNDARY",
            )

            // Lock one of those DASHED AUTOMATIC edges into a SOLID USER edge and verify it ALSO persists!
            val dashedEdge = roles.entries.first { it.value == io.github.psd2live.rig.edit.MeshEdgeRole.AUTOMATIC }.key
            val beforeLockHead = workspace.history().headNodeId
            editor.topology("constrain_edge", picked = setOf(dashedEdge.endpointLow, dashedEdge.endpointHigh), select = emptySet())
            awaitState(
                description = "constrain_edge commit and preview rebuild",
                timeoutMs = 15_000L,
                failureMessage = { editor.error ?: vm.state.value.errorMessage },
            ) {
                workspace.history().headNodeId != beforeLockHead &&
                    !editor.busy &&
                    !vm.state.value.isBusy &&
                    !vm.state.value.workspaceEditBusy
            }
            val afterLockMesh = requireNotNull(
                vm.state.value.previewModel?.rig?.puppet?.drawables?.firstOrNull { it.id == drawable.id }?.mesh,
            )
            assertEquals(
                io.github.psd2live.rig.edit.MeshEdgeRole.USER,
                io.github.psd2live.rig.edit.MeshMeshingOps.classifyEdges(afterLockMesh)[dashedEdge],
                "Constraining a dashed edge must persistently lock it as SOLID USER in previewModel",
            )
        }
    }

    @Test
    fun deformBrushShortClickSwitchesArtMeshWhileLongPressAndDragStayOnCurrentTarget() = runBlocking {
        withHeadEditor { vm, editor, viewport ->
            val preview = requireNotNull(vm.state.value.previewModel)
            vm.setCanvasViewOptions(
                vm.state.value.activeCanvas.id,
                editor.state.activeTabView.copy(showWarp = false, showRotation = false),
                io.github.psd2live.ui.state.CanvasMode.EDIT,
            )
            val zoomedViewport = viewport.copy(scale = 2.5)
            editor.viewport = zoomedViewport
            val meshLayers = editor.state.effectiveVisibleLayerIds.filter { id ->
                editor.target(preview.rig.puppet, id, null)?.kind == "mesh"
            }
            var pair: Pair<Pair<String, Offset>, Pair<String, Offset>>? = null
            outer@ for (a in meshLayers) {
                for (b in meshLayers) {
                    if (a == b) continue
                    val probeA = findNonVertexProbeOnLayer(editor, zoomedViewport, a, setOf(a, b)) ?: continue
                    val probeB = findNonVertexProbeOnLayer(editor, zoomedViewport, b, setOf(a, b)) ?: continue
                    pair = (a to probeA) to (b to probeB)
                    break@outer
                }
            }
            assertNotNull(pair, "Expected two distinct ArtMeshes with interior probes")
            val (layerA, posA) = pair.first
            val (layerB, posB) = pair.second

            var fakeNowMs = 1_000L
            val prevClock = editor.gestureClockMs
            editor.gestureClockMs = { fakeNowMs }
            try {

            editor.objects = setOf(layerA)
            editor.setHierarchyMode(EditHierarchyMode.DEFORM)
            editor.activateTool(CanvasTool.BRUSH)
            assertEquals(CanvasTool.BRUSH, editor.tool)
            assertEquals(setOf(layerA), editor.objects)

            // 1. Long press (> BRUSH_CLICK_MAX_MS, no drag) over layerB -> must NOT switch away from layerA.
            editor.press(posB, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += BRUSH_CLICK_MAX_MS + 100L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(setOf(layerA), editor.objects, "Long press in brush mode must NOT switch ArtMesh")
            assertEquals(layerA, editor.state.selectedLayerId)

            // 2. Press + Drag (> EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX) starting over layerB -> must NOT switch away from layerA.
            editor.press(posB, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += 40L
            editor.move(posB + Offset(32f, 0f), zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            editor.finishSelection(zoomedViewport)
            awaitState(
                description = "brush drag settle",
                timeoutMs = 15_000L,
                failureMessage = { editor.error ?: vm.state.value.errorMessage },
            ) { !editor.busy && !vm.state.value.isBusy && !vm.state.value.workspaceEditBusy }
            assertEquals(setOf(layerA), editor.objects, "Press + drag in brush mode must NOT switch ArtMesh")
            assertEquals(layerA, editor.state.selectedLayerId)

            // 3. Short click (<= BRUSH_CLICK_MAX_MS, <= 5px jitter) over layerB -> switches cleanly to layerB in-place!
            editor.press(posB, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += 60L
            editor.move(posB + Offset(2f, 1f), zoomedViewport, shift = false, alt = false, ctrl = false)
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(CanvasTool.BRUSH, editor.tool, "Short-click switch must keep BRUSH active")
            assertEquals(setOf(layerB), editor.objects, "Short click over another ArtMesh must switch target")
            assertEquals(layerB, editor.state.selectedLayerId)

            // 4. Shift + short click over layerA -> adds layerA to multi-mesh brush edit set; Alt + short click removes it.
            editor.press(posA, zoomedViewport, shift = true, alt = false, ctrl = false)
            fakeNowMs += 50L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(setOf(layerB, layerA), editor.objects, "Shift + short click in brush mode must add ArtMesh")

            editor.press(posA, zoomedViewport, shift = false, alt = true, ctrl = false)
            fakeNowMs += 50L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(setOf(layerB), editor.objects, "Alt + short click in brush mode must remove ArtMesh")

            // 5. Same short-click switching works inside Element Focus and EDIT mode without dropping focus/mode!
            assertTrue(editor.enterElementFocus())
            editor.activateTool(CanvasTool.BRUSH)
            editor.press(posA, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += 50L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertTrue(editor.inElementFocus, "Short-click switch in brush mode must stay in Element Focus")
            assertEquals(setOf(layerA), editor.objects)

            editor.setHierarchyMode(EditHierarchyMode.EDIT)
            editor.activateTool(CanvasTool.BRUSH)
            editor.press(posB, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += 50L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode, "Short-click switch in brush mode must stay in EDIT mode")
            assertEquals(setOf(layerB), editor.objects)

            // 6. Empty canvas clicks in brush mode match Select:
            //    - Long press or drag on empty canvas must NOT exit EDIT / Element Focus or clear Level-1 selection.
            val emptyPos = Offset(-2000f, -2000f)
            editor.press(emptyPos, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += BRUSH_CLICK_MAX_MS + 100L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(EditHierarchyMode.EDIT, editor.hierarchyMode, "Long press on empty canvas must NOT exit EDIT mode")
            assertEquals(setOf(layerB), editor.objects)

            //    - Short click on empty canvas in EDIT mode -> exits EDIT to DEFORM Object Focus.
            editor.press(emptyPos, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += 50L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(EditHierarchyMode.DEFORM, editor.hierarchyMode, "Short click on empty canvas in EDIT exits to DEFORM")
            assertTrue(editor.inObjectFocus)
            assertEquals(setOf(layerB), editor.objects)

            //    - In Element Focus: short click on empty canvas -> exits Element Focus to Object Focus.
            assertTrue(editor.enterElementFocus())
            editor.activateTool(CanvasTool.BRUSH)
            editor.press(emptyPos, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += 50L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertTrue(editor.inObjectFocus, "Short click on empty canvas in Element Focus exits to Object Focus")
            assertEquals(setOf(layerB), editor.objects)

            //    - In Object Focus: long press on empty canvas keeps selection; short click cancels Level-1 selection!
            editor.press(emptyPos, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += BRUSH_CLICK_MAX_MS + 100L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertEquals(setOf(layerB), editor.objects, "Long press on empty canvas in Object Focus must NOT deselect")

            editor.press(emptyPos, zoomedViewport, shift = false, alt = false, ctrl = false)
            fakeNowMs += 50L
            editor.release()
            editor.finishSelection(zoomedViewport)
            assertTrue(editor.objects.isEmpty(), "Short click on empty canvas in Object Focus cancels Level-1 selection")
            assertNull(editor.state.selectedLayerId)
            assertNull(editor.state.selectedDeformerId)
            } finally {
                editor.gestureClockMs = prevClock
            }
        }
    }

    @Test
    fun transformBoxToggleMatchesPhotoshopShowTransformControls() = runBlocking {
        withHeadEditor { _, editor, viewport ->
            val (_, layers) = findOverlappingScreenPoint(editor, viewport, minCount = 1)
            assertTrue(layers.isNotEmpty())
            val layerA = layers.first()

            editor.objects = setOf(layerA)
            editor.setHierarchyMode(EditHierarchyMode.DEFORM)
            editor.activateTool(CanvasTool.SELECT)

            // Default ON: TransformBox is active and exposed in top options for SELECT.
            assertTrue(editor.showTransformControls)
            assertTrue(editor.drawsTransformBox)
            assertTrue(
                io.github.psd2live.ui.tooloptions.topOptions(editor).any { it.id == "select.showTransformBox" },
                "SELECT mode bar must expose Transform Box toggle",
            )

            // Turning OFF hides TransformBox immediately.
            editor.showTransformControls = false
            assertFalse(editor.drawsTransformBox, "Disabling showTransformControls must suppress drawsTransformBox")

            // Switching to BRUSH hides the TransformBox toggle from top options.
            editor.activateTool(CanvasTool.BRUSH)
            assertFalse(
                io.github.psd2live.ui.tooloptions.topOptions(editor).any { it.id == "select.showTransformBox" },
                "BRUSH mode bar must not show Select's Transform Box toggle",
            )

            // Switching back to SELECT restores toggle state cleanly.
            editor.activateTool(CanvasTool.SELECT)
            assertFalse(editor.drawsTransformBox)
            editor.showTransformControls = true
            assertTrue(editor.drawsTransformBox)
        }
    }

    @Test
    fun unifiedTransformCageSupportsModelessBezierAndRigidEditsWithoutFinishButton() = runBlocking {
        withHeadEditor { vm, editor, viewport ->
            val (_, layers) = findOverlappingScreenPoint(editor, viewport, minCount = 1)
            assertTrue(layers.isNotEmpty())
            val layerA = layers.first()

            editor.objects = setOf(layerA)
            editor.setHierarchyMode(EditHierarchyMode.DEFORM)
            editor.activateTool(CanvasTool.SELECT)
            val prevSnap = editor.snapDeformationToKeys
            editor.snapDeformationToKeys = false
            try {
            assertTrue(editor.showTransformControls)
            assertEquals(2, editor.transformCageDivisions, "Unified TransformCage defaults to 2x2")
            assertEquals(9, editor.temporaryWarpScreen(viewport).size)

            // Zero modal "Finish" button in top options; grid selector is exposed right beside Transform Box.
            val topIds = io.github.psd2live.ui.tooloptions.topOptions(editor).map { it.id }
            assertFalse("tempWarp.end" in topIds, "Unified TransformCage must not require a modal Finish button")
            assertTrue("select.showTransformBox" in topIds)
            assertTrue("cage.divisions" in topIds)

            val cage0 = assertNotNull(editor.activeTransformCage())
            val tl = assertNotNull(cage0.screenGeometry(viewport).anchors[0 to 0])

            // 1. Direct corner Bezier drag commits immediately on release (1 history step) with zero modal lock.
            val head0 = workspace.history().headNodeId
            assertTrue(editor.press(tl, viewport, shift = false, alt = false, ctrl = false))
            assertTrue(editor.inGesture)
            editor.move(tl + Offset(-20f, -15f), viewport, shift = false, alt = false, ctrl = false)
            editor.release()
            awaitState(
                description = "unified cage corner warp commit",
                timeoutMs = 15_000L,
                failureMessage = { editor.error ?: vm.state.value.errorMessage },
            ) {
                workspace.history().headNodeId != head0 &&
                    !editor.busy && !vm.state.value.isBusy && !vm.state.value.workspaceEditBusy
            }
            val warpedCage = assertNotNull(editor.activeTransformCage())
            assertTrue(warpedCage.warped, "Cage stays in its bent shape across continuous edits")
            assertTrue(
                io.github.psd2live.ui.tooloptions.topOptions(editor).any { it.id == "cage.reset" },
                "Modified cage reveals conditional Reset Box chip",
            )

            // 2. Immediately follow with whole-box Body move (still no Finish button!).
            val head1 = workspace.history().headNodeId
            val geom = warpedCage.screenGeometry(viewport)
            val bodyPos = (assertNotNull(geom.anchors[0 to 0]) + assertNotNull(geom.anchors[1 to 1])) * 0.5f
            assertTrue(editor.press(bodyPos, viewport, shift = false, alt = false, ctrl = false))
            editor.move(bodyPos + Offset(24f, 12f), viewport, shift = false, alt = false, ctrl = false)
            editor.release()
            awaitState(
                description = "unified cage body move commit",
                timeoutMs = 15_000L,
                failureMessage = { editor.error ?: vm.state.value.errorMessage },
            ) {
                workspace.history().headNodeId != head1 &&
                    !editor.busy && !vm.state.value.isBusy && !vm.state.value.workspaceEditBusy
            }

            // 3. Object Focus Ctrl + Edge shear must start a cage shear (not get intercepted by ctrlPenetratePick).
            val head2 = workspace.history().headNodeId
            val cage2 = assertNotNull(editor.activeTransformCage())
            val geom2 = cage2.screenGeometry(viewport)
            val edgeProbe = listOf(geom2.topCurve, geom2.bottomCurve, geom2.leftCurve, geom2.rightCurve)
                .flatten()
                .firstOrNull { pt -> cage2.hitTest(pt, viewport, editor.revealedCageAnchors(), includeBody = true) is CageHandle.Edge }
            assertNotNull(edgeProbe, "Expected a hittable outer CageHandle.Edge point on the active TransformCage")
            assertTrue(editor.press(edgeProbe, viewport, shift = false, alt = false, ctrl = true))
            assertTrue(editor.inGesture, "Ctrl+Edge in Object Focus must engage TransformCage shear")
            editor.move(edgeProbe + Offset(24f, 0f), viewport, shift = false, alt = false, ctrl = true)
            editor.release()
            awaitState(
                description = "unified cage ctrl+edge shear commit",
                timeoutMs = 15_000L,
                failureMessage = { editor.error ?: vm.state.value.errorMessage },
            ) {
                workspace.history().headNodeId != head2 &&
                    !editor.busy && !vm.state.value.isBusy && !vm.state.value.workspaceEditBusy
            }
            assertEquals(setOf(layerA), editor.objects, "Ctrl+Edge shear must keep active layer selected")

            // 4. Reset Box snaps cage back to a fresh upright rectangle without undoing edits.
            editor.resetTransformCage()
            val resetCage = assertNotNull(editor.activeTransformCage())
            assertFalse(resetCage.warped)
            assertEquals(0f, resetCage.frameAngleDeg)

            // 5. Switching divisions to 1x1 produces 2x2=4 corner anchors, and 3x3 produces 4x4=16.
            editor.changeTransformCageDivisions(1)
            assertEquals(4, editor.temporaryWarpScreen(viewport).size)
            editor.changeTransformCageDivisions(3)
            assertEquals(16, editor.temporaryWarpScreen(viewport).size)
            } finally {
                editor.snapDeformationToKeys = prevSnap
            }
        }
    }
}
