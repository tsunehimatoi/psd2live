/** Verifies inflate tool options, pin live preview/cancel/commit history edits, and brush stroke behavior. */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.awaitState
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.tooloptions.menuOptions
import io.github.psd2live.ui.tooloptions.topOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CanvasInflatePinTest {

    private lateinit var tempDir: Path
    private lateinit var vm: PSD2LiveViewModel
    private lateinit var workspace: DesktopWorkspace
    private lateinit var baseHeadNodeId: String

    @BeforeAll
    fun setUpFixture() = runBlocking {
        tempDir = Files.createTempDirectory("psd2live-inflate-pin-")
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
            val preview = requireNotNull(vm.state.value.previewModel)
            val editor = vm.canvasEditorFor(vm.state.value.activeCanvas.id)
            editor.setHierarchyMode(EditHierarchyMode.DEFORM)
            editor.exitElementFocus()
            editor.selectInflateMode(InflateMode.BRUSH)
            editor.activateTool(CanvasTool.SELECT)
            editor.objects = emptySet()
            editor.vertices = emptySet()
            editor.selectLayer(null)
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

    private fun firstMeshAndCenter(editor: CanvasEditor, viewport: CanvasViewport): Pair<String, Offset> {
        val preview = requireNotNull(editor.state.previewModel)
        for (layerId in editor.state.effectiveVisibleLayerIds) {
            val target = editor.target(preview.rig.puppet, layerId, null) ?: continue
            if (target.kind != "mesh" || target.count < 4) continue
            val pts = editor.screen(target.geometry.points, target, viewport)
            val center = Offset(pts.map { it.x }.average().toFloat(), pts.map { it.y }.average().toFloat())
            return layerId to center
        }
        error("Expected at least one mesh layer in head fixture")
    }

    private fun averageDistanceFrom(points: List<Offset>, center: Offset): Double =
        points.map { hypot((it.x - center.x).toDouble(), (it.y - center.y).toDouble()) }.average()

    @Test
    fun inflateToolOptionsExposeModeToggleAndPinControls() = runBlocking {
        withHeadEditor { _, editor, viewport ->
            val (layerId, _) = firstMeshAndCenter(editor, viewport)
            editor.objects = setOf(layerId)
            editor.enterElementFocus()
            editor.activateTool(CanvasTool.INFLATE)

            assertEquals(InflateMode.BRUSH, editor.inflateMode)
            val brushTopIds = topOptions(editor).map { it.id }
            assertTrue("inflate.mode" in brushTopIds, "Expected inflate.mode in topOptions: $brushTopIds")
            // Brush mode right-click menu exposes quick brush tuning under the cursor without mode/stage chrome.
            val brushMenuIds = menuOptions(editor).map { it.id }
            assertTrue("brush.radius" in brushMenuIds, "Brush right-click menu should expose radius: $brushMenuIds")
            assertTrue("brush.hardness" in brushMenuIds, "Brush right-click menu should expose hardness: $brushMenuIds")
            assertTrue("brush.strength" in brushMenuIds, "Brush right-click menu should expose strength: $brushMenuIds")
            assertTrue("variant.brushTip" in brushMenuIds, "Brush right-click menu should expose brush tip: $brushMenuIds")
            assertFalse("inflate.mode" in brushMenuIds, "Top-bar inflate.mode must not duplicate in context menu")
            assertFalse("deformation.stage" in brushMenuIds, "Global geometry stage must stay in bottom options bar")
            assertFalse("deformation.keyPolicy" in brushMenuIds, "Global key policy must stay in bottom options bar")
            assertFalse("deformation.correctionMode" in brushMenuIds, "Global correction mode must stay in bottom options bar")

            editor.selectInflateMode(InflateMode.PIN)
            assertEquals(InflateMode.PIN, editor.inflateMode)
            val pinTopIds = topOptions(editor).map { it.id }
            assertTrue("inflate.mode" in pinTopIds)
            assertTrue("inflate.pin.radius" in pinTopIds)
            assertTrue("inflate.pin.strength" in pinTopIds)
            assertTrue("inflate.pin.apply" in pinTopIds)
            assertTrue("inflate.pin.cancel" in pinTopIds)

            // Pin mode top-bar controls and global pipeline settings stay out of the context menu; disabled actions are hidden.
            val idleMenuIds = menuOptions(editor).map { it.id }
            assertFalse("inflate.mode" in idleMenuIds, "Top-bar inflate.mode must not duplicate in context menu")
            assertFalse("inflate.pin.radius" in idleMenuIds, "Top-bar inflate.pin.radius must not duplicate in context menu")
            assertFalse("inflate.pin.strength" in idleMenuIds, "Top-bar inflate.pin.strength must not duplicate in context menu")
            assertFalse("soft.falloff" in idleMenuIds, "Pin mode falloff belongs in bottom bar, not context menu")
            assertFalse("inflate.pin.apply" in idleMenuIds, "Disabled inflate.pin.apply must be hidden in context menu")
            assertFalse("inflate.pin.cancel" in idleMenuIds, "Disabled inflate.pin.cancel must be hidden in context menu")
            assertFalse("deformation.stage" in idleMenuIds, "Geometry stage belongs in bottom options bar, not context menu")

            // Select tool in Deform mode must stay free of stage/policy/element/soft-selection chrome.
            editor.activateTool(CanvasTool.SELECT)
            editor.softSelection = true
            val selectMenuIds = menuOptions(editor).map { it.id }
            assertFalse("edit.element" in selectMenuIds, "Element mode belongs in top bar, not context menu")
            assertFalse("soft.selection" in selectMenuIds, "Soft selection toggle belongs in top bar, not context menu")
            assertFalse("soft.radius" in selectMenuIds, "Soft radius belongs in bottom bar, not context menu")
            assertFalse("deformation.stage" in selectMenuIds, "Geometry stage belongs in bottom bar, not context menu")
            editor.softSelection = false
        }
    }

    @Test
    fun inflatePinLivePreviewCancelAndCommitSingleHistoryEdit() = runBlocking {
        withHeadEditor { vm, editor, viewport ->
            val (layerId, center) = firstMeshAndCenter(editor, viewport)
            editor.objects = setOf(layerId)
            editor.enterElementFocus()
            editor.activateTool(CanvasTool.INFLATE)
            editor.radius = 220f
            editor.selectInflateMode(InflateMode.PIN)
            assertEquals(220f, editor.inflatePinRadius, 1e-2f)

            val initialModel = requireNotNull(editor.state.previewModel).rig.puppet
            val initialTarget = requireNotNull(editor.target(initialModel, layerId, null))
            val initialPts = editor.screen(initialTarget.geometry.points, initialTarget, viewport)
            val initialAvgDist = averageDistanceFrom(initialPts, center)
            val stateBefore = vm.currentWorkspaceState()

            // Plant pin at center -> live preview updates immediately without mutating history.
            assertTrue(editor.press(center, viewport, shift = false, alt = false, ctrl = false))
            editor.release()
            assertTrue(editor.hasActiveInflatePin)
            assertNotNull(editor.inflatePinCenter)
            assertNotNull(editor.preview, "Planting pin with non-zero strength should produce live preview")
            assertEquals(stateBefore, vm.currentWorkspaceState(), "Live preview must not mutate history before commit")

            // Positive strength inflates outward.
            editor.updateInflatePinStrength(0.6f)
            val inflatedTarget = requireNotNull(editor.target(requireNotNull(editor.preview), layerId, null))
            val inflatedAvgDist = averageDistanceFrom(editor.screen(inflatedTarget.geometry.points, inflatedTarget, viewport), center)
            assertTrue(inflatedAvgDist > initialAvgDist, "Positive pin strength should inflate vertices outward ($inflatedAvgDist > $initialAvgDist)")

            // Negative strength deflates inward.
            editor.updateInflatePinStrength(-0.6f)
            val deflatedTarget = requireNotNull(editor.target(requireNotNull(editor.preview), layerId, null))
            val deflatedAvgDist = averageDistanceFrom(editor.screen(deflatedTarget.geometry.points, deflatedTarget, viewport), center)
            assertTrue(deflatedAvgDist < initialAvgDist, "Negative pin strength should deflate vertices inward ($deflatedAvgDist < $initialAvgDist)")

            // Dragging the radius ring updates inflatePinRadius live.
            val sc = requireNotNull(editor.inflatePinScreenCenter(viewport))
            val ringPoint = Offset(sc.x + editor.inflatePinRadius, sc.y)
            assertEquals(InflatePinHandle.RADIUS_RING, editor.hitTestInflatePinHandle(ringPoint, viewport))
            editor.press(ringPoint, viewport, shift = false, alt = false, ctrl = false)
            editor.move(Offset(sc.x + 150f, sc.y), viewport, shift = false)
            editor.release()
            assertEquals(150f, editor.inflatePinRadius, 2f)

            // Esc cancels the active pin and restores original geometry without mutating history.
            assertEquals(EscapeStage.CANCEL_GESTURE, editor.handleEscape())
            assertFalse(editor.hasActiveInflatePin)
            assertNull(editor.inflatePinCenter)
            assertNull(editor.preview)
            assertEquals(stateBefore, vm.currentWorkspaceState())

            // Plant pin again and commit via confirmInflatePin() -> persisted as one undoable edit.
            editor.radius = 220f
            editor.press(center, viewport, shift = false, alt = false, ctrl = false)
            editor.release()
            editor.updateInflatePinStrength(0.55f)
            assertTrue(editor.confirmInflatePin())
            awaitState(
                description = "pin inflate commit",
                timeoutMs = 15_000L,
                failureMessage = { vm.state.value.errorMessage },
            ) { !editor.busy && !vm.state.value.isBusy }
            assertFalse(editor.hasActiveInflatePin)
            assertNotEquals(stateBefore, vm.currentWorkspaceState(), "Committing pin should advance workspace history")
            val committedTarget = requireNotNull(editor.target(requireNotNull(editor.state.previewModel).rig.puppet, layerId, null))
            val committedAvgDist = averageDistanceFrom(editor.screen(committedTarget.geometry.points, committedTarget, viewport), center)
            assertTrue(committedAvgDist > initialAvgDist, "Committed pin inflate should persist in model")
        }
    }

    @Test
    fun inflateBrushModePreservesStrokeBehaviorWithoutPin() = runBlocking {
        withHeadEditor { vm, editor, viewport ->
            val (layerId, center) = firstMeshAndCenter(editor, viewport)
            editor.objects = setOf(layerId)
            editor.enterElementFocus()
            editor.activateTool(CanvasTool.INFLATE)
            editor.selectInflateMode(InflateMode.BRUSH)
            editor.radius = 200f
            editor.strength = 0.8f

            val initialTarget = requireNotNull(editor.target(requireNotNull(editor.state.previewModel).rig.puppet, layerId, null))
            val initialPts = editor.screen(initialTarget.geometry.points, initialTarget, viewport)

            editor.press(center, viewport, shift = false, alt = false, ctrl = false)
            assertFalse(editor.hasActiveInflatePin, "BRUSH mode must not activate PIN session")
            editor.move(center + Offset(25f, 10f), viewport, shift = false)
            assertNotNull(editor.preview, "BRUSH inflate stroke should produce live preview during drag")
            editor.release()
            awaitState(
                description = "brush inflate commit",
                timeoutMs = 15_000L,
                failureMessage = { vm.state.value.errorMessage },
            ) { !editor.busy && !vm.state.value.isBusy }
            val afterTarget = requireNotNull(editor.target(requireNotNull(editor.state.previewModel).rig.puppet, layerId, null))
            val afterPts = editor.screen(afterTarget.geometry.points, afterTarget, viewport)
            val maxMove = initialPts.indices.maxOf { (afterPts[it] - initialPts[it]).getDistance() }
            assertTrue(maxMove > 0.01f, "BRUSH inflate stroke should deform mesh vertices (maxMove=$maxMove)")
        }
    }
}
