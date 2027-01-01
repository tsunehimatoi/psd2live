/** Compact context menus, menu rows, and floating popup positioning for desktop panels. */
package io.github.psd2live.ui.components

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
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
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.LocalMenuGlide
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideRow
import io.github.psd2live.ui.views.texture.menuAppearance
import io.github.psd2live.ui.views.texture.menuPanel
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Compact context-menu row: fixed icon column + single-line label, tight desktop ergonomics.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun CompactMenuItem(
	text: String,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	danger: Boolean = false,
	active: Boolean = false,
	trailingText: String? = null,
	trailingBadge: (@Composable () -> Unit)? = null,
	icon: (@Composable () -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var isHovered by remember { mutableStateOf(false) }

	val labelColor = when {
		!enabled -> colors.textDisabled
		danger -> colors.error
		active -> colors.accent
		else -> colors.textPrimary
	}

	// Inside a menu with the gliding highlight the row leaves its hover fill to it, as every menu row does.
	val glide = LocalMenuGlide.current
	val itemBg = when {
		!enabled -> Color.Transparent
		isHovered && danger && !glide -> colors.error.copy(alpha = 0.14f)
		isHovered && !glide -> colors.controlHover.copy(alpha = 0.75f)
		active -> colors.accent.copy(alpha = 0.12f)
		else -> Color.Transparent
	}

	Row(
		modifier = modifier
			.glideRow(enabled, danger)
			.fillMaxWidth()
			.height(26.dp)
			.clip(RoundedCornerShape(4.dp))
			.background(itemBg)
			.handCursor(enabled)
			.onPointerEvent(PointerEventType.Enter) { if (enabled) isHovered = true }
			.onPointerEvent(PointerEventType.Exit) { isHovered = false }
			.clickable(enabled = enabled, onClick = onClick)
			.padding(horizontal = 8.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.SpaceBetween,
	) {
		Row(
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(8.dp),
			modifier = Modifier.weight(1f, fill = false),
		) {
			Box(
				modifier = Modifier.size(16.dp),
				contentAlignment = Alignment.Center,
			) {
				icon?.invoke()
			}
			Text(
				text = text,
				style = typography.body.copy(
					fontSize = 11.5.sp,
					fontWeight = if (active || (isHovered && !danger)) FontWeight.Medium else FontWeight.Normal,
				),
				color = labelColor,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		}
		if (trailingBadge != null) {
			trailingBadge()
		} else if (!trailingText.isNullOrBlank()) {
			Text(
				text = trailingText,
				style = typography.monoSmall.copy(fontSize = 9.5.sp),
				color = colors.textMuted,
			)
		}
	}
}

@Composable
fun CompactMenuSection(title: String) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Text(
		text = title.uppercase(),
		style = typography.caption.copy(
			fontSize = 9.sp,
			fontWeight = FontWeight.Bold,
			letterSpacing = 0.5.sp,
		),
		color = colors.textMuted.copy(alpha = 0.8f),
		modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 5.dp, bottom = 2.dp),
	)
}

@Composable
fun CompactMenuDivider() {
	val colors = LocalToolColors.current
	Divider(
		color = colors.divider.copy(alpha = 0.6f),
		thickness = 0.5.dp,
		modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp),
	)
}

internal val LocalMenuOpensLeft = compositionLocalOf { false }

/**
 * The panels' context menu, opened at the click ([clickOffset] in the holding layout; under its left edge when zero),
 * flipping to the left of it or above it where the window runs out. It looks and moves as the canvas's context menu
 * does - frosted, fading in, scaling up from the corner at the click and rising the last few pixels into place - so
 * every right-click menu in the editor feels the same.
 */
@Composable
fun TreeContextMenu(
	expanded: Boolean,
	onDismissRequest: () -> Unit,
	clickOffset: Offset = Offset.Zero,
	modifier: Modifier = Modifier,
	minWidth: Dp = 200.dp,
	maxWidth: Dp = 270.dp,
	preferredMaxWidth: Dp? = null,
	content: @Composable ColumnScope.() -> Unit,
) {
	val expandedStates = remember { MutableTransitionState(false) }
	expandedStates.targetState = expanded
	if (!expandedStates.currentState && !expandedStates.targetState) return

	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	// The corner of the menu at the click, which it grows from.
	var corner by remember { mutableStateOf(TransformOrigin(0f, 0f)) }
	var lockedLeft by remember(expanded) { mutableStateOf<Boolean?>(null) }
	val positionProvider = remember(clickOffset, density, preferredMaxWidth) {
		object : PopupPositionProvider {
			override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
				val marginPx = with(density) { 8.dp.roundToPx() }
				val cursorPaddingPx = with(density) { 2.dp.roundToPx() }
				val mouseX = anchorBounds.left + if (clickOffset != Offset.Zero) clickOffset.x.roundToInt() else with(density) { 24.dp.roundToPx() }
				val mouseY = if (clickOffset != Offset.Zero) anchorBounds.top + clickOffset.y.roundToInt() else anchorBounds.bottom
				var x = mouseX + cursorPaddingPx
				val left = lockedLeft ?: run {
					val decided = if (preferredMaxWidth != null) {
						val neededPx = with(density) { preferredMaxWidth.roundToPx() }
						val rightSpace = windowSize.width - marginPx - x
						val leftSpace = (mouseX - cursorPaddingPx) - marginPx
						rightSpace < neededPx && leftSpace > rightSpace
					} else {
						x + popupContentSize.width > windowSize.width - marginPx
					}
					if (preferredMaxWidth != null) lockedLeft = decided
					decided
				}
				if (left) x = mouseX - popupContentSize.width - cursorPaddingPx
				x = x.coerceIn(marginPx, max(marginPx, windowSize.width - popupContentSize.width - marginPx))
				var y = mouseY + cursorPaddingPx
				val up = y + popupContentSize.height > windowSize.height - marginPx
				if (up) {
					val upY = mouseY - popupContentSize.height - cursorPaddingPx
					y = if (upY >= marginPx) upY else (windowSize.height - popupContentSize.height - marginPx)
				}
				y = y.coerceIn(marginPx, max(marginPx, windowSize.height - popupContentSize.height - marginPx))
				corner = TransformOrigin(if (left) 1f else 0f, if (up) 1f else 0f)
				return IntOffset(x, y)
			}
		}
	}

	Popup(popupPositionProvider = positionProvider, onDismissRequest = onDismissRequest, properties = PopupProperties(focusable = true)) {
		CompositionLocalProvider(
			LocalDensity provides density,
			LocalToolColors provides colors,
			LocalToolTypography provides typography,
			LocalMenuOpensLeft provides (corner.pivotFractionX == 1f),
		) {
			Column(
				modifier
					.menuAppearance(expandedStates, corner, rise = corner.pivotFractionY == 1f)
					.widthIn(min = minWidth, max = maxWidth)
					.menuPanel()
					.padding(4.dp),
			) { MenuGlide { Column(verticalArrangement = Arrangement.spacedBy(1.dp), content = content) } }
		}
	}
}
