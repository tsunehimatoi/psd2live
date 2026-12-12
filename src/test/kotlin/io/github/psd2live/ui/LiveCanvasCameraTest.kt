package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.LiveCanvasCamera
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.pendingDotBreath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveCanvasCameraTest {
	@TempDir lateinit var temp: Path

	@Test
	fun panZoomDragAndSyncUpdateVersionsAndSignals() {
		val camera = LiveCanvasCamera(initialZoom = 1.0, initialPanX = 0.0, initialPanY = 0.0)
		assertEquals(0L, camera.version)
		assertFalse(camera.isDragging)
		assertFalse(camera.cameraDirty)

		// Pan increments version, marks dirty, and wakes cameraActivity.
		val fallbackBefore = camera.observeFallback()
		assertTrue(camera.panBy(12.5, -8.0, gpu = null, compositedActive = false))
		assertEquals(12.5, camera.panX)
		assertEquals(-8.0, camera.panY)
		assertTrue(camera.cameraDirty)
		assertEquals(1L, camera.version)
		assertTrue(camera.cameraActivity.tryReceive().isSuccess)
		assertTrue(camera.observeFallback() > fallbackBefore)

		// Zero delta is a no-op.
		assertFalse(camera.panBy(0.0, 0.0, gpu = null, compositedActive = false))
		assertEquals(1L, camera.version)

		// Document sync is ignored while cameraDirty is true.
		assertFalse(camera.syncFromDocument(2f, 50f, 60f, gpu = null, compositedActive = false))
		assertEquals(1.0, camera.zoom)

		// Marking clean allows document sync to apply.
		camera.markClean()
		assertTrue(camera.syncFromDocument(2f, 50f, 60f, gpu = null, compositedActive = false))
		assertEquals(2.0, camera.zoom)
		assertEquals(50.0, camera.panX)
		assertEquals(60.0, camera.panY)
		assertEquals(2L, camera.version)
		assertTrue(camera.cameraActivity.tryReceive().isSuccess)

		// Wheel zoom outside drag emits persistSignal.
		assertTrue(camera.setCamera(2.5, 45.0, 55.0, dirty = true, gpu = null, compositedActive = false))
		assertTrue(camera.persistSignal.tryReceive().isSuccess)
		assertEquals(3L, camera.version)

		// Drag suppresses persistSignal and blocks document sync until endDrag.
		camera.beginDrag(Offset(100f, 200f), zoomAnchor = null, gpu = null, compositedActive = false)
		assertTrue(camera.isDragging)
		assertEquals(Offset(100f, 200f), camera.dragStartPos)
		assertEquals(Offset(100f, 200f), camera.lastDragPos)
		assertTrue(camera.setCamera(3.0, 40.0, 50.0, dirty = true, gpu = null, compositedActive = false))
		assertFalse(camera.persistSignal.tryReceive().isSuccess)
		camera.markClean()
		assertFalse(camera.syncFromDocument(1f, 0f, 0f, gpu = null, compositedActive = false))

		assertTrue(camera.endDrag(gpu = null, compositedActive = false))
		assertFalse(camera.isDragging)
		assertNull(camera.zoomDragAnchor)
		assertFalse(camera.endDrag(gpu = null, compositedActive = false))

		// FPS updates bump fpsVersion and fallback tick when not composited.
		val fpsFallbackBefore = camera.observeFpsFallback()
		camera.setFps(240f, gpu = null, compositedActive = false)
		assertEquals(240f, camera.liveFps)
		assertEquals(1L, camera.fpsVersion)
		assertTrue(camera.observeFpsFallback() > fpsFallbackBefore)
	}

	@Test
	fun pendingDotBreathMatchesSmoothSymmetricTriangleCycle() {
		assertEquals(0.45f, pendingDotBreath(0L), 1e-4f)
		assertEquals(1.0f, pendingDotBreath(900_000_000L), 1e-4f)
		assertEquals(0.45f, pendingDotBreath(1_800_000_000L), 1e-4f)
		val quarter = pendingDotBreath(450_000_000L)
		val threeQuarter = pendingDotBreath(1_350_000_000L)
		assertTrue(quarter in 0.45f..1.0f)
		assertTrue(abs(quarter - threeQuarter) < 1e-4f)
	}

	@Test
	fun viewportAndCubismViewportMatchCameraTransformAndEditorLiveDrawChannel() = runBlocking {
		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
					vm.attachWorkspace(workspace)
					val path = Characters.headPsd(temp)
					workspace.importPsd(path.toString(), discardUnsaved = true)
					withTimeout(30_000L) {
						while (vm.state.value.previewModel == null || vm.state.value.isBusy) delay(10L)
					}
					val model = requireNotNull(vm.state.value.previewModel)
					val camera = LiveCanvasCamera(initialZoom = 1.5, initialPanX = 40.0, initialPanY = -20.0)
					val vp = camera.viewport(model, IntSize(800, 600))
					val cubism = camera.cubismViewport(model, 800, 600)
					assertTrue(vp.scale > 0.0)
					assertEquals((vp.canvasHeight * vp.scale / 600.0).toFloat(), cubism.scale, 1e-5f)
					assertEquals((40.0 / 400.0).toFloat(), cubism.offsetX, 1e-5f)
					assertEquals((20.0 / 300.0).toFloat(), cubism.offsetY, 1e-5f)

					// Verify CanvasEditor liveDrawVersion tracks cursor, marquee, and notifyLiveDraw without recomposing.
					val editor = vm.canvasEditorFor(vm.state.value.activeCanvas.id)
					val v0 = editor.liveDrawVersion
					editor.cursor = Offset(12f, 34f)
					assertTrue(editor.liveDrawVersion > v0)

					assertFalse(editor.hasMarquee)
					val v1 = editor.liveDrawVersion
					editor.marquee = listOf(Offset(0f, 0f), Offset(10f, 10f))
					assertTrue(editor.hasMarquee)
					assertTrue(editor.liveDrawVersion > v1)

					val v2 = editor.liveDrawVersion
					editor.marquee = listOf(Offset(0f, 0f), Offset(20f, 20f))
					assertTrue(editor.hasMarquee)
					assertTrue(editor.liveDrawVersion > v2)

					editor.marquee = emptyList()
					assertFalse(editor.hasMarquee)

					val v3 = editor.liveDrawVersion
					val fallbackBefore = editor.observeLiveDrawFallback()
					editor.notifyLiveDraw()
					assertTrue(editor.liveDrawVersion > v3)
					assertTrue(editor.observeLiveDrawFallback() > fallbackBefore)

					// Verify move/clearHover drive liveDrawVersion cleanly in Edit mode.
					val v4 = editor.liveDrawVersion
					editor.move(Offset(400f, 300f), vp, false, false, false)
					assertTrue(editor.liveDrawVersion > v4)
					editor.clearHover()
					assertNull(editor.hoveredLayerId)
					assertNull(editor.hoveredDeformerId)
				}
			}
		}
	}
}
