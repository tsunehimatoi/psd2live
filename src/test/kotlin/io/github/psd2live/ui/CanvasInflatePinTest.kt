package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.tooloptions.topOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanvasInflatePinTest {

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

            // Default BRUSH mode still exposes the mode toggle in ModeBarToolOptions.
            assertEquals(InflateMode.BRUSH, editor.inflateMode)
            val brushTopIds = topOptions(editor).map { it.id }
            assertTrue("inflate.mode" in brushTopIds, "Expected inflate.mode in topOptions: $brushTopIds")

            // Switching to PIN mode exposes radius, strength, apply, and cancel in ModeBarToolOptions.
            editor.selectInflateMode(InflateMode.PIN)
            assertEquals(InflateMode.PIN, editor.inflateMode)
            val pinTopIds = topOptions(editor).map { it.id }
            assertTrue("inflate.mode" in pinTopIds)
            assertTrue("inflate.pin.radius" in pinTopIds)
            assertTrue("inflate.pin.strength" in pinTopIds)
            assertTrue("inflate.pin.apply" in pinTopIds)
            assertTrue("inflate.pin.cancel" in pinTopIds)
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
            withTimeout(15_000L) {
                while (editor.busy || vm.state.value.isBusy) delay(10L)
            }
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
            withTimeout(15_000L) {
                while (editor.busy || vm.state.value.isBusy) delay(10L)
            }
            val afterTarget = requireNotNull(editor.target(requireNotNull(editor.state.previewModel).rig.puppet, layerId, null))
            val afterPts = editor.screen(afterTarget.geometry.points, afterTarget, viewport)
            val maxMove = initialPts.indices.maxOf { (afterPts[it] - initialPts[it]).getDistance() }
            assertTrue(maxMove > 0.01f, "BRUSH inflate stroke should deform mesh vertices (maxMove=$maxMove)")
        }
    }
}
