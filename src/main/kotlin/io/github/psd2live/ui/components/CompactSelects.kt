/** Compact dropdown and select controls backed by automatic multi-column categorized menus. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor

/** Shared dropdown menu body switching automatically between flat list and multi-column categorized grid. */
@Composable
private fun <T> CompactMenuOptions(
	options: List<T>,
	selected: T,
	label: (T) -> String,
	optionEnabled: (T) -> Boolean,
	optionDescription: ((T) -> String?)?,
	onPick: (T) -> Unit,
	gridMaxHeight: Dp = 420.dp,
) {
	if (options.size > AUTO_MULTI_COLUMN_THRESHOLD) {
		CategorizedMenuGrid(
			columns = distributeMenuColumns(options),
			isSelected = { it == selected },
			label = label,
			onSelect = onPick,
			itemEnabled = optionEnabled,
			itemDescription = optionDescription,
			maxHeight = gridMaxHeight,
			searchable = options.size > AUTO_SEARCH_THRESHOLD,
		)
	} else {
		for (option in options) {
			AppMenuItem(
				text = label(option),
				isChecked = option == selected,
				enabled = optionEnabled(option),
				description = optionDescription?.invoke(option),
				onClick = { onPick(option) },
			)
		}
	}
}

/**
 * A field showing the chosen one of [options] by [label], which opens them as a menu: for choices with more values
 * than a row of radio buttons holds (the graphics settings). Disabled [options] by [optionEnabled] show but cannot
 * be picked.
 */
@Composable
fun <T> CompactSelect(
	options: List<T>,
	selected: T,
	label: (T) -> String,
	onSelect: (T) -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	optionEnabled: (T) -> Boolean = { true },
	optionDescription: ((T) -> String?)? = null,
	height: Dp = 24.dp,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var open by remember { mutableStateOf(false) }
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()
	Box(modifier) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.height(height)
				.background(when {
					!enabled -> colors.controlBackground.copy(alpha = 0.4f)
					open -> colors.controlActive
					isHovered -> colors.controlHover
					else -> colors.controlBackground
				}, RoundedCornerShape(Corners.Control))
				.border(BorderStroke(1.dp, when {
					!enabled -> colors.border.copy(alpha = 0.3f)
					open || isHovered -> colors.borderHover
					else -> colors.border
				}), RoundedCornerShape(Corners.Control))
				.hoverable(interactionSource)
				.clickable(enabled = enabled, interactionSource = interactionSource, indication = null) { open = true }
				.handCursor(enabled)
				.padding(start = 8.dp, end = 4.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Text(
				text = label(selected),
				style = typography.body.copy(fontSize = 11.sp),
				color = if (enabled) colors.textPrimary else colors.textDisabled,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			IconChevron(expanded = true, tint = if (enabled) colors.textMuted else colors.textDisabled)
		}
		AppDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
			CompactMenuOptions(
				options = options,
				selected = selected,
				label = label,
				optionEnabled = optionEnabled,
				optionDescription = optionDescription,
				onPick = { option ->
					open = false
					if (option != selected) onSelect(option)
				},
			)
		}
	}
}

/** Compact selector. [menuMaxHeight] lets lists scroll when they exceed the available menu height. */
@Composable
fun <T> CompactDropdown(
	items: List<T>,
	selectedItem: T,
	onItemSelected: (T) -> Unit,
	modifier: Modifier = Modifier,
	itemLabel: (T) -> String = { it.toString() },
	itemEnabled: (T) -> Boolean = { true },
	itemDescription: ((T) -> String?)? = null,
	enabled: Boolean = true,
	height: Dp = 24.dp,
	menuMaxHeight: Dp? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var expanded by remember { mutableStateOf(false) }

	Box(modifier = modifier) {
		Row(
			modifier = Modifier
				.height(height)
				.fillMaxWidth()
				.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
				.border(BorderStroke(1.dp, colors.border), RoundedCornerShape(Corners.Control))
				.handCursor(enabled)
				.clickable(enabled = enabled) { expanded = true }
				.padding(horizontal = 6.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.SpaceBetween,
		) {
			Text(
				text = itemLabel(selectedItem),
				style = typography.body.copy(fontSize = 11.5.sp),
				color = if (enabled) colors.textPrimary else colors.textDisabled,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			IconChevron(expanded = expanded, modifier = Modifier.size(10.dp), tint = colors.textMuted)
		}

		val multiColumn = items.size > AUTO_MULTI_COLUMN_THRESHOLD
		AppDropdownMenu(
			expanded = expanded,
			onDismissRequest = { expanded = false },
			modifier = if (multiColumn || menuMaxHeight == null) Modifier
				else Modifier.heightIn(max = menuMaxHeight).verticalScroll(rememberScrollState()),
		) {
			CompactMenuOptions(
				options = items,
				selected = selectedItem,
				label = itemLabel,
				optionEnabled = itemEnabled,
				optionDescription = itemDescription,
				onPick = { item ->
					onItemSelected(item)
					expanded = false
				},
				gridMaxHeight = menuMaxHeight ?: 420.dp,
			)
		}
	}
}
