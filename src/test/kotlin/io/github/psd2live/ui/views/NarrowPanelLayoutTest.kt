package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.theme.ToolColors
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Panels dragged narrow keep every toolbar control in view, at every display scale. */
class NarrowPanelLayoutTest {
	/** Windows display scales, and what the UI scale makes of them. */
	private val scales = listOf(1f, 1.15f, 1.25f, 1.4375f, 1.5f, 1.75f, 2f, 2.25f)

	private fun rows(widths: List<Int>, maxWidth: Int, separators: Set<Int> = emptySet()) =
		panelToolbarRows(widths.indices.toList(), widths.toIntArray(), { it in separators }, gap = 3, maxWidth = maxWidth)

	@Test fun controlsThatFitStayOnOneRow() {
		assertEquals(listOf(listOf(0, 1, 2)), rows(listOf(22, 22, 22), maxWidth = 72))
		assertEquals(listOf(listOf(0, 1), listOf(2)), rows(listOf(22, 22, 22), maxWidth = 71))
	}

	@Test fun aSeparatorNeverOpensOrClosesARow() {
		assertEquals(listOf(listOf(0, 1, 2)), rows(listOf(22, 5, 22), maxWidth = 55, separators = setOf(1)))
		assertEquals(listOf(listOf(0), listOf(2)), rows(listOf(22, 5, 22), maxWidth = 54, separators = setOf(1)))
		assertEquals(listOf(listOf(1)), rows(listOf(5, 22, 5), maxWidth = 100, separators = setOf(0, 2)))
		// Nor with only a spacer after it, and before one it keeps its place.
		assertEquals(listOf(listOf(0, 2)), rows(listOf(22, 5, 0), maxWidth = 100, separators = setOf(1)))
		assertEquals(listOf(listOf(0, 1, 2, 3)), rows(listOf(22, 5, 0, 22), maxWidth = 100, separators = setOf(1)))
	}

	@Test fun aSpacerStaysOnTheRowItFollows() {
		// The spacer has no width of its own, so it must not push the next row's controls off its left edge.
		assertEquals(listOf(listOf(0, 1, 2), listOf(3)), rows(listOf(22, 22, 0, 22), maxWidth = 48))
	}

	/** A toolbar in a scene whose width changes from frame to frame. */
	@OptIn(ExperimentalComposeUiApi::class)
	private class Bar(val scale: Float, widest: Int, content: @Composable (Bar) -> Unit) : AutoCloseable {
		var width by mutableIntStateOf(0)
		var height = 0
		val controls = mutableMapOf<Int, Rect>()
		var clicks = 0
		private var time = 0L
		val scene = ImageComposeScene(widest, 400, density = Density(scale)) {
			CompactToolTheme(colors = ToolColors.Dark, uiScale = 1f, fontScale = 1f) {
				Box(Modifier.layout { measurable, _ ->
					val placeable = measurable.measure(Constraints(maxWidth = width))
					layout(placeable.width, placeable.height) { placeable.place(0, 0) }
				}.onSizeChanged { height = it.height }) { content(this@Bar) }
			}
		}

		/** The number of rows of controls after the next frame, [width] pixels wide and [ms] later. */
		fun rowsAt(width: Int, ms: Int = 16): Int {
			this.width = width
			Snapshot.sendApplyNotifications()
			time += ms * 1_000_000L
			scene.render(time).close()
			Snapshot.sendApplyNotifications()
			// Rows and the gaps between them, inside 3dp of padding and above the divider.
			return with(Density(scale)) {
				val gap = 3.dp.roundToPx()
				((height - 2 * gap - 1.dp.toPx() + gap) / (22.dp.roundToPx() + gap)).roundToInt()
			}
		}

		fun click(at: Offset) {
			for (type in listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release)) {
				scene.sendPointerEvent(type, at, buttons = PointerButtons(isPrimaryPressed = type == PointerEventType.Press),
					button = if (type == PointerEventType.Move) null else PointerButton.Primary)
				rowsAt(width)
			}
		}

		override fun close() = scene.close()
	}

	@OptIn(ExperimentalComposeUiApi::class)
	private fun <T> ImageComposeScene.use(block: (ImageComposeScene) -> T): T = try { block(this) } finally { close() }

	private val labels = listOf("New parameter", "New folder", "Related only")

	/** The controls of the parameters panel's toolbar: three labelled buttons, six icons, two separators and a spacer. */
	@Composable private fun ParametersLikeBar(bar: Bar, query: String = "", searches: Boolean = true, onQuery: (String) -> Unit = {}) {
		PanelToolbar(labels = labels, search = if (searches) PanelSearch(query, onQuery, "Search") else null) { labelsShown ->
			for (index in 0 until 9) {
				if (index == 3) Spacer(Modifier.weight(1f))
				if (index == 2 || index == 5) PanelToolbarSeparator()
				Box(Modifier.onGloballyPositioned { bar.controls[index] = it.boundsInRoot() }) {
					if (index < 3) PanelToolButton(labels[index], index < labelsShown, onClick = {}, enabled = true, tooltip = "") {}
					else PanelIconButton(onClick = { bar.clicks++ }, tooltip = "") {}
				}
			}
		}
	}

	/**
	 * The width in pixels of the parameters panel's toolbar on one row, its padding included: the folded search and six
	 * more icons, three buttons without their labels, two separators and a spacer. Every size rounds by itself.
	 */
	private fun oneRow(scale: Float): Int = with(Density(scale)) {
		val icon = 22.dp.roundToPx()
		val button = maxOf(icon, 12.dp.roundToPx() + 2 * 5.dp.roundToPx())
		val separator = 1.dp.roundToPx() + 2 * 2.dp.roundToPx()
		2 * 4.dp.roundToPx() + 7 * icon + 3 * button + 2 * separator + 12 * 3.dp.roundToPx()
	}

	/** Checks that every control of [bar] shows whole and by itself. */
	private fun assertAllShow(bar: Bar, count: Int, message: String) {
		assertEquals((0 until count).toSet(), bar.controls.keys, message)
		val rects = bar.controls.values.toList()
		for (rect in rects) assertTrue(rect.width > 0f && rect.left >= 0f && rect.right <= bar.width && rect.bottom <= bar.height, "$message: $rect")
		for (a in rects.indices) for (b in a + 1 until rects.size) assertTrue(!rects[a].overlaps(rects[b]), "$message: ${rects[a]} over ${rects[b]}")
	}

	@Test fun everyToolbarControlShowsAtAnyWidth() = onEdt {
		for (scale in scales) for (query in listOf("", "angle")) Bar(scale, 1200) { ParametersLikeBar(it, query) }.use { bar ->
			for (dp in 560 downTo 60 step 20) {
				repeat(2) { bar.rowsAt((dp * scale).toInt()) }
				assertAllShow(bar, 9, "$dp dp at $scale, query '$query'")
			}
		}
	}

	@Test fun resizingWrapsOnlyOnceTheControlsNoLongerFit() = onEdt {
		for (scale in scales) for (step in if (scale in listOf(1f, 1.25f, 1.5f)) listOf(1, 23) else listOf(7)) Bar(scale, 1400) { ParametersLikeBar(it) }.use { bar ->
			val narrowing = ((640 * scale).toInt() downTo (180 * scale).toInt() step step).toList()
			for (width in narrowing + narrowing.reversed())
				assertEquals(if (width >= oneRow(scale)) 1 else 2, bar.rowsAt(width), "$width px at $scale in steps of $step")
		}
	}

	@Test fun aToolbarComesToRestAtEveryWidth() = onEdt {
		// Rounding must not let a label change what the controls beside it measure: the field and the labels would take turns.
		for (scale in listOf(1.25f, 1.4375f)) Bar(scale, 1400) { ParametersLikeBar(it) }.use { bar ->
			for (width in (300 * scale).toInt()..(560 * scale).toInt()) {
				repeat(6) { bar.rowsAt(width, ms = 400) }
				val rest = bar.controls.toMap()
				repeat(4) {
					bar.rowsAt(width, ms = 400)
					assertEquals(rest, bar.controls.toMap(), "$width px at $scale")
				}
			}
		}
	}

	@Test fun textAndManySeparatorsCountAsMeasured() = onEdt {
		// The hierarchy names its canvas in the toolbar, and the history has three separators.
		for (scale in scales) Bar(scale, 1200) {
			PanelToolbar(labels = labels, search = PanelSearch("", {}, "Search")) { labelsShown ->
				Spacer(Modifier.weight(1f))
				PanelToolbarText("Canvas 1 · Edit")
				for (index in 0 until 6) {
					if (index % 2 == 1) PanelToolbarSeparator()
					PanelToolButton(labels.getOrElse(index) { "" }, index < labelsShown, onClick = {}, enabled = true, tooltip = "") {}
				}
			}
		}.use { bar ->
			val rows = ((180 * scale).toInt()..(600 * scale).toInt()).map(bar::rowsAt)
			assertEquals(rows.sortedDescending(), rows, "widening at $scale")
			assertEquals(1, rows.last())
		}
	}

	@Test fun theFirstFrameIsLaidOutLikeTheNext() = onEdt {
		for (scale in scales) for (dp in listOf(200, 290, 360, 420)) Bar(scale, 1200) { ParametersLikeBar(it) }.use { bar ->
			val width = (dp * scale).toInt()
			val rows = bar.rowsAt(width)
			assertAllShow(bar, 9, "first frame, $dp dp at $scale")
			// The labels join a frame later and move only what is left of the spacer.
			val right = (3 until 9).map { bar.controls.getValue(it) }
			repeat(20) { assertEquals(rows, bar.rowsAt(width), "$dp dp at $scale") }
			assertEquals(right, (3 until 9).map { bar.controls.getValue(it) }, "$dp dp at $scale")
		}
	}

	@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
	@Test fun typingGoesOnWhileThePanelCrossesTheFold() = onEdt {
		// The second letter goes in after the first is deleted in the folded toolbar.
		var query by mutableStateOf("")
		val source = javax.swing.JPanel()
		Bar(1f, 600) { ParametersLikeBar(it, query) { typed -> query = typed } }.use { bar ->
			fun type(letter: Char) {
				val typed = java.awt.event.KeyEvent(source, java.awt.event.KeyEvent.KEY_TYPED, 0L, 0, java.awt.event.KeyEvent.VK_UNDEFINED, letter)
				bar.scene.sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = letter.code, nativeEvent = typed))
				repeat(3) { bar.rowsAt(bar.width) }
			}
			fun press(key: Key) {
				bar.scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
				bar.scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
				repeat(3) { bar.rowsAt(bar.width) }
			}
			repeat(3) { bar.rowsAt(440) }
			bar.click(Offset(60f, 14f))
			type('a')
			for (width in 440 downTo 300 step 10) bar.rowsAt(width)
			assertEquals(2, bar.rowsAt(300), "the search takes a row above the controls")
			press(Key.Backspace)
			assertEquals("", query)
			type('b')
			for (width in 300..440 step 10) bar.rowsAt(width)
			type('c')
			assertEquals("bc", query)
			// Escape empties it and lets the narrow toolbar fold it away.
			for (width in 440 downTo 300 step 10) bar.rowsAt(width)
			press(Key.Escape)
			assertEquals("", query)
			assertEquals(1, bar.rowsAt(300))
			// In a wide toolbar Escape leaves the field focused; what is typed next counts as before.
			repeat(3) { bar.rowsAt(440) }
			bar.click(Offset(60f, 14f))
			type('d')
			press(Key.Escape)
			type('e')
			for (width in 440 downTo 300 step 10) bar.rowsAt(width)
			press(Key.Backspace)
			type('f')
			assertEquals("f", query)
		}
	}

	@Test fun aSearchInUseKeepsItsRowUntilItIsClosed() = onEdt {
		Bar(1f, 600) { ParametersLikeBar(it) }.use { bar ->
			repeat(3) { bar.rowsAt(440) }
			bar.click(Offset(60f, 14f))
			for (width in 440 downTo 300 step 10) bar.rowsAt(width)
			assertEquals(2, bar.rowsAt(300))
			// The click takes the focus. Were the empty field to fold away on the press, the button would move from under it.
			bar.click(bar.controls.getValue(8).center)
			assertEquals(1, bar.clicks)
			assertEquals(2, bar.rowsAt(300))
		}
	}

	@Test fun aSearchTakenAwayInUseComesBackFolded() = onEdt {
		// As the log's is while the log is collapsed.
		var searches by mutableStateOf(true)
		Bar(1f, 600) { ParametersLikeBar(it, searches = searches) }.use { bar ->
			repeat(3) { bar.rowsAt(440) }
			bar.click(Offset(60f, 14f))
			searches = false
			for (width in 440 downTo 300 step 10) bar.rowsAt(width)
			searches = true
			repeat(3) { bar.rowsAt(300) }
			assertEquals(1, bar.rowsAt(300))
		}
	}
}
