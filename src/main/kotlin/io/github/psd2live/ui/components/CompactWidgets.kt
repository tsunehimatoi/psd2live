/** Core compact DCC buttons, toggles, checkboxes, radio buttons, and scrim-dismiss helpers. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor

/**
 * Click-to-dismiss for a full-window dialog scrim. Without a MaterialTheme the default indication
 * tints a hovered clickable 10% black, and the scrim is hovered whenever the pointer is in the
 * window, so the whole window brightened each time a dropdown popup took the pointer away.
 */
fun Modifier.scrimDismiss(enabled: Boolean = true, onDismiss: () -> Unit): Modifier =
	clickable(interactionSource = null, indication = null, enabled = enabled, onClick = onDismiss)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CompactTooltipWrapper(
	tooltip: String?,
	modifier: Modifier,
	content: @Composable (Modifier) -> Unit,
) {
	if (tooltip.isNullOrBlank()) {
		content(modifier)
		return
	}
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	TooltipArea(
		tooltip = {
			Surface(
				color = colors.panelElevated,
				shape = RoundedCornerShape(Corners.Control),
				border = BorderStroke(1.dp, colors.border),
				elevation = 4.dp,
			) {
				Text(
					text = tooltip,
					style = typography.caption.copy(fontSize = 10.sp),
					color = colors.textPrimary,
					modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
				)
			}
		},
		modifier = modifier,
		delayMillis = Motion.TooltipDelay,
	) {
		content(Modifier)
	}
}

/** Practical Compact Tool Button */
@Composable
fun CompactButton(
	text: String,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	isPrimary: Boolean = false,
	danger: Boolean = false,
	leadingIcon: (@Composable () -> Unit)? = null,
	height: Dp = 26.dp,
	shape: Shape = RoundedCornerShape(Corners.Control),
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()
	val isPressed by interactionSource.collectIsPressedAsState()

	val bgColor = when {
		!enabled -> colors.controlBackground.copy(alpha = 0.4f)
		danger && (isHovered || isPressed) -> colors.error.copy(alpha = 0.22f)
		danger -> colors.error.copy(alpha = 0.12f)
		isPrimary -> if (isHovered || isPressed) colors.accentHover else colors.accent
		isPressed -> colors.controlActive
		isHovered -> colors.controlHover
		else -> colors.controlBackground
	}

	val borderColor = when {
		!enabled -> colors.border.copy(alpha = 0.3f)
		danger -> colors.error.copy(alpha = if (isHovered) 0.75f else 0.5f)
		isPrimary -> colors.accent
		isHovered -> colors.borderHover
		else -> colors.border
	}

	val textColor = when {
		!enabled -> colors.textDisabled
		danger -> colors.error
		isPrimary -> colors.accentText
		else -> colors.textPrimary
	}

	Box(
		modifier = modifier
			.height(height)
			.background(bgColor, shape)
			.border(BorderStroke(1.dp, borderColor), shape)
			.hoverable(interactionSource)
			.clickable(enabled = enabled, interactionSource = interactionSource, indication = null) { onClick() }
			.handCursor(enabled)
			.padding(horizontal = 6.dp),
		contentAlignment = Alignment.Center,
	) {
		Row(
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.Center,
		) {
			if (leadingIcon != null) {
				leadingIcon()
				Spacer(Modifier.width(5.dp))
			}
			Text(
				text = text,
				style = typography.body.copy(
					fontSize = 11.sp,
					fontWeight = if (isPrimary || danger) FontWeight.Medium else FontWeight.Normal,
				),
				color = textColor,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				textAlign = TextAlign.Center,
			)
		}
	}
}

@Composable
internal fun CompactSplitButton(
	text: String,
	onClick: () -> Unit,
	optionsLabel: String,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	leadingIcon: (@Composable () -> Unit)? = null,
	height: Dp = 26.dp,
	options: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit,
) {
	var open by remember(enabled) { mutableStateOf(false) }
	val tint = if (enabled) LocalToolColors.current.textMuted else LocalToolColors.current.textDisabled
	Box(modifier) {
		Row {
			CompactButton(
				text, { open = false; onClick() }, Modifier.weight(1f), enabled, isPrimary = true,
				leadingIcon = leadingIcon, height = height,
				shape = RoundedCornerShape(topStart = Corners.Control, bottomStart = Corners.Control),
			)
			CompactIconButton(
				{ open = !open },
				enabled = enabled, tooltip = optionsLabel, size = height,
				shape = RoundedCornerShape(topEnd = Corners.Control, bottomEnd = Corners.Control), label = optionsLabel,
			) {
				IconChevron(expanded = true, tint = tint)
			}
		}
		AppDropdownMenu(expanded = open && enabled, onDismissRequest = { open = false }) { options { open = false } }
	}
}

/** Practical Compact Icon Button */
@Composable
fun CompactIconButton(
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	tooltip: String? = null,
	size: Dp = 24.dp,
	shape: Shape = RoundedCornerShape(Corners.Control),
	label: String? = null,
	content: @Composable () -> Unit,
) {
	val colors = LocalToolColors.current
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()
	val isPressed by interactionSource.collectIsPressedAsState()

	val bgColor = when {
		!enabled -> Color.Transparent
		isPressed -> colors.controlActive
		isHovered -> colors.controlHover
		else -> colors.controlBackground
	}

	CompactTooltipWrapper(tooltip = tooltip, modifier = modifier) { boxModifier ->
		Box(
			modifier = boxModifier
				.size(size)
				.background(bgColor, shape)
				.border(BorderStroke(1.dp, if (isHovered && enabled) colors.borderHover else colors.border), shape)
				.hoverable(interactionSource)
				.clickable(enabled = enabled, interactionSource = interactionSource, indication = null) { onClick() }
				.then(if (label == null) Modifier else Modifier.semantics { contentDescription = label })
				.handCursor(enabled),
			contentAlignment = Alignment.Center,
		) {
			content()
		}
	}
}

/** Compact Checkbox */
@Composable
fun CompactCheckbox(
	checked: Boolean,
	onCheckedChange: (Boolean) -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	label: String = "",
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()

	Row(
		modifier = modifier
			.hoverable(interactionSource)
			.clickable(enabled = enabled, interactionSource = interactionSource, indication = null) {
				onCheckedChange(!checked)
			}
			.handCursor(enabled)
			.padding(vertical = 2.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Box(
			modifier = Modifier
				.size(14.dp)
				.background(
					if (checked) colors.accent else colors.inputBackground,
					RoundedCornerShape(2.dp),
				)
				.border(
					BorderStroke(1.dp, if (checked) colors.accent else if (isHovered && enabled) colors.borderHover else colors.border),
					RoundedCornerShape(2.dp),
				),
			contentAlignment = Alignment.Center,
		) {
			if (checked) {
				IconCheck(modifier = Modifier.size(10.dp), tint = Color.White)
			}
		}
		if (label.isNotEmpty()) {
			Spacer(Modifier.width(6.dp))
			Text(
				text = label,
				style = typography.body.copy(fontSize = 11.5.sp),
				color = if (enabled) colors.textPrimary else colors.textDisabled,
			)
		}
	}
}

@Composable
fun CompactToggleChip(
	text: String,
	selected: Boolean,
	onToggle: () -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	leadingIcon: (@Composable () -> Unit)? = null,
	showCheckWhenSelected: Boolean = true,
	height: Dp = 22.dp,
	tooltip: String? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()
	val isPressed by interactionSource.collectIsPressedAsState()

	val bgColor = when {
		!enabled -> colors.controlBackground.copy(alpha = 0.35f)
		selected -> if (isHovered || isPressed) colors.accent.copy(alpha = 0.28f) else colors.accent.copy(alpha = 0.16f)
		isPressed -> colors.controlActive
		isHovered -> colors.controlHover
		else -> colors.controlBackground.copy(alpha = 0.65f)
	}

	val borderColor = when {
		!enabled -> colors.border.copy(alpha = 0.25f)
		selected -> colors.accent
		isHovered -> colors.borderHover
		else -> colors.border
	}

	val contentColor = when {
		!enabled -> colors.textDisabled
		selected -> colors.accent
		isHovered -> colors.textPrimary
		else -> colors.textMuted
	}

	CompactTooltipWrapper(tooltip = tooltip, modifier = modifier) { boxModifier ->
		Box(
			modifier = boxModifier
				.height(height)
				.background(bgColor, RoundedCornerShape(Corners.Control))
				.border(BorderStroke(1.dp, borderColor), RoundedCornerShape(Corners.Control))
				.hoverable(interactionSource)
				.clickable(enabled = enabled, interactionSource = interactionSource, indication = null) { onToggle() }
				.handCursor(enabled)
				.padding(horizontal = 4.dp),
			contentAlignment = Alignment.Center,
		) {
			Row(
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.Center,
			) {
				if (leadingIcon != null) {
					leadingIcon()
					if (text.isNotEmpty()) Spacer(Modifier.width(3.dp))
				} else if (selected && showCheckWhenSelected) {
					IconCheck(modifier = Modifier.size(9.dp), tint = contentColor)
					Spacer(Modifier.width(3.dp))
				}
				if (text.isNotEmpty()) Text(
					text = text,
					style = typography.body.copy(
						fontSize = 10.5.sp,
						fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
					),
					color = contentColor,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
			}
		}
	}
}

/** Compact Radio Button matching CompactCheckbox design */
@Composable
fun CompactRadioButton(
	selected: Boolean,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	label: String = "",
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()

	Row(
		modifier = modifier
			.hoverable(interactionSource)
			.clickable(enabled = enabled, interactionSource = interactionSource, indication = null, onClick = onClick)
			.padding(vertical = 2.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Box(
			modifier = Modifier
				.size(14.dp)
				.clip(CircleShape)
				.background(colors.inputBackground, CircleShape)
				.border(
					BorderStroke(1.dp, if (selected) colors.accent else if (isHovered && enabled) colors.borderHover else colors.border),
					CircleShape,
				),
			contentAlignment = Alignment.Center,
		) {
			if (selected) {
				Box(
					modifier = Modifier
						.size(6.dp)
						.clip(CircleShape)
						.background(colors.accent, CircleShape),
				)
			}
		}
		if (label.isNotEmpty()) {
			Spacer(Modifier.width(6.dp))
			Text(
				text = label,
				style = typography.body.copy(fontSize = 11.5.sp),
				color = if (enabled) colors.textPrimary else colors.textDisabled,
			)
		}
	}
}
