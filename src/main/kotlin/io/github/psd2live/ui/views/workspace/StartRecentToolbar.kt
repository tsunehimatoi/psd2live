/** Filter, sort, column-stepper, and grid/list toolbar controls for the Start hub recent-projects browser. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.BarTooltip

/** Shared compact segmented-control chrome used across filter, column stepper, and view-mode toggles. */
@Composable
private fun StartSegmentedBar(
	horizontalSpacing: Dp = 0.dp,
	content: @Composable RowScope.() -> Unit,
) {
	val colors = LocalToolColors.current
	val shape = RoundedCornerShape(Corners.Control)
	Row(
		modifier = Modifier
			.height(22.dp)
			.clip(shape)
			.background(colors.panelBackground)
			.border(0.5.dp, colors.divider, shape)
			.padding(1.5.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(horizontalSpacing),
		content = content,
	)
}

/** Three-way segmented filter control: All / Projects / PSD. */
@Composable
internal fun KindFilterSegmented(
	selected: RecentKindFilter,
	onSelect: (RecentKindFilter) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val items = listOf(
		RecentKindFilter.ALL to tr("start.recent.filter.all"),
		RecentKindFilter.PROJECT to tr("canvas.start.kind.project"),
		RecentKindFilter.PSD to tr("canvas.start.kind.psd"),
	)
	StartSegmentedBar(horizontalSpacing = 1.dp) {
		items.forEach { (kind, label) ->
			val active = selected == kind
			val interaction = remember { MutableInteractionSource() }
			val hovered by interaction.collectIsHoveredAsState()
			Box(
				modifier = Modifier
					.fillMaxHeight()
					.clip(RoundedCornerShape(Corners.Control - 1.dp))
					.background(when {
						active -> colors.controlBackground
						hovered -> colors.controlHover.copy(alpha = 0.55f)
						else -> Color.Transparent
					})
					.hoverable(interaction)
					.clickable(interactionSource = interaction, indication = null) { onSelect(kind) }
					.handCursor()
					.padding(horizontal = 8.dp),
				contentAlignment = Alignment.Center,
			) {
				Text(
					text = label,
					style = typography.caption.copy(
						fontSize = 10.5.sp,
						fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
					),
					color = if (active || hovered) colors.textPrimary else colors.textMuted,
					maxLines = 1,
				)
			}
		}
	}
}

/** Compact toggle button for sorting recent files by most recent or by name. */
@Composable
internal fun SortOrderButton(
	order: RecentSortOrder,
	onToggle: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val label = tr(if (order == RecentSortOrder.RECENT) "start.recent.sort.recent" else "start.recent.sort.name")
	val shape = RoundedCornerShape(Corners.Control)
	BarTooltip(tr("start.recent.sort.tooltip")) {
		Row(
			modifier = Modifier
				.height(22.dp)
				.clip(shape)
				.background(if (hovered) colors.controlHover.copy(alpha = 0.6f) else colors.panelBackground)
				.border(0.5.dp, colors.divider, shape)
				.hoverable(interaction)
				.clickable(interactionSource = interaction, indication = null, onClick = onToggle)
				.handCursor()
				.padding(horizontal = 7.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(4.dp),
		) {
			SortGlyph(if (hovered) colors.textPrimary else colors.textMuted)
			Text(
				text = label,
				style = typography.caption.copy(fontSize = 10.5.sp),
				color = if (hovered) colors.textPrimary else colors.textMuted,
				maxLines = 1,
			)
		}
	}
}

@Composable
private fun SortGlyph(tint: Color) {
	GridIcon(Modifier.size(11.dp), tint) {
		line(5.8f, 3.5f, 5.8f, 14.5f)
		line(3.3f, 6.2f, 5.8f, 3.5f)
		line(8.3f, 6.2f, 5.8f, 3.5f)
		line(12.2f, 3.5f, 12.2f, 14.5f)
		line(9.7f, 11.8f, 12.2f, 14.5f)
		line(14.7f, 11.8f, 12.2f, 14.5f)
	}
}

/** Discrete column-count stepper replacing the legacy continuous slider. */
@Composable
internal fun ColumnCountStepper(
	columns: Int,
	onChange: (Int) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	StartSegmentedBar {
		StepperIconButton(
			tooltip = tr("start.recent.columns.fewer"),
			enabled = columns > StartPageModel.MIN_COLUMNS,
			onClick = { onChange(columns - 1) },
		) { tint ->
			GridIcon(Modifier.size(10.dp), tint) { line(3.5f, 9.0f, 14.5f, 9.0f) }
		}
		BarTooltip(tr("start.recent.columns.label", columns)) {
			Text(
				text = tr("start.recent.columns.short", columns),
				style = typography.monoSmall.copy(fontSize = 10.sp),
				color = colors.textMuted,
				maxLines = 1,
				modifier = Modifier.padding(horizontal = 5.dp),
			)
		}
		StepperIconButton(
			tooltip = tr("start.recent.columns.more"),
			enabled = columns < StartPageModel.MAX_COLUMNS,
			onClick = { onChange(columns + 1) },
		) { tint ->
			GridIcon(Modifier.size(10.dp), tint) {
				line(3.5f, 9.0f, 14.5f, 9.0f)
				line(9.0f, 3.5f, 9.0f, 14.5f)
			}
		}
	}
}

@Composable
private fun StepperIconButton(
	tooltip: String,
	enabled: Boolean,
	onClick: () -> Unit,
	icon: @Composable (Color) -> Unit,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val tint = when {
		!enabled -> colors.textDisabled
		hovered -> colors.textPrimary
		else -> colors.textMuted
	}
	BarTooltip(tooltip) {
		Box(
			modifier = Modifier
				.size(19.dp)
				.clip(RoundedCornerShape(Corners.Control - 1.dp))
				.background(if (hovered && enabled) colors.controlHover.copy(alpha = 0.6f) else Color.Transparent)
				.hoverable(interaction, enabled)
				.clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
				.handCursor(enabled),
			contentAlignment = Alignment.Center,
		) {
			icon(tint)
		}
	}
}

/** Segmented toggle between Grid and List views matching [KindFilterSegmented] and [ColumnCountStepper]. */
@Composable
internal fun ViewModeSegmented(
	grid: Boolean,
	onSelectGrid: (Boolean) -> Unit,
) {
	StartSegmentedBar(horizontalSpacing = 1.dp) {
		ViewModeSegmentButton(
			tooltip = tr("start.recent.grid"),
			active = grid,
			onClick = { onSelectGrid(true) },
		) { GridGlyph(it) }
		ViewModeSegmentButton(
			tooltip = tr("start.recent.list"),
			active = !grid,
			onClick = { onSelectGrid(false) },
		) { ListGlyph(it) }
	}
}

@Composable
private fun ViewModeSegmentButton(
	tooltip: String,
	active: Boolean,
	onClick: () -> Unit,
	icon: @Composable (Color) -> Unit,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val tint = if (active || hovered) colors.textPrimary else colors.textMuted
	BarTooltip(tooltip) {
		Box(
			modifier = Modifier
				.size(21.dp, 19.dp)
				.clip(RoundedCornerShape(Corners.Control - 1.dp))
				.background(when {
					active -> colors.controlBackground
					hovered -> colors.controlHover.copy(alpha = 0.55f)
					else -> Color.Transparent
				})
				.hoverable(interaction)
				.clickable(interactionSource = interaction, indication = null, onClick = onClick)
				.handCursor(),
			contentAlignment = Alignment.Center,
		) {
			icon(tint)
		}
	}
}
