package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.document.Bounds
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The camera the PSD guide's steps share, moved by the mouse and the keys on a bare canvas. */
class PsdGuideCameraTest {
	/** Shows an image of 200 by 100 on a canvas of 400 by 300 in the top left corner of a larger scene. */
	@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
	private class Preview(framed: Bounds? = null) : AutoCloseable {
		lateinit var camera: GuideCamera
		val clicks = mutableListOf<Offset>()
		val commands = mutableListOf<ShortcutAction>()
		var hover: Offset? = null
		var moves = 0
		var size by mutableStateOf(DpSize(400.dp, 300.dp))
		var artwork by mutableStateOf(Bounds(0f, 0f, 200f, 100f))
		private var time = 0L
		private val scene = ImageComposeScene(600, 600, density = Density(1f)) {
			camera = rememberGuideCamera(artwork, GuideFraming(inset = 10.dp, margin = 0.5f, maxZoom = 8f), framed)
			Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopStart) {
				Box(
					Modifier.requiredSize(size).guideCanvasInput(
						camera = camera,
						keymap = Keymap.DEFAULT,
						overTarget = false,
						onHover = { hover = it },
						onClick = { clicks += it },
						onCommand = { commands += it; true },
						onMoved = { moves++ },
					),
				)
			}
		}
		val viewport get() = assertNotNull(camera.viewport)

		init { frames() }

		/** Enough frames for a glide to end. */
		fun frames() = repeat(4) {
			Snapshot.sendApplyNotifications()
			time += 1_000_000_000
			scene.render(time).close()
		}

		fun move(to: Offset) = scene.sendPointerEvent(PointerEventType.Move, to)

		fun press(at: Offset, button: PointerButton = PointerButton.Primary, ctrl: Boolean = false) {
			move(at)
			scene.sendPointerEvent(PointerEventType.Press, at, button = button, keyboardModifiers = PointerKeyboardModifiers(isCtrlPressed = ctrl))
		}

		fun release(at: Offset, button: PointerButton = PointerButton.Primary) =
			scene.sendPointerEvent(PointerEventType.Release, at, button = button)

		fun wheel(at: Offset, notches: Float) {
			move(at)
			scene.sendPointerEvent(PointerEventType.Scroll, at, scrollDelta = Offset(0f, notches))
		}

		fun key(key: Key, type: KeyEventType = KeyEventType.KeyDown) = scene.sendKeyEvent(KeyEvent(key, type))

		override fun close() = scene.close()
	}

	private fun assertNear(expected: Offset, actual: Offset, message: String? = null) =
		assertTrue((expected - actual).getDistance() < 0.05f, "${message.orEmpty()} expected $expected, but got $actual")

	@Test fun theOverviewFitsTheImageAndFramingCentersBoundsWithTheirMargin() = onEdt {
		Preview().use { preview ->
			// 380 of the 400 pixels are free for the 200 of the image.
			assertEquals(1.9f, preview.viewport.scale)
			assertNear(Offset(200f, 150f), preview.viewport.toCanvas(100f, 50f))
			assertTrue(preview.camera.atOverview)

			// 50 by 60 with half the longer side around it on every side takes 110 by 120.
			preview.camera.frame(Bounds(0f, 40f, 50f, 100f))
			preview.frames()
			assertEquals(280f / 120f, preview.viewport.scale, 1e-3f)
			assertNear(Offset(200f, 150f), preview.viewport.toCanvas(25f, 70f))
			assertFalse(preview.camera.atOverview)

			// A speck would fill the canvas were it not for the limit.
			preview.camera.frame(Bounds(10f, 10f, 11f, 11f))
			preview.frames()
			assertEquals(280f / 45f, preview.viewport.scale, 1e-3f)

			preview.camera.frame(null)
			preview.frames()
			assertEquals(1.9f, preview.viewport.scale, 1e-3f)
			assertTrue(preview.camera.atOverview)
		}
		Preview(framed = Bounds(0f, 40f, 50f, 100f)).use { preview ->
			assertNear(Offset(200f, 150f), preview.viewport.toCanvas(25f, 70f), "The first layout already shows what is framed:")
		}
	}

	@Test fun theWheelZoomsAboutThePointer() = onEdt {
		Preview().use { preview ->
			val at = Offset(120f, 90f)
			val point = preview.viewport.toImage(at)
			repeat(3) { preview.wheel(at, -1f) }
			assertEquals(1.9f * 1.15f.pow(3), preview.viewport.scale, 1e-3f)
			assertEquals(1.15f.pow(3), preview.camera.zoomSinceFramed, 1e-3f)
			assertNear(at, preview.viewport.toCanvas(point.x, point.y))
			repeat(5) { preview.wheel(at, 1f) }
			assertEquals(1.9f / 1.15f.pow(2), preview.viewport.scale, 1e-3f)
			assertNear(at, preview.viewport.toCanvas(point.x, point.y))
			assertEquals(8, preview.moves)
			assertFalse(preview.camera.atOverview)
		}
	}

	@Test fun theZoomGestureZoomsAboutThePress() = onEdt {
		Preview().use { preview ->
			val at = Offset(300f, 200f)
			val point = preview.viewport.toImage(at)
			preview.press(at, PointerButton.Tertiary, ctrl = true)
			preview.move(Offset(300f, 188f))
			preview.move(Offset(280f, 176f))
			preview.release(Offset(280f, 176f), PointerButton.Tertiary)
			assertEquals(1.9f * 1.15f, preview.viewport.scale, 1e-3f)
			assertNear(at, preview.viewport.toCanvas(point.x, point.y))
		}
	}

	@Test fun everyDragTakesTheImageAlong() = onEdt {
		for ((name, button, space) in listOf(
			Triple("left", PointerButton.Primary, false),
			Triple("middle", PointerButton.Tertiary, false),
			Triple("Space and left", PointerButton.Primary, true),
		)) Preview().use { preview ->
			preview.press(Offset(10f, 10f)) // The keys go to the canvas once it was clicked.
			preview.release(Offset(10f, 10f))
			preview.clicks.clear()
			if (space) preview.key(Key.Spacebar)
			preview.press(Offset(100f, 100f), button)
			// The way within the slop of a click counts too.
			for (step in 1..30) preview.move(Offset(100f + 2f * step, 100f - step))
			assertNull(preview.hover, name)
			preview.release(Offset(160f, 70f), button)
			assertNear(Offset(260f, 120f), preview.viewport.toCanvas(100f, 50f), name)
			assertEquals(1.9f, preview.viewport.scale, name)
			assertEquals(emptyList(), preview.clicks, name)

			// It lasts no longer than the button is held.
			preview.move(Offset(50f, 50f))
			assertEquals(Offset(50f, 50f), preview.hover, name)
			assertNear(Offset(260f, 120f), preview.viewport.toCanvas(100f, 50f), name)
		}
	}

	@Test fun onlyAPressThatStaysInPlaceIsAClick() = onEdt {
		Preview().use { preview ->
			preview.press(Offset(100f, 100f))
			preview.move(Offset(102f, 102f))
			preview.release(Offset(102f, 102f))
			assertEquals(listOf(Offset(102f, 102f)), preview.clicks)
			assertTrue(preview.camera.atOverview)

			// A drag that comes back was still a drag.
			preview.press(Offset(100f, 100f))
			preview.move(Offset(140f, 100f))
			preview.move(Offset(100f, 100f))
			preview.release(Offset(100f, 100f))
			assertEquals(1, preview.clicks.size)
			assertNear(Offset(200f, 150f), preview.viewport.toCanvas(100f, 50f))

			// As is one that leaves the canvas at once.
			preview.press(Offset(398f, 100f))
			preview.move(Offset(450f, 100f))
			assertNull(preview.hover)
			preview.move(Offset(460f, 100f))
			preview.release(Offset(460f, 100f))
			assertEquals(1, preview.clicks.size)
			assertNear(Offset(262f, 150f), preview.viewport.toCanvas(100f, 50f))

			preview.press(Offset(100f, 100f), PointerButton.Secondary)
			preview.release(Offset(100f, 100f), PointerButton.Secondary)
			assertEquals(1, preview.clicks.size, "The right button picks nothing")
		}
	}

	@Test fun artworkOfAnotherSizeIsFittedAgainButLeavesAMovedViewAlone() = onEdt {
		Preview().use { preview ->
			// As another alpha threshold in the Mesh step counts more or fewer pixels in.
			preview.artwork = Bounds(-20f, -10f, 220f, 110f)
			preview.frames()
			assertEquals(380f / 240f, preview.viewport.scale, 1e-3f)
			preview.wheel(Offset(120f, 90f), -2f)
			val moved = preview.viewport
			preview.artwork = Bounds(-40f, -10f, 200f, 120f)
			preview.frames()
			assertEquals(moved, preview.viewport)
		}
	}

	@Test fun aResizedCanvasKeepsWhatIsFramedFittedAndAMovedViewWhereItIs() = onEdt {
		Preview().use { preview ->
			preview.size = DpSize(220.dp, 300.dp)
			preview.frames()
			assertEquals(1f, preview.viewport.scale)
			assertNear(Offset(110f, 150f), preview.viewport.toCanvas(100f, 50f))

			preview.camera.frame(Bounds(0f, 40f, 50f, 100f))
			preview.frames()
			preview.size = DpSize(400.dp, 300.dp)
			preview.frames()
			assertEquals(280f / 120f, preview.viewport.scale, 1e-3f)

			preview.press(Offset(100f, 100f))
			preview.move(Offset(150f, 100f))
			preview.release(Offset(150f, 100f))
			val center = preview.viewport.toImage(Offset(200f, 150f))
			preview.size = DpSize(300.dp, 300.dp)
			preview.frames()
			assertNear(Offset(150f, 150f), preview.viewport.toCanvas(center.x, center.y))
			assertEquals(280f / 120f, preview.viewport.scale, 1e-3f)
		}
	}

	@Test fun canvasShortcutsGoToTheStep() = onEdt {
		Preview().use { preview ->
			preview.press(Offset(100f, 100f))
			preview.release(Offset(100f, 100f))
			for (key in listOf(Key.F, Key.MoveHome, Key.Escape, Key.Spacebar)) {
				preview.key(key)
				preview.key(key, KeyEventType.KeyUp)
			}
			assertEquals(listOf(ShortcutAction.FRAME_VIEW, ShortcutAction.RESET_CAMERA, ShortcutAction.CANCEL), preview.commands)
		}
	}
}
