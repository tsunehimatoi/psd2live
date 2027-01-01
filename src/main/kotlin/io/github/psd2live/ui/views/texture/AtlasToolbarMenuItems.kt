/**
 * Row, section, action strip, switch, slider, swatch, submenu, and radio controls for [FloatingMenu].
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import kotlin.math.exp
import kotlin.math.ln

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

/** One quick-action tile in a Windows-11-style horizontal icon strip at the top of a context menu. */
internal data class FloatingMenuAction(
	val label: String,
	val tooltip: String = label,
	val enabled: Boolean = true,
	val active: Boolean = false,
	val danger: Boolean = false,
	val icon: @Composable (Color) -> Unit,
	val onClick: () -> Unit,
)

/**
 * Windows-11-style horizontal quick-action bar across the top of a context menu (e.g. Cut / Copy / Paste / Hide / Delete),
 * participating natively in the surrounding [MenuGlide] highlight and arrival animation when present.
 */
@Composable
internal fun FloatingMenuActionStrip(
	actions: List<FloatingMenuAction>,
	modifier: Modifier = Modifier,
	onHover: (() -> Unit)? = null,
) {
	if (actions.isEmpty()) return
	val colors = LocalToolColors.current
	val glide = LocalMenuGlide.current
	Row(
		modifier = modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp).menuArrival(0),
		verticalAlignment = Alignment.CenterVertically,
	) {
		actions.forEachIndexed { index, action ->
			if (index > 0) {
				Box(Modifier.width(0.5.dp).height(24.dp).background(colors.border.copy(alpha = 0.45f)))
			}
			val interactionSource = remember { MutableInteractionSource() }
			val hovered by interactionSource.collectIsHoveredAsState()
			LaunchedEffect(hovered) { if (hovered) onHover?.invoke() }
			val bg by animateColorAsState(
				when {
					!action.enabled -> Color.Transparent
					!glide && action.danger && hovered -> colors.error.copy(alpha = 0.14f)
					!glide && action.active && hovered -> colors.accent.copy(alpha = 0.20f)
					action.active && !hovered -> colors.accent.copy(alpha = 0.12f)
					!glide && hovered -> colors.controlHover.copy(alpha = 0.75f)
					else -> Color.Transparent
				},
				tween(Motion.Instant),
			)
			val iconTint = when {
				!action.enabled -> colors.textDisabled
				action.danger -> colors.error
				action.active -> colors.accent
				else -> colors.textPrimary
			}
			val labelTint = when {
				!action.enabled -> colors.textDisabled
				action.danger -> colors.error
				action.active -> colors.accent
				hovered -> colors.textPrimary
				else -> colors.textMuted
			}
			Box(Modifier.weight(1f).padding(horizontal = 1.dp)) {
				BarTooltip(action.tooltip) {
					Column(
						modifier = Modifier
							.fillMaxWidth()
							.height(42.dp)
							.glideItem(
								enabled = action.enabled,
								onEnter = { onHover?.invoke() },
								spanWidth = false,
								danger = action.danger,
							)
							.clip(RoundedCornerShape(Corners.Control))
							.background(bg)
							.hoverable(interactionSource)
							.handCursor(action.enabled)
							.clickable(
								interactionSource = interactionSource,
								indication = null,
								enabled = action.enabled,
								onClick = action.onClick,
							)
							.semantics { contentDescription = action.tooltip }
							.padding(horizontal = 2.dp, vertical = 4.dp),
						horizontalAlignment = Alignment.CenterHorizontally,
						verticalArrangement = Arrangement.Center,
					) {
						Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { action.icon(iconTint) }
						Spacer(Modifier.height(2.dp))
						Text(
							text = action.label,
							color = labelTint,
							fontSize = 9.5.sp,
							maxLines = 1,
							overflow = TextOverflow.Ellipsis,
						)
					}
				}
			}
		}
	}
}

/** A pin row of a [FloatingMenu]: [label], the [value] it pins at, and a push pin. */
@Composable
internal fun FloatingMenuPin(label: String, value: String, pinned: Boolean, onToggle: () -> Unit, enabled: Boolean = true) {
	val colors = LocalToolColors.current
	val tint by animateColorAsState(if (pinned) colors.accent else colors.textMuted.copy(alpha = 0.8f), tween(Motion.Fade))
	FloatingMenuRow(label, onToggle, selected = pinned, enabled = enabled, trailing = value, bar = false, control = {
		io.github.psd2live.ui.components.IconPin(pinned, Modifier.size(12.dp), tint)
	})
}

/** A row of a [FloatingMenu] with optional icon, label, hint, trailing note, or control. */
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

/** A value row of a [FloatingMenu], on one line: the label, a slider and the value as [display] shows it. */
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

@Composable
private fun FloatingMenuValueLabel(label: String, enabled: Boolean) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Text(label, color = if (enabled) colors.textMuted else colors.textMuted.copy(alpha = 0.5f),
		style = typography.captionSmall, maxLines = 1,
		overflow = TextOverflow.Ellipsis, modifier = Modifier.width(54.dp))
}

/** A value row of a [FloatingMenu] choosing one of a few colours. */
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

/** A row of a [FloatingMenu] that opens a second level, aligned vertically to this row. */
@Composable
internal fun FloatingMenuSubmenuRow(
	label: String,
	open: Boolean,
	onOpen: () -> Unit,
	trailing: String? = null,
	danger: Boolean = false,
	icon: (@Composable (Color) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val cascadeAnchor = io.github.psd2live.ui.views.tooloptions.LocalMenuCascadeAnchor.current
	var rowTopInRoot by remember { mutableFloatStateOf(Float.NaN) }
	val interactionSource = remember { MutableInteractionSource() }
	val hovered by interactionSource.collectIsHoveredAsState()
	val triggerOpen: () -> Unit = {
		if (!rowTopInRoot.isNaN()) cascadeAnchor?.activeRowTopInRoot = rowTopInRoot
		onOpen()
	}
	LaunchedEffect(hovered) { if (hovered) triggerOpen() }
	LaunchedEffect(open, rowTopInRoot) {
		if (open && !rowTopInRoot.isNaN()) cascadeAnchor?.activeRowTopInRoot = rowTopInRoot
	}
	val tint = when {
		danger -> colors.error
		open || hovered -> colors.textPrimary
		else -> colors.textMuted
	}
	val glide = LocalMenuGlide.current
	val background by animateColorAsState(when {
		open && danger -> colors.error.copy(alpha = 0.14f)
		open -> colors.controlHover.copy(alpha = 0.75f)
		hovered && !glide && danger -> colors.error.copy(alpha = 0.14f)
		hovered && !glide -> colors.controlHover.copy(alpha = 0.75f)
		else -> Color.Transparent
	}, tween(Motion.Instant))
	Row(
		Modifier
			.fillMaxWidth()
			.height(26.dp)
			.onGloballyPositioned { coords ->
				rowTopInRoot = coords.positionInRoot().y
				if (open) cascadeAnchor?.activeRowTopInRoot = rowTopInRoot
			}
			.clip(RoundedCornerShape(5.dp))
			.background(background)
			.hoverable(interactionSource)
			.clickable(interactionSource = interactionSource, indication = null, onClick = triggerOpen)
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
		if (trailing != null) Text(trailing, color = if (danger) colors.error.copy(alpha = 0.85f) else colors.textMuted.copy(alpha = 0.8f), fontSize = 10.sp, maxLines = 1,
			modifier = Modifier.padding(horizontal = 4.dp))
		GridIcon(Modifier.size(10.dp).rotate(if (io.github.psd2live.ui.views.tooloptions.LocalMenuOpensLeft.current) 90f else -90f), tint) { outline(path { m(3.6f, 6.8f); l(9f, 11.8f); l(14.4f, 6.8f) }, 1.6f) }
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
