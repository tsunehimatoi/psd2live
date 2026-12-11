package io.github.psd2live.ui.imgui

import imgui.ImGui
import imgui.flag.ImGuiConfigFlags
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.ui.imgui.kit.CustomTitleBarBar
import io.github.psd2live.ui.imgui.kit.DockingPresets
import io.github.psd2live.ui.imgui.kit.FloatingOverlay
import io.github.psd2live.ui.imgui.kit.FontManager
import io.github.psd2live.ui.imgui.kit.GestureGuard
import io.github.psd2live.ui.imgui.kit.GestureListener
import io.github.psd2live.ui.imgui.kit.IconAtlas
import io.github.psd2live.ui.imgui.kit.IconId
import io.github.psd2live.ui.imgui.kit.ImStyleTokens
import io.github.psd2live.ui.imgui.kit.OverlayAnchor
import io.github.psd2live.ui.imgui.kit.ParameterSliderCallbacks
import io.github.psd2live.ui.imgui.kit.ParameterSliderList
import io.github.psd2live.ui.imgui.kit.ParameterSliderModel
import io.github.psd2live.ui.imgui.kit.PropertyGrid
import io.github.psd2live.ui.imgui.kit.UiMetrics
import io.github.psd2live.ui.imgui.platform.GlfwImGuiHost
import io.github.psd2live.ui.imgui.platform.NativeFileDialogs
import io.github.psd2live.ui.imgui.platform.WindowHostConfig
import io.github.psd2live.ui.state.WorkspacePreset
import org.junit.jupiter.api.Assumptions
import org.lwjgl.glfw.GLFW
import org.lwjgl.opengl.GL33C
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImGuiLiveSmokeTest {

	@Test
	fun `live GLFW GL3 ImGui host renders 4-language FreeType fonts, IconAtlas, FBO, Docking, and 200 params`() {
		// Skip cleanly on headless CI runners without a display server
		val canInitGlfw = runCatching { GLFW.glfwInit() }.getOrDefault(false)
		Assumptions.assumeTrue(canInitGlfw, "GLFW display unavailable in headless environment")

		assertTrue(NativeFileDialogs.ensureInitialized(), "NFD_Init should succeed")

		val host = GlfwImGuiHost(
			WindowHostConfig(
				title = "Smoke",
				width = 960,
				height = 640,
				decorated = false,
				enableViewports = true,
				enableDocking = true,
			),
		)
		val fonts = FontManager()
		val icons = IconAtlas()
		val metrics = UiMetrics(1.0f, 1.0f, 1.0f)
		val tokens = ImStyleTokens.Dark
		val guard = GestureGuard(object : GestureListener {
			override fun onGestureStart(gestureId: String) = Unit
			override fun onGestureCommit(gestureId: String) = Unit
		})
		val params = List(200) { i ->
			ParameterSliderModel(
				id = "p_$i",
				name = "Parameter $i",
				value = 0f,
				min = -30f,
				max = 30f,
				defaultValue = 0f,
				gridKeys = floatArrayOf(-30f, 0f, 30f),
			)
		}
		val sliderList = ParameterSliderList(
			gestureGuard = guard,
			callbacks = object : ParameterSliderCallbacks {
				override fun onPreviewValue(paramId: String, newValue: Float) = Unit
			},
		)

		try {
			host.init {
				for (lang in AppLanguage.entries) {
					fonts.rebuild(lang, metrics)
					assertEquals(1.0f, ImGui.getIO().fontGlobalScale)
					assertTrue(ImGui.getIO().fonts.isBuilt)
				}
				tokens.applyTo(ImGui.getStyle(), metrics)
			}

			val fbo = host.fboRegistry.getOrCreate("canvas")
			var frames = 0
			var avgFrameNs = 0.0

			host.runLoop(
				onRenderFboViewports = {
					fbo.renderIfNeeded(320, 240) { _, _ ->
						GL33C.glClearColor(0.1f, 0.2f, 0.3f, 1f)
						GL33C.glClear(GL33C.GL_COLOR_BUFFER_BIT)
					}
				},
				onRenderUi = {
					val t0 = System.nanoTime()
					icons.ensureBuilt(metrics)
					assertTrue(icons.textureId > 0)
					val barH = CustomTitleBarBar.render(
						glfwWindow = host.glfwWindow,
						title = "Smoke",
						isDirty = false,
						darkTheme = true,
						metrics = metrics,
						tokens = tokens,
						icons = icons,
						titleBarSupport = host.titleBarSupport,
						modeController = host.modeController,
						interactiveRects = host.interactiveRects,
						onToggleTheme = {},
						onCycleLanguage = {},
						onCloseRequested = { host.requestClose() },
					)
					val dockId = DockingPresets.beginHostDockSpace("SmokeDock", barH, tokens)
					if (frames == 0) {
						val vp = ImGui.getMainViewport()
						DockingPresets.applyPreset(dockId, WorkspacePreset.EDIT, vp.sizeX, (vp.sizeY - barH).coerceAtLeast(1f))
					}
					if (ImGui.begin(DockingPresets.PanelIds.CANVAS_PRIMARY)) {
						val cx = ImGui.getCursorScreenPosX()
						val cy = ImGui.getCursorScreenPosY()
						fbo.drawImGuiImage(320f, 240f)
						FloatingOverlay.bar("##ov", OverlayAnchor.TOP_LEFT, cx, cy, 320f, 240f, metrics, tokens) {
							FloatingOverlay.chip("Warp", true, metrics, tokens, IconId.WARP_LATTICE, icons)
						}
					}
					ImGui.end()
					if (ImGui.begin(DockingPresets.PanelIds.PARAMETERS)) {
						sliderList.render("##params", params, metrics, tokens, fonts, icons)
					}
					ImGui.end()
					if (ImGui.begin(DockingPresets.PanelIds.INSPECTOR)) {
						PropertyGrid.row("r", "Sample", metrics, tokens) { _, _ ->
							ImGui.textUnformatted("OK")
						}
					}
					ImGui.end()
					avgFrameNs += (System.nanoTime() - t0)
					frames++
					if (frames >= 12) {
						host.requestClose()
					}
				},
			)

			assertTrue(frames >= 12)
			assertTrue(ImGui.getIO().hasConfigFlags(ImGuiConfigFlags.DockingEnable))
			assertTrue(ImGui.getIO().hasConfigFlags(ImGuiConfigFlags.ViewportsEnable))
			val avgMs = (avgFrameNs / frames) / 1_000_000.0
			// Warmed frames (excluding first frame atlas/dock setup) should stay crisp and fast;
			// check total average stays well within interactive limits on CI/dev hosts.
			assertTrue(avgMs < 25.0, "Live ImGui smoke average frame too slow: $avgMs ms")
		} finally {
			icons.close()
			host.close()
		}
	}
}
