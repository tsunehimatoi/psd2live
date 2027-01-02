/** Draw-order hover card, inline numeric editor, wheel stepper, and anchored popover. */
package io.github.psd2live.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed as isKeyShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.ComponentPalette
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.isPrimaryPressed
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.BarTooltip
import io.github.psd2live.ui.views.texture.menuAppearance
import io.github.psd2live.ui.views.texture.menuPanel
import io.github.psd2live.util.runBestEffort
import kotlin.math.roundToInt

private const val HOVER_CARD_MAX_CELLS = 16

@Composable
internal fun DrawOrderHoverCard(model: RigPreviewModel, group: List<DrawableOrderEntry>) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val shown = group.take(HOVER_CARD_MAX_CELLS)
	val columns = when {
		shown.size == 1 -> 1
		shown.size <= 4 -> 2
		shown.size <= 9 -> 3
		else -> 4
	}
	val cell = when (columns) {
		1 -> 150.dp
		2 -> 84.dp
		else -> 64.dp
	}
	val minOrder = group.minOf { it.effectiveOrder }.roundToInt()
	val maxOrder = group.maxOf { it.effectiveOrder }.roundToInt()
	Column(
		modifier = Modifier.padding(6.dp),
		verticalArrangement = Arrangement.spacedBy(5.dp),
	) {
		Text(
			text = buildString {
				append(tr("canvas.drawOrder.title"))
				append(": ")
				append(if (minOrder == maxOrder) "$minOrder" else "$minOrder – $maxOrder")
				if (group.size > 1) append(" · ").append(group.size)
			},
			style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		val showOrder = minOrder != maxOrder || group.any { it.isOverridden }
		shown.chunked(columns).forEach { row ->
			Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
				row.forEach { entry -> DrawOrderHoverCell(model, entry, cell, showOrder) }
			}
		}
		if (group.size > shown.size) {
			Text(
				text = "+${group.size - shown.size}",
				style = typography.caption.copy(fontSize = 10.sp),
				color = colors.textMuted,
			)
		}
	}
}

@Composable
private fun DrawOrderHoverCell(model: RigPreviewModel, entry: DrawableOrderEntry, side: Dp, showOrder: Boolean) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val awtColor = ComponentPalette.strong(entry.layerId)
	val swatch = Color(awtColor.red, awtColor.green, awtColor.blue)
	Column(modifier = Modifier.width(side), verticalArrangement = Arrangement.spacedBy(2.dp)) {
		ArtMeshPreview(
			model = model,
			drawable = entry.drawable,
			size = side,
			backdrop = ArtMeshPreviewBackdrop.Checkerboard,
			contentPadding = 4.dp,
			shape = RoundedCornerShape(2.dp),
			border = BorderStroke(if (entry.isSelected) 1.5.dp else 1.dp, if (entry.isSelected) colors.accent else colors.border),
		)
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
			Box(Modifier.size(6.dp).background(swatch, RoundedCornerShape(1.dp)))
			Text(
				text = entry.drawable.name,
				style = typography.caption.copy(fontSize = 9.sp, fontWeight = if (entry.isSelected) FontWeight.SemiBold else FontWeight.Normal),
				color = if (entry.isSelected) colors.accent else colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		}
		if (showOrder) {
			Text(
				text = buildString {
					append(entry.effectiveOrder.roundToInt())
					if (entry.isOverridden) append(" · ").append(tr("canvas.drawOrder.default", entry.defaultOrder.roundToInt()))
				},
				style = typography.caption.copy(fontSize = 9.sp, fontFamily = FontFamily.Monospace),
				color = colors.textMuted,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		}
	}
}

/** Steps a draw order integer (0..1000) from a mouse-wheel event: ±1 default, ±10 with Shift, ±100 with Ctrl/Cmd. */
internal fun stepDrawOrderByWheel(
	current: Int,
	scrollDeltaY: Float,
	shiftPressed: Boolean = false,
	primaryPressed: Boolean = false,
): Int {
	if (scrollDeltaY == 0f) return current.coerceIn(0, 1000)
	val step = when {
		primaryPressed -> 100
		shiftPressed -> 10
		else -> 1
	}
	val dir = if (scrollDeltaY < 0f) 1 else -1
	return (current + dir * step).coerceIn(0, 1000)
}

/**
 * Seamless single-line inline numeric input for Draw Order (0..1000) that blends natively into
 * [io.github.psd2live.ui.views.texture.FloatingMenuRow] and hierarchy tree rows.
 *
 * - Direct typing (auto-focused and fully selected on mount).
 * - Mouse wheel (±1 / Shift ±10 / Ctrl ±100) and Up/Down arrows edit the local draft ONLY.
 * - Changes are committed strictly on Enter or clicking the confirm check icon (`onApply` + `onDone`).
 * - Escape cancels without applying (`onCancel`).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun InlineDrawOrderInput(
	targetId: String,
	currentOrder: Float,
	defaultOrder: Float,
	isOverridden: Boolean,
	onApply: (Float) -> Unit,
	onReset: () -> Unit,
	onDone: () -> Unit,
	onCancel: () -> Unit,
	autoFocus: Boolean = true,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val inputFocus = remember { FocusRequester() }

	val initialInt = currentOrder.roundToInt().coerceIn(0, 1000)
	val fieldState = remember(targetId, initialInt) {
		val text = initialInt.toString()
		TextFieldState(initialText = text, initialSelection = TextRange(0, text.length))
	}
	LaunchedEffect(targetId, autoFocus) {
		if (autoFocus) runBestEffort("InlineDrawOrderInput.focus") { inputFocus.requestFocus() }
	}

	val parsedInt = fieldState.text.toString().toIntOrNull()
	val isValid = parsedInt != null && parsedInt in 0..1000

	fun setDraft(nextInt: Int) {
		val clamped = nextInt.coerceIn(0, 1000).toString()
		fieldState.setTextAndPlaceCursorAtEnd(clamped)
	}

	fun commit() {
		val value = fieldState.text.toString().toIntOrNull()?.coerceIn(0, 1000) ?: return
		if (value != initialInt) onApply(value.toFloat())
		onDone()
	}

	Row(
		modifier = modifier
			.onPointerEvent(PointerEventType.Scroll) { event ->
				val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
				if (deltaY != 0f) {
					val base = fieldState.text.toString().toIntOrNull() ?: initialInt
					setDraft(
						stepDrawOrderByWheel(
							current = base,
							scrollDeltaY = deltaY,
							shiftPressed = event.keyboardModifiers.isShiftPressed,
							primaryPressed = event.keyboardModifiers.isPrimaryPressed,
						),
					)
					event.changes.forEach { it.consume() }
				}
			}
			.onPreviewKeyEvent { event ->
				if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
				when (event.key) {
					Key.Enter, Key.NumPadEnter -> {
						commit()
						true
					}
					Key.Escape -> {
						onCancel()
						true
					}
					Key.DirectionUp -> {
						val base = fieldState.text.toString().toIntOrNull() ?: initialInt
						setDraft(base + if (event.isKeyShiftPressed) 10 else 1)
						true
					}
					Key.DirectionDown -> {
						val base = fieldState.text.toString().toIntOrNull() ?: initialInt
						setDraft(base - if (event.isKeyShiftPressed) 10 else 1)
						true
					}
					else -> false
				}
			},
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(3.dp),
	) {
		// Recessed compact numeric capsule matching menu / tree surface tokens
		val borderColor = if (isValid) colors.accent else colors.error
		Box(
			modifier = Modifier
				.width(46.dp)
				.height(20.dp)
				.clip(RoundedCornerShape(Corners.Control))
				.background(colors.controlBackground.copy(alpha = 0.85f))
				.border(1.dp, borderColor, RoundedCornerShape(Corners.Control))
				.padding(horizontal = 5.dp),
			contentAlignment = Alignment.CenterEnd,
		) {
			BasicTextField(
				state = fieldState,
				inputTransformation = InputTransformation {
					val raw = asCharSequence().toString()
					val filtered = raw.filter { it.isDigit() }.take(4)
					if (filtered != raw) replace(0, length, filtered)
				},
				lineLimits = TextFieldLineLimits.SingleLine,
				textStyle = typography.monoSmall.copy(
					fontSize = 10.5.sp,
					color = colors.textPrimary,
					textAlign = TextAlign.End,
				),
				cursorBrush = SolidColor(colors.accent),
				modifier = Modifier.fillMaxWidth().focusRequester(inputFocus),
			)
		}

		if (isOverridden) {
			InlineActionGlyphButton(
				tooltip = "${tr("canvas.drawOrder.reset")} (${defaultOrder.roundToInt()})",
				enabled = true,
				accent = false,
				onClick = {
					onReset()
					onDone()
				},
			) { tint ->
				IconReset(Modifier.size(11.dp), tint = tint)
			}
		}

		InlineActionGlyphButton(
			tooltip = tr("canvas.drawOrder.title"),
			enabled = isValid,
			accent = true,
			onClick = { commit() },
		) { tint ->
			IconCheck(Modifier.size(11.dp), tint = tint)
		}
	}
}

@Composable
private fun InlineActionGlyphButton(
	tooltip: String,
	enabled: Boolean,
	accent: Boolean,
	onClick: () -> Unit,
	icon: @Composable (Color) -> Unit,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val bg by animateColorAsState(
		when {
			!enabled -> Color.Transparent
			accent && hovered -> colors.accent.copy(alpha = 0.24f)
			accent -> colors.accent.copy(alpha = 0.14f)
			hovered -> colors.controlHover.copy(alpha = 0.75f)
			else -> Color.Transparent
		},
		tween(Motion.Instant),
	)
	val tint = when {
		!enabled -> colors.textDisabled
		accent -> colors.accent
		hovered -> colors.textPrimary
		else -> colors.textMuted
	}
	BarTooltip(tooltip) {
		Box(
			modifier = Modifier
				.size(20.dp)
				.clip(RoundedCornerShape(Corners.Control))
				.background(bg)
				.hoverable(interaction)
				.handCursor(enabled)
				.clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
			contentAlignment = Alignment.Center,
		) {
			icon(tint)
		}
	}
}

/**
 * Lightweight in-place single-row pill anchored directly over the clicked draw order number in the hierarchy tree
 * (or beside a tick on [DrawOrderRuler]), with zero modal chrome.
 */
@Composable
fun DrawOrderPopover(
	targetId: String,
	targetName: String,
	currentOrder: Float,
	defaultOrder: Float,
	isOverridden: Boolean,
	anchorOffset: Offset,
	onApply: (Float) -> Unit,
	onReset: () -> Unit,
	onDismiss: () -> Unit,
) {
	val density = LocalDensity.current
	val visibility = remember { MutableTransitionState(false) }
	visibility.targetState = true
	val provider = remember(anchorOffset, density) {
		object : PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: IntRect,
				windowSize: IntSize,
				layoutDirection: LayoutDirection,
				popupContentSize: IntSize,
			): IntOffset {
				val margin = with(density) { 6.dp.roundToPx() }
				// Align the pill's right edge with the clicked draw-order number and center it on that exact row.
				val rawX = anchorBounds.left + anchorOffset.x.roundToInt() - popupContentSize.width
				val maxX = (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin)
				val x = rawX.coerceIn(margin, maxX)
				val rawY = anchorBounds.top + anchorOffset.y.roundToInt() - popupContentSize.height / 2
				val maxY = (windowSize.height - popupContentSize.height - margin).coerceAtLeast(margin)
				val y = rawY.coerceIn(margin, maxY)
				return IntOffset(x, y)
			}
		}
	}
	Popup(
		popupPositionProvider = provider,
		onDismissRequest = onDismiss,
		properties = PopupProperties(focusable = true),
	) {
		Box(
			Modifier
				.menuAppearance(visibility, TransformOrigin(1f, 0.5f), rise = false)
				.menuPanel()
				.padding(horizontal = 4.dp, vertical = 2.dp),
		) {
			InlineDrawOrderInput(
				targetId = targetId,
				currentOrder = currentOrder,
				defaultOrder = defaultOrder,
				isOverridden = isOverridden,
				onApply = onApply,
				onReset = onReset,
				onDone = onDismiss,
				onCancel = onDismiss,
				autoFocus = true,
			)
		}
	}
}
