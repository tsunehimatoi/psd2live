package io.github.psd2live.ui.imgui.kit

import imgui.ImGui
import imgui.flag.ImGuiCol
import imgui.flag.ImGuiStyleVar
import imgui.flag.ImGuiWindowFlags

/** Anchor corner/edge for a canvas [FloatingOverlay] bar. */
enum class OverlayAnchor {
	TOP_LEFT,
	TOP_CENTER,
	TOP_RIGHT,
	BOTTOM_LEFT,
	BOTTOM_CENTER,
	BOTTOM_RIGHT,
}

/**
 * Translucent, borderless floating canvas toolbar chrome replacing `AtlasToolbar.kt`.
 *
 * Anchored with `dp(8)` inset inside the host viewport/canvas window. Tracks pointer hit coverage
 * so clicks/wheels on the floating chrome stay consumed while empty canvas space passes through.
 */
object FloatingOverlay {

	const val CANVAS_INSET_DP = 8f

	/**
	 * Renders a floating overlay anchored inside a parent canvas region starting at
	 * `(canvasMinX, canvasMinY)` of size `(canvasW, canvasH)`.
	 * Returns `true` if the mouse pointer is currently hovering the overlay chrome.
	 */
	inline fun bar(
		id: String,
		anchor: OverlayAnchor,
		canvasMinX: Float,
		canvasMinY: Float,
		canvasW: Float,
		canvasH: Float,
		metrics: UiMetrics,
		tokens: ImStyleTokens,
		crossinline content: () -> Unit,
	): Boolean {
		val inset = metrics.pxF(CANVAS_INSET_DP)
		val pivotX = when (anchor) {
			OverlayAnchor.TOP_LEFT, OverlayAnchor.BOTTOM_LEFT -> 0f
			OverlayAnchor.TOP_CENTER, OverlayAnchor.BOTTOM_CENTER -> 0.5f
			OverlayAnchor.TOP_RIGHT, OverlayAnchor.BOTTOM_RIGHT -> 1f
		}
		val pivotY = when (anchor) {
			OverlayAnchor.TOP_LEFT, OverlayAnchor.TOP_CENTER, OverlayAnchor.TOP_RIGHT -> 0f
			OverlayAnchor.BOTTOM_LEFT, OverlayAnchor.BOTTOM_CENTER, OverlayAnchor.BOTTOM_RIGHT -> 1f
		}
		val posX = when (anchor) {
			OverlayAnchor.TOP_LEFT, OverlayAnchor.BOTTOM_LEFT -> canvasMinX + inset
			OverlayAnchor.TOP_CENTER, OverlayAnchor.BOTTOM_CENTER -> canvasMinX + canvasW * 0.5f
			OverlayAnchor.TOP_RIGHT, OverlayAnchor.BOTTOM_RIGHT -> canvasMinX + canvasW - inset
		}
		val posY = when (anchor) {
			OverlayAnchor.TOP_LEFT, OverlayAnchor.TOP_CENTER, OverlayAnchor.TOP_RIGHT -> canvasMinY + inset
			OverlayAnchor.BOTTOM_LEFT, OverlayAnchor.BOTTOM_CENTER, OverlayAnchor.BOTTOM_RIGHT -> canvasMinY + canvasH - inset
		}

		ImGui.setNextWindowPos(posX, posY, imgui.flag.ImGuiCond.Always, pivotX, pivotY)
		ImGui.setNextWindowViewport(ImGui.getWindowViewport().id)
		ImGui.pushStyleColor(ImGuiCol.WindowBg, tokens.panelElevated.withAlpha(0.84f).abgr)
		ImGui.pushStyleColor(ImGuiCol.Border, tokens.border.abgr)
		ImGui.pushStyleVar(ImGuiStyleVar.WindowRounding, metrics.pxF(ImCorners.PANEL))
		ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, metrics.pxF(6f), metrics.pxF(4f))
		ImGui.pushStyleVar(ImGuiStyleVar.WindowBorderSize, 1f)
		ImGui.pushStyleVar(ImGuiStyleVar.ItemSpacing, metrics.pxF(4f), metrics.pxF(3f))

		val flags = ImGuiWindowFlags.NoDecoration or
			ImGuiWindowFlags.NoMove or
			ImGuiWindowFlags.NoSavedSettings or
			ImGuiWindowFlags.AlwaysAutoResize or
			ImGuiWindowFlags.NoFocusOnAppearing or
			ImGuiWindowFlags.NoNav or
			ImGuiWindowFlags.NoDocking

		var hovered = false
		if (ImGui.begin(id, flags)) {
			content()
			hovered = ImGui.isWindowHovered(imgui.flag.ImGuiHoveredFlags.AllowWhenBlockedByPopup)
		}
		ImGui.end()
		ImGui.popStyleVar(4)
		ImGui.popStyleColor(2)
		return hovered
	}

	/** Accent-highlighted chip button inside a [FloatingOverlay]. */
	fun chip(
		label: String,
		selected: Boolean,
		metrics: UiMetrics,
		tokens: ImStyleTokens,
		icon: IconId? = null,
		icons: IconAtlas? = null,
		tooltip: String? = null,
		enabled: Boolean = true,
	): Boolean {
		val bg = when {
			selected -> tokens.accent.withAlpha(0.24f)
			else -> ImColor32(0)
		}
		val hoverBg = if (selected) tokens.accent.withAlpha(0.32f) else tokens.controlHover.withAlpha(0.75f)
		val textCol = when {
			!enabled -> tokens.textDisabled
			selected -> tokens.accent
			else -> tokens.textPrimary
		}

		ImGui.pushStyleColor(ImGuiCol.Button, bg.abgr)
		ImGui.pushStyleColor(ImGuiCol.ButtonHovered, hoverBg.abgr)
		ImGui.pushStyleColor(ImGuiCol.ButtonActive, tokens.controlActive.abgr)
		ImGui.pushStyleColor(ImGuiCol.Text, textCol.abgr)
		ImGui.pushStyleVar(ImGuiStyleVar.FrameRounding, metrics.pxF(ImCorners.CONTROL))
		ImGui.pushStyleVar(ImGuiStyleVar.FrameBorderSize, if (selected) 1f else 0f)
		if (selected) {
			ImGui.pushStyleColor(ImGuiCol.Border, tokens.accent.withAlpha(0.6f).abgr)
		}

		if (!enabled) ImGui.beginDisabled()
		val clicked = if (icon != null && icons != null && icons.textureId != 0 && label.isEmpty()) {
			val sz = metrics.pxF(14f)
			ImGui.button("##$icon", sz + metrics.pxF(8f), metrics.pxF(22f)).also {
				val minX = ImGui.getItemRectMinX()
				val minY = ImGui.getItemRectMinY()
				val maxX = ImGui.getItemRectMaxX()
				val maxY = ImGui.getItemRectMaxY()
				icons.draw(
					ImGui.getWindowDrawList(),
					icon,
					(minX + maxX - sz) * 0.5f,
					(minY + maxY - sz) * 0.5f,
					sz,
					textCol,
				)
			}
		} else {
			ImGui.button(label, 0f, metrics.pxF(22f))
		}
		if (!enabled) ImGui.endDisabled()

		if (selected) ImGui.popStyleColor()
		ImGui.popStyleVar(2)
		ImGui.popStyleColor(4)

		if (!tooltip.isNullOrBlank() && ImGui.isItemHovered()) {
			ImGui.beginTooltip()
			ImGui.textUnformatted(tooltip)
			ImGui.endTooltip()
		}
		return clicked && enabled
	}

	/** Vertical divider inside a horizontal [FloatingOverlay] bar. */
	fun divider(metrics: UiMetrics, tokens: ImStyleTokens) {
		val x = metrics.lineCoord(ImGui.getCursorScreenPosX() + metrics.pxF(2f))
		val y = ImGui.getCursorScreenPosY() + metrics.pxF(3f)
		val h = metrics.pxF(16f)
		ImGui.getWindowDrawList().addLine(x, y, x, y + h, tokens.divider.abgr, 1f)
		ImGui.dummy(metrics.pxF(5f), metrics.pxF(22f))
	}
}
