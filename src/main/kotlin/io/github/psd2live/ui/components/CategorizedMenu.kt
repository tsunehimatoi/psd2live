/** Multi-column categorized menu grid and selector popup with shared hover glide and search filtering. */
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.LocalMenuGlide
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.MenuItemSideTip
import io.github.psd2live.ui.views.texture.glideItem

/** One named or unnamed section inside a column of a Blender-style multi-column menu. */
data class MenuCategoryGroup<T>(
	val title: String? = null,
	val items: List<T>,
)

/** One vertical column inside a multi-column menu, holding one or more [MenuCategoryGroup]s. */
data class MenuCategoryColumn<T>(
	val groups: List<MenuCategoryGroup<T>>,
)

/** Threshold above which flat dropdown menus switch from a single column to a balanced multi-column grid. */
internal const val AUTO_MULTI_COLUMN_THRESHOLD = 10

/** Threshold above which flat multi-column dropdown menus show an inline filter input. */
internal const val AUTO_SEARCH_THRESHOLD = 24

/** Balanced column count for a flat list of [itemCount] entries so menus stay compact and rectangular. */
internal fun autoMenuColumnCount(itemCount: Int): Int = when {
	itemCount <= AUTO_MULTI_COLUMN_THRESHOLD -> 1
	itemCount <= 20 -> 2
	itemCount <= 36 -> 3
	else -> 4
}

/** Splits [items] top-to-bottom across [columnCount] balanced columns while preserving item order. */
internal fun <T> distributeMenuColumns(items: List<T>, columnCount: Int = autoMenuColumnCount(items.size)): List<MenuCategoryColumn<T>> {
	if (items.isEmpty()) return emptyList()
	val cols = columnCount.coerceIn(1, items.size)
	if (cols == 1) return listOf(MenuCategoryColumn(listOf(MenuCategoryGroup(null, items))))
	val base = items.size / cols
	val rem = items.size % cols
	val result = ArrayList<MenuCategoryColumn<T>>(cols)
	var start = 0
	for (c in 0 until cols) {
		val count = base + if (c < rem) 1 else 0
		if (count > 0) {
			result += MenuCategoryColumn(listOf(MenuCategoryGroup(null, items.subList(start, start + count))))
			start += count
		}
	}
	return result
}

/**
 * Blender-style multi-column categorized menu body rendered inside an [AppDropdownMenu] or [Popup].
 *
 * Uses a single shared [MenuGlide] sliding hover highlight across all columns, subtle hairline column/section
 * separators, optional live search filtering, and compact DCC rows with check indicators.
 */
@Composable
fun <T> CategorizedMenuGrid(
	columns: List<MenuCategoryColumn<T>>,
	isSelected: (T) -> Boolean,
	label: (T) -> String,
	onSelect: (T) -> Unit,
	modifier: Modifier = Modifier,
	itemEnabled: (T) -> Boolean = { true },
	itemHint: ((T) -> String?)? = null,
	itemDescription: ((T) -> String?)? = null,
	columnWidth: Dp = 148.dp,
	maxHeight: Dp = 420.dp,
	searchable: Boolean = false,
	searchPlaceholder: String? = null,
	searchMatcher: ((T, String) -> Boolean)? = null,
	showCheckSlot: Boolean = true,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var query by remember { mutableStateOf("") }
	val trimmed = query.trim()

	val visibleColumns = remember(columns, trimmed) {
		if (trimmed.isEmpty()) {
			columns.mapNotNull { col ->
				val nonEmpty = col.groups.filter { it.items.isNotEmpty() }
				if (nonEmpty.isEmpty()) null else MenuCategoryColumn(nonEmpty)
			}
		} else {
			val q = trimmed.lowercase()
			columns.mapNotNull { col ->
				val groups = col.groups.mapNotNull { group ->
					val matched = group.items.filter { item ->
						searchMatcher?.invoke(item, q)
							?: (label(item).lowercase().contains(q) ||
								(group.title?.lowercase()?.contains(q) == true) ||
								(itemHint?.invoke(item)?.lowercase()?.contains(q) == true))
					}
					if (matched.isEmpty()) null else MenuCategoryGroup(group.title, matched)
				}
				if (groups.isEmpty()) null else MenuCategoryColumn(groups)
			}
		}
	}

	val hasOuterGlide = LocalMenuGlide.current

	@Composable
	fun GridBody() {
		Column(
			modifier = modifier.padding(2.dp),
			verticalArrangement = Arrangement.spacedBy(6.dp),
		) {
			if (searchable) {
				CompactTextField(
					value = query,
					onValueChange = { query = it },
					placeholder = searchPlaceholder ?: tr("menu.filter.placeholder"),
					leadingIcon = { IconSearch(Modifier.size(11.dp), tint = colors.textMuted) },
					trailingIcon = if (query.isEmpty()) null else {
						{
							CompactIconButton(
								onClick = { query = "" },
								tooltip = tr("parameters.clearSearch"),
								size = 16.dp,
							) {
								IconClose(Modifier.size(8.dp), tint = colors.textMuted)
							}
						}
					},
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}

			if (visibleColumns.isEmpty()) {
				Box(
					modifier = Modifier.width(columnWidth).padding(horizontal = 8.dp, vertical = 10.dp),
					contentAlignment = Alignment.CenterStart,
				) {
					Text(
						text = "0",
						style = typography.caption,
						color = colors.textMuted,
					)
				}
			} else {
				Box(
					modifier = Modifier
						.heightIn(max = maxHeight)
						.verticalScroll(rememberScrollState()),
				) {
					Row(
						modifier = Modifier.height(IntrinsicSize.Min),
						horizontalArrangement = Arrangement.spacedBy(6.dp),
					) {
						visibleColumns.forEachIndexed { colIndex, col ->
							if (colIndex > 0) {
								Box(
									modifier = Modifier
										.fillMaxHeight()
										.padding(vertical = 2.dp)
										.width(0.5.dp)
										.background(colors.divider.copy(alpha = 0.55f)),
								)
							}
							Column(
								modifier = Modifier.width(columnWidth),
								verticalArrangement = Arrangement.spacedBy(1.dp),
							) {
								col.groups.forEachIndexed { groupIndex, group ->
									if (groupIndex > 0) {
										Spacer(Modifier.height(6.dp))
									}
									if (!group.title.isNullOrBlank()) {
										Column(
											modifier = Modifier
												.fillMaxWidth()
												.padding(horizontal = 6.dp, vertical = 2.dp),
											verticalArrangement = Arrangement.spacedBy(3.dp),
										) {
											Text(
												text = group.title,
												style = typography.captionSmall.copy(
													fontWeight = FontWeight.SemiBold,
													letterSpacing = 0.2.sp,
												),
												color = colors.textMuted,
												maxLines = 1,
												overflow = TextOverflow.Ellipsis,
											)
											Divider(
												color = colors.divider.copy(alpha = 0.45f),
												thickness = 0.5.dp,
											)
										}
									}
									for (item in group.items) {
										CategorizedMenuCell(
											text = label(item),
											selected = isSelected(item),
											enabled = itemEnabled(item),
											hint = itemHint?.invoke(item),
											description = itemDescription?.invoke(item),
											showCheckSlot = showCheckSlot,
											onClick = { onSelect(item) },
										)
									}
								}
							}
						}
					}
				}
			}
		}
	}

	if (hasOuterGlide) {
		GridBody()
	} else {
		MenuGlide { GridBody() }
	}
}

@Composable
private fun CategorizedMenuCell(
	text: String,
	selected: Boolean,
	enabled: Boolean,
	hint: String?,
	description: String?,
	showCheckSlot: Boolean,
	onClick: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val glide = LocalMenuGlide.current
	val bg = when {
		!enabled -> Color.Transparent
		selected -> colors.selection.copy(alpha = 0.78f)
		hovered && !glide -> colors.controlHover.copy(alpha = 0.75f)
		else -> Color.Transparent
	}
	val textColor = when {
		!enabled -> colors.textDisabled
		selected -> colors.selectionText
		else -> colors.textPrimary
	}

	Row(
		modifier = Modifier
			.fillMaxWidth()
			.height(23.dp)
			.glideItem(enabled && !selected, spanWidth = false)
			.clip(RoundedCornerShape(Corners.Control))
			.background(bg)
			.hoverable(interaction)
			.handCursor(enabled)
			.clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
			.padding(horizontal = 6.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(5.dp),
	) {
		MenuItemSideTip(description, hovered && enabled)
		if (showCheckSlot) {
			Box(Modifier.size(11.dp), contentAlignment = Alignment.Center) {
				if (selected) {
					IconCheck(
						modifier = Modifier.size(10.dp),
						tint = if (enabled) colors.accent else colors.textDisabled,
					)
				}
			}
		}
		Text(
			text = text,
			style = typography.body.copy(
				fontSize = 11.sp,
				fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
			),
			color = textColor,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f),
		)
		if (!hint.isNullOrBlank()) {
			Text(
				text = hint,
				style = typography.captionSmall,
				color = if (selected) colors.selectionText.copy(alpha = 0.75f) else colors.textMuted,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		}
	}
}

/**
 * Selector button paired with a Blender-style categorized multi-column rectangular popup.
 */
@Composable
fun <T> CompactCategorizedSelect(
	columns: List<MenuCategoryColumn<T>>,
	selected: T,
	label: (T) -> String,
	onSelect: (T) -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	optionEnabled: (T) -> Boolean = { true },
	optionHint: ((T) -> String?)? = null,
	optionDescription: ((T) -> String?)? = null,
	columnWidth: Dp = 140.dp,
	maxHeight: Dp = 420.dp,
	searchable: Boolean = false,
	searchPlaceholder: String? = null,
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
				.background(
					when {
						!enabled -> colors.controlBackground.copy(alpha = 0.4f)
						open -> colors.controlActive
						isHovered -> colors.controlHover
						else -> colors.controlBackground
					},
					RoundedCornerShape(Corners.Control),
				)
				.border(
					BorderStroke(
						1.dp,
						when {
							!enabled -> colors.border.copy(alpha = 0.3f)
							open || isHovered -> colors.borderHover
							else -> colors.border
						},
					),
					RoundedCornerShape(Corners.Control),
				)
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
			IconChevron(expanded = open, tint = if (enabled) colors.textMuted else colors.textDisabled)
		}

		AppDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
			CategorizedMenuGrid(
				columns = columns,
				isSelected = { it == selected },
				label = label,
				onSelect = { option ->
					open = false
					if (option != selected) onSelect(option)
				},
				itemEnabled = optionEnabled,
				itemHint = optionHint,
				itemDescription = optionDescription,
				columnWidth = columnWidth,
				maxHeight = maxHeight,
				searchable = searchable,
				searchPlaceholder = searchPlaceholder,
			)
		}
	}
}
