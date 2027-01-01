/** Compact tab bar and section header chrome shared across desktop inspector panels. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor

/** Compact Tab Bar */
@Composable
fun CompactTabBar(
	tabs: List<String>,
	selectedIndex: Int,
	onTabSelected: (Int) -> Unit,
	modifier: Modifier = Modifier,
	height: Dp = 26.dp,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	Row(
		modifier = modifier
			.height(height)
			.fillMaxWidth()
			.background(colors.windowBackground)
			.border(BorderStroke(1.dp, colors.divider))
			.horizontalScroll(rememberScrollState()),
		verticalAlignment = Alignment.CenterVertically,
	) {
		tabs.forEachIndexed { index, title ->
			val isSelected = index == selectedIndex
			val interactionSource = remember(index) { MutableInteractionSource() }
			val isHovered by interactionSource.collectIsHoveredAsState()

			val bg = when {
				isSelected -> colors.panelBackground
				isHovered -> colors.controlHover
				else -> Color.Transparent
			}

			Box(
				modifier = Modifier
					.fillMaxHeight()
					.background(bg)
					.drawBehind {
						if (isSelected) {
							drawRect(
								color = colors.accent,
								topLeft = Offset.Zero,
								size = Size(size.width, 2.dp.toPx()),
							)
						}
					}
					.handCursor()
					.clickable(interactionSource = interactionSource, indication = null) {
						onTabSelected(index)
					}
					.border(
						BorderStroke(
							1.dp,
							if (isSelected) colors.divider else Color.Transparent,
						),
					)
					.padding(horizontal = 10.dp),
				contentAlignment = Alignment.Center,
			) {
				Text(
					text = title,
					style = typography.body.copy(
						fontSize = 11.5.sp,
						fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
					),
					color = if (isSelected) colors.textPrimary else colors.textMuted,
				)
			}
		}
	}
}

/** Compact Section Header */
@Composable
fun CompactSectionHeader(
	title: String,
	modifier: Modifier = Modifier,
	trailing: (@Composable () -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	Row(
		modifier = modifier
			.fillMaxWidth()
			.height(24.dp)
			.background(colors.panelElevated)
			.border(BorderStroke(1.dp, colors.divider))
			.padding(horizontal = 8.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.SpaceBetween,
	) {
		Text(
			text = title,
			style = typography.header.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		trailing?.invoke()
	}
}
