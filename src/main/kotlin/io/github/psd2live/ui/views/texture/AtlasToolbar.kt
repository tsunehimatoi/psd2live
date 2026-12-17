package io.github.psd2live.ui.views.texture

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import io.github.psd2live.ui.theme.Corners
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.ICON_FINE
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.frostedGlass
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.onGloballyPositioned
import kotlin.math.exp
import kotlin.math.ln

/*
 * The atlas page's floating controls, in the edit canvas's language: a frosted bar like its mode bar, an accent
 * button like its mode button, chips like its deform-level chips and a menu that scales in like its mode menu.
 */

/**
 * Marks a control floating over a canvas as the canvas's chrome: presses and wheel turns that land on it, its
 * padding and the gaps between its rows included, stop here instead of reaching the canvas under it. The
 * canvas skips consumed presses, so no control has to be fenced off by a hand-kept rectangle.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.canvasChrome(): Modifier = this
	.onPointerEvent(PointerEventType.Press) { event -> event.changes.forEach { it.consume() } }
	.onPointerEvent(PointerEventType.Scroll) { event -> event.changes.forEach { it.consume() } }

/** A frosted bar of controls floating over a canvas; it lifts while hovered, as the edit canvas's mode bar does. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun FloatingBar(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
	val interactionSource = remember { MutableInteractionSource() }
	val hoveredBySource by interactionSource.collectIsHoveredAsState()
	var hoveredByEvent by remember { mutableStateOf(false) }
	val hovered = hoveredBySource || hoveredByEvent
	val elevation by animateDpAsState(if (hovered) 8.dp else 2.dp, tween(Motion.Expand))
	Row(
		modifier
			.canvasChrome()
			.frostedGlass(RoundedCornerShape(6.dp), isHovered = hovered, elevation = elevation, alpha = if (hovered) 0.88f else 0.78f)
			.hoverable(interactionSource)
			.onPointerEvent(PointerEventType.Enter) { hoveredByEvent = true }
			.onPointerEvent(PointerEventType.Exit) { hoveredByEvent = false }
			.padding(horizontal = 4.dp, vertical = 3.dp)
			.animateContentSize(tween(Motion.Expand, easing = FastOutSlowInEasing)),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(3.dp),
		content = content,
	)
}

/** Exact integer physical-pixel hairline (1 px at 100%-150% DPI, 2 px at 200%+) so borders never smear across fractional pixels. */
@Composable
internal fun hairlineDp(): Dp = with(LocalDensity.current) {
	maxOf(1, (0.65f * density).roundToInt()).toDp()
}

/** A short vertical rule between groups of a [FloatingBar]. */
@Composable
internal fun BarDivider() {
	Box(Modifier.padding(horizontal = 2.dp).height(14.dp).width(hairlineDp()).background(LocalToolColors.current.border.copy(alpha = 0.45f)))
}

/** A hover tooltip in the canvas bars' style. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BarTooltip(text: String?, content: @Composable () -> Unit) {
	if (text.isNullOrBlank()) { content(); return }
	val typography = LocalToolTypography.current
	TooltipArea(
		tooltip = {
			BarTooltipPanel {
				Text(text, style = typography.captionSmall, color = LocalToolColors.current.textPrimary,
					modifier = Modifier.widthIn(max = 280.dp).padding(horizontal = 7.dp, vertical = 4.dp))
			}
		},
		delayMillis = Motion.TooltipDelay,
	) { content() }
}

/** Shared tooltip chrome for text tips and richer thumbnail previews. */
@Composable
internal fun BarTooltipPanel(content: @Composable () -> Unit) {
	val colors = LocalToolColors.current
	Surface(color = colors.panelElevated, shape = RoundedCornerShape(4.dp), border = BorderStroke(hairlineDp(), colors.border), elevation = 4.dp) {
		content()
	}
}

/**
 * A chip of a [FloatingBar]: an optional icon and a label, accent-filled while [selected] - the edit canvas's
 * deform-level chip. [chevron] marks one that opens a menu.
 */
@Composable
internal fun BarChip(
	label: String?,
	selected: Boolean,
	onClick: () -> Unit,
	enabled: Boolean = true,
	tooltip: String? = null,
	chevron: Boolean = false,
	open: Boolean = false,
	icon: (@Composable (Color) -> Unit)? = null,
	labelSlot: (@Composable (Color) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val interactionSource = remember { MutableInteractionSource() }
	val hovered by interactionSource.collectIsHoveredAsState()
	val background by animateColorAsState(when {
		selected -> colors.accent.copy(alpha = 0.22f)
		open || hovered && enabled -> colors.controlHover.copy(alpha = 0.7f)
		else -> Color.Transparent
	}, tween(Motion.Instant))
	val tint by animateColorAsState(when {
		!enabled -> colors.textMuted.copy(alpha = 0.5f)
		selected -> colors.accent
		hovered || open -> colors.textPrimary
		else -> colors.textMuted
	}, tween(Motion.Instant))
	val hasLabel = label != null || labelSlot != null
	BarTooltip(tooltip) {
		val hairline = hairlineDp()
		Row(
			Modifier
				.height(24.dp)
				.defaultMinSize(minWidth = 24.dp)
				.clip(RoundedCornerShape(4.dp))
				.background(background)
				.border(hairline, if (selected) colors.accent.copy(alpha = 0.5f) else Color.Transparent, RoundedCornerShape(4.dp))
				.hoverable(interactionSource)
				.clickable(interactionSource = interactionSource, indication = null, enabled = enabled, onClick = onClick)
				.semantics { contentDescription = label ?: tooltip ?: "" }
				.padding(horizontal = if (!hasLabel && !chevron) 5.dp else 7.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.Center,
		) {
			if (icon != null) icon(tint)
			if (icon != null && hasLabel) Spacer(Modifier.width(5.dp))
			if (labelSlot != null) {
				labelSlot(tint)
			} else if (label != null) {
				Text(label, color = tint, fontSize = 11.sp, maxLines = 1,
					fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
			}
			if (chevron) { Spacer(Modifier.width(4.dp)); Chevron(tint, open) }
		}
	}
}

/** The menu chevron of the mode button: it turns over while its menu is open. */
@Composable
internal fun Chevron(tint: Color, open: Boolean) {
	val turn by animateFloatAsState(if (open) 180f else 0f, tween(Motion.Quick, easing = FastOutSlowInEasing))
	GridIcon(Modifier.size(10.dp).rotate(turn), tint) {
		outline(path { m(3.6f, 6.8f); l(9f, 11.8f); l(14.4f, 6.8f) }, 1.6f)
	}
}

/**
 * The bar's primary action, shaped like the edit canvas's mode button: an accent body that runs [onClick] and a
 * chevron that opens its options. [onMenu] toggles the options; [open] says they show. [emphasis] makes it a page's
 * one main action: a little taller and fuller, the same accent glass.
 */
@Composable
internal fun AccentSplitButton(
	label: String,
	icon: @Composable (Color) -> Unit,
	onClick: () -> Unit,
	open: Boolean,
	onMenu: () -> Unit,
	enabled: Boolean = true,
	tooltip: String? = null,
	menuTooltip: String? = null,
	emphasis: Boolean = false,
	showLabel: Boolean = true,
) {
	val colors = LocalToolColors.current
	val height = if (emphasis) 28.dp else 24.dp
	val body = remember { MutableInteractionSource() }
	val menu = remember { MutableInteractionSource() }
	val bodyHovered by body.collectIsHoveredAsState()
	val menuHovered by menu.collectIsHoveredAsState()
	val tint = if (enabled) colors.accent else colors.textMuted.copy(alpha = 0.6f)
	val lift = if (emphasis) 0.08f else 0f
	fun fill(hovered: Boolean, pressed: Boolean) = when {
		!enabled -> colors.accent.copy(alpha = 0.08f)
		pressed -> colors.accent.copy(alpha = 0.3f + lift)
		hovered -> colors.accent.copy(alpha = 0.26f + lift)
		else -> colors.accent.copy(alpha = 0.18f + lift)
	}
	val bodyFill by animateColorAsState(fill(bodyHovered, false), tween(Motion.Instant))
	val menuFill by animateColorAsState(fill(menuHovered, open), tween(Motion.Instant))
	val hairline = hairlineDp()
	Row(
		Modifier
			.height(height)
			.clip(RoundedCornerShape(4.dp))
			.border(hairline, colors.accent.copy(alpha = if (open) 0.75f + lift else if (enabled) 0.5f + lift * 2 else 0.2f), RoundedCornerShape(4.dp)),
		verticalAlignment = Alignment.CenterVertically,
	) {
		BarTooltip(tooltip) {
			Row(
				Modifier
					.height(height)
					.background(bodyFill)
					.hoverable(body)
					.clickable(interactionSource = body, indication = null, enabled = enabled, onClick = onClick)
					.semantics { contentDescription = label }
					.padding(start = if (emphasis) 10.dp else 6.dp, end = if (emphasis) 12.dp else 7.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				icon(tint)
				if (showLabel) {
					Spacer(Modifier.width(if (emphasis) 6.dp else 5.dp))
					Text(label, color = tint, fontSize = if (emphasis) 12.sp else 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
				}
			}
		}
		Box(Modifier.width(hairline).height(height).background(colors.accent.copy(alpha = if (enabled) 0.4f else 0.15f)))
		BarTooltip(menuTooltip) {
			Box(
				Modifier
					.height(height)
					.background(menuFill)
					.hoverable(menu)
					.clickable(interactionSource = menu, indication = null, enabled = enabled, onClick = onMenu)
					.semantics { contentDescription = menuTooltip ?: label }
					.padding(horizontal = if (emphasis) 7.dp else 5.dp),
				contentAlignment = Alignment.Center,
			) { Chevron(tint, open) }
		}
	}
}

/**
 * The bar's one-click primary action, accent-filled like [AccentSplitButton]'s body: an optional icon and a label, or
 * the icon alone when [label] is null (its name then goes in the [tooltip]). [emphasis] sizes it as [AccentSplitButton]'s.
 */
@Composable
internal fun AccentButton(label: String?, onClick: () -> Unit, enabled: Boolean = true, tooltip: String? = null,
                          emphasis: Boolean = false, icon: (@Composable (Color) -> Unit)? = null) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val tint = if (enabled) colors.accent else colors.textMuted.copy(alpha = 0.6f)
	val fill by animateColorAsState(when {
		!enabled -> colors.accent.copy(alpha = 0.08f)
		hovered -> colors.accent.copy(alpha = if (emphasis) 0.36f else 0.3f)
		else -> colors.accent.copy(alpha = if (emphasis) 0.26f else 0.2f)
	}, tween(Motion.Instant))
	val hairline = hairlineDp()
	BarTooltip(tooltip) {
		Row(
			Modifier
				.height(if (emphasis) 28.dp else 24.dp)
				.defaultMinSize(minWidth = 24.dp)
				.clip(RoundedCornerShape(4.dp))
				.background(fill)
				.border(hairline, colors.accent.copy(alpha = if (enabled) (if (emphasis) 0.7f else 0.55f) else 0.2f), RoundedCornerShape(4.dp))
				.hoverable(interaction)
				.clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
				.semantics { contentDescription = label ?: tooltip ?: "" }
				.padding(horizontal = if (label == null) 5.dp else if (emphasis) 12.dp else if (icon != null) 8.dp else 10.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.Center,
		) {
			if (icon != null) icon(tint)
			if (icon != null && label != null) Spacer(Modifier.width(if (emphasis) 6.dp else 5.dp))
			if (label != null) Text(label, color = tint, fontSize = if (emphasis) 12.sp else 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
		}
	}
}

/**
 * A menu dropping from a bar control, in the mode menu's style: frosted, scaling in from its anchor's corner.
 * Put it in the anchor's Box; [alignment] TopStart drops it under the anchor's left edge, TopEnd under its right.
 * [rise] opens it above the anchor instead, for controls at the bottom of a canvas (align the Box BottomStart).
 * When [width] is unspecified, the menu is at least as wide as its anchor control and expands to fit its content.
 */
@Composable
internal fun FloatingMenu(
	expanded: Boolean,
	onDismiss: () -> Unit,
	width: Dp = Dp.Unspecified,
	alignment: Alignment = Alignment.TopStart,
	rise: Boolean = false,
	content: @Composable ColumnScope.() -> Unit,
) {
	val visibility = remember { MutableTransitionState(false) }
	visibility.targetState = expanded
	if (!visibility.currentState && !visibility.targetState) return
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	var anchorWidthPx by remember { mutableStateOf(0) }
	val gapPx = with(density) { 4.dp.roundToPx() }
	val marginPx = with(density) { 4.dp.roundToPx() }
	val alignEnd = alignment == Alignment.TopEnd || alignment == Alignment.BottomEnd
	val positionProvider = remember(gapPx, marginPx, alignEnd, rise) {
		object : androidx.compose.ui.window.PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: androidx.compose.ui.unit.IntRect,
				windowSize: androidx.compose.ui.unit.IntSize,
				layoutDirection: androidx.compose.ui.unit.LayoutDirection,
				popupContentSize: androidx.compose.ui.unit.IntSize,
			): IntOffset {
				if (anchorWidthPx != anchorBounds.width) anchorWidthPx = anchorBounds.width
				val rawX = if (alignEnd) anchorBounds.right - popupContentSize.width else anchorBounds.left
				val x = rawX.coerceIn(marginPx, maxOf(marginPx, windowSize.width - popupContentSize.width - marginPx))
				val aboveY = anchorBounds.top - gapPx - popupContentSize.height
				val belowY = anchorBounds.bottom + gapPx
				val rawY = if (rise) {
					if (aboveY >= marginPx || aboveY >= windowSize.height - belowY - popupContentSize.height) aboveY else belowY
				} else {
					if (belowY + popupContentSize.height <= windowSize.height - marginPx || belowY + popupContentSize.height <= windowSize.height) belowY else aboveY
				}
				val y = rawY.coerceIn(marginPx, maxOf(marginPx, windowSize.height - popupContentSize.height - marginPx))
				return IntOffset(x, y)
			}
		}
	}
	val anchorMinWidth = with(density) { anchorWidthPx.toDp() }
	val minOuterWidth = if (width != Dp.Unspecified) maxOf(width, anchorMinWidth) else anchorMinWidth
	val minInnerWidth = (minOuterWidth - 8.dp).coerceAtLeast(0.dp)
	val body: @Composable () -> Unit = {
		CompositionLocalProvider(LocalDensity provides density, LocalToolColors provides colors, LocalToolTypography provides typography) {
			Box(
				Modifier
					.menuAppearance(visibility, TransformOrigin(if (alignEnd) 0.88f else 0.12f, if (rise) 1f else 0f), rise)
					.then(if (width != Dp.Unspecified) Modifier.width(minOuterWidth) else Modifier.defaultMinSize(minWidth = anchorMinWidth))
					.heightIn(max = 360.dp)
					.menuPanel()
					.padding(4.dp)
					.verticalScroll(rememberScrollState()),
			) {
				MenuGlide {
					Column(
						Modifier.width(IntrinsicSize.Max).defaultMinSize(minWidth = minInnerWidth),
						verticalArrangement = Arrangement.spacedBy(1.dp),
						content = content,
					)
				}
			}
		}
	}
	Popup(
		popupPositionProvider = positionProvider,
		onDismissRequest = onDismiss,
		properties = PopupProperties(focusable = true),
		content = body,
	)
}

/**
 * A small side popover shown to the right (or left, when near the window's right edge) of a hovered dropdown row to
 * explain an abbreviated option without covering sibling rows in the open list.
 */
@Composable
internal fun MenuItemSideTip(description: String?, visible: Boolean) {
	if (!visible || description.isNullOrBlank()) return
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	val gapPx = with(density) { 10.dp.roundToPx() }
	val marginPx = with(density) { 8.dp.roundToPx() }
	val provider = remember(gapPx, marginPx) {
		object : androidx.compose.ui.window.PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: androidx.compose.ui.unit.IntRect,
				windowSize: androidx.compose.ui.unit.IntSize,
				layoutDirection: androidx.compose.ui.unit.LayoutDirection,
				popupContentSize: androidx.compose.ui.unit.IntSize,
			): IntOffset {
				val right = anchorBounds.right + gapPx
				val left = anchorBounds.left - gapPx - popupContentSize.width
				val opensLeft = right + popupContentSize.width > windowSize.width - marginPx &&
					(left >= marginPx || anchorBounds.left > windowSize.width - anchorBounds.right)
				val x = (if (opensLeft) left else right)
					.coerceIn(marginPx, maxOf(marginPx, windowSize.width - popupContentSize.width - marginPx))
				val y = anchorBounds.top
					.coerceIn(marginPx, maxOf(marginPx, windowSize.height - popupContentSize.height - marginPx))
				return IntOffset(x, y)
			}
		}
	}
	Popup(
		popupPositionProvider = provider,
		properties = PopupProperties(focusable = false),
	) {
		CompositionLocalProvider(
			LocalDensity provides density,
			LocalToolColors provides colors,
			LocalToolTypography provides typography,
		) {
			Box(
				Modifier
					.widthIn(max = 220.dp)
					.menuPanel()
					.padding(horizontal = 8.dp, vertical = 5.dp),
			) {
				Text(
					text = description,
					style = typography.captionSmall.copy(fontSize = 10.5.sp, lineHeight = 14.5.sp),
					color = colors.textPrimary,
				)
			}
		}
	}
}

/**
 * How every menu comes and goes: fading in while it grows from [origin] and settles toward its anchor, leaving
 * quicker than it came. [rise] for a menu that opens upward from its anchor.
 */
@Composable
internal fun Modifier.menuAppearance(visibility: MutableTransitionState<Boolean>, origin: TransformOrigin, @Suppress("UNUSED_PARAMETER") rise: Boolean): Modifier {
	val transition = rememberTransition(visibility, "menu")
	val alpha by transition.animateFloat({
		if (false isTransitioningTo true) spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 2400f)
		else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f)
	}, "alpha") { if (it) 1f else 0f }
	val scale by transition.animateFloat({
		if (false isTransitioningTo true) spring(dampingRatio = 0.68f, stiffness = 2400f)
		else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f)
	}, "scale") { if (it) 1f else 0.94f }
	// Drop offscreen layer compositing once settled so open menus render directly with ClearType LCD subpixel AA.
	return if (alpha >= 0.999f && kotlin.math.abs(scale - 1f) <= 0.001f) {
		this
	} else {
		graphicsLayer {
			this.alpha = alpha; scaleX = scale; scaleY = scale
			transformOrigin = origin
		}
	}
}

/** The elevated panel every menu sits on. */
@Composable
internal fun Modifier.menuPanel(): Modifier {
	val colors = LocalToolColors.current
	val shape = RoundedCornerShape(Corners.Panel)
	return this
		.clip(shape)
		.background(colors.panelElevated, shape)
		.border(hairlineDp(), colors.border, shape)
}

/** A menu row arriving with a crisp fade-in, without sliding movement. */
@Composable
internal fun Modifier.menuArrival(index: Int): Modifier {
	val arrival = remember { androidx.compose.animation.core.Animatable(0f) }
	// Staggered on the frame clock, so it keeps time with the frames that draw it.
	LaunchedEffect(Unit) {
		if (index > 0) kotlinx.coroutines.delay((index * 8L).coerceAtMost(40L))
		arrival.animateTo(1f, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 2400f))
	}
	val a = arrival.value
	return if (a >= 0.999f) this else graphicsLayer { alpha = a }
}

/**
 * True inside a menu column whose one highlight glides to the hovered row, the way the mode menu's does: its rows
 * then leave the hover fill to it.
 */
internal val LocalMenuGlide = androidx.compose.runtime.staticCompositionLocalOf { false }

/**
 * The rows of one menu column and the one highlight that glides between them: each [glideRow] reports where it sits
 * and takes the highlight when the pointer enters it, and arrives a few milliseconds after the row above it.
 */
internal class MenuGlideHost {
	var coordinates: androidx.compose.ui.layout.LayoutCoordinates? = null
	var target by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
	var danger by mutableStateOf(false)
	private var rows = 0
	fun nextRow(): Int = rows++
}

internal val LocalMenuGlideHost = androidx.compose.runtime.staticCompositionLocalOf<MenuGlideHost?> { null }

/**
 * Gives [content] the mode menu's motion: its rows (those marked with [glideRow]) arrive one after another and one
 * highlight glides to the row under the pointer instead of each row lighting up on its own. Items marked with
 * [glideItem] take the highlight without arriving, and may sit anywhere in [content]: a grid's highlight glides
 * across as well as down.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun MenuGlide(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
	val colors = LocalToolColors.current
	val density = LocalDensity.current
	val host = remember { MenuGlideHost() }
	val target = host.target
	val glow by animateFloatAsState(if (target != null) 1f else 0f, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f))
	val highlightColor by animateColorAsState(if (host.danger) colors.error.copy(alpha = 0.14f) else colors.controlHover.copy(alpha = 0.75f), spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f))
	val left = remember { androidx.compose.animation.core.Animatable(0f) }
	val top = remember { androidx.compose.animation.core.Animatable(0f) }
	val width = remember { androidx.compose.animation.core.Animatable(0f) }
	val height = remember { androidx.compose.animation.core.Animatable(0f) }
	LaunchedEffect(target) {
		val rect = target ?: return@LaunchedEffect
		val edges = listOf(left to rect.left, top to rect.top, width to rect.width, height to rect.height)
		// Appearing, it starts on its row; moving, it glides there with a crisp slight rebound.
		if (glow < 0.05f) edges.forEach { (edge, value) -> edge.snapTo(value) }
		else kotlinx.coroutines.coroutineScope {
			edges.forEach { (edge, value) -> launch { edge.animateTo(value, spring(dampingRatio = 0.76f, stiffness = 2800f)) } }
		}
	}
	Box(modifier.onGloballyPositioned { host.coordinates = it }.onPointerEvent(PointerEventType.Exit) { host.target = null }) {
		Box(
			Modifier
				.offset { IntOffset(left.value.roundToInt(), top.value.roundToInt()) }
				.size(with(density) { width.value.toDp() }, with(density) { height.value.toDp() })
				.alpha(glow)
				.clip(RoundedCornerShape(5.dp))
				.background(highlightColor),
		)
		CompositionLocalProvider(LocalMenuGlide provides true, LocalMenuGlideHost provides host) { content() }
	}
}

/**
 * A row of a [MenuGlide] column: it arrives in turn, sliding in from its side, and takes the gliding highlight when
 * [enabled] and the pointer enters it, telling [onEnter]. Outside a [MenuGlide] it changes nothing.
 */
@Composable
internal fun Modifier.glideRow(enabled: Boolean, danger: Boolean = false, onEnter: () -> Unit = {}): Modifier {
	val host = LocalMenuGlideHost.current ?: return this
	val index = remember { host.nextRow() }
	return glideItem(enabled, onEnter, spanWidth = true, danger = danger).menuArrival(index)
}

/**
 * An item of a [MenuGlide] that takes the gliding highlight when [enabled] and the pointer enters it, telling
 * [onEnter], without a row's arrival; its own hover fill is left to the highlight. The highlight follows it when it
 * moves and leaves with it; [spanWidth] stretches it across the column, as a menu row's. Outside a [MenuGlide] it
 * changes nothing.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.glideItem(enabled: Boolean, onEnter: () -> Unit = {}, spanWidth: Boolean = false, danger: Boolean = false): Modifier {
	val host = LocalMenuGlideHost.current ?: return this
	val holder = remember { arrayOfNulls<androidx.compose.ui.geometry.Rect>(1) }
    androidx.compose.runtime.SideEffect { if (!enabled && host.target == holder[0]) host.target = null }
	androidx.compose.runtime.DisposableEffect(host) {
		onDispose { if (holder[0] != null && host.target == holder[0]) host.target = null }
	}
	return this
		.onGloballyPositioned { c ->
			host.coordinates?.takeIf { it.isAttached }?.let { panel ->
				val box = panel.localBoundingBoxOf(c, clipBounds = false)
				val bounds = if (spanWidth) box.copy(left = 0f, right = panel.size.width.toFloat()) else box
				if (holder[0] != null && host.target == holder[0]) host.target = bounds
				holder[0] = bounds
			}
		}
		.onPointerEvent(PointerEventType.Enter) { host.target = if (enabled) holder[0] else null; host.danger = enabled && danger; onEnter() }
}

/** A caption over a group of [FloatingMenu] rows. */
@Composable
internal fun FloatingMenuSection(text: String) {
	Text(text.uppercase(), color = LocalToolColors.current.textMuted.copy(alpha = 0.8f), fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold,
		letterSpacing = 0.4.sp, modifier = Modifier.padding(start = 8.dp, top = 5.dp, bottom = 2.dp))
}

/** A rule between groups of [FloatingMenu] rows. */
@Composable
internal fun FloatingMenuDivider() {
	Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp).height(0.5.dp).background(LocalToolColors.current.border.copy(alpha = 0.5f)))
}

/**
 * A pin row of a [FloatingMenu]: [label], the [value] it pins at, and a push pin - filled and accented while
 * [pinned]. A click pins or unpins.
 */
@Composable
internal fun FloatingMenuPin(label: String, value: String, pinned: Boolean, onToggle: () -> Unit, enabled: Boolean = true) {
	val colors = LocalToolColors.current
	val tint by animateColorAsState(if (pinned) colors.accent else colors.textMuted.copy(alpha = 0.8f), tween(Motion.Fade))
	FloatingMenuRow(label, onToggle, selected = pinned, enabled = enabled, trailing = value, bar = false, control = {
		io.github.psd2live.ui.components.IconPin(pinned, Modifier.size(12.dp), tint)
	})
}

/**
 * A row of a [FloatingMenu], like the mode menu's: a bar at its edge while [selected] (unless [bar] is off, for
 * rows whose [control] shows the state), an icon, a label and an optional hint under it, a trailing note or control.
 */
@Composable
internal fun FloatingMenuRow(
	label: String,
	onClick: () -> Unit,
	selected: Boolean = false,
	enabled: Boolean = true,
	hint: String? = null,
	description: String? = null,
	trailing: String? = null,
	bar: Boolean = true,
	danger: Boolean = false,
	warning: Boolean = false,
	icon: (@Composable (Color) -> Unit)? = null,
	control: (@Composable () -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val interactionSource = remember { MutableInteractionSource() }
	val hovered by interactionSource.collectIsHoveredAsState()
	val tint = when {
		!enabled -> colors.textDisabled
		danger -> colors.error
		warning -> colors.warning
		else -> colors.textPrimary
	}
	val glide = LocalMenuGlide.current
	val background by animateColorAsState(if (hovered && enabled && !glide) {
		if (danger) colors.error.copy(alpha = 0.14f) else colors.controlHover.copy(alpha = 0.75f)
	} else Color.Transparent, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f))
	val edge by animateFloatAsState(if (selected && bar) 1f else 0f, spring(dampingRatio = 0.78f, stiffness = 2800f))
	Row(
		Modifier
			.glideRow(enabled, danger)
			.fillMaxWidth()
			.defaultMinSize(minHeight = 28.dp)
			.clip(RoundedCornerShape(5.dp))
			.background(background)
			.hoverable(interactionSource)
			.clickable(interactionSource = interactionSource, indication = null, enabled = enabled, onClick = onClick)
			.semantics { contentDescription = label }
			.padding(horizontal = 6.dp, vertical = 3.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		MenuItemSideTip(description, hovered && enabled)
		Box(Modifier.width(2.dp).height(14.dp * edge).clip(CircleShape).background(colors.accent.copy(alpha = edge)))
		Spacer(Modifier.width(5.dp))
		if (icon != null) {
			Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { icon(tint) }
			Spacer(Modifier.width(7.dp))
		} else Spacer(Modifier.width(2.dp))
		Column(Modifier.weight(1f)) {
			Text(label, color = tint, fontSize = 11.5.sp,
				fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
			if (hint != null) Text(hint, color = colors.textMuted.copy(alpha = 0.8f), fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
		}
		if (trailing != null) Text(
			trailing,
			color = when {
				danger -> colors.error.copy(alpha = 0.85f)
				warning -> colors.warning.copy(alpha = 0.85f)
				else -> colors.textMuted.copy(alpha = 0.7f)
			},
			fontSize = 9.5.sp,
			maxLines = 1,
			modifier = Modifier.padding(start = 6.dp),
		)
		if (control != null) Box(Modifier.padding(start = 8.dp, end = 2.dp)) { control() }
	}
}

/** An on/off row of a [FloatingMenu]: a sliding track at the end shows [checked]. */
@Composable
internal fun FloatingMenuSwitch(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean = true,
                                hint: String? = null) {
	val colors = LocalToolColors.current
	val thumb by animateDpAsState(if (checked) 10.dp else 2.dp, tween(Motion.Fade))
	val track by animateColorAsState(when {
		!enabled -> colors.border.copy(alpha = 0.4f)
		checked -> colors.accent
		else -> colors.border
	}, tween(Motion.Fade))
	FloatingMenuRow(label, { onCheckedChange(!checked) }, selected = checked, enabled = enabled, hint = hint, bar = false, control = {
		Box(Modifier.size(20.dp, 12.dp).clip(RoundedCornerShape(6.dp)).background(track)) {
			Box(Modifier.offset(x = thumb, y = 2.dp).size(8.dp).clip(CircleShape).background(Color.White.copy(alpha = if (enabled) 1f else 0.6f)))
		}
	})
}

/**
 * A value row of a [FloatingMenu], on one line: the label, a slider and the value as [display] shows it.
 * [logarithmic] spreads a size range that runs to the document's long side so the small sizes keep their room.
 */
@Composable
internal fun FloatingMenuSlider(
	label: String,
	value: Float,
	onValueChange: (Float) -> Unit,
	valueRange: ClosedFloatingPointRange<Float>,
	display: String,
	logarithmic: Boolean = false,
	enabled: Boolean = true,
	onValueChangeStarted: () -> Unit = {},
	onValueChangeFinished: () -> Unit = {},
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(Modifier.fillMaxWidth().height(24.dp).padding(start = 9.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
		FloatingMenuValueLabel(label, enabled)
		val clamped = value.coerceIn(valueRange.start, valueRange.endInclusive)
		val slider = Modifier.weight(1f).padding(horizontal = 4.dp)
		if (logarithmic && valueRange.start > 0f) {
			val start = ln(valueRange.start)
			val end = ln(valueRange.endInclusive)
			CompactSlider(ln(clamped), { onValueChange(exp(it).coerceIn(valueRange.start, valueRange.endInclusive)) },
				valueRange = start..end, modifier = slider, height = 12.dp, enabled = enabled,
				onValueChangeStarted = onValueChangeStarted, onValueChangeFinished = onValueChangeFinished)
		} else {
			CompactSlider(clamped, onValueChange, valueRange = valueRange, modifier = slider, height = 12.dp, enabled = enabled,
				onValueChangeStarted = onValueChangeStarted, onValueChangeFinished = onValueChangeFinished)
		}
		Text(display, color = if (enabled) colors.textPrimary else colors.textMuted, style = typography.monoSmall.copy(fontSize = 9.5.sp),
			maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.width(40.dp))
	}
}

/** The label column of a [FloatingMenu]'s one-line value rows, so sliders and swatches line up. */
@Composable
private fun FloatingMenuValueLabel(label: String, enabled: Boolean) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Text(label, color = if (enabled) colors.textMuted else colors.textMuted.copy(alpha = 0.5f),
		style = typography.captionSmall, maxLines = 1,
		overflow = TextOverflow.Ellipsis, modifier = Modifier.width(54.dp))
}

/**
 * A value row of a [FloatingMenu] choosing one of a few colours: the label, then a swatch per choice, each named
 * in its tooltip, the chosen one ringed.
 */
@Composable
internal fun FloatingMenuSwatches(label: String, swatches: List<Pair<String, Color>>, selected: Int, onSelect: (Int) -> Unit) {
	val colors = LocalToolColors.current
	Row(Modifier.fillMaxWidth().height(24.dp).padding(start = 9.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
		FloatingMenuValueLabel(label, enabled = true)
		Row(Modifier.weight(1f).padding(start = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
			swatches.forEachIndexed { index, (name, color) ->
				BarTooltip(name) {
					Box(
						Modifier
							.size(20.dp)
							.glideItem(enabled = true)
							.clip(CircleShape)
							.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onSelect(index) }
							.semantics { contentDescription = name },
						contentAlignment = Alignment.Center,
					) {
						Box(
							Modifier
								.size(12.dp)
								.clip(CircleShape)
								.background(color)
								.then(if (index == selected) Modifier.border(1.5.dp, colors.textPrimary, CircleShape) else Modifier),
						)
					}
				}
			}
		}
	}
}

/**
 * A row of a [FloatingMenu] that opens a second level: its icon, label and current value, and a chevron pointing to
 * where the level opens. [open] marks the level showing; [onOpen] runs on a hover or a click.
 */
@Composable
internal fun FloatingMenuSubmenuRow(label: String, open: Boolean, onOpen: () -> Unit, trailing: String? = null,
                                    icon: (@Composable (Color) -> Unit)? = null) {
	val colors = LocalToolColors.current
	val interactionSource = remember { MutableInteractionSource() }
	val hovered by interactionSource.collectIsHoveredAsState()
	LaunchedEffect(hovered) { if (hovered) onOpen() }
	val tint = if (open || hovered) colors.textPrimary else colors.textMuted
	// Open, the row keeps its fill while the pointer works the second level; hovered, a gliding highlight may light it.
	val glide = LocalMenuGlide.current
	val background by animateColorAsState(when {
		open -> colors.controlHover.copy(alpha = 0.75f)
		hovered && !glide -> colors.controlHover.copy(alpha = 0.75f)
		else -> Color.Transparent
	}, tween(Motion.Instant))
	Row(
		Modifier
			.fillMaxWidth()
			.height(26.dp)
			.clip(RoundedCornerShape(5.dp))
			.background(background)
			.hoverable(interactionSource)
			.clickable(interactionSource = interactionSource, indication = null, onClick = onOpen)
			.semantics { contentDescription = label }
			.padding(horizontal = 6.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Spacer(Modifier.width(7.dp))
		if (icon != null) {
			Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { icon(tint) }
			Spacer(Modifier.width(7.dp))
		}
		Text(label, color = tint, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
		if (trailing != null) Text(trailing, color = colors.textMuted.copy(alpha = 0.8f), fontSize = 10.sp, maxLines = 1,
			modifier = Modifier.padding(horizontal = 4.dp))
		GridIcon(Modifier.size(10.dp).rotate(if (io.github.psd2live.ui.views.tooloptions.LocalMenuOpensLeft.current) 90f else -90f), tint) { outline(path { m(3.6f, 6.8f); l(9f, 11.8f); l(14.4f, 6.8f) }, 1.6f) }
	}
}

/**
 * A value chip of a [FloatingBar]: the label and the value. Dragging it sideways scrubs the value, the way a
 * Blender field does; a click drops a [FloatingMenuSlider] under it for a precise pick.
 * [scrub] maps a horizontal drag of one pixel to a new value from the value the drag started at.
 */
@Composable
internal fun BarValueChip(
	label: String,
	display: String,
	value: Float,
	onValueChange: (Float) -> Unit,
	valueRange: ClosedFloatingPointRange<Float>,
	scrub: (start: Float, dx: Float) -> Float,
	logarithmic: Boolean = false,
	enabled: Boolean = true,
	tooltip: String? = null,
	onCommit: () -> Unit = {},
	rise: Boolean = false,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interactionSource = remember { MutableInteractionSource() }
	val hovered by interactionSource.collectIsHoveredAsState()
	var open by remember { mutableStateOf(false) }
	var dragging by remember { mutableStateOf(false) }
	val background by animateColorAsState(when {
		dragging || open -> colors.accent.copy(alpha = 0.18f)
		hovered && enabled -> colors.controlHover.copy(alpha = 0.7f)
		else -> Color.Transparent
	}, tween(Motion.Instant))
	val currentValue by rememberUpdatedState(value)
	val change by rememberUpdatedState(onValueChange)
	val commit by rememberUpdatedState(onCommit)
	val scrubber by rememberUpdatedState(scrub)
	Box {
		BarTooltip(tooltip) {
			Row(
				Modifier
					.height(24.dp)
					.clip(RoundedCornerShape(4.dp))
					.background(background)
					.border(0.5.dp, if (dragging || open) colors.accent.copy(alpha = 0.45f) else colors.border.copy(alpha = 0.35f), RoundedCornerShape(4.dp))
					.hoverable(interactionSource)
					.pointerHoverIcon(PointerIcon(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.E_RESIZE_CURSOR)))
					.pointerInput(enabled) {
						if (!enabled) return@pointerInput
						awaitEachGesture {
							val down = awaitFirstDown()
							down.consume()
							val start = currentValue
							var moved = false
							while (true) {
								val event = awaitPointerEvent()
								val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
								if (!pointer.pressed) { pointer.consume(); break }
								val dx = pointer.position.x - down.position.x
								if (!moved && kotlin.math.abs(dx) > viewConfiguration.touchSlop / 2f) { moved = true; dragging = true }
								if (moved) change(scrubber(start, dx).coerceIn(valueRange.start, valueRange.endInclusive))
								pointer.consume()
							}
							if (moved) { dragging = false; commit() } else open = !open
						}
					}
					.semantics { contentDescription = "$label $display" }
					.padding(horizontal = 5.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Text(label, color = if (enabled) colors.textMuted else colors.textMuted.copy(alpha = 0.5f), fontSize = 10.sp, maxLines = 1)
				Spacer(Modifier.width(4.dp))
				Text(display, color = if (enabled) colors.textPrimary else colors.textMuted, style = typography.monoSmall.copy(fontSize = 10.sp), maxLines = 1)
			}
		}
		FloatingMenu(open, { open = false; commit() }, width = 200.dp, alignment = if (rise) Alignment.BottomStart else Alignment.TopStart, rise = rise) {
			FloatingMenuSlider(label, value, onValueChange, valueRange, display, logarithmic, enabled)
		}
	}
}

/**
 * A choice of a few, side by side, in the mode menu's motion: the choice in force sits on an accent pill that glides
 * to a new pick, and a second, fainter pill glides after the pointer from segment to segment. A segment shows its
 * [icon], or its [label] when it has none; [tooltip] names it.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun <T> GlidingSegments(
	choices: List<T>,
	selected: T,
	onSelect: (T) -> Unit,
	label: (T) -> String?,
	modifier: Modifier = Modifier,
	tooltip: (T) -> String? = { null },
	iconOf: (@Composable (T, Color) -> Unit)? = null,
	enabled: Boolean = true,
) {
	val colors = LocalToolColors.current
	val density = LocalDensity.current
	val bounds = remember { androidx.compose.runtime.mutableStateMapOf<Int, Pair<Float, Float>>() }
	var hovered by remember { mutableStateOf<Int?>(null) }
	val selectedIndex = choices.indexOf(selected)

	@Composable
	fun pill(index: Int?, fill: Color, edge: Color) {
		val target = index?.let { bounds[it] }
		val x = remember { androidx.compose.animation.core.Animatable(0f) }
		val w = remember { androidx.compose.animation.core.Animatable(0f) }
		val shown by animateFloatAsState(if (target != null) 1f else 0f, tween(Motion.Quick, easing = FastOutSlowInEasing))
		LaunchedEffect(target) {
			val (left, width) = target ?: return@LaunchedEffect
			// Appearing, it starts on its segment; moving, it glides there.
			if (shown < 0.05f) { x.snapTo(left); w.snapTo(width) }
			else kotlinx.coroutines.coroutineScope {
				launch { x.animateTo(left, tween(Motion.Quick, easing = FastOutSlowInEasing)) }
				launch { w.animateTo(width, tween(Motion.Quick, easing = FastOutSlowInEasing)) }
			}
		}
		Box(
			Modifier
				.offset { IntOffset(x.value.roundToInt(), 0) }
				.width(with(density) { w.value.toDp() })
				.height(22.dp)
				.alpha(shown)
				.clip(RoundedCornerShape(4.dp))
				.background(fill)
				.border(0.5.dp, edge, RoundedCornerShape(4.dp)),
		)
	}

	Box(modifier.onPointerEvent(PointerEventType.Exit) { hovered = null }, contentAlignment = Alignment.CenterStart) {
		pill(hovered?.takeIf { it != selectedIndex && enabled }, colors.controlHover.copy(alpha = 0.75f), Color.Transparent)
		pill(selectedIndex.takeIf { it >= 0 }, colors.accent.copy(alpha = 0.22f), colors.accent.copy(alpha = 0.5f))
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
			choices.forEachIndexed { i, choice ->
				val isSelected = i == selectedIndex
				val isHovered = hovered == i
				val tint by animateColorAsState(when {
					!enabled -> colors.textMuted.copy(alpha = 0.5f)
					isSelected -> colors.accent
					isHovered -> colors.textPrimary
					else -> colors.textMuted
				}, tween(Motion.Instant))
				// Measured outside the tooltip, whose own box would make every segment sit at its origin.
				Box(
					Modifier
						.onGloballyPositioned {
							val next = it.positionInParent().x to it.size.width.toFloat()
							if (bounds[i] != next) bounds[i] = next
						}
						.onPointerEvent(PointerEventType.Enter) { hovered = i },
				) {
				BarTooltip(tooltip(choice)) {
					Row(
						Modifier
							.height(22.dp)
							.defaultMinSize(minWidth = 24.dp)
							.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = enabled) { onSelect(choice) }
							.semantics { contentDescription = label(choice) ?: tooltip(choice) ?: "" }
							.padding(horizontal = if (iconOf != null && label(choice) == null) 5.dp else 7.dp),
						verticalAlignment = Alignment.CenterVertically,
						horizontalArrangement = Arrangement.Center,
					) {
						if (iconOf != null) iconOf(choice, tint)
						val text = label(choice)
						if (iconOf != null && text != null) Spacer(Modifier.width(5.dp))
						if (text != null) Text(text, color = tint, fontSize = 11.sp, maxLines = 1,
							fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium)
					}
				}
				}
			}
		}
	}
}

/** One choice of a group in a [FloatingMenu]: a radio mark at the end, filled while [selected]. */
@Composable
internal fun FloatingMenuRadio(label: String, selected: Boolean, onSelect: () -> Unit, enabled: Boolean = true, hint: String? = null,
                               description: String? = null, icon: (@Composable (Color) -> Unit)? = null) {
	FloatingMenuRow(label, onSelect, selected = selected, enabled = enabled, hint = hint, description = description, bar = false, icon = icon,
		control = { RadioMark(selected, enabled) })
}

/** A radio mark: a ring, with an accent dot while [selected]. */
@Composable
internal fun RadioMark(selected: Boolean, enabled: Boolean = true) {
	val colors = LocalToolColors.current
	val mark by animateFloatAsState(if (selected) 1f else 0f, tween(Motion.Fade, easing = FastOutSlowInEasing))
	val rim = if (selected) colors.accent else colors.textMuted.copy(alpha = 0.8f)
	GridIcon(Modifier.size(12.dp).alpha(if (enabled) 1f else 0.5f), rim) {
		ring(9f, 9f, 7.4f)
		if (mark > 0f) dot(9f, 9f, 4.2f * mark, colors.accent)
	}
}

/** The notices of the last command and the layout, one per line, in a frosted banner the user can close. */
@Composable
internal fun NoticeBanner(messages: List<Pair<String, Color>>, onClose: (() -> Unit)?, modifier: Modifier = Modifier,
                          actions: List<Pair<String, () -> Unit>> = emptyList()) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val accent = messages.firstOrNull()?.second ?: colors.warning
	Row(
		modifier
			.canvasChrome()
			.widthIn(max = 480.dp)
			.frostedGlass(RoundedCornerShape(6.dp), elevation = 4.dp, alpha = 0.9f)
			.border(0.5.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
			.padding(start = 6.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
		verticalAlignment = Alignment.Top,
	) {
		GridIcon(Modifier.padding(top = 1.dp).size(14.dp), accent) {
			// A warning triangle with its mark.
			shape(path { m(9f, 1.8f); l(16.4f, 15.6f); l(1.6f, 15.6f); z() })
			line(9f, 6.8f, 9f, 10.8f)
			dot(9f, 13.2f, 1.1f)
		}
		Column(Modifier.weight(1f, fill = false).padding(start = 6.dp, end = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
			for ((message, color) in messages) {
				Text(message, style = typography.captionSmall, color = if (color == colors.error) color else colors.textPrimary,
					maxLines = 3, overflow = TextOverflow.Ellipsis)
			}
			if (actions.isNotEmpty()) Row(Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
				for ((label, onClick) in actions) AccentButton(label, onClick)
			}
		}
		if (onClose != null) Box(Modifier.clip(RoundedCornerShape(3.dp)).clickable(onClick = onClose).padding(2.dp)) { IconClose(tint = colors.textMuted) }
	}
}

/** Arranged by mesh shape: two triangles nested in one square. */
@Composable
internal fun IconArrangeMesh(tint: Color, modifier: Modifier = Modifier) = GridIcon(modifier.size(14.dp), tint) {
	shape(path { m(2.4f, 4.6f); l(2.4f, 15.6f); l(13.4f, 15.6f); z() })
	shape(path { m(4.6f, 2.4f); l(15.6f, 2.4f); l(15.6f, 13.4f); z() })
}

/** Arranged by rectangle: two rectangles side by side. */
@Composable
internal fun IconArrangeRect(tint: Color, modifier: Modifier = Modifier) = GridIcon(modifier.size(14.dp), tint) {
	panel(2.4f, 2.6f, 5.8f, 12.8f)
	panel(9.8f, 2.6f, 5.8f, 8.4f)
}

/** Only the selection: a dashed frame round one tile. */
@Composable
internal fun IconArrangeSelection(tint: Color, modifier: Modifier = Modifier) = GridIcon(modifier.size(14.dp), tint) {
	box(2f, 2f, 14f, 14f, 1.6f, ICON_FINE, dash = floatArrayOf(1.6f, 2.6f))
	panel(5.6f, 5.6f, 6.8f, 6.8f, 1f)
}

/** The atlas budget: a stack of pages, the front one divided into tiles. */
@Composable
internal fun IconAtlasPages(tint: Color, modifier: Modifier = Modifier) = GridIcon(modifier.size(14.dp), tint) {
	behind(rectPath(2f, 5f, 11f, 11f, 1.2f)) { box(5f, 2f, 11f, 11f, 1.2f, ICON_FINE) }
	panel(2f, 5f, 11f, 11f)
	line(2f, 11.2f, 13f, 11.2f, ICON_FINE)
	line(7.4f, 5f, 7.4f, 16f, ICON_FINE)
}

/** The automatic arrangement: two tiles with a circling arrow round them. */
@Composable
internal fun IconArrangeAuto(tint: Color, modifier: Modifier = Modifier) = GridIcon(modifier.size(14.dp), tint) {
	panel(5.4f, 5.4f, 3.2f, 7.2f, 0.8f, ICON_FINE)
	panel(9.6f, 5.4f, 3.2f, 4f, 0.8f, ICON_FINE)
	arcArrow(9f, 9f, 7.2f, -60f, 210f)
}
