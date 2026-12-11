package io.github.psd2live.ui.imgui.kit

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import imgui.ImGuiStyle
import imgui.flag.ImGuiCol
import io.github.psd2live.ui.theme.ColorToken
import io.github.psd2live.ui.theme.CustomTheme
import io.github.psd2live.ui.theme.ThemeCatalog
import io.github.psd2live.ui.theme.ToolColors

/**
 * Packed RGBA color (`0xAABBGGRR` in Dear ImGui `ImU32` order) with lossless float/ARGB helpers.
 */
@JvmInline
value class ImColor32(val abgr: Int) {
	val r: Int get() = abgr and 0xFF
	val g: Int get() = (abgr ushr 8) and 0xFF
	val b: Int get() = (abgr ushr 16) and 0xFF
	val a: Int get() = (abgr ushr 24) and 0xFF

	val rF: Float get() = r / 255f
	val gF: Float get() = g / 255f
	val bF: Float get() = b / 255f
	val aF: Float get() = a / 255f

	fun withAlpha(alpha: Float): ImColor32 {
		val newA = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
		return ImColor32((abgr and 0x00FFFFFF) or (newA shl 24))
	}

	fun multiplyAlpha(factor: Float): ImColor32 = withAlpha(aF * factor)

	fun toArgb(): Int = (a shl 24) or (r shl 16) or (g shl 8) or b

	companion object {
		fun rgba(r: Int, g: Int, b: Int, a: Int = 255): ImColor32 =
			ImColor32(((a and 0xFF) shl 24) or ((b and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (r and 0xFF))

		fun fromArgb(argb: Int): ImColor32 {
			val a = (argb ushr 24) and 0xFF
			val r = (argb ushr 16) and 0xFF
			val g = (argb ushr 8) and 0xFF
			val b = argb and 0xFF
			return rgba(r, g, b, a)
		}

		fun fromCompose(color: Color): ImColor32 = fromArgb(color.toArgb())

		fun lerp(a: ImColor32, b: ImColor32, t: Float): ImColor32 {
			val k = t.coerceIn(0f, 1f)
			val inv = 1f - k
			return rgba(
				r = (a.r * inv + b.r * k + 0.5f).toInt(),
				g = (a.g * inv + b.g * k + 0.5f).toInt(),
				b = (a.b * inv + b.b * k + 0.5f).toInt(),
				a = (a.a * inv + b.a * k + 0.5f).toInt(),
			)
		}
	}
}

/** Corner radii in `dp`, matching `Shapes.kt`. */
object ImCorners {
	const val CONTROL = 4f
	const val PANEL = 6f
	const val MODAL = 8f
}

/** Surface spacing in `dp`, matching `Shapes.kt`. */
object ImSpacing {
	const val GAP = 4f
	const val MARGIN = 6f
}

/** Motion timings in milliseconds, matching `Motion.kt`. */
object ImMotion {
	const val INSTANT_MS = 80
	const val QUICK_MS = 100
	const val FADE_MS = QUICK_MS
	const val FOLD_MS = QUICK_MS
	const val EXPAND_MS = QUICK_MS
	const val PULSE_MS = 900
	const val TOOLTIP_DELAY_MS = 400

	fun easeOutCubic(t: Float): Float {
		val u = 1f - t.coerceIn(0f, 1f)
		return 1f - u * u * u
	}

	fun easeOutQuad(t: Float): Float {
		val u = t.coerceIn(0f, 1f)
		return 1f - (1f - u) * (1f - u)
	}
}

/**
 * Strongly typed Dear ImGui color & geometry tokens carrying 1:1 parity with `ToolColors`
 * (Dark / Light / all [ThemeCatalog] presets / [CustomTheme] overrides) and `Shapes.kt`.
 */
data class ImStyleTokens(
	val isDark: Boolean,
	val windowBackground: ImColor32,
	val panelBackground: ImColor32,
	val panelElevated: ImColor32,
	val inputBackground: ImColor32,
	val controlBackground: ImColor32,
	val controlHover: ImColor32,
	val controlActive: ImColor32,
	val border: ImColor32,
	val borderHover: ImColor32,
	val divider: ImColor32,
	val accent: ImColor32,
	val patchFill: ImColor32,
	val accentHover: ImColor32,
	val accentText: ImColor32,
	val selection: ImColor32,
	val selectionText: ImColor32,
	val textPrimary: ImColor32,
	val textMuted: ImColor32,
	val textDisabled: ImColor32,
	val success: ImColor32,
	val warning: ImColor32,
	val error: ImColor32,
	val checkerLight: ImColor32,
	val checkerDark: ImColor32,
	val scrim: ImColor32,
	val highlight: ImColor32,
	val highlightContainer: ImColor32,
	val errorContainer: ImColor32,
	val codeBackground: ImColor32,
	val codeKeyword: ImColor32,
	val codeString: ImColor32,
	val codeIdentifier: ImColor32,
	val tagSystem: ImColor32,
	val tagSystemText: ImColor32,
	val tagMcp: ImColor32,
	val tagMcpText: ImColor32,
	val tagAgent: ImColor32,
	val tagAgentText: ImColor32,
	val tagUser: ImColor32,
	val tagUserText: ImColor32,
) {
	/** Applies all semantic colors and pixel-snapped `ImCorners`/`ImSpacing` metrics to [style]. */
	fun applyTo(style: ImGuiStyle, metrics: UiMetrics) {
		style.windowPadding.set(metrics.pxF(ImSpacing.MARGIN), metrics.pxF(ImSpacing.MARGIN))
		style.framePadding.set(metrics.pxF(6f), metrics.pxF(3f))
		style.cellPadding.set(metrics.pxF(4f), metrics.pxF(2f))
		style.itemSpacing.set(metrics.pxF(ImSpacing.GAP), metrics.pxF(ImSpacing.GAP))
		style.itemInnerSpacing.set(metrics.pxF(4f), metrics.pxF(3f))
		style.indentSpacing = metrics.pxF(14f)
		style.scrollbarSize = metrics.pxF(10f)
		style.grabMinSize = metrics.pxF(8f)

		style.windowRounding = metrics.pxF(ImCorners.PANEL)
		style.childRounding = metrics.pxF(ImCorners.PANEL)
		style.frameRounding = metrics.pxF(ImCorners.CONTROL)
		style.popupRounding = metrics.pxF(ImCorners.CONTROL)
		style.scrollbarRounding = metrics.pxF(ImCorners.CONTROL)
		style.grabRounding = metrics.pxF(ImCorners.CONTROL)
		style.tabRounding = metrics.pxF(ImCorners.CONTROL)

		style.windowBorderSize = 1f
		style.childBorderSize = 1f
		style.popupBorderSize = 1f
		style.frameBorderSize = 1f
		style.tabBorderSize = 0f
		style.dockingSeparatorSize = metrics.pxF(ImSpacing.GAP)

		style.setColor(ImGuiCol.Text, textPrimary.abgr)
		style.setColor(ImGuiCol.TextDisabled, textDisabled.abgr)
		style.setColor(ImGuiCol.WindowBg, panelBackground.abgr)
		style.setColor(ImGuiCol.ChildBg, panelBackground.abgr)
		style.setColor(ImGuiCol.PopupBg, panelElevated.abgr)
		style.setColor(ImGuiCol.Border, border.abgr)
		style.setColor(ImGuiCol.BorderShadow, 0)
		style.setColor(ImGuiCol.FrameBg, inputBackground.abgr)
		style.setColor(ImGuiCol.FrameBgHovered, controlHover.abgr)
		style.setColor(ImGuiCol.FrameBgActive, controlActive.abgr)
		style.setColor(ImGuiCol.TitleBg, windowBackground.abgr)
		style.setColor(ImGuiCol.TitleBgActive, panelElevated.abgr)
		style.setColor(ImGuiCol.TitleBgCollapsed, windowBackground.abgr)
		style.setColor(ImGuiCol.MenuBarBg, windowBackground.abgr)
		style.setColor(ImGuiCol.ScrollbarBg, windowBackground.abgr)
		style.setColor(ImGuiCol.ScrollbarGrab, controlBackground.abgr)
		style.setColor(ImGuiCol.ScrollbarGrabHovered, controlHover.abgr)
		style.setColor(ImGuiCol.ScrollbarGrabActive, controlActive.abgr)
		style.setColor(ImGuiCol.CheckMark, accent.abgr)
		style.setColor(ImGuiCol.SliderGrab, accent.abgr)
		style.setColor(ImGuiCol.SliderGrabActive, accentHover.abgr)
		style.setColor(ImGuiCol.Button, controlBackground.abgr)
		style.setColor(ImGuiCol.ButtonHovered, controlHover.abgr)
		style.setColor(ImGuiCol.ButtonActive, controlActive.abgr)
		style.setColor(ImGuiCol.Header, selection.abgr)
		style.setColor(ImGuiCol.HeaderHovered, controlHover.abgr)
		style.setColor(ImGuiCol.HeaderActive, selection.abgr)
		style.setColor(ImGuiCol.Separator, divider.abgr)
		style.setColor(ImGuiCol.SeparatorHovered, borderHover.abgr)
		style.setColor(ImGuiCol.SeparatorActive, accent.abgr)
		style.setColor(ImGuiCol.ResizeGrip, border.abgr)
		style.setColor(ImGuiCol.ResizeGripHovered, accentHover.abgr)
		style.setColor(ImGuiCol.ResizeGripActive, accent.abgr)
		style.setColor(ImGuiCol.Tab, windowBackground.abgr)
		style.setColor(ImGuiCol.TabHovered, controlHover.abgr)
		style.setColor(ImGuiCol.TabSelected, panelBackground.abgr)
		style.setColor(ImGuiCol.TabSelectedOverline, accent.abgr)
		style.setColor(ImGuiCol.TabDimmed, windowBackground.abgr)
		style.setColor(ImGuiCol.TabDimmedSelected, panelBackground.abgr)
		style.setColor(ImGuiCol.TabDimmedSelectedOverline, border.abgr)
		style.setColor(ImGuiCol.DockingPreview, accent.withAlpha(0.35f).abgr)
		style.setColor(ImGuiCol.DockingEmptyBg, windowBackground.abgr)
		style.setColor(ImGuiCol.PlotLines, accent.abgr)
		style.setColor(ImGuiCol.PlotLinesHovered, accentHover.abgr)
		style.setColor(ImGuiCol.PlotHistogram, highlight.abgr)
		style.setColor(ImGuiCol.PlotHistogramHovered, accentHover.abgr)
		style.setColor(ImGuiCol.TableHeaderBg, panelElevated.abgr)
		style.setColor(ImGuiCol.TableBorderStrong, border.abgr)
		style.setColor(ImGuiCol.TableBorderLight, divider.abgr)
		style.setColor(ImGuiCol.TableRowBg, 0)
		style.setColor(ImGuiCol.TableRowBgAlt, controlBackground.withAlpha(0.22f).abgr)
		style.setColor(ImGuiCol.TextSelectedBg, selection.abgr)
		style.setColor(ImGuiCol.DragDropTarget, accent.abgr)
		style.setColor(ImGuiCol.NavCursor, accent.abgr)
		style.setColor(ImGuiCol.ModalWindowDimBg, scrim.abgr)
	}

	/** Looks up any color token by its [ColorToken] key. */
	fun colorFor(token: ColorToken): ImColor32 = when (token) {
		ColorToken.WINDOW_BACKGROUND -> windowBackground
		ColorToken.PANEL_BACKGROUND -> panelBackground
		ColorToken.PANEL_ELEVATED -> panelElevated
		ColorToken.INPUT_BACKGROUND -> inputBackground
		ColorToken.SCRIM -> scrim
		ColorToken.CONTROL_BACKGROUND -> controlBackground
		ColorToken.CONTROL_HOVER -> controlHover
		ColorToken.CONTROL_ACTIVE -> controlActive
		ColorToken.BORDER -> border
		ColorToken.BORDER_HOVER -> borderHover
		ColorToken.DIVIDER -> divider
		ColorToken.ACCENT -> accent
		ColorToken.ACCENT_HOVER -> accentHover
		ColorToken.ACCENT_TEXT -> accentText
		ColorToken.SELECTION -> selection
		ColorToken.SELECTION_TEXT -> selectionText
		ColorToken.PATCH_FILL -> patchFill
		ColorToken.HIGHLIGHT -> highlight
		ColorToken.HIGHLIGHT_CONTAINER -> highlightContainer
		ColorToken.TEXT_PRIMARY -> textPrimary
		ColorToken.TEXT_MUTED -> textMuted
		ColorToken.TEXT_DISABLED -> textDisabled
		ColorToken.SUCCESS -> success
		ColorToken.WARNING -> warning
		ColorToken.ERROR -> error
		ColorToken.ERROR_CONTAINER -> errorContainer
		ColorToken.CODE_BACKGROUND -> codeBackground
		ColorToken.CODE_KEYWORD -> codeKeyword
		ColorToken.CODE_STRING -> codeString
		ColorToken.CODE_IDENTIFIER -> codeIdentifier
		ColorToken.TAG_SYSTEM -> tagSystem
		ColorToken.TAG_SYSTEM_TEXT -> tagSystemText
		ColorToken.TAG_MCP -> tagMcp
		ColorToken.TAG_MCP_TEXT -> tagMcpText
		ColorToken.TAG_AGENT -> tagAgent
		ColorToken.TAG_AGENT_TEXT -> tagAgentText
		ColorToken.TAG_USER -> tagUser
		ColorToken.TAG_USER_TEXT -> tagUserText
		ColorToken.CHECKER_LIGHT -> checkerLight
		ColorToken.CHECKER_DARK -> checkerDark
	}

	companion object {
		val Dark: ImStyleTokens by lazy { fromToolColors(ToolColors.Dark) }
		val Light: ImStyleTokens by lazy { fromToolColors(ToolColors.Light) }

		fun fromThemeId(id: String, customThemes: List<CustomTheme> = emptyList()): ImStyleTokens =
			fromToolColors(ThemeCatalog.resolve(id, customThemes))

		fun fromToolColors(c: ToolColors): ImStyleTokens = ImStyleTokens(
			isDark = c.isDark,
			windowBackground = ImColor32.fromCompose(c.windowBackground),
			panelBackground = ImColor32.fromCompose(c.panelBackground),
			panelElevated = ImColor32.fromCompose(c.panelElevated),
			inputBackground = ImColor32.fromCompose(c.inputBackground),
			controlBackground = ImColor32.fromCompose(c.controlBackground),
			controlHover = ImColor32.fromCompose(c.controlHover),
			controlActive = ImColor32.fromCompose(c.controlActive),
			border = ImColor32.fromCompose(c.border),
			borderHover = ImColor32.fromCompose(c.borderHover),
			divider = ImColor32.fromCompose(c.divider),
			accent = ImColor32.fromCompose(c.accent),
			patchFill = ImColor32.fromCompose(c.patchFill),
			accentHover = ImColor32.fromCompose(c.accentHover),
			accentText = ImColor32.fromCompose(c.accentText),
			selection = ImColor32.fromCompose(c.selection),
			selectionText = ImColor32.fromCompose(c.selectionText),
			textPrimary = ImColor32.fromCompose(c.textPrimary),
			textMuted = ImColor32.fromCompose(c.textMuted),
			textDisabled = ImColor32.fromCompose(c.textDisabled),
			success = ImColor32.fromCompose(c.success),
			warning = ImColor32.fromCompose(c.warning),
			error = ImColor32.fromCompose(c.error),
			checkerLight = ImColor32.fromCompose(c.checkerLight),
			checkerDark = ImColor32.fromCompose(c.checkerDark),
			scrim = ImColor32.fromCompose(c.scrim),
			highlight = ImColor32.fromCompose(c.highlight),
			highlightContainer = ImColor32.fromCompose(c.highlightContainer),
			errorContainer = ImColor32.fromCompose(c.errorContainer),
			codeBackground = ImColor32.fromCompose(c.codeBackground),
			codeKeyword = ImColor32.fromCompose(c.codeKeyword),
			codeString = ImColor32.fromCompose(c.codeString),
			codeIdentifier = ImColor32.fromCompose(c.codeIdentifier),
			tagSystem = ImColor32.fromCompose(c.tagSystem),
			tagSystemText = ImColor32.fromCompose(c.tagSystemText),
			tagMcp = ImColor32.fromCompose(c.tagMcp),
			tagMcpText = ImColor32.fromCompose(c.tagMcpText),
			tagAgent = ImColor32.fromCompose(c.tagAgent),
			tagAgentText = ImColor32.fromCompose(c.tagAgentText),
			tagUser = ImColor32.fromCompose(c.tagUser),
			tagUserText = ImColor32.fromCompose(c.tagUserText),
		)
	}
}
