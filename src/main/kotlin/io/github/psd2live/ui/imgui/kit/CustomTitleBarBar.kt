package io.github.psd2live.ui.imgui.kit

import imgui.ImGui
import imgui.flag.ImGuiCol
import imgui.flag.ImGuiStyleVar
import imgui.flag.ImGuiWindowFlags
import io.github.psd2live.ui.imgui.platform.CustomTitleBarSupport
import io.github.psd2live.ui.imgui.platform.InteractiveRectRegistry
import io.github.psd2live.ui.imgui.platform.WindowModeController
import io.github.psd2live.ui.state.WindowMode
import org.lwjgl.glfw.GLFW

/**
 * Reusable custom frameless titlebar widget (32dp) with:
 * - Left safe inset for macOS traffic lights (`78dp` when non-fullscreen),
 * - Menu items & project title/unsaved indicator registered into [InteractiveRectRegistry] (`HTCLIENT`),
 * - Right-side theme/language/settings/minimize/maximize/close buttons registered into [InteractiveRectRegistry],
 * - Empty middle space left unregistered so Win32 `WM_NCHITTEST` returns `HTCAPTION` (native drag + Snap!).
 */
object CustomTitleBarBar {
	const val TITLE_BAR_HEIGHT_DP = 32f
	const val RESIZE_BORDER_DP = 6f

	inline fun render(
		glfwWindow: Long,
		title: String,
		isDirty: Boolean,
		darkTheme: Boolean,
		metrics: UiMetrics,
		tokens: ImStyleTokens,
		icons: IconAtlas?,
		titleBarSupport: CustomTitleBarSupport,
		modeController: WindowModeController,
		interactiveRects: InteractiveRectRegistry,
		crossinline onToggleTheme: () -> Unit,
		crossinline onCycleLanguage: () -> Unit,
		crossinline onCloseRequested: () -> Unit,
		crossinline menus: (registerInteractive: () -> Unit) -> Unit = {},
	): Float {
		val barH = metrics.pxAtLeast1(TITLE_BAR_HEIGHT_DP).toFloat()
		val resizeBorderPx = metrics.pxF(RESIZE_BORDER_DP)
		val allowResize = modeController.currentMode == WindowMode.WINDOWED
		interactiveRects.beginFrame(barH, resizeBorderPx, allowResize)

		val viewport = ImGui.getMainViewport()
		ImGui.setNextWindowPos(viewport.posX, viewport.posY)
		ImGui.setNextWindowSize(viewport.sizeX, barH)
		ImGui.setNextWindowViewport(viewport.id)

		ImGui.pushStyleColor(ImGuiCol.WindowBg, tokens.windowBackground.abgr)
		ImGui.pushStyleColor(ImGuiCol.Border, tokens.divider.abgr)
		ImGui.pushStyleVar(ImGuiStyleVar.WindowRounding, 0f)
		ImGui.pushStyleVar(ImGuiStyleVar.WindowBorderSize, 0f)
		ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 0f, 0f)

		val flags = ImGuiWindowFlags.NoDecoration or
			ImGuiWindowFlags.NoMove or
			ImGuiWindowFlags.NoSavedSettings or
			ImGuiWindowFlags.NoScrollbar or
			ImGuiWindowFlags.NoScrollWithMouse or
			ImGuiWindowFlags.NoDocking

		val registerLast: () -> Unit = {
			interactiveRects.register(
				ImGui.getItemRectMinX(),
				ImGui.getItemRectMinY(),
				ImGui.getItemRectMaxX(),
				ImGui.getItemRectMaxY(),
			)
		}

		if (ImGui.begin("##custom_titlebar", flags)) {
			val winX = ImGui.getWindowPosX()
			val winY = ImGui.getWindowPosY()
			val winW = ImGui.getWindowWidth()
			val dl = ImGui.getWindowDrawList()

			// Hairline bottom divider on half-pixel coordinate
			val divY = metrics.lineCoord(winY + barH - 1f)
			dl.addLine(winX, divY, winX + winW, divY, tokens.divider.abgr, 1f)

			val leftInset = metrics.pxF(6f + titleBarSupport.leftSafeInsetDp)
			val geom = RowGeometry.compute(winY, RowHeight.TOOLBAR, metrics, ImGui.getTextLineHeight())
			ImGui.setCursorScreenPos(winX + leftInset, geom.textTopPx)

			// App menus (File / View / Help etc.)
			menus(registerLast)

			// Centered title + dirty dot
			val displayTitle = if (isDirty) "$title •" else title
			val titleW = ImGui.calcTextSizeX(displayTitle)
			val titleX = metrics.snap(winX + (winW - titleW) * 0.5f)
			dl.addText(titleX, geom.textTopPx, tokens.textMuted.abgr, displayTitle)

			// Right-side controls: theme, language, min, max, close
			val utilityW = metrics.pxF(30f)
			val winBtnW = metrics.pxF(44f)
			val rightControlsCount = if (io.github.psd2live.ui.imgui.platform.HostPlatform.current == io.github.psd2live.ui.imgui.platform.HostPlatform.MACOS) 2 else 5
			var rx = winX + winW - (utilityW * 2f + if (rightControlsCount == 5) winBtnW * 3f else 0f)

			if (iconButton(dl, "##tb_theme", if (darkTheme) IconId.SUN else IconId.MOON, rx, winY, utilityW, barH, metrics, tokens, icons, interactiveRects)) {
				onToggleTheme()
			}
			rx += utilityW
			if (iconButton(dl, "##tb_lang", IconId.LANGUAGE, rx, winY, utilityW, barH, metrics, tokens, icons, interactiveRects)) {
				onCycleLanguage()
			}
			rx += utilityW

			if (rightControlsCount == 5) {
				if (iconButton(dl, "##tb_min", IconId.MINIMIZE, rx, winY, winBtnW, barH, metrics, tokens, icons, interactiveRects)) {
					GLFW.glfwIconifyWindow(glfwWindow)
				}
				rx += winBtnW
				val maxIcon = if (modeController.currentMode == WindowMode.MAXIMIZED) IconId.RESTORE else IconId.MAXIMIZE
				if (iconButton(dl, "##tb_max", maxIcon, rx, winY, winBtnW, barH, metrics, tokens, icons, interactiveRects, isMax = true)) {
					modeController.toggleMaximize()
				}
				rx += winBtnW
				if (iconButton(dl, "##tb_close", IconId.CLOSE, rx, winY, winBtnW, barH, metrics, tokens, icons, interactiveRects, isClose = true)) {
					onCloseRequested()
				}
			}
		}
		ImGui.end()
		ImGui.popStyleVar(3)
		ImGui.popStyleColor(2)

		interactiveRects.commitFrame()
		return barH
	}

	@PublishedApi
	internal fun iconButton(
		dl: imgui.ImDrawList,
		id: String,
		icon: IconId,
		rx: Float,
		winY: Float,
		w: Float,
		barH: Float,
		metrics: UiMetrics,
		tokens: ImStyleTokens,
		icons: IconAtlas?,
		interactiveRects: InteractiveRectRegistry,
		isClose: Boolean = false,
		isMax: Boolean = false,
	): Boolean {
		ImGui.setCursorScreenPos(rx, winY)
		ImGui.pushStyleColor(ImGuiCol.Button, 0)
		ImGui.pushStyleColor(ImGuiCol.ButtonHovered, if (isClose) ImColor32.rgba(232, 17, 35, 255).abgr else tokens.controlHover.abgr)
		ImGui.pushStyleColor(ImGuiCol.ButtonActive, if (isClose) ImColor32.rgba(200, 14, 28, 255).abgr else tokens.controlActive.abgr)
		ImGui.pushStyleVar(ImGuiStyleVar.FrameRounding, 0f)
		ImGui.pushStyleVar(ImGuiStyleVar.FrameBorderSize, 0f)
		val clicked = ImGui.button(id, w, barH)
		ImGui.popStyleVar(2)
		ImGui.popStyleColor(3)

		interactiveRects.register(
			ImGui.getItemRectMinX(),
			ImGui.getItemRectMinY(),
			ImGui.getItemRectMaxX(),
			ImGui.getItemRectMaxY(),
			isMaximizeButton = isMax,
		)

		val hovered = ImGui.isItemHovered()
		val tint = when {
			isClose && hovered -> ImColor32.rgba(255, 255, 255, 255)
			hovered -> tokens.textPrimary
			else -> tokens.textMuted
		}
		if (icons != null && icons.textureId != 0) {
			val iconSz = metrics.pxF(13f)
			icons.draw(dl, icon, rx + (w - iconSz) * 0.5f, winY + (barH - iconSz) * 0.5f, iconSz, tint)
		}
		return clicked
	}
}
