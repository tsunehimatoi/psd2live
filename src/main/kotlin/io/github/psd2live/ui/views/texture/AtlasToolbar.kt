/**
 * Floating toolbar primitives for the atlas viewport: frosted bars, chips, split/accent buttons, gliding segments, and banners.
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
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
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.frostedGlass
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/*
 * The atlas page's floating bar primitives, in the edit canvas's language: a frosted bar like its mode bar,
 * an accent button like its mode button, chips like its deform-level chips, gliding segments, and notice banners.
 * Menu container/glide primitives live in [AtlasToolbarMenus.kt], menu rows/controls in [AtlasToolbarMenuItems.kt],
 * and texture-specific icons/progress chrome in [AtlasToolbarChrome.kt].
 */

/**
 * True while the user is actively dragging a canvas gesture (stroke, marquee, handle drag, pan).
 * Floating chrome reads this to suppress hover expansion and pass pointer moves cleanly through.
 */
internal val LocalCanvasGestureActive = compositionLocalOf { false }

/**
 * Marks a control floating over a canvas as the canvas's chrome: presses and wheel turns that land on it, its
 * padding and the gaps between its rows included, stop here instead of reaching the canvas under it. The
 * canvas skips consumed presses, so no control has to be fenced off by a hand-kept rectangle.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.canvasChrome(): Modifier {
	val gestureActive = LocalCanvasGestureActive.current
	return if (gestureActive) this
	else this
		.onPointerEvent(PointerEventType.Press) { event -> event.changes.forEach { it.consume() } }
		.onPointerEvent(PointerEventType.Scroll) { event -> event.changes.forEach { it.consume() } }
}

/** A frosted bar of controls floating over a canvas; it lifts while hovered, as the edit canvas's mode bar does. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun FloatingBar(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
	val gestureActive = LocalCanvasGestureActive.current
	val interactionSource = remember { MutableInteractionSource() }
	val hoveredBySource by interactionSource.collectIsHoveredAsState()
	var hoveredByEvent by remember { mutableStateOf(false) }
	val hovered = !gestureActive && (hoveredBySource || hoveredByEvent)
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
internal fun AccentButton(
	label: String?,
	onClick: () -> Unit,
	enabled: Boolean = true,
	tooltip: String? = null,
	emphasis: Boolean = false,
	icon: (@Composable (Color) -> Unit)? = null,
) {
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
 * A value chip of a [FloatingBar]: the label and the value. Dragging it sideways scrubs the value, the way a
 * Blender field does; a click drops a [FloatingMenuSlider] under it for a precise pick.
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
 * to a new pick, and a second, fainter pill glides after the pointer from segment to segment.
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

/** The notices of the last command and the layout, one per line, in a frosted banner the user can close. */
@Composable
internal fun NoticeBanner(
	messages: List<Pair<String, Color>>,
	onClose: (() -> Unit)?,
	modifier: Modifier = Modifier,
	actions: List<Pair<String, () -> Unit>> = emptyList(),
) {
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
