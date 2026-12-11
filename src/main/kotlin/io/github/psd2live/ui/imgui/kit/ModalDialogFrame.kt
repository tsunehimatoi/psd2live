package io.github.psd2live.ui.imgui.kit

import imgui.ImGui
import imgui.flag.ImGuiCol
import imgui.flag.ImGuiCond
import imgui.flag.ImGuiKey
import imgui.flag.ImGuiStyleVar
import imgui.flag.ImGuiWindowFlags
import imgui.type.ImBoolean

/** Visual severity tone for [ModalDialogFrame], matching `ui/components/ModalDialogFrame.kt`. */
enum class ModalTone {
	NONE,
	SUCCESS,
	WARNING,
	ERROR,
}

/** Button specification for the modal footer. Primary button is always placed last on the right. */
data class ModalAction(
	val label: String,
	val primary: Boolean = false,
	val enabled: Boolean = true,
	val onClick: () -> Unit,
)

/**
 * Standardized in-window modal dialog frame with scrim dim, tone badge, close button, scrolling
 * body, equal-height footer buttons (primary action last), and `Escape` / `Enter` keyboard handling.
 */
object ModalDialogFrame {

	/**
	 * Renders a centered modal popup when [isOpen] is true (call `ImGui.openPopup(id)` on trigger,
	 * or pass `openRequested = true` once to open automatically).
	 */
	inline fun show(
		id: String,
		title: String,
		metrics: UiMetrics,
		tokens: ImStyleTokens,
		fonts: FontManager,
		icons: IconAtlas? = null,
		widthDp: Float = 440f,
		maxHeightDp: Float = 640f,
		tone: ModalTone = ModalTone.NONE,
		subtitle: String? = null,
		dismissible: Boolean = true,
		footerActions: List<ModalAction> = emptyList(),
		crossinline onDismiss: () -> Unit = {},
		noinline onConfirm: (() -> Unit)? = null,
		crossinline footerStart: () -> Unit = {},
		crossinline body: () -> Unit,
	) {
		val viewport = ImGui.getMainViewport()
		val centerX = viewport.workPosX + viewport.workSizeX * 0.5f
		val centerY = viewport.workPosY + viewport.workSizeY * 0.5f
		val wPx = metrics.pxF(widthDp).coerceAtMost((viewport.workSizeX - metrics.pxF(48f)).coerceAtLeast(240f))
		val maxHPx = metrics.pxF(maxHeightDp).coerceAtMost((viewport.workSizeY - metrics.pxF(48f)).coerceAtLeast(180f))

		ImGui.setNextWindowPos(centerX, centerY, ImGuiCond.Appearing, 0.5f, 0.5f)
		ImGui.setNextWindowSizeConstraints(wPx, metrics.pxF(120f), wPx, maxHPx)

		val borderCol = if (tone == ModalTone.ERROR) tokens.error.withAlpha(0.75f) else tokens.border
		ImGui.pushStyleColor(ImGuiCol.PopupBg, tokens.panelBackground.abgr)
		ImGui.pushStyleColor(ImGuiCol.Border, borderCol.abgr)
		ImGui.pushStyleColor(ImGuiCol.ModalWindowDimBg, tokens.scrim.abgr)
		ImGui.pushStyleVar(ImGuiStyleVar.WindowRounding, metrics.pxF(ImCorners.MODAL))
		ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 0f, 0f)
		ImGui.pushStyleVar(ImGuiStyleVar.WindowBorderSize, 1f)

		val openFlag = ImBoolean(true)
		val flags = ImGuiWindowFlags.NoTitleBar or
			ImGuiWindowFlags.NoResize or
			ImGuiWindowFlags.AlwaysAutoResize or
			ImGuiWindowFlags.NoSavedSettings

		if (ImGui.beginPopupModal(id, openFlag, flags)) {
			val padX = metrics.pxF(16f)
			val padTop = metrics.pxF(12f)
			val padBottom = metrics.pxF(10f)
			val winW = ImGui.getWindowWidth()

			// 1. Header row
			ImGui.setCursorPos(padX, padTop)
			val headerRow = RowLayout.computeCurrentRow(RowHeight.STANDARD, metrics)
			var cursorX = ImGui.getCursorScreenPosX()

			if (tone != ModalTone.NONE) {
				val badgeR = metrics.pxF(9f)
				val badgeColor = when (tone) {
					ModalTone.SUCCESS -> tokens.success
					ModalTone.WARNING -> tokens.warning
					ModalTone.ERROR -> tokens.error
					ModalTone.NONE -> tokens.accent
				}
				val dl = ImGui.getWindowDrawList()
				val cx = cursorX + badgeR
				val cy = headerRow.centerY
				dl.addCircleFilled(cx, cy, badgeR, badgeColor.withAlpha(0.18f).abgr, 20)
				if (tone == ModalTone.SUCCESS && icons != null && icons.textureId != 0) {
					val iconSz = metrics.pxF(11f)
					icons.draw(dl, IconId.CHECK, cx - iconSz * 0.5f, cy - iconSz * 0.5f, iconSz, badgeColor)
				} else {
					val glyph = if (tone == ModalTone.SUCCESS) "✓" else "!"
					val gw = ImGui.calcTextSizeX(glyph)
					dl.addText(cx - gw * 0.5f, metrics.snap(cy - ImGui.getTextLineHeight() * 0.5f), badgeColor.abgr, glyph)
				}
				cursorX += badgeR * 2f + metrics.pxF(8f)
			}

			val closeSize = metrics.pxF(24f)
			val titleMaxW = (ImGui.getWindowPosX() + winW - padX - closeSize - metrics.pxF(8f) - cursorX).coerceAtLeast(40f)
			val titleColor = if (tone == ModalTone.ERROR) tokens.error else tokens.textPrimary
			RowLayout.positionCursorAt(cursorX, headerRow, ImGui.getTextLineHeight())
			fonts.withTitleFont {
				val truncated = PropertyGrid.truncateLabel(title, titleMaxW) { ImGui.calcTextSizeX(it) }
				ImGui.pushStyleColor(ImGuiCol.Text, titleColor.abgr)
				ImGui.textUnformatted(truncated.displayText)
				ImGui.popStyleColor()
			}

			// Close button at top right
			val closeScreenX = ImGui.getWindowPosX() + winW - metrics.pxF(10f) - closeSize
			val closeScreenY = metrics.snap(headerRow.centerY - closeSize * 0.5f)
			ImGui.setCursorScreenPos(closeScreenX, closeScreenY)
			if (!dismissible) ImGui.beginDisabled()
			ImGui.pushStyleColor(ImGuiCol.Button, 0)
			ImGui.pushStyleColor(ImGuiCol.ButtonHovered, tokens.controlHover.abgr)
			ImGui.pushStyleColor(ImGuiCol.ButtonActive, tokens.controlActive.abgr)
			val closeClicked = ImGui.button("##modal_close", closeSize, closeSize)
			ImGui.popStyleColor(3)
			if (!dismissible) ImGui.endDisabled()

			val closeTint = when {
				!dismissible -> tokens.textDisabled
				ImGui.isItemHovered() -> tokens.textPrimary
				else -> tokens.textMuted
			}
			if (icons != null && icons.textureId != 0) {
				val iconSz = metrics.pxF(10f)
				icons.draw(
					ImGui.getWindowDrawList(),
					IconId.CLOSE,
					closeScreenX + (closeSize - iconSz) * 0.5f,
					closeScreenY + (closeSize - iconSz) * 0.5f,
					iconSz,
					closeTint,
				)
			} else {
				val xw = ImGui.calcTextSizeX("×")
				ImGui.getWindowDrawList().addText(
					closeScreenX + (closeSize - xw) * 0.5f,
					metrics.snap(closeScreenY + (closeSize - ImGui.getTextLineHeight()) * 0.5f),
					closeTint.abgr,
					"×",
				)
			}

			var curY = padTop + headerRow.heightPx.toFloat()
			if (!subtitle.isNullOrBlank()) {
				ImGui.setCursorPos(padX, curY)
				ImGui.pushStyleColor(ImGuiCol.Text, tokens.textMuted.abgr)
				ImGui.pushTextWrapPos(winW - padX)
				ImGui.textWrapped(subtitle)
				ImGui.popTextWrapPos()
				ImGui.popStyleColor()
				curY = ImGui.getCursorPosY() + metrics.pxF(6f)
			} else {
				curY += metrics.pxF(6f)
			}

			// 2. Scrollable body
			val footerH = if (footerActions.isNotEmpty()) metrics.pxF(46f) else 0f
			val bodyAvailH = (maxHPx - curY - footerH - padBottom).coerceAtLeast(metrics.pxF(60f))
			ImGui.setCursorPos(0f, curY)
			ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, padX, metrics.pxF(4f))
			ImGui.beginChild("##modal_body", winW, bodyAvailH, false)
			body()
			ImGui.endChild()
			ImGui.popStyleVar()

			// 3. Footer row (divider + panelElevated strip + equal-height buttons with primary last)
			if (footerActions.isNotEmpty()) {
				val dl = ImGui.getWindowDrawList()
				val footerTopScreenY = ImGui.getCursorScreenPosY()
				val winX = ImGui.getWindowPosX()
				dl.addRectFilled(winX, footerTopScreenY, winX + winW, footerTopScreenY + footerH, tokens.panelElevated.abgr)
				val divY = metrics.lineCoord(footerTopScreenY)
				dl.addLine(winX, divY, winX + winW, divY, tokens.divider.abgr, 1f)

				val btnH = metrics.pxAtLeast1(RowHeight.STANDARD.dp).toFloat()
				val btnY = metrics.snap(footerTopScreenY + (footerH - btnH) * 0.5f)
				val btnGap = metrics.pxF(8f)

				ImGui.setCursorScreenPos(winX + padX, btnY)
				footerStart()

				// Place primary-last buttons flush right
				val ordered = footerActions.sortedBy { if (it.primary) 1 else 0 }
				val btnPadX = metrics.pxF(16f)
				val widths = ordered.map { act ->
					(ImGui.calcTextSizeX(act.label) + btnPadX * 2f).coerceAtLeast(metrics.pxF(72f))
				}
				val totalBtnW = widths.sum() + (ordered.size - 1).coerceAtLeast(0) * btnGap
				var bx = winX + winW - padX - totalBtnW
				for (i in ordered.indices) {
					val act = ordered[i]
					val bw = widths[i]
					ImGui.setCursorScreenPos(bx, btnY)
					if (!act.enabled) ImGui.beginDisabled()
					if (act.primary) {
						ImGui.pushStyleColor(ImGuiCol.Button, tokens.accent.abgr)
						ImGui.pushStyleColor(ImGuiCol.ButtonHovered, tokens.accentHover.abgr)
						ImGui.pushStyleColor(ImGuiCol.ButtonActive, tokens.accent.abgr)
						ImGui.pushStyleColor(ImGuiCol.Text, tokens.accentText.abgr)
					} else {
						ImGui.pushStyleColor(ImGuiCol.Button, tokens.controlBackground.abgr)
						ImGui.pushStyleColor(ImGuiCol.ButtonHovered, tokens.controlHover.abgr)
						ImGui.pushStyleColor(ImGuiCol.ButtonActive, tokens.controlActive.abgr)
						ImGui.pushStyleColor(ImGuiCol.Text, tokens.textPrimary.abgr)
					}
					if (ImGui.button(act.label, bw, btnH) && act.enabled) {
						act.onClick()
					}
					ImGui.popStyleColor(4)
					if (!act.enabled) ImGui.endDisabled()
					bx += bw + btnGap
				}
				ImGui.setCursorScreenPos(winX, footerTopScreenY + footerH)
				ImGui.dummy(0f, 0f)
			}

			// Keyboard Escape / Enter handling
			val escPressed = dismissible && ImGui.isKeyPressed(ImGuiKey.Escape)
			val enterPressed = !ImGui.getIO().wantTextInput &&
				(ImGui.isKeyPressed(ImGuiKey.Enter) || ImGui.isKeyPressed(ImGuiKey.KeypadEnter))

			if (closeClicked || escPressed || !openFlag.get()) {
				onDismiss()
				ImGui.closeCurrentPopup()
			} else if (enterPressed && onConfirm != null) {
				onConfirm()
			}

			ImGui.endPopup()
		}

		ImGui.popStyleVar(3)
		ImGui.popStyleColor(3)
	}
}
