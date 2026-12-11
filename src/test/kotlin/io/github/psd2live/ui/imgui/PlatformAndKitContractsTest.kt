package io.github.psd2live.ui.imgui

import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.ui.imgui.kit.DockBuilderOp
import io.github.psd2live.ui.imgui.kit.DockingPresets
import io.github.psd2live.ui.imgui.kit.FontManager
import io.github.psd2live.ui.imgui.kit.GestureGuardState
import io.github.psd2live.ui.imgui.kit.GestureListener
import io.github.psd2live.ui.imgui.kit.ImKeyChordInput
import io.github.psd2live.ui.imgui.kit.ImStyleTokens
import io.github.psd2live.ui.imgui.kit.ShortcutFocusContext
import io.github.psd2live.ui.imgui.kit.ShortcutRegistryAdapter
import io.github.psd2live.ui.imgui.platform.HostPlatform
import io.github.psd2live.ui.imgui.platform.IdlePacer
import io.github.psd2live.ui.imgui.platform.ScreenRect
import io.github.psd2live.ui.imgui.platform.TitleBarHitTest
import io.github.psd2live.ui.imgui.platform.TitleBarHitZone
import io.github.psd2live.ui.imgui.platform.TitleBarInteractiveRect
import io.github.psd2live.ui.imgui.platform.WindowPlacementMath
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.WorkspacePreset
import io.github.psd2live.ui.theme.ColorToken
import io.github.psd2live.ui.theme.CustomTheme
import io.github.psd2live.ui.theme.ThemeCatalog
import io.github.psd2live.ui.theme.ToolColors
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlatformAndKitContractsTest {

	@Test
	fun `ImStyleTokens preserves every ColorToken across Dark Light and Custom themes`() {
		for (preset in ThemeCatalog.builtIns) {
			val tokens = ImStyleTokens.fromToolColors(preset.colors)
			assertEquals(preset.colors.isDark, tokens.isDark)
			for (token in ColorToken.entries) {
				assertEquals(token.read(preset.colors).toArgb(), tokens.colorFor(token).toArgb(), "Mismatch on $token in ${preset.id}")
			}
		}

		val custom = CustomTheme(
			id = "test-custom",
			name = "Test",
			baseId = ThemeCatalog.DARK_ID,
			overrides = mapOf(ColorToken.ACCENT to Color(0xFFFF5500)),
		)
		val resolved = ImStyleTokens.fromThemeId("test-custom", listOf(custom))
		assertEquals(0xFFFF5500.toInt(), resolved.accent.toArgb())
		assertEquals(ToolColors.Dark.windowBackground.toArgb(), resolved.windowBackground.toArgb())
	}

	@Test
	fun `IdlePacer enters event-wait sleep after 500ms inactivity and wakes on activity`() {
		val pacer = IdlePacer(idleThresholdMs = 500L, waitTimeoutSec = 0.5)
		assertEquals(0.0, pacer.pollOrWaitTimeoutSec(1000L, hasActiveAnimation = false, hasActiveInteraction = false, hasPendingAsyncWork = false))
		assertEquals(0.0, pacer.pollOrWaitTimeoutSec(1400L, hasActiveAnimation = false, hasActiveInteraction = false, hasPendingAsyncWork = false))
		assertEquals(0.5, pacer.pollOrWaitTimeoutSec(1500L, hasActiveAnimation = false, hasActiveInteraction = false, hasPendingAsyncWork = false))
		assertEquals(0.0, pacer.pollOrWaitTimeoutSec(1600L, hasActiveAnimation = true, hasActiveInteraction = false, hasPendingAsyncWork = false))
		assertEquals(0.0, pacer.pollOrWaitTimeoutSec(1700L, hasActiveAnimation = false, hasActiveInteraction = false, hasPendingAsyncWork = false))
	}

	@Test
	fun `WindowPlacementMath keeps maximized bounds inside workarea and supports drag restore`() {
		val mon = ScreenRect(0, 0, 1920, 1080)
		val work = ScreenRect(0, 0, 1920, 1040)
		assertEquals(work, WindowPlacementMath.maximizedBounds(mon, work, isWindows = true))

		// Auto-hidden taskbar guard on Windows
		val autoHide = WindowPlacementMath.maximizedBounds(mon, mon, isWindows = true)
		assertEquals(1079, autoHide.height)

		val restored = WindowPlacementMath.restoreForDragBounds(
			currentBounds = work,
			restoredWidth = 1000,
			restoredHeight = 700,
			pointerScreenX = 960,
			pointerScreenY = 12,
		)
		assertEquals(1000, restored.width)
		assertEquals(700, restored.height)
		assertTrue(restored.contains(960, 12))
	}

	@Test
	fun `TitleBarHitTest separates resize borders, interactive rects, and caption drag region`() {
		val rects = listOf(
			TitleBarInteractiveRect(minX = 110f, minY = 100f, maxX = 180f, maxY = 132f),
			TitleBarInteractiveRect(minX = 1012f, minY = 100f, maxX = 1056f, maxY = 132f, isMaximizeButton = true),
		)
		fun hit(cx: Float, cy: Float, allowResize: Boolean = true) = TitleBarHitTest.classify(
			cursorScreenX = cx,
			cursorScreenY = cy,
			windowX = 100f,
			windowY = 100f,
			windowWidth = 1000f,
			windowHeight = 700f,
			titleBarHeightPx = 32f,
			resizeBorderPx = 6f,
			allowResize = allowResize,
			interactiveRects = rects,
		)

		assertEquals(TitleBarHitZone.TOP_LEFT, hit(102f, 102f))
		assertEquals(TitleBarHitZone.RIGHT, hit(1098f, 300f))
		assertEquals(TitleBarHitZone.CLIENT, hit(140f, 116f))
		assertEquals(TitleBarHitZone.MAX_BUTTON, hit(1030f, 116f))
		assertEquals(TitleBarHitZone.CAPTION, hit(500f, 116f))
		assertEquals(TitleBarHitZone.CAPTION, hit(102f, 102f, allowResize = false))
		assertEquals(TitleBarHitZone.CLIENT, hit(500f, 200f))
	}

	@Test
	fun `GestureGuardState commits strictly once per completed drag gesture`() {
		val events = ArrayList<String>()
		val guard = GestureGuardState(object : GestureListener {
			override fun onGestureStart(gestureId: String) { events += "start:$gestureId" }
			override fun onGesturePreview(gestureId: String) { events += "preview:$gestureId" }
			override fun onGestureCommit(gestureId: String) { events += "commit:$gestureId" }
			override fun onGestureCancel(gestureId: String) { events += "cancel:$gestureId" }
		})

		guard.begin("param_1")
		guard.update("param_1")
		guard.update("param_1")
		guard.commit("param_1")
		guard.commit("param_1") // duplicate commit ignored

		assertEquals(listOf("start:param_1", "preview:param_1", "preview:param_1", "commit:param_1"), events)
		assertFalse(guard.isActive)
	}

	@Test
	fun `ShortcutRegistryAdapter blocks canvas keys during text input and routes scopes accurately`() {
		val keymap = Keymap.DEFAULT
		// Bare 'V' in CANVAS context fires TOOL_SELECT
		assertEquals(
			ShortcutAction.TOOL_SELECT,
			ShortcutRegistryAdapter.resolvePressedAction(keymap, ImKeyChordInput("V"), wantTextInput = false, ShortcutFocusContext.CANVAS),
		)
		// Same 'V' is blocked while typing into a text field
		assertNull(
			ShortcutRegistryAdapter.resolvePressedAction(keymap, ImKeyChordInput("V"), wantTextInput = true, ShortcutFocusContext.CANVAS),
		)
		// APP-level Ctrl+S fires when not typing, and Ctrl+C is yielded to InputText while typing
		assertEquals(
			ShortcutAction.SAVE_PROJECT,
			ShortcutRegistryAdapter.resolvePressedAction(keymap, ImKeyChordInput("S", ctrl = true), wantTextInput = false, ShortcutFocusContext.APP_ONLY),
		)
		assertNull(
			ShortcutRegistryAdapter.resolvePressedAction(keymap, ImKeyChordInput("C", ctrl = true), wantTextInput = true, ShortcutFocusContext.APP_ONLY),
		)
	}

	@Test
	fun `DockingPresets compiles valid split and dock operations for every WorkspacePreset`() {
		for (preset in WorkspacePreset.entries) {
			val tree = DockingPresets.treeFor(preset)
			assertTrue(tree.allPanelIds().isNotEmpty(), "Preset $preset has no panels")
			var nextId = 100
			val ops = DockingPresets.compileOperations(1, tree) { _, _, _ ->
				val a = nextId++
				val b = nextId++
				a to b
			}
			val docked = ops.filterIsInstance<DockBuilderOp.DockWindow>()
			assertEquals(tree.allPanelIds().size, docked.size, "Preset $preset dropped a panel")
		}
	}

	@Test
	fun `FontManager provides targeted glyph subset keys and deterministic OS font plans`() {
		for (lang in AppLanguage.entries) {
			assertTrue(FontManager.glyphSubsetKey(lang).isNotBlank())
			val plan = FontManager.resolveFontPlan(lang, HostPlatform.WINDOWS) { path ->
				path.endsWith("segoeui.ttf") || path.endsWith("consola.ttf") || path.endsWith("msyh.ttc")
			}
			assertEquals("C:/Windows/Fonts/segoeui.ttf", plan.primaryUiFontPath)
			assertEquals("C:/Windows/Fonts/consola.ttf", plan.tabularMonoFontPath)
		}
	}
}
