package io.github.psd2live.ui.imgui.kit

import imgui.ImDrawList
import imgui.ImGui
import imgui.ImGuiListClipper
import imgui.callback.ImListClipperCallback
import imgui.flag.ImGuiCol
import imgui.flag.ImGuiInputTextFlags
import imgui.flag.ImGuiKey
import imgui.flag.ImGuiMouseButton
import imgui.type.ImString
import java.util.Locale
import kotlin.math.abs

/** Kind of keyframe mark rendered along a [ParameterSliderRow] track. */
enum class KeyMarkKind {
	GRID_KEY,
	BLEND_KEY,
}

/**
 * Mutable parameter row entry consumed by [ParameterSliderList] without allocating per-frame maps.
 */
data class ParameterSliderModel(
	val id: String,
	val name: String,
	var value: Float,
	val min: Float,
	val max: Float,
	val defaultValue: Float,
	val gridKeys: FloatArray = FloatArray(0),
	val blendKeys: FloatArray = FloatArray(0),
	var locked: Boolean = false,
	var drivenByPhysics: Boolean = false,
	var highlightedKeys: FloatArray = FloatArray(0),
)

/** Callbacks from [ParameterSliderRow] interactions. */
interface ParameterSliderCallbacks {
	fun onPreviewValue(paramId: String, newValue: Float)
	fun onToggleKeyAtCurrent(paramId: String) {}
	fun onToggleLock(paramId: String) {}
	fun onCopyValue(paramId: String, value: Float) {}
}

/**
 * Pure geometry and hit-testing math for [ParameterSliderRow], isolated for headless unit testing.
 */
object ParameterSliderMath {
	const val EPS_KEY = 1e-4f

	fun normalized(value: Float, min: Float, max: Float): Float {
		val span = max - min
		if (span <= 1e-6f) return 0f
		return ((value - min) / span).coerceIn(0f, 1f)
	}

	fun xOf(trackLeft: Float, trackWidth: Float, value: Float, min: Float, max: Float): Float =
		trackLeft + normalized(value, min, max) * trackWidth.coerceAtLeast(1f)

	fun valueOf(cursorX: Float, trackLeft: Float, trackWidth: Float, min: Float, max: Float): Float {
		val t = ((cursorX - trackLeft) / trackWidth.coerceAtLeast(1f)).coerceIn(0f, 1f)
		return min + t * (max - min)
	}

	/**
	 * Computes the active fill range `[fillStartX, fillEndX]` along the slider track:
	 * - Bidirectional (`min < 0f && max > 0f`): fills from `0f` toward `value`.
	 * - Unidirectional (`min >= 0f` or `max <= 0f`): fills from `min` toward `value`.
	 */
	fun fillRangeX(
		trackLeft: Float,
		trackWidth: Float,
		value: Float,
		min: Float,
		max: Float,
	): Pair<Float, Float> {
		val clamped = value.coerceIn(min, max)
		val anchor = if (min < 0f && max > 0f) 0f else min
		val xAnchor = xOf(trackLeft, trackWidth, anchor, min, max)
		val xValue = xOf(trackLeft, trackWidth, clamped, min, max)
		return minOf(xAnchor, xValue) to maxOf(xAnchor, xValue)
	}

	/** Returns the zero-tick X position when `0f` lies strictly inside `(min, max)`, or `null`. */
	fun zeroTickX(trackLeft: Float, trackWidth: Float, min: Float, max: Float): Float? {
		if (min >= 0f || max <= 0f) return null
		return xOf(trackLeft, trackWidth, 0f, min, max)
	}

	/** True when [value] matches any key in [gridKeys] or [blendKeys] within [EPS_KEY]. */
	fun isOnKey(value: Float, gridKeys: FloatArray, blendKeys: FloatArray): Boolean {
		for (k in gridKeys) if (abs(k - value) < EPS_KEY) return true
		for (k in blendKeys) if (abs(k - value) < EPS_KEY) return true
		return false
	}

	/** Finds the nearest key within [snapRadiusPx] of [cursorX], or `null`. */
	fun hitTestKey(
		cursorX: Float,
		trackLeft: Float,
		trackWidth: Float,
		min: Float,
		max: Float,
		gridKeys: FloatArray,
		blendKeys: FloatArray,
		snapRadiusPx: Float,
	): Float? {
		var best: Float? = null
		var bestDist = snapRadiusPx
		for (k in gridKeys) {
			val d = abs(xOf(trackLeft, trackWidth, k, min, max) - cursorX)
			if (d <= bestDist) {
				bestDist = d
				best = k
			}
		}
		for (k in blendKeys) {
			val d = abs(xOf(trackLeft, trackWidth, k, min, max) - cursorX)
			if (d <= bestDist) {
				bestDist = d
				best = k
			}
		}
		return best
	}

	fun formatTabularValue(value: Float): String = String.format(Locale.US, "%.2f", value)
}

/**
 * High-frequency virtualized parameter list + `ImDrawList` slider row widget:
 * - Outer virtualization via [ImGuiListClipper] (submits only visible rows)
 * - Rounded track, bidirectional/unidirectional fill, zero-tick, key diamonds/circles, thumb with
 *   on-key white core, right-aligned Tabular Figures value box
 * - Left-click drag scrub (single [GestureGuard] undo node), click on key snaps, `Ctrl+Click`
 *   resets to default, double-click edits numeric value inline, right-click opens context menu.
 */
class ParameterSliderList(
	private val gestureGuard: GestureGuard,
	private val callbacks: ParameterSliderCallbacks,
) {
	private var editingParamId: String? = null
	private val editBuffer = ImString(32)
	private var focusEditNextFrame = false
	private var draggingParamId: String? = null
	private var contextMenuParamId: String? = null

	// Pre-allocated clipper callback avoids per-frame lambda object allocation on the hot path.
	private var activeItems: List<ParameterSliderModel> = emptyList()
	private lateinit var activeMetrics: UiMetrics
	private lateinit var activeTokens: ImStyleTokens
	private lateinit var activeFonts: FontManager
	private var activeIcons: IconAtlas? = null

	private val clipperCallback = object : ImListClipperCallback() {
		override fun accept(index: Int) {
			val item = activeItems[index]
			renderRow(item, activeMetrics, activeTokens, activeFonts, activeIcons)
		}
	}

	/** Draws a scrollable virtualized list of [items] using [ImGuiListClipper]. */
	fun render(
		id: String,
		items: List<ParameterSliderModel>,
		metrics: UiMetrics,
		tokens: ImStyleTokens,
		fonts: FontManager,
		icons: IconAtlas? = null,
		availHeightPx: Float = 0f,
	) {
		val rowH = metrics.pxAtLeast1(RowHeight.COMPACT.dp).toFloat()
		ImGui.beginChild(id, 0f, availHeightPx, false)
		activeItems = items
		activeMetrics = metrics
		activeTokens = tokens
		activeFonts = fonts
		activeIcons = icons

		ImGuiListClipper.forEach(items.size, rowH.toInt(), clipperCallback)
		renderContextPopup()
		ImGui.endChild()
	}

	/** Renders a single parameter row cleanly without per-frame heap allocations in steady state. */
	fun renderRow(
		item: ParameterSliderModel,
		metrics: UiMetrics,
		tokens: ImStyleTokens,
		fonts: FontManager,
		icons: IconAtlas? = null,
	) {
		val availW = ImGui.getContentRegionAvailX().coerceAtLeast(1f)
		val rowLeft = metrics.snap(ImGui.getCursorScreenPosX())
		val rowTop = metrics.snap(ImGui.getCursorScreenPosY())
		val rowH = metrics.pxAtLeast1(RowHeight.COMPACT.dp).toFloat()
		val centerY = metrics.lineCoord(rowTop + rowH * 0.5f)
		val gap = metrics.pxF(ImSpacing.GAP)

		val labelW = (availW * 0.34f).coerceIn(metrics.pxF(72f), metrics.pxF(140f))
		val valueW = metrics.pxF(48f)
		val iconBtnW = metrics.pxF(16f)
		val trackLeft = rowLeft + labelW + gap
		val trackRight = (rowLeft + availW - valueW - iconBtnW - gap * 2f).coerceAtLeast(trackLeft + 24f)
		val trackW = (trackRight - trackLeft).coerceAtLeast(1f)
		val valueLeft = trackRight + gap
		val lockLeft = valueLeft + valueW + gap

		val drawList = ImGui.getWindowDrawList()
		val enabled = !item.locked && !item.drivenByPhysics

		ImGui.pushID(item.id)
		try {
			// 1. Parameter name (left column)
			val nameTrunc = PropertyGrid.truncateLabel(item.name, labelW) { ImGui.calcTextSizeX(it) }
			val textY = metrics.snap(centerY - ImGui.getTextLineHeight() * 0.5f)
			val nameColor = when {
				item.drivenByPhysics -> tokens.textDisabled
				item.locked -> tokens.accent
				else -> tokens.textPrimary
			}
			drawList.addText(rowLeft, textY, nameColor.abgr, nameTrunc.displayText)

			// 2. Track interaction hitbox
			val trackInset = metrics.pxF(5f)
			val innerLeft = trackLeft + trackInset
			val innerW = (trackW - trackInset * 2f).coerceAtLeast(1f)
			ImGui.setCursorScreenPos(trackLeft, rowTop)
			ImGui.invisibleButton("##track", trackW, rowH)
			val trackHovered = ImGui.isItemHovered()
			val trackActive = ImGui.isItemActive()

			if (enabled && ImGui.isItemActivated()) {
				if (ImGui.getIO().keyCtrl) {
					gestureGuard.beginCustom(item.id)
					item.value = item.defaultValue.coerceIn(item.min, item.max)
					callbacks.onPreviewValue(item.id, item.value)
					gestureGuard.commitCustom(item.id)
					draggingParamId = null
				} else {
					draggingParamId = item.id
					gestureGuard.beginCustom(item.id)
					val mx = ImGui.getMousePosX()
					val snappedKey = ParameterSliderMath.hitTestKey(
						mx, innerLeft, innerW, item.min, item.max,
						item.gridKeys, item.blendKeys, metrics.pxF(6f),
					)
					val nextVal = snappedKey ?: ParameterSliderMath.valueOf(mx, innerLeft, innerW, item.min, item.max)
					item.value = nextVal.coerceIn(item.min, item.max)
					callbacks.onPreviewValue(item.id, item.value)
					gestureGuard.updateCustom(item.id)
				}
			} else if (enabled && trackActive && draggingParamId == item.id) {
				val mx = ImGui.getMousePosX()
				val nextVal = ParameterSliderMath.valueOf(mx, innerLeft, innerW, item.min, item.max)
				if (abs(nextVal - item.value) > 1e-5f) {
					item.value = nextVal.coerceIn(item.min, item.max)
					callbacks.onPreviewValue(item.id, item.value)
					gestureGuard.updateCustom(item.id)
				}
			} else if (draggingParamId == item.id && !trackActive) {
				draggingParamId = null
				gestureGuard.commitCustom(item.id)
			}

			if (trackHovered && ImGui.isMouseClicked(ImGuiMouseButton.Right)) {
				contextMenuParamId = item.id
				ImGui.openPopup("##param_ctx")
			}

			// 3. Draw track, zero-tick, fill bar, key diamonds/circles, and thumb via ImDrawList
			drawSliderTrack(
				drawList = drawList,
				item = item,
				trackLeft = innerLeft,
				trackW = innerW,
				centerY = centerY,
				metrics = metrics,
				tokens = tokens,
				enabled = enabled,
				hovered = trackHovered,
			)

			// 4. Right-aligned Tabular Figures value box (double-click to edit inline)
			val valBoxTop = metrics.snap(centerY - metrics.pxF(9f))
			val valBoxH = metrics.pxAtLeast1(18f).toFloat()
			if (editingParamId == item.id) {
				ImGui.setCursorScreenPos(valueLeft, valBoxTop)
				ImGui.setNextItemWidth(valueW)
				if (focusEditNextFrame) {
					ImGui.setKeyboardFocusHere()
					focusEditNextFrame = false
				}
				fonts.withTabularFont(small = true) {
					val flags = ImGuiInputTextFlags.EnterReturnsTrue or ImGuiInputTextFlags.AutoSelectAll
					val committed = ImGui.inputText("##val_edit", editBuffer, flags)
					val escaped = ImGui.isItemFocused() && ImGui.isKeyPressed(ImGuiKey.Escape)
					val deactivated = ImGui.isItemDeactivated()
					if (committed || (deactivated && !escaped)) {
						val parsed = editBuffer.get().replace(',', '.').toFloatOrNull()
						if (parsed != null && parsed.isFinite()) {
							gestureGuard.beginCustom(item.id)
							item.value = parsed.coerceIn(item.min, item.max)
							callbacks.onPreviewValue(item.id, item.value)
							gestureGuard.commitCustom(item.id)
						}
						editingParamId = null
					} else if (escaped) {
						editingParamId = null
					}
				}
			} else {
				ImGui.setCursorScreenPos(valueLeft, valBoxTop)
				ImGui.invisibleButton("##val_btn", valueW, valBoxH)
				val valHovered = ImGui.isItemHovered()
				if (enabled && valHovered && ImGui.isMouseDoubleClicked(ImGuiMouseButton.Left)) {
					editingParamId = item.id
					editBuffer.set(ParameterSliderMath.formatTabularValue(item.value))
					focusEditNextFrame = true
				}
				val boxBorder = if (valHovered && enabled) tokens.borderHover else tokens.border
				drawList.addRectFilled(valueLeft, valBoxTop, valueLeft + valueW, valBoxTop + valBoxH, tokens.inputBackground.abgr, metrics.pxF(2f))
				drawList.addRect(valueLeft, valBoxTop, valueLeft + valueW, valBoxTop + valBoxH, boxBorder.abgr, metrics.pxF(2f))

				fonts.withTabularFont(small = true) {
					val formatted = ParameterSliderMath.formatTabularValue(item.value)
					val textW = ImGui.calcTextSizeX(formatted)
					val padR = metrics.pxF(4f)
					val vx = (valueLeft + valueW - padR - textW).coerceAtLeast(valueLeft + 2f)
					val vy = metrics.snap(centerY - ImGui.getTextLineHeight() * 0.5f)
					val valColor = if (enabled) tokens.textPrimary else tokens.textDisabled
					drawList.addText(vx, vy, valColor.abgr, formatted)
				}
			}

			// 5. Lock button at row tail
			val lockTop = metrics.snap(centerY - iconBtnW * 0.5f)
			ImGui.setCursorScreenPos(lockLeft, lockTop)
			ImGui.invisibleButton("##lock_btn", iconBtnW, iconBtnW)
			val lockHovered = ImGui.isItemHovered()
			if (ImGui.isItemClicked(ImGuiMouseButton.Left)) {
				callbacks.onToggleLock(item.id)
			}
			val lockTint = when {
				item.locked -> tokens.accent
				lockHovered -> tokens.textPrimary
				else -> tokens.textMuted
			}
			if (icons != null && icons.textureId != 0) {
				val pad = metrics.pxF(2f)
				icons.draw(drawList, if (item.locked) IconId.LOCK else IconId.UNLOCK, lockLeft + pad, lockTop + pad, iconBtnW - pad * 2f, lockTint)
			} else {
				val glyph = if (item.locked) "L" else "·"
				drawList.addText(lockLeft + 4f, lockTop, lockTint.abgr, glyph)
			}

			if (nameTrunc.wasTruncated && ImGui.isMouseHoveringRect(rowLeft, rowTop, rowLeft + labelW, rowTop + rowH)) {
				ImGui.beginTooltip()
				ImGui.textUnformatted(item.name)
				ImGui.endTooltip()
			}

			ImGui.setCursorScreenPos(rowLeft, rowTop + rowH)
			ImGui.dummy(0f, 0f)
		} finally {
			ImGui.popID()
		}
	}

	private fun drawSliderTrack(
		drawList: ImDrawList,
		item: ParameterSliderModel,
		trackLeft: Float,
		trackW: Float,
		centerY: Float,
		metrics: UiMetrics,
		tokens: ImStyleTokens,
		enabled: Boolean,
		hovered: Boolean,
	) {
		val trackH = metrics.pxAtLeast1(3f).toFloat()
		val halfH = trackH * 0.5f
		val trackColor = tokens.controlBackground.abgr
		drawList.addRectFilled(trackLeft, centerY - halfH, trackLeft + trackW, centerY + halfH, trackColor, halfH)

		// Active fill bar (bidirectional from 0 when min < 0 < max, else from min)
		val (fillA, fillB) = ParameterSliderMath.fillRangeX(trackLeft, trackW, item.value, item.min, item.max)
		if (fillB - fillA > 0.5f) {
			val fillColor = if (enabled) tokens.accent.withAlpha(0.55f) else tokens.textDisabled.withAlpha(0.35f)
			drawList.addRectFilled(fillA, centerY - halfH, fillB, centerY + halfH, fillColor.abgr, halfH)
		}

		// Zero tick mark
		val zeroX = ParameterSliderMath.zeroTickX(trackLeft, trackW, item.min, item.max)
		if (zeroX != null) {
			val tickX = metrics.lineCoord(zeroX)
			val tickHalf = metrics.pxF(4f)
			drawList.addLine(tickX, centerY - tickHalf, tickX, centerY + tickHalf, tokens.borderHover.abgr, 1f)
		}

		// Keyform diamond / circle marks
		val keyR = metrics.pxF(3.0f)
		for (k in item.gridKeys) {
			val kx = ParameterSliderMath.xOf(trackLeft, trackW, k, item.min, item.max)
			val isHi = containsKey(item.highlightedKeys, k)
			drawKeyDiamond(drawList, kx, centerY, keyR, isHi, tokens)
		}
		for (k in item.blendKeys) {
			val kx = ParameterSliderMath.xOf(trackLeft, trackW, k, item.min, item.max)
			val isHi = containsKey(item.highlightedKeys, k)
			drawKeySquare(drawList, kx, centerY, keyR * 0.9f, isHi, tokens)
		}

		// Thumb with white center dot when sitting on a key
		val thumbX = ParameterSliderMath.xOf(trackLeft, trackW, item.value, item.min, item.max)
		val thumbR = metrics.pxF(if (hovered && enabled) 5.2f else 4.6f)
		val onKey = ParameterSliderMath.isOnKey(item.value, item.gridKeys, item.blendKeys)
		val thumbCol = if (enabled) tokens.accent else tokens.textDisabled
		drawList.addCircleFilled(thumbX, centerY, thumbR, thumbCol.abgr, 16)
		if (onKey && enabled) {
			drawList.addCircleFilled(thumbX, centerY, thumbR * 0.42f, tokens.accentText.abgr, 12)
		}
	}

	private fun drawKeyDiamond(
		drawList: ImDrawList,
		cx: Float,
		cy: Float,
		r: Float,
		highlighted: Boolean,
		tokens: ImStyleTokens,
	) {
		if (highlighted) {
			drawList.addQuadFilled(cx, cy - r, cx + r, cy, cx, cy + r, cx - r, cy, tokens.accent.abgr)
		} else {
			drawList.addQuadFilled(cx, cy - r, cx + r, cy, cx, cy + r, cx - r, cy, tokens.panelBackground.abgr)
			drawList.addQuad(cx, cy - r, cx + r, cy, cx, cy + r, cx - r, cy, tokens.textMuted.abgr, 1.2f)
		}
	}

	private fun drawKeySquare(
		drawList: ImDrawList,
		cx: Float,
		cy: Float,
		r: Float,
		highlighted: Boolean,
		tokens: ImStyleTokens,
	) {
		if (highlighted) {
			drawList.addRectFilled(cx - r, cy - r, cx + r, cy + r, tokens.accent.abgr, 1f)
		} else {
			drawList.addRectFilled(cx - r, cy - r, cx + r, cy + r, tokens.panelBackground.abgr, 1f)
			drawList.addRect(cx - r, cy - r, cx + r, cy + r, tokens.textMuted.abgr, 1f, 0, 1.2f)
		}
	}

	private fun renderContextPopup() {
		val targetId = contextMenuParamId ?: return
		val item = activeItems.firstOrNull { it.id == targetId } ?: return
		if (ImGui.beginPopup("##param_ctx")) {
			if (ImGui.menuItem("Key at Current", "", false, !item.locked)) {
				callbacks.onToggleKeyAtCurrent(item.id)
			}
			if (ImGui.menuItem("Reset to Default", "", false, !item.locked)) {
				gestureGuard.beginCustom(item.id)
				item.value = item.defaultValue.coerceIn(item.min, item.max)
				callbacks.onPreviewValue(item.id, item.value)
				gestureGuard.commitCustom(item.id)
			}
			if (ImGui.menuItem("Copy Value")) {
				callbacks.onCopyValue(item.id, item.value)
			}
			if (ImGui.menuItem(if (item.locked) "Unlock" else "Lock")) {
				callbacks.onToggleLock(item.id)
			}
			ImGui.endPopup()
		} else {
			contextMenuParamId = null
		}
	}

	private fun containsKey(arr: FloatArray, value: Float): Boolean {
		for (k in arr) if (abs(k - value) < ParameterSliderMath.EPS_KEY) return true
		return false
	}
}
