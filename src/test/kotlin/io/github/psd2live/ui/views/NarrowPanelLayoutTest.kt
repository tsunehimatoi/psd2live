/** Verifies narrow panel toolbar wrapping, parameter track widths, and dock minimum sizing across display scales. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.render.FrameInputBatcher
import io.github.psd2live.rig.edit.materializedParameterTree
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.WorkspacePreset
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.ToolColors
import kotlinx.coroutines.runBlocking
import java.awt.GraphicsEnvironment
import javax.swing.JWindow
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.skia.Bitmap
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Tag

@Tag("integration")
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

	@Test fun theNameColumnGivesWayBeforeTheTrack() {
		val column = ParameterNameColumn(width = 96.dp, min = 24.dp)
		assertEquals(96.dp, column.widthIn(400.dp))
		// 15dp before the name, 81dp of controls after the track and 48dp of track leave the rest to the name.
		assertEquals(56.dp, column.widthIn(200.dp))
		assertEquals(24.dp, column.widthIn(60.dp))
	}

	@OptIn(ExperimentalComposeUiApi::class)
	@Test fun namesOfEveryDepthEndInOneLineAndLeaveTheTrackItsWidth() = onEdt {
		// The last row is a repeating parameter's, whose ring button takes 13dp of the column.
		val indents = listOf(0, 8, 16, 16 + 13)
		for (scale in scales) for (width in listOf(420, 260, 200, 184)) {
			val density = Density(scale)
			val column = ParameterNameColumn(width = 96.dp, min = 40.dp)
			val ends = mutableMapOf<Int, Float>()
			val tracks = mutableMapOf<Int, Float>()
			ImageComposeScene((width * scale).toInt(), 40, density = density) {
				indents.forEachIndexed { row, indent ->
					Row(Modifier.padding(start = (2 + indent).dp)) {
						Spacer(Modifier.width(13.dp))
						Box(Modifier.parameterNameWidth(column, indent = indent.dp).height(4.dp).onGloballyPositioned { ends[row] = it.boundsInRoot().right })
						Spacer(Modifier.width(7.dp))
						Box(Modifier.weight(1f).size(4.dp).onGloballyPositioned { tracks[row] = it.boundsInRoot().width })
						Spacer(Modifier.width(74.dp))
					}
				}
			}.use { it.render().close() }
			val expected = with(density) { (15.dp + column.widthIn((width * scale).toInt().toDp())).toPx() }
			for (row in indents.indices) {
				assertTrue(abs(ends.getValue(row) - expected) <= 2f, "row $row ends at ${ends[row]}, not $expected, $width dp at $scale")
				assertTrue(tracks.getValue(row) >= with(density) { 48.dp.toPx() } - 3f, "row $row has a track of ${tracks[row]}, $width dp at $scale")
			}
		}
	}

	/** A generated head, its parameters in one level of folders. */
	private val head by lazy { runBlocking { WorkspacePreviewBuilder().build(Characters.head(false)) } }

	/** Runs [block] with a view model showing the [head]. */
	private fun withHead(block: (PSD2LiveViewModel) -> Unit) {
		val model = head
		onEdt { PSD2LiveViewModel().use { viewModel ->
			viewModel.setStateForTest(viewModel.state.value.copy(analysis = model.analysis, previewModel = model))
			block(viewModel)
		} }
	}

	@OptIn(ExperimentalComposeUiApi::class)
	private class Panel(width: Int, height: Int, scale: Float, viewModel: PSD2LiveViewModel, content: @Composable (PSD2LiveState) -> Unit) : AutoCloseable {
		private var time = 0L
		private val scene = ImageComposeScene(width, height, density = Density(scale)) {
			CompactToolTheme(colors = ToolColors.Dark, uiScale = 1f, fontScale = 1f) {
				val state by viewModel.state.collectAsState()
				content(state)
			}
		}

		fun frames(count: Int = 4) = repeat(count) {
			// Drags are gathered up for the next frame of the window, which there is none of here.
			FrameInputBatcher.flushAll()
			Snapshot.sendApplyNotifications()
			time += 16_000_000L
			scene.render(time).close()
		}

		/** Where the items described by [text] are, whole, also where they are cut off. */
		fun find(text: String): List<Rect> {
			fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
			return scene.semanticsOwners.flatMap { all(it.unmergedRootSemanticsNode) }
				.filter { node -> node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(text) } }
				.map { Rect(it.positionInRoot, it.size.toSize()) }
		}

		/** Drags from [from] by each of [moves] in turn. */
		fun drag(from: Offset, vararg moves: Float) {
			fun send(type: PointerEventType, at: Offset, down: Boolean) {
				scene.sendPointerEvent(type, at, buttons = PointerButtons(isPrimaryPressed = down),
					button = if (type == PointerEventType.Move) null else PointerButton.Primary)
				frames(2)
			}
			send(PointerEventType.Move, from - Offset(30f, 0f), false)
			send(PointerEventType.Move, from, false)
			send(PointerEventType.Press, from, true)
			var at = from
			for (move in moves) for (step in 1..10) {
				at += Offset(move / 10, 0f)
				send(PointerEventType.Move, at, true)
			}
			send(PointerEventType.Release, at, false)
		}

		override fun close() = scene.close()
	}

	@Test fun theRowsOfTheRealPanelKeepTheirTracks() = withHead { viewModel ->
		val parameter = viewModel.state.value.previewModel!!.rig.puppet.parameters.first { it.name == "Angle Z" }
		for (scale in listOf(1f, 1.25f, 1.5f)) for (dp in listOf(182, 230, 420)) {
			val width = (dp * scale).toInt()
			Panel(width, 900, scale, viewModel) { ParametersListView(it, viewModel) }.use { panel ->
				panel.frames()
				val name = panel.find(parameter.name + " — ").single()
				val value = panel.find(parameter.name + " (" + parameter.id.raw + ")").single()
				with(Density(scale)) {
					assertTrue(value.left - name.right >= (7.dp + 48.dp).toPx() - 3f, "track between $name and $value, $dp dp at $scale")
					assertTrue(value.right <= width - 36.dp.toPx() + 3f, "$value leaves room for the reset, $dp dp at $scale")
					assertTrue(dp < 420 || abs(name.right - (15 + 96).dp.toPx()) <= 3f, "a wide panel shows the set width, not $name")
				}
			}
		}
	}

	@Test fun draggingTheNamesAgainstTheLimitKeepsTheirSetWidth() = withHead { viewModel ->
		val before = AppSettings.parameterNameWidth
		try {
			for ((moves, expected) in listOf(floatArrayOf(40f) to 150f, floatArrayOf(-10f, 60f) to 150f, floatArrayOf(-20f) to 60f)) {
				AppSettings.parameterNameWidth = 150f
				// 230dp leave the names 80 of their 150.
				Panel(230, 900, 1f, viewModel) { ParametersListView(it, viewModel) }.use { panel ->
					panel.frames()
					val name = panel.find("Angle Z — ").single()
					panel.drag(Offset(15f + 80f + 3.5f, name.center.y), *moves)
				}
				assertEquals(expected, AppSettings.parameterNameWidth, 1.5f, "moves ${moves.toList()}")
			}
		} finally {
			AppSettings.parameterNameWidth = before
		}
	}

	private val gap = 4f
	private val parametersMin = parametersPanelMinWidth(0).value
	private fun minWidth(module: String) = if (module == "parameters") parametersMin else null
	private fun leaf(vararg modules: String) = DockNode(id = modules.first(), modules = modules.toList())
	private fun split(id: String, horizontal: Boolean, first: DockNode, second: DockNode, ratio: Float = .5f) =
		DockNode(id = id, horizontal = horizontal, ratio = ratio, first = first, second = second)

	/** The width of the pane holding [module] in a dock [width] wide, or null without one. */
	private fun paneWidth(node: DockNode, module: String, width: Float, gap: Float = this.gap): Float? {
		val first = node.first ?: return width.takeIf { module in node.modules }
		val second = node.second!!
		if (!node.horizontal) return paneWidth(first, module, width, gap) ?: paneWidth(second, module, width, gap)
		val left = (width - gap) * node.ratio
		return paneWidth(first, module, left, gap) ?: paneWidth(second, module, width - gap - left, gap)
	}

	/** The width of the pane holding [module] after dragging [movements] in a 1004px wide workspace. */
	private fun widthAfter(root: DockNode, module: String, vararg movements: Pair<String, Float>): Float =
		paneWidth(resizedDividers(root, root, mapOf(*movements), 1004f, 600f, gap, ::minWidth)!!, module, 1004f)!!

	private fun assertWidth(expected: Float, actual: Float) = assertTrue(abs(expected - actual) < .5f, "expected $expected, was $actual")

	@Test fun theMinimumLeavesATrackAtEveryFolderDepth() {
		for (depth in 0..6) {
			val rows = parametersPanelMinWidth(depth) - 6.dp
			val names = ParameterNameColumn(width = 96.dp, min = (24 + 8 * depth).dp).widthIn(rows)
			assertEquals(48.dp, rows - 15.dp - names - 81.dp, "depth $depth")
		}
	}

	@Test fun foldersCountWhereTheyHoldParameters() {
		fun group(id: String, vararg children: ParameterNode) = ParameterNode.Group(ParameterGroupId(id), id, true, children.toList())
		val puppet = head.rig.puppet
		val parameter = ParameterNode.Param(puppet.parameters.first().id)
		fun depthOf(vararg tree: ParameterNode) = parameterFolderDepth(puppet.copy(parameterTree = tree.toList()))
		assertEquals(0, parameterFolderDepth(null))
		assertEquals(2, depthOf(group("A", group("B", parameter)), parameter))
		assertEquals(1, depthOf(group("A", parameter, group("B", group("C")))))
	}

	@Test fun theDockStopsAtTheMinimumOfTheOpenModel() {
		assumeFalse(GraphicsEnvironment.isHeadless(), "the dock measures itself on a screen")
		withHead { viewModel ->
			// A window to place the dock in, never seen.
			val window = JWindow().apply { focusableWindowState = false; setBounds(-4000, -4000, 10, 10); isVisible = true }
			try {
				viewModel.addWorkspace(WorkspacePreset.BLANK)
				for (module in listOf("hierarchy", "parameters")) viewModel.setModuleVisible(module, true)
				Panel(1280, 500, 1f, viewModel) { DockWorkspaceView(it, viewModel, Modifier.fillMaxSize(), mainWindow = window) }.use { panel ->
					// The left end of the panel: an item inside [folders] starts 15dp and 8dp per folder from it.
					fun left(folders: Int): Float {
						panel.frames()
						return panel.find("Angle Z — ").single().left - 15 - 8 * folders
					}
					fun drag(folders: Int, by: Float): Float {
						panel.drag(Offset(left(folders) - 2, 250f), by)
						return left(folders)
					}
					val right = 1280f
					assertEquals(parametersPanelMinWidth(1).value, right - drag(1, 600f), 2f)
					val model = viewModel.state.value.previewModel!!
					val puppet = model.rig.puppet
					val nested = listOf("X", "Y").fold(puppet.materializedParameterTree()) { tree, id ->
						listOf(ParameterNode.Group(ParameterGroupId(id), id, true, tree))
					}
					viewModel.setStateForTest(viewModel.state.value.copy(
						previewModel = model.copy(rig = model.rig.copy(puppet = puppet.copy(parameterTree = nested)))))
					assertEquals(parametersPanelMinWidth(1).value, right - left(3), 2f, "a new minimum moves nothing by itself")
					drag(3, -60f)
					assertEquals(parametersPanelMinWidth(3).value, right - drag(3, 600f), 2f)
				}
			} finally {
				window.dispose()
			}
		}
	}

	@Test fun aDividerStopsAtTheParametersPanelsMinimum() {
		val right = split("d", true, leaf("canvas"), leaf("parameters", "layers"))
		assertWidth(parametersMin, widthAfter(right, "parameters", "d" to 480f))
		assertWidth(400f, widthAfter(right, "parameters", "d" to 100f))
		val left = split("d", true, leaf("parameters"), leaf("canvas"))
		assertWidth(parametersMin, widthAfter(left, "parameters", "d" to -480f))
		// Also as a tab in the background, which may be the next one selected.
		assertWidth(parametersMin, widthAfter(split("d", true, leaf("canvas"), leaf("layers", "parameters")), "parameters", "d" to 480f))
		// Any other panel still goes down to eight gaps.
		assertWidth(32f, widthAfter(left, "canvas", "d" to 490f))
	}

	@Test fun theMinimumHoldsInsideAColumnAndNextToAnotherDivider() {
		val column = split("v", false, leaf("parameters"), leaf("inspector"))
		assertWidth(parametersMin, widthAfter(split("d", true, leaf("canvas"), column), "parameters", "d" to 480f))
		val nested = split("outer", true, leaf("hierarchy"), split("inner", true, leaf("canvas"), leaf("parameters")), ratio = .2f)
		assertWidth(parametersMin, widthAfter(nested, "parameters", "inner" to 900f))
		// Heights are not limited by a width.
		val moved = resizedDividers(column, column, mapOf("v" to -290f), 1004f, 600f, gap, ::minWidth)!!
		assertWidth(32f, (600f - gap) * moved.ratio)
	}

	@Test fun aPaneAlreadyBelowItsMinimumOnlyGrows() {
		val narrow = split("d", true, leaf("canvas"), leaf("parameters"), ratio = .9f)
		assertWidth(100f, widthAfter(narrow, "parameters", "d" to 40f))
		assertWidth(120f, widthAfter(narrow, "parameters", "d" to -20f))
	}

	@Test fun dividersDraggedTogetherStayInLine() {
		var root = split("v", false, split("top", true, leaf("canvas"), leaf("inspector"), .6f), split("bottom", true, leaf("log"), leaf("parameters"), .6f))
		repeat(50) { root = resizedDividers(root, root, mapOf("top" to 10f, "bottom" to 10f, "v" to 1f), 1004f, 600f, gap, ::minWidth)!! }
		assertWidth(parametersMin, paneWidth(root, "parameters", 1004f)!!)
		assertWidth(parametersMin, paneWidth(root, "inspector", 1004f)!!)
		assertWidth(298f + 50f, (600f - gap) * root.ratio)
	}

	@OptIn(ExperimentalComposeUiApi::class)
	@Test fun theParametersToolbarNeedsWhatTheseTestsCount() = onEdt {
		PSD2LiveViewModel().use { viewModel ->
			viewModel.addWorkspace(WorkspacePreset.RIG)
			for (scale in scales) {
				val oneRow = oneRow(scale)
				fun toolbarHeight(width: Int): Int = ImageComposeScene(width, 300, density = Density(scale)) {
					CompactToolTheme(colors = ToolColors.Dark, uiScale = 1f, fontScale = 1f) {
						val state by viewModel.state.collectAsState()
						assertTrue(state.previewLive, "the preset shows a preview, and the toolbar its unlock button")
						ParametersListView(state, viewModel)
					}
				}.use { scene ->
					for (frame in 0L..3L) {
						Snapshot.sendApplyNotifications()
						scene.render(frame * 16_000_000L).close()
					}
					// The toolbar's background ends at its divider, left of the first control.
					Bitmap.makeFromImage(scene.render(64_000_000L)).use { image ->
						(1 until image.height).first { image.getColor(1, it) != image.getColor(1, 0) }
					}
				}
				val row = with(Density(scale)) { 22.dp.roundToPx() + 3.dp.roundToPx() }
				assertEquals(row, toolbarHeight(oneRow - 1) - toolbarHeight(oneRow), "one pixel less than $oneRow at $scale takes another row")
			}
		}
	}

	@Test fun presetsGiveTheParametersToolbarOneRow() {
		// The dock of the default 1280 wide window, less the navigation and margins, at each display scale.
		for (scale in listOf(1f, 1.25f, 1.5f, 1.75f, 2f)) {
			val gap = with(Density(scale)) { 4.dp.toPx() }
			val dock = with(Density(scale)) { (1280.dp - WorkspaceRailExpandedWidth - Spacing.Margin * 3).toPx() }
			val shown = WorkspacePreset.entries.filter { "parameters" in presetVisibleLayout(it).first?.allModules().orEmpty() }
			assertTrue(shown.containsAll(listOf(WorkspacePreset.EDIT, WorkspacePreset.RIG, WorkspacePreset.ANIMATION, WorkspacePreset.PHYSICS)))
			for (preset in shown) {
				val pane = paneWidth(presetVisibleLayout(preset).first!!, "parameters", dock, gap)!!
				assertTrue(pane >= oneRow(scale) + 1, "$preset gives the parameters $pane of ${oneRow(scale)} px at $scale")
			}
		}
	}
}
