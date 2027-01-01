/** Dropdown menu popup containers, menu rows, submenus, and section chrome for the title bar and app menus. */
package io.github.psd2live.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.LocalMenuGlide
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.MenuItemSideTip
import io.github.psd2live.ui.views.texture.glideRow
import io.github.psd2live.ui.views.texture.menuAppearance
import io.github.psd2live.ui.views.texture.menuPanel

/** How far a title bar menu's name sits in from its button's edge; its menu's labels line up with it. */
internal val MenuTitleInset = 10.dp

/** How far a menu row's label sits in from the menu's edge: the panel's padding and the row's own. */
private val MenuRowInset = 4.dp + 8.dp

/**
 * A title bar menu, on the panel every menu sits on: it grows in from its button and leaves quicker than it came, its
 * rows glide one highlight between them, and its labels line up under the button's name. Tutorial steps place the
 * menu and its spotlight in the same full-window popup.
 */
@Composable
internal fun AppSeamlessDropdownMenu(
	expanded: Boolean,
	onDismissRequest: () -> Unit,
	modifier: Modifier = Modifier,
	tutorialOverlay: (@Composable () -> Unit)? = null,
	/** Lines the menu's right edge up with the anchor's, for buttons at the right end of the bar. */
	alignEnd: Boolean = false,
	content: @Composable ColumnScope.() -> Unit,
) {
	val visibility = remember { MutableTransitionState(false) }
	visibility.targetState = expanded
	if (!visibility.currentState && !visibility.targetState) return
	val density = LocalDensity.current
	var anchorWidthPx by remember { mutableStateOf(0) }
	val gapPx = with(density) { 2.dp.roundToPx() }
	val shiftPx = with(density) { (MenuRowInset - MenuTitleInset).roundToPx() }
	val positionProvider = remember(tutorialOverlay != null, gapPx, shiftPx, alignEnd) {
		object : PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: IntRect,
				windowSize: IntSize,
				layoutDirection: LayoutDirection,
				popupContentSize: IntSize,
			): IntOffset {
				if (anchorWidthPx != anchorBounds.width) anchorWidthPx = anchorBounds.width
				return if (tutorialOverlay != null) IntOffset.Zero
				else IntOffset(
					if (alignEnd) anchorBounds.right - popupContentSize.width else (anchorBounds.left - shiftPx).coerceAtLeast(0),
					anchorBounds.bottom + gapPx,
				)
			}
		}
	}
	val minInnerWidth = with(density) { (anchorWidthPx - 8.dp.roundToPx()).coerceAtLeast(0).toDp() }
	Popup(
		popupPositionProvider = positionProvider,
		onDismissRequest = onDismissRequest,
		properties = PopupProperties(focusable = true),
	) {
		Box(if (tutorialOverlay != null) Modifier.fillMaxSize() else Modifier) {
			Box(
				(if (tutorialOverlay != null) Modifier.offset(y = 32.dp) else Modifier)
					.menuAppearance(visibility, TransformOrigin(if (alignEnd) 0.88f else 0.12f, 0f), rise = false)
					.menuPanel()
					.padding(4.dp),
			) {
				MenuGlide {
					Column(
						modifier.width(IntrinsicSize.Max).defaultMinSize(minWidth = minInnerWidth),
						verticalArrangement = Arrangement.spacedBy(1.dp),
					) { content() }
				}
			}
			// Draw after the menu, in the same popup. No cross-popup z-order or coordinate conversion.
			tutorialOverlay?.invoke()
		}
	}
}

/**
 * A menu dropping from the control it is composed beside (put both in one Box), on the panel and with the motion of
 * every menu: under the control's left edge, or above it when there is no room below, and kept inside the window.
 * The drop-in replacement for Material's DropdownMenu; [offset] shifts it from that spot.
 */
@Composable
fun AppDropdownMenu(
	expanded: Boolean,
	onDismissRequest: () -> Unit,
	modifier: Modifier = Modifier,
	offset: DpOffset = DpOffset.Zero,
	content: @Composable ColumnScope.() -> Unit,
) {
	val visibility = remember { MutableTransitionState(false) }
	visibility.targetState = expanded
	if (!visibility.currentState && !visibility.targetState) return
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	var anchorWidthPx by remember { mutableStateOf(0) }
	val gapPx = with(density) { 2.dp.roundToPx() }
	val marginPx = with(density) { 8.dp.roundToPx() }
	val shiftX = with(density) { offset.x.roundToPx() }
	val shiftY = with(density) { offset.y.roundToPx() }
	var transformOrigin by remember { mutableStateOf(TransformOrigin(0.12f, 0f)) }
	val positionProvider = remember(gapPx, marginPx, shiftX, shiftY) {
		object : PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: IntRect,
				windowSize: IntSize,
				layoutDirection: LayoutDirection,
				popupContentSize: IntSize,
			): IntOffset {
				if (anchorWidthPx != anchorBounds.width) anchorWidthPx = anchorBounds.width
				val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(0)
				val rawX = anchorBounds.left + shiftX
				val x = if (rawX <= maxX) rawX.coerceAtLeast(0) else maxX
				val below = anchorBounds.bottom + gapPx + shiftY
				val openUp = below + popupContentSize.height > windowSize.height - marginPx &&
					anchorBounds.top - gapPx - popupContentSize.height - shiftY >= 0
				val y = if (!openUp) below.coerceAtMost((windowSize.height - popupContentSize.height - marginPx).coerceAtLeast(0))
				else (anchorBounds.top - gapPx - popupContentSize.height - shiftY).coerceAtLeast(0)
				val pivotX = if (rawX > maxX) 0.88f else 0.12f
				transformOrigin = TransformOrigin(pivotX, if (openUp) 1f else 0f)
				return IntOffset(x, y)
			}
		}
	}
	val minInnerWidth = with(density) { (anchorWidthPx - 8.dp.roundToPx()).coerceAtLeast(0).toDp() }
	Popup(
		popupPositionProvider = positionProvider,
		onDismissRequest = onDismissRequest,
		properties = PopupProperties(focusable = true),
	) {
		CompositionLocalProvider(
			LocalDensity provides density,
			LocalToolColors provides colors,
			LocalToolTypography provides typography,
		) {
			Box(
				Modifier
					.menuAppearance(visibility, transformOrigin, rise = transformOrigin.pivotFractionY > 0.5f)
					.menuPanel()
					.padding(4.dp),
			) {
				MenuGlide {
					Column(
						modifier.width(IntrinsicSize.Max).defaultMinSize(minWidth = minInnerWidth),
						verticalArrangement = Arrangement.spacedBy(1.dp),
						content = content,
					)
				}
			}
		}
	}
}

/**
 * The body of a menu in a popup of its own (a filter, a sort order, a column list): the panel every menu sits on,
 * arriving as menus do, with the rows' gliding highlight. [modifier] sizes the column of rows.
 */
@Composable
fun AppMenuPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
	val visibility = remember { MutableTransitionState(false) }
	visibility.targetState = true
	Box(
		Modifier
			.menuAppearance(visibility, TransformOrigin(0.12f, 0f), rise = false)
			.menuPanel()
			.padding(4.dp),
	) {
		MenuGlide {
			Column(modifier.width(IntrinsicSize.Max), verticalArrangement = Arrangement.spacedBy(1.dp), content = content)
		}
	}
}

/**
 * A row of an app menu, in the menus' style: a rounded fill on hover (the gliding highlight inside a title bar menu),
 * an optional check, icon and tree rail, the label and its shortcut. In a menu without the gliding highlight the row
 * keeps clear of the menu's edges.
 */
@Composable
fun AppMenuItem(
	text: String,
	shortcut: String? = null,
	isChecked: Boolean? = null,
	enabled: Boolean = true,
	highlighted: Boolean = false,
	description: String? = null,
	icon: (@Composable (tint: Color) -> Unit)? = null,
	indentCheckSpace: Boolean = false,
	/**
	 * Renders the entry as a nested sub-option: a tree rail hangs off the parent's check column and
	 * the whole row shifts right. [isLastChild] closes the rail at the row's vertical center so a
	 * child group does not read as if more entries followed.
	 */
	isChild: Boolean = false,
	isLastChild: Boolean = false,
	modifier: Modifier = Modifier,
	onHover: (() -> Unit)? = null,
	/** A control of its own at the row's end, after the shortcut: a pin, say. */
	trailing: (@Composable () -> Unit)? = null,
	onClick: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val isHovered by interaction.collectIsHoveredAsState()
	LaunchedEffect(isHovered) { if (isHovered) onHover?.invoke() }
	val glide = LocalMenuGlide.current
	val fill by animateColorAsState(
		when {
			!enabled -> Color.Transparent
			highlighted -> colors.controlHover.copy(alpha = 0.5f)
			isHovered && !glide -> colors.controlHover.copy(alpha = 0.75f)
			else -> Color.Transparent
		},
		spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f),
	)
	val contentColor = if (enabled) colors.textPrimary else colors.textDisabled

	Row(
		modifier = modifier
			.then(if (glide) Modifier else Modifier.padding(horizontal = 4.dp))
			.glideRow(enabled)
			.fillMaxWidth()
			.height(26.dp)
			.clip(RoundedCornerShape(Corners.Control))
			.background(fill)
			.hoverable(interaction)
			.handCursor(enabled)
			.clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
			.padding(horizontal = 8.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		MenuItemSideTip(description, isHovered && enabled)
		Row(
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
			modifier = Modifier.weight(1f),
		) {
			if (isChild) {
				Canvas(
					modifier = Modifier
						.width(12.dp)
						.fillMaxHeight(),
				) {
					val railX = 1.dp.toPx()
					val midY = size.height / 2f
					val railColor = if (enabled) colors.border else colors.border.copy(alpha = 0.45f)
					drawLine(
						color = railColor,
						start = Offset(railX, 0f),
						end = Offset(railX, if (isLastChild) midY else size.height),
						strokeWidth = 1.dp.toPx(),
					)
					drawLine(
						color = railColor,
						start = Offset(railX, midY),
						end = Offset(size.width, midY),
						strokeWidth = 1.dp.toPx(),
					)
				}
			}
			if (isChecked != null) {
				Text(
					text = if (isChecked) "✓" else " ",
					style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Bold),
					color = if (isChecked) colors.accent else Color.Transparent,
					modifier = Modifier.width(14.dp),
				)
			} else if (indentCheckSpace) {
				Spacer(modifier = Modifier.width(14.dp))
			}
			if (icon != null) {
				Box(
					modifier = Modifier.size(15.dp),
					contentAlignment = Alignment.Center,
				) {
					icon(if (enabled && !isHovered && !highlighted) colors.textMuted else contentColor)
				}
			}
			Text(
				text = text,
				style = typography.body.copy(fontSize = 11.5.sp),
				color = contentColor,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		}

		if (!shortcut.isNullOrBlank()) {
			Spacer(modifier = Modifier.width(16.dp))
			Text(
				text = shortcut,
				style = typography.monoSmall.copy(fontSize = 10.sp),
				color = if (enabled) colors.textMuted else colors.textDisabled,
				maxLines = 1,
			)
		}
		if (trailing != null) {
			Spacer(modifier = Modifier.width(12.dp))
			trailing()
		}
	}
}

/** A row opening a second level beside it, on the same panel and with the same motion as its menu. */
@Composable
fun AppSubmenuItem(
	text: String,
	isOpen: Boolean,
	onOpen: () -> Unit,
	onDismiss: () -> Unit,
	modifier: Modifier = Modifier,
	content: @Composable ColumnScope.() -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	val interaction = remember { MutableInteractionSource() }
	val isHovered by interaction.collectIsHoveredAsState()
	LaunchedEffect(isHovered) { if (isHovered) onOpen() }
	var opensLeft by remember { mutableStateOf(false) }
	val glide = LocalMenuGlide.current
	// Open, the row keeps its fill while the pointer works the second level.
	val fill by animateColorAsState(
		when {
			isOpen -> colors.controlHover.copy(alpha = 0.75f)
			isHovered && !glide -> colors.controlHover.copy(alpha = 0.75f)
			else -> Color.Transparent
		},
		tween(Motion.Instant),
	)
	val visibility = remember { MutableTransitionState(false) }
	visibility.targetState = isOpen

	Box(
		modifier = modifier
			.then(if (glide) Modifier else Modifier.padding(horizontal = 4.dp))
			.glideRow(true)
			.fillMaxWidth(),
	) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.height(26.dp)
				.clip(RoundedCornerShape(Corners.Control))
				.background(fill)
				.hoverable(interaction)
				.handCursor()
				.clickable(interactionSource = interaction, indication = null, onClick = onOpen)
				.padding(horizontal = 8.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.SpaceBetween,
		) {
			Text(
				text = text,
				style = typography.body.copy(fontSize = 11.5.sp),
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
			IconChevron(
				expanded = false,
				modifier = Modifier.size(9.dp),
				tint = if (isOpen || isHovered) colors.textPrimary else colors.textMuted,
			)
		}

		if (visibility.currentState || visibility.targetState) {
			// The next level's first row lines up with this one, flipping left when near the right window edge
			// and clamping vertically so cascading menus never overflow off-screen.
			val inset = with(density) { 4.dp.roundToPx() }
			val margin = with(density) { 8.dp.roundToPx() }
			val positionProvider = remember(inset, margin) {
				object : PopupPositionProvider {
					override fun calculatePosition(
						anchorBounds: IntRect,
						windowSize: IntSize,
						layoutDirection: LayoutDirection,
						popupContentSize: IntSize,
					): IntOffset {
						val rightX = anchorBounds.right + inset
						val leftX = anchorBounds.left - inset - popupContentSize.width
						val flipLeft = rightX + popupContentSize.width > windowSize.width - margin &&
							(leftX >= margin || anchorBounds.left > windowSize.width - anchorBounds.right)
						if (opensLeft != flipLeft) opensLeft = flipLeft
						val x = (if (flipLeft) leftX else rightX)
							.coerceIn(margin, maxOf(margin, windowSize.width - popupContentSize.width - margin))
						val y = (anchorBounds.top - inset)
							.coerceIn(margin, maxOf(margin, windowSize.height - popupContentSize.height - margin))
						return IntOffset(x, y)
					}
				}
			}
			Popup(
				popupPositionProvider = positionProvider,
				onDismissRequest = onDismiss,
				properties = PopupProperties(focusable = false),
			) {
				CompositionLocalProvider(
					LocalDensity provides density,
					LocalToolColors provides colors,
					LocalToolTypography provides typography,
				) {
					Box(
						Modifier
							.menuAppearance(visibility, TransformOrigin(if (opensLeft) 1f else 0f, 0.1f), rise = false)
							.menuPanel()
							.padding(4.dp),
					) {
						MenuGlide {
							Column(
								Modifier.widthIn(min = 180.dp, max = 260.dp).width(IntrinsicSize.Max),
								verticalArrangement = Arrangement.spacedBy(1.dp),
							) { content() }
						}
					}
				}
			}
		}
	}
}

@Composable
fun AppMenuSeparator() {
	val colors = LocalToolColors.current
	Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp).height(1.dp).background(colors.divider))
}

@Composable
fun AppMenuHeader(text: String) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Text(
		text = text,
		style = typography.caption.copy(fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.4.sp),
		color = colors.textMuted.copy(alpha = 0.8f),
		modifier = Modifier
			.fillMaxWidth()
			.padding(start = 8.dp, end = 8.dp, top = 5.dp, bottom = 2.dp),
	)
}
