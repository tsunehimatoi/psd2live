package io.github.psd2live.ui.imgui

import imgui.ImGui
import imgui.flag.ImGuiCol
import imgui.flag.ImGuiInputTextFlags
import imgui.type.ImBoolean
import imgui.type.ImFloat
import imgui.type.ImString
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.ui.imgui.kit.CustomTitleBarBar
import io.github.psd2live.ui.imgui.kit.DockingPresets
import io.github.psd2live.ui.imgui.kit.FontManager
import io.github.psd2live.ui.imgui.kit.GestureGuard
import io.github.psd2live.ui.imgui.kit.GestureListener
import io.github.psd2live.ui.imgui.kit.IconAtlas
import io.github.psd2live.ui.imgui.kit.IconId
import io.github.psd2live.ui.imgui.kit.ImStyleTokens
import io.github.psd2live.ui.imgui.kit.ModalAction
import io.github.psd2live.ui.imgui.kit.ModalDialogFrame
import io.github.psd2live.ui.imgui.kit.ModalTone
import io.github.psd2live.ui.imgui.kit.OverlayAnchor
import io.github.psd2live.ui.imgui.kit.FloatingOverlay
import io.github.psd2live.ui.imgui.kit.ParameterSliderCallbacks
import io.github.psd2live.ui.imgui.kit.ParameterSliderList
import io.github.psd2live.ui.imgui.kit.ParameterSliderModel
import io.github.psd2live.ui.imgui.kit.PropertyGrid
import io.github.psd2live.ui.imgui.kit.ShortcutFocusContext
import io.github.psd2live.ui.imgui.kit.ShortcutRegistryAdapter
import io.github.psd2live.ui.imgui.kit.UiMetrics
import io.github.psd2live.ui.imgui.platform.FileFilter
import io.github.psd2live.ui.imgui.platform.GlfwImGuiHost
import io.github.psd2live.ui.imgui.platform.NativeFileDialogs
import io.github.psd2live.ui.imgui.platform.WindowHostConfig
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.WindowMode
import io.github.psd2live.ui.state.WorkspacePreset
import org.lwjgl.opengl.GL33C
import kotlin.math.cos
import kotlin.math.sin

/**
 * Standalone Dear ImGui + GLFW + OpenGL 3.3 Core sandbox entry point exercising:
 * - Custom frameless titlebar with Win32/macOS/Linux platform hooks
 * - 4-language FreeType font atlas + Tabular Figures + 4x SSAA 18-grid IconAtlas
 * - Docking presets (`WorkspacePreset`) + Multi-Viewport (`ViewportsEnable`)
 * - FBO viewport texture bridge + `FloatingOverlay`
 * - `PropertyGrid` + 200-parameter virtualized `ParameterSliderList` + `GestureGuard`
 * - `ModalDialogFrame` + `NativeFileDialogs` (`lwjgl-nfd`)
 */
object ImGuiSandboxMain {

	@JvmStatic
	fun main(args: Array<String>) {
		val host = GlfwImGuiHost(
			WindowHostConfig(
				title = "PSD2Live ImGui Sandbox",
				width = 1440,
				height = 900,
				decorated = false,
				enableViewports = true,
				enableDocking = true,
			),
		)

		val fonts = FontManager()
		val icons = IconAtlas()
		var darkTheme = true
		var language = AppLanguage.ENGLISH
		var uiScale = 1.0f
		var fontScale = 1.0f
		var metrics = UiMetrics(1.0f, uiScale, fontScale)
		var tokens = ImStyleTokens.Dark

		val gestureLog = ArrayDeque<String>(16)
		val gestureGuard = GestureGuard(object : GestureListener {
			override fun onGestureStart(gestureId: String) {
				if (gestureLog.size >= 12) gestureLog.removeFirst()
				gestureLog.addLast("start: $gestureId")
			}

			override fun onGestureCommit(gestureId: String) {
				if (gestureLog.size >= 12) gestureLog.removeFirst()
				gestureLog.addLast("commit: $gestureId (1 history node)")
			}

			override fun onGestureCancel(gestureId: String) {
				if (gestureLog.size >= 12) gestureLog.removeFirst()
				gestureLog.addLast("cancel: $gestureId")
			}
		})

		val parameters = List(200) { idx ->
			val bipolar = idx % 2 == 0
			ParameterSliderModel(
				id = "param_$idx",
				name = if (idx == 0) "ParamAngleX (Head Turn Horizontal)" else "Parameter ${idx + 1}",
				value = 0f,
				min = if (bipolar) -30f else 0f,
				max = if (bipolar) 30f else 1f,
				defaultValue = 0f,
				gridKeys = if (bipolar) floatArrayOf(-30f, 0f, 30f) else floatArrayOf(0f, 1f),
				blendKeys = if (idx % 5 == 0) floatArrayOf(if (bipolar) -15f else 0.5f) else FloatArray(0),
			)
		}

		val sliderList = ParameterSliderList(
			gestureGuard = gestureGuard,
			callbacks = object : ParameterSliderCallbacks {
				override fun onPreviewValue(paramId: String, newValue: Float) = Unit
				override fun onToggleLock(paramId: String) {
					parameters.firstOrNull { it.id == paramId }?.let { it.locked = !it.locked }
				}
				override fun onCopyValue(paramId: String, value: Float) {
					host.setClipboardText(value.toString())
				}
			},
		)

		var activePreset = WorkspacePreset.EDIT
		var needsDockReset = true
		var animateCanvas = false
		var phase = 0f
		var selectedOverlayTool = 0
		var showModalRequested = false
		var lastPickedPath: String? = null
		val inspectorName = ImString("Avatar_Rig_01", 128)
		val inspectorScale = ImFloat(1.0f)
		val inspectorVisible = ImBoolean(true)

		host.onContentScaleChanged = { sx, _ ->
			metrics = UiMetrics(sx, uiScale, fontScale)
		}
		host.onFilesDropped = { paths ->
			lastPickedPath = paths.firstOrNull()
		}

		try {
			host.init {
				metrics = UiMetrics(host.contentScaleX, uiScale, fontScale)
				fonts.rebuild(language, metrics)
				tokens.applyTo(ImGui.getStyle(), metrics)
			}

			val primaryFbo = host.fboRegistry.getOrCreate("canvas")

			host.runLoop(
				clearR = tokens.windowBackground.rF,
				clearG = tokens.windowBackground.gF,
				clearB = tokens.windowBackground.bF,
				hasActiveAnimation = { animateCanvas },
				onStepEvaluation = { dt ->
					if (animateCanvas) {
						phase += dt * 1.8f
						parameters[0].value = sin(phase) * 30f
						parameters[1].value = (cos(phase) * 0.5f + 0.5f)
						primaryFbo.markDirty()
					}
				},
				onRenderFboViewports = {
					if (primaryFbo.isAllocated && primaryFbo.isDirty) {
						primaryFbo.bind()
						val pulse = 0.14f + 0.06f * sin(phase)
						GL33C.glClearColor(0.11f, 0.13f + pulse * 0.3f, 0.18f + pulse * 0.5f, 1.0f)
						GL33C.glClear(GL33C.GL_COLOR_BUFFER_BIT or GL33C.GL_DEPTH_BUFFER_BIT)
						primaryFbo.unbind(markClean = true)
					}
				},
				onRenderUi = {
					val rebuiltFonts = fonts.ensureBuilt(language, metrics) {
						host.rebuildFontsTexture()
					}
					if (rebuiltFonts) {
						tokens.applyTo(ImGui.getStyle(), metrics)
					}
					icons.ensureBuilt(metrics)

					val barH = CustomTitleBarBar.render(
						glfwWindow = host.glfwWindow,
						title = "PSD2Live Sandbox",
						isDirty = gestureLog.isNotEmpty(),
						darkTheme = darkTheme,
						metrics = metrics,
						tokens = tokens,
						icons = icons,
						titleBarSupport = host.titleBarSupport,
						modeController = host.modeController,
						interactiveRects = host.interactiveRects,
						onToggleTheme = {
							darkTheme = !darkTheme
							tokens = if (darkTheme) ImStyleTokens.Dark else ImStyleTokens.Light
							tokens.applyTo(ImGui.getStyle(), metrics)
							host.setDarkTheme(darkTheme)
						},
						onCycleLanguage = {
							val all = AppLanguage.entries
							language = all[(all.indexOf(language) + 1) % all.size]
						},
						onCloseRequested = { host.requestClose() },
						menus = { registerRect ->
							if (ImGui.button("Open PSD")) {
								lastPickedPath = NativeFileDialogs.openFile(
									glfwWindow = host.glfwWindow,
									filters = listOf(FileFilter("PSD / Layout", "psd,json,zip")),
								)
							}
							registerRect()
							ImGui.sameLine(0f, metrics.pxF(4f))
							if (ImGui.button("Preset: ${activePreset.name}")) {
								val presets = listOf(WorkspacePreset.EDIT, WorkspacePreset.RIG, WorkspacePreset.TEXTURE, WorkspacePreset.PHYSICS)
								activePreset = presets[(presets.indexOf(activePreset) + 1) % presets.size]
								needsDockReset = true
							}
							registerRect()
							ImGui.sameLine(0f, metrics.pxF(4f))
							if (ImGui.button("Modal")) {
								showModalRequested = true
							}
							registerRect()
						},
					)

					val dockId = DockingPresets.beginHostDockSpace("SandboxDockSpace", barH, tokens)
					if (needsDockReset) {
						needsDockReset = false
						val vp = ImGui.getMainViewport()
						DockingPresets.applyPreset(dockId, activePreset, vp.sizeX, (vp.sizeY - barH).coerceAtLeast(1f))
					}

					// Shortcuts check
					for (act in ShortcutRegistryAdapter.pollPressedActions(Keymap.DEFAULT, ShortcutFocusContext.CANVAS)) {
						when (act) {
							ShortcutAction.TOGGLE_FULLSCREEN -> host.modeController.toggleFullscreen()
							ShortcutAction.OPEN_SETTINGS -> showModalRequested = true
							else -> Unit
						}
					}

					// Primary Canvas Window with FBO + FloatingOverlay
					if (ImGui.begin(DockingPresets.PanelIds.CANVAS_PRIMARY)) {
						val availW = ImGui.getContentRegionAvailX().coerceAtLeast(1f)
						val availH = ImGui.getContentRegionAvailY().coerceAtLeast(1f)
						val canvasMinX = ImGui.getCursorScreenPosX()
						val canvasMinY = ImGui.getCursorScreenPosY()

						primaryFbo.resizeIfNeeded(availW.toInt(), availH.toInt())
						primaryFbo.drawImGuiImage(availW, availH)

						FloatingOverlay.bar(
							id = "##canvas_overlay",
							anchor = OverlayAnchor.TOP_LEFT,
							canvasMinX = canvasMinX,
							canvasMinY = canvasMinY,
							canvasW = availW,
							canvasH = availH,
							metrics = metrics,
							tokens = tokens,
						) {
							if (FloatingOverlay.chip("", selectedOverlayTool == 0, metrics, tokens, IconId.WARP_LATTICE, icons, "Warp")) {
								selectedOverlayTool = 0
							}
							ImGui.sameLine()
							if (FloatingOverlay.chip("", selectedOverlayTool == 1, metrics, tokens, IconId.ROTATION_DEFORMER, icons, "Rotation")) {
								selectedOverlayTool = 1
							}
							ImGui.sameLine()
							FloatingOverlay.divider(metrics, tokens)
							ImGui.sameLine()
							if (FloatingOverlay.chip(if (animateCanvas) "Pause" else "Play", animateCanvas, metrics, tokens)) {
								animateCanvas = !animateCanvas
								primaryFbo.markDirty()
							}
						}
					}
					ImGui.end()

					// Virtualized 200-parameter panel
					if (ImGui.begin(DockingPresets.PanelIds.PARAMETERS)) {
						sliderList.render("##param_list", parameters, metrics, tokens, fonts, icons)
					}
					ImGui.end()

					// Inspector PropertyGrid
					if (ImGui.begin(DockingPresets.PanelIds.INSPECTOR)) {
						PropertyGrid.row("name", "Model Display Name (Very Long Label)", metrics, tokens) { _, _ ->
							ImGui.inputText("##name", inspectorName, ImGuiInputTextFlags.None)
							host.imeBridge.updateActiveCaret(ImGui.getItemRectMinX(), ImGui.getItemRectMinY(), ImGui.getTextLineHeight())
						}
						PropertyGrid.row("scale", "Scale Factor", metrics, tokens) { _, _ ->
							ImGui.dragFloat("##scale", inspectorScale.data, 0.01f, 0.1f, 4.0f, "%.2f")
						}
						PropertyGrid.row("vis", "Visible", metrics, tokens) { _, _ ->
							ImGui.checkbox("##vis", inspectorVisible)
						}
						PropertyGrid.row("mode", "Window Mode", metrics, tokens) { _, _ ->
							if (ImGui.button(host.modeController.currentMode.name, -1f, 0f)) {
								val modes = WindowMode.entries
								host.modeController.apply(modes[(modes.indexOf(host.modeController.currentMode) + 1) % modes.size])
							}
						}
						if (!lastPickedPath.isNullOrBlank()) {
							ImGui.pushStyleColor(ImGuiCol.Text, tokens.textMuted.abgr)
							ImGui.textWrapped("Selected: $lastPickedPath")
							ImGui.popStyleColor()
						}
					}
					ImGui.end()

					if (ImGui.begin(DockingPresets.PanelIds.LOG)) {
						for (line in gestureLog) {
							ImGui.textUnformatted(line)
						}
					}
					ImGui.end()

					if (showModalRequested) {
						showModalRequested = false
						ImGui.openPopup("##sandbox_modal")
					}
					ModalDialogFrame.show(
						id = "##sandbox_modal",
						title = "Sandbox Dialog",
						subtitle = "Esc closes, Enter confirms, primary action sits last.",
						tone = ModalTone.SUCCESS,
						metrics = metrics,
						tokens = tokens,
						fonts = fonts,
						icons = icons,
						footerActions = listOf(
							ModalAction("Cancel", primary = false) { ImGui.closeCurrentPopup() },
							ModalAction("Confirm", primary = true) { ImGui.closeCurrentPopup() },
						),
						onConfirm = { ImGui.closeCurrentPopup() },
					) {
						ImGui.textWrapped("Language: ${language.name}, DPI=${host.contentScaleX}, FontGlobalScale=${ImGui.getIO().fontGlobalScale}")
					}
				},
			)
		} finally {
			icons.close()
			host.close()
		}
	}
}
