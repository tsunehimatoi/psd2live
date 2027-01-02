/** Verifies PSD guide camera framing, panning, zooming, input handling, and shortcut dispatch. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.document.Bounds
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.parseKeyBinding
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PsdGuideCameraTest {
	/**
	 * Shows an image of 200 by 100 on a canvas of 400 by 300 in the top left corner of a larger scene, with a control of
	 * a bar at (20, 20) over it. A frame takes [step]; by default every animation ends between two of them.
	 */
	@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
	private class Preview(framed: Bounds? = null, keymap: Keymap = Keymap.DEFAULT, private val step: Long = 1_000_000_000) : AutoCloseable {
		lateinit var camera: GuideCamera
		val clicks = mutableListOf<Offset>()
		val commands = mutableListOf<ShortcutAction>()
		var hover: Offset? = null
		var moves = 0
		var barClicks = 0
		var size by mutableStateOf(DpSize(400.dp, 300.dp))
		var artwork by mutableStateOf(Bounds(0f, 0f, 200f, 100f))
		var windowFocused by mutableStateOf(true)
		val elsewhere = FocusRequester()
		private val window = object : WindowInfo {
			override val isWindowFocused get() = windowFocused
		}
		private var time = 0L
		private val scene = ImageComposeScene(600, 600, density = Density(1f)) {
			camera = rememberGuideCamera(artwork, GuideFraming(inset = 10.dp, margin = 0.5f, maxZoom = 8f), framed)
			val focus = remember { FocusRequester() }
			CompositionLocalProvider(LocalWindowInfo provides window) {
				Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopStart) {
					Box(
						Modifier.requiredSize(size).guideCanvasInput(
							camera = camera,
							keymap = keymap,
							overTarget = false,
							onHover = { hover = it },
							onClick = { clicks += it },
							onCommand = { commands += it; true },
							onMoved = { moves++ },
							focus = focus,
						),
					)
					Column(Modifier.returnsFocusTo(focus)) { Box(Modifier.size(40.dp).clickable { barClicks++ }) }
					Box(Modifier.align(Alignment.BottomEnd).size(40.dp).focusRequester(elsewhere).focusable())
				}
			}
		}
		val viewport get() = assertNotNull(camera.viewport)

		init { frames() }

		/** By default enough frames for a glide to end. */
		fun frames(count: Int = 4) = repeat(count) {
			Snapshot.sendApplyNotifications()
			time += step
			scene.render(time).close()
		}

		fun move(to: Offset) = scene.sendPointerEvent(PointerEventType.Move, to)

		fun press(at: Offset, button: PointerButton = PointerButton.Primary, ctrl: Boolean = false, alt: Boolean = false) {
			move(at)
			scene.sendPointerEvent(PointerEventType.Press, at, button = button,
				keyboardModifiers = PointerKeyboardModifiers(isCtrlPressed = ctrl, isAltPressed = alt))
		}

		fun release(at: Offset, button: PointerButton = PointerButton.Primary) =
			scene.sendPointerEvent(PointerEventType.Release, at, button = button)

		fun click(at: Offset) { press(at); release(at) }

		fun wheel(at: Offset, notches: Float, alt: Boolean = false) {
			move(at)
			scene.sendPointerEvent(PointerEventType.Scroll, at, scrollDelta = Offset(0f, notches),
				keyboardModifiers = PointerKeyboardModifiers(isAltPressed = alt))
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

			// 50 by 60 with half the longer side around it on every side takes 110 by 120.
			preview.camera.frame(Bounds(0f, 40f, 50f, 100f))
			preview.frames()
			assertEquals(280f / 120f, preview.viewport.scale, 1e-3f)
			assertNear(Offset(200f, 150f), preview.viewport.toCanvas(25f, 70f))

			// A speck would fill the canvas were it not for the limit.
			preview.camera.frame(Bounds(10f, 10f, 11f, 11f))
			preview.frames()
			assertEquals(280f / 45f, preview.viewport.scale, 1e-3f)

			// Framing goes no farther away than the overview, and no closer than its limit.
			preview.camera.frame(Bounds(-200f, -100f, 400f, 200f))
			preview.frames()
			assertEquals(1.9f, preview.viewport.scale, 1e-3f)
			preview.artwork = Bounds(0f, 0f, 1000f, 800f)
			preview.camera.frame(Bounds(10f, 10f, 11f, 11f))
			preview.frames()
			assertEquals(8f * 280f / 800f, preview.viewport.scale, 1e-3f)
			preview.artwork = Bounds(0f, 0f, 200f, 100f)

			preview.camera.frame(null)
			preview.frames()
			assertEquals(1.9f, preview.viewport.scale, 1e-3f)
			assertNear(Offset(200f, 150f), preview.viewport.toCanvas(100f, 50f))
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
			preview.move(Offset(280f, 90f)) // It ends with the button.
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
			preview.click(Offset(50f, 50f)) // The keys go to the canvas once it was clicked.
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
			assertEquals(0, preview.moves)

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
			// Nobody zoomed, whatever framing would come to on this canvas.
			assertEquals(1f, preview.camera.zoomSinceFramed, 1e-3f)
		}
	}

	@Test fun theWheelComesBackNotchByNotchFromBeyondTheLimits() = onEdt {
		for (direction in listOf(-1f, 1f)) Preview().use { preview ->
			val at = Offset(100f, 100f)
			repeat(40) { preview.wheel(at, direction) }
			val limit = preview.viewport.scale
			assertEquals(1.9f * if (direction < 0) 64f else 0.05f, limit, 1e-3f * limit)

			// The same scale is above the upper limit on a smaller canvas, and below the lower one on a larger one.
			preview.size = if (direction < 0) DpSize(210.dp, 160.dp) else DpSize(600.dp, 560.dp)
			preview.frames()
			assertEquals(limit, preview.viewport.scale)
			preview.wheel(at, direction)
			assertEquals(limit, preview.viewport.scale, 1e-3f * limit)
			preview.wheel(at, -direction)
			assertEquals(limit * 1.15f.pow(direction), preview.viewport.scale, 1e-3f * limit)
		}
	}

	@Test fun whatIsFramedIsFollowedUntilTheViewIsMoved() = onEdt {
		Preview(framed = Bounds(0f, 40f, 50f, 100f)).use { preview ->
			preview.camera.follow(Bounds(100f, 0f, 120f, 60f))
			preview.frames()
			assertNear(Offset(200f, 150f), preview.viewport.toCanvas(110f, 30f))
			preview.wheel(Offset(120f, 90f), -1f)
			val moved = preview.viewport
			preview.camera.follow(Bounds(0f, 40f, 50f, 100f))
			preview.frames()
			assertEquals(moved, preview.viewport)
		}
	}

	@Test fun framingGlidesUntilSomethingElseMovesTheView() = onEdt {
		val target = Bounds(0f, 40f, 50f, 100f)
		Preview(step = 16_000_000).use { preview ->
			preview.camera.frame(target)
			preview.frames(4)
			assertTrue(preview.viewport.scale > 1.9f && preview.viewport.scale < 2.3f, "On the way: ${preview.viewport}")
			preview.wheel(Offset(120f, 90f), -1f)
			val moved = preview.viewport
			preview.frames(30)
			assertEquals(moved, preview.viewport)

			preview.camera.frame(target)
			preview.frames(4)
			preview.size = DpSize(220.dp, 300.dp)
			preview.frames(1)
			val fitted = preview.viewport
			assertNear(Offset(110f, 150f), fitted.toCanvas(25f, 70f))
			preview.frames(30)
			assertEquals(fitted, preview.viewport)
		}
	}

	@Test fun anotherButtonLeavesADragAlone() = onEdt {
		for ((held, other) in listOf(
			PointerButton.Tertiary to PointerButton.Primary,
			PointerButton.Primary to PointerButton.Tertiary,
			PointerButton.Primary to PointerButton.Secondary,
		)) Preview().use { preview ->
			preview.press(Offset(100f, 100f), held)
			preview.move(Offset(130f, 100f))
			preview.press(Offset(130f, 100f), other)
			preview.move(Offset(140f, 100f))
			preview.release(Offset(140f, 100f), other)
			preview.move(Offset(180f, 100f))
			preview.release(Offset(180f, 100f), held)
			assertNear(Offset(280f, 150f), preview.viewport.toCanvas(100f, 50f), "$held with $other")
			assertEquals(emptyList(), preview.clicks)
			preview.click(Offset(100f, 100f))
			assertEquals(1, preview.clicks.size)
		}
	}

	@Test fun spaceMovesTheViewOnlyWhileItIsHeld() = onEdt {
		val at = Offset(100f, 100f)
		val lettingGo = listOf<Pair<String, (Preview) -> Unit>>(
			"on the canvas" to { it.key(Key.Spacebar, KeyEventType.KeyUp) },
			"in another control" to { it.elsewhere.requestFocus(); it.key(Key.Spacebar, KeyEventType.KeyUp) },
			"in another window" to { it.windowFocused = false; it.frames(); it.windowFocused = true },
		)
		for ((where, letGo) in lettingGo) Preview().use { preview ->
			preview.click(at)
			preview.clicks.clear()
			preview.key(Key.Spacebar)
			preview.click(at)
			assertEquals(emptyList(), preview.clicks, "A press with Space held picks nothing")
			letGo(preview)
			preview.frames()
			preview.click(at)
			assertEquals(listOf(at), preview.clicks, "Space was let go $where")
		}
	}

	@Test fun aClickOnTheBarLeavesTheKeysToTheCanvas() = onEdt {
		Preview().use { preview ->
			preview.click(Offset(100f, 100f))
			preview.click(Offset(20f, 20f))
			assertEquals(1, preview.barClicks)
			assertEquals(1, preview.clicks.size)
			preview.key(Key.F)
			assertEquals(listOf(ShortcutAction.FRAME_VIEW), preview.commands)
		}
	}

	@Test fun reboundShortcutsWorkOnTheMouse() = onEdt {
		fun binding(text: String) = listOf(assertNotNull(parseKeyBinding(text)))
		val keymap = Keymap.DEFAULT
			.with(ShortcutAction.PAN_VIEW, binding("Ctrl+MouseLeft"))
			.with(ShortcutAction.FRAME_VIEW, binding("MouseBack"))
			.with(ShortcutAction.RESET_CAMERA, binding("Alt+WheelUp"))
		Preview(keymap = keymap).use { preview ->
			val at = Offset(100f, 100f)
			preview.press(at, ctrl = true)
			preview.move(Offset(101f, 100f)) // Less than a click may slip, but the gesture has no click to tell from.
			preview.release(Offset(101f, 100f))
			assertNear(Offset(201f, 150f), preview.viewport.toCanvas(100f, 50f))
			val view = preview.viewport
			preview.press(at, PointerButton.Back)
			preview.release(at, PointerButton.Back)
			preview.wheel(at, -1f, alt = true)
			assertEquals(listOf(ShortcutAction.FRAME_VIEW, ShortcutAction.RESET_CAMERA), preview.commands)
			assertEquals(view, preview.viewport)
			assertEquals(emptyList(), preview.clicks)
		}
	}

	@Test fun stationaryMovesAfterClickDragOrLayoutDoNotResurrectHover() = onEdt {
		Preview().use { preview ->
			// 1. Hover -> click clears hover; stationary moves and layout resize keep it null; real move restores it.
			preview.move(Offset(80f, 80f))
			preview.move(Offset(120f, 90f))
			assertEquals(Offset(120f, 90f), preview.hover)
			preview.click(Offset(120f, 90f))
			assertEquals(listOf(Offset(120f, 90f)), preview.clicks)
			assertNull(preview.hover)
			preview.move(Offset(120f, 90f))
			preview.move(Offset(120f, 90f))
			preview.size = DpSize(360.dp, 280.dp)
			preview.frames()
			assertNull(preview.hover)
			preview.move(Offset(140f, 90f))
			assertEquals(Offset(140f, 90f), preview.hover)

			// 2. After a drag, stationary moves at the release point do not resurrect hover until the pointer moves.
			preview.press(Offset(140f, 90f))
			preview.move(Offset(190f, 90f))
			preview.release(Offset(190f, 90f))
			assertNull(preview.hover)
			preview.move(Offset(190f, 90f))
			preview.move(Offset(190f, 90f))
			assertNull(preview.hover)
			preview.move(Offset(195f, 95f))
			assertEquals(Offset(195f, 95f), preview.hover)

			// 3. Clicking the overlapping bar, then entering the canvas without moving, keeps hover null until real movement.
			preview.click(Offset(20f, 20f))
			assertEquals(1, preview.barClicks)
			preview.move(Offset(100f, 100f))
			assertNull(preview.hover)
			preview.move(Offset(100f, 100f))
			assertNull(preview.hover)
			preview.move(Offset(110f, 100f))
			assertEquals(Offset(110f, 100f), preview.hover)
		}
	}

	@Test fun canvasShortcutsGoToTheStep() = onEdt {
		Preview().use { preview ->
			preview.click(Offset(100f, 100f))
			for (key in listOf(Key.F, Key.MoveHome, Key.Escape, Key.Spacebar)) {
				preview.key(key)
				preview.key(key, KeyEventType.KeyUp)
			}
			assertEquals(listOf(ShortcutAction.FRAME_VIEW, ShortcutAction.RESET_CAMERA, ShortcutAction.CANCEL), preview.commands)
		}
	}
}
