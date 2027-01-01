/** Verifies warp Bezier handle hover corridor and persistent anchor selection stay clickable. */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.core.BezierHandleDir
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.awaitState
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CanvasBezierHandleTest {

    private lateinit var tempDir: Path
    private lateinit var vm: PSD2LiveViewModel
    private lateinit var workspace: DesktopWorkspace

    @BeforeAll
    fun setUpFixture() = runBlocking {
        tempDir = Files.createTempDirectory("psd2live-bezier-handle-")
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

    @Test
    fun hoverCorridorAndPersistentSelectionKeepBezierHandlesClickable() = runBlocking {
        withContext(Dispatchers.Main) {
            val preview = requireNotNull(vm.state.value.previewModel)
            val warp = preview.rig.puppet.deformers.filterIsInstance<Deformer.Warp>().first()
            vm.selectDeformer(warp.id.raw)
            val editor = vm.canvasEditorFor(vm.state.value.activeCanvas.id)
            editor.setHierarchyMode(EditHierarchyMode.DEFORM)
            editor.enterElementFocus()
            editor.setEditLevel(2)
            editor.activateTool(CanvasTool.SELECT)

            val viewport = CanvasViewport(
                scale = 1.5,
                offsetX = 400.0,
                offsetY = 400.0,
                canvasWidth = preview.analysis.source.widthPx.toFloat(),
                canvasHeight = preview.analysis.source.heightPx.toFloat(),
            )
            editor.viewport = viewport
            editor.ensureBezierState()
            val bState = assertNotNull(editor.bezierState)
            val target = assertNotNull(editor.target())
            assertEquals("warp", target.kind)

            val anchorKey = 0 to 0
            val handleKey = Triple(0, 0, BezierHandleDir.RIGHT)
            val anchorModel = assertNotNull(bState.anchors[anchorKey])
            val handleModel = assertNotNull(bState.handles[handleKey])
            val anchorScreen = editor.screen(floatArrayOf(anchorModel.x, anchorModel.y), target, viewport).first()
            val handleScreen = editor.screen(floatArrayOf(handleModel.x, handleModel.y), target, viewport).first()
            val midStem = Offset((anchorScreen.x + handleScreen.x) * 0.5f, (anchorScreen.y + handleScreen.y) * 0.5f)

            // 1. Hovering the anchor reveals its handles; sliding midway along the stem keeps them revealed.
            editor.updateHover(anchorScreen, viewport)
            assertEquals(anchorKey, editor.hoveredBezierAnchor)
            assertTrue(anchorKey in editor.revealedBezierAnchors())

            editor.updateHover(midStem, viewport)
            assertNull(editor.hoveredBezierAnchor)
            assertTrue(
                anchorKey in editor.revealedBezierAnchors(),
                "Moving off the anchor along the handle stem must keep handles visible",
            )

            // 2. Arriving at the handle hits it and press() grabs it immediately.
            editor.updateHover(handleScreen, viewport)
            assertEquals(handleKey, editor.hoveredBezierHandle)
            assertTrue(editor.press(handleScreen, viewport, shift = false, alt = false))
            assertEquals(handleKey, editor.activeBezierHandle)
            assertEquals(anchorKey, editor.selectedBezierAnchor)
            editor.release()
            assertNull(editor.activeBezierHandle)

            // 3. After releasing and moving the cursor far away, the selected anchor's handles stay revealed & clickable.
            val farAway = Offset(2f, 2f)
            editor.updateHover(farAway, viewport)
            assertEquals(anchorKey, editor.selectedBezierAnchor)
            assertTrue(
                anchorKey in editor.revealedBezierAnchors(),
                "Selected Bezier anchor must keep its tangent handles revealed after mouse leaves",
            )
            assertTrue(editor.press(handleScreen, viewport, shift = false, alt = false))
            assertEquals(handleKey, editor.activeBezierHandle)
            editor.release()

            // 4. Clicking empty space clears the persistent Bezier anchor selection.
            editor.press(farAway, viewport, shift = false, alt = false)
            editor.release()
            assertNull(editor.selectedBezierAnchor)
            assertFalse(anchorKey in editor.revealedBezierAnchors())
        }
    }
}
