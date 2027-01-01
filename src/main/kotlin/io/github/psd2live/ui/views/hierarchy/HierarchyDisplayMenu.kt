/** Hierarchy toolbar dropdown for display toggles and batch visibility actions. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.AppMenuHeader
import io.github.psd2live.ui.components.AppMenuItem
import io.github.psd2live.ui.components.AppMenuPanel
import io.github.psd2live.ui.components.AppMenuSeparator
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.ICON_FINE
import io.github.psd2live.ui.components.IconDrawOrder
import io.github.psd2live.ui.components.IconEye
import io.github.psd2live.ui.theme.LocalToolColors

/** The hierarchy toolbar's display options dropdown combining display switches and batch visibility actions. */
@Composable
internal fun HierarchyDisplayMenu(
	showDrawOrderNumbers: Boolean,
	showRelations: Boolean,
	showDrawOrderRuler: Boolean,
	compactSingleChildDeformers: Boolean,
	onToggleDrawOrderNumbers: (Boolean) -> Unit,
	onToggleRelations: (Boolean) -> Unit,
	onToggleDrawOrderRuler: (Boolean) -> Unit,
	onToggleCompactDeformers: (Boolean) -> Unit,
	onShowAll: () -> Unit,
	onHideAll: () -> Unit,
) {
	val colors = LocalToolColors.current
	var open by remember { mutableStateOf(false) }
	val anyEnabled = showDrawOrderNumbers || showRelations || showDrawOrderRuler || compactSingleChildDeformers
	val activeItems = buildList {
		if (showDrawOrderNumbers) add(tr("canvas.hierarchy.toggleDrawOrderNumbers"))
		if (showRelations) add(tr("canvas.hierarchy.toggleRelations"))
		if (showDrawOrderRuler) add(tr("canvas.hierarchy.toggleDrawOrderRuler"))
		if (compactSingleChildDeformers) add(tr("canvas.hierarchy.toggleCompactDeformers"))
	}
	val tooltip = if (activeItems.isEmpty()) {
		tr("canvas.hierarchy.display")
	} else {
		"${tr("canvas.hierarchy.display")}: ${activeItems.joinToString(" · ")}"
	}
	Box(contentAlignment = Alignment.Center) {
		PanelToolButton(
			label = tr("canvas.hierarchy.display"),
			showLabel = false,
			onClick = { open = !open },
			enabled = true,
			active = open,
			tooltip = tooltip,
		) {
			IconEye(
				visible = anyEnabled,
				modifier = Modifier.size(13.dp),
				tint = when {
					open -> colors.accent
					anyEnabled -> colors.textMuted
					else -> colors.textDisabled
				},
			)
		}
		if (open) {
			Popup(
				alignment = Alignment.BottomEnd,
				offset = IntOffset(0, 4),
				onDismissRequest = { open = false },
				properties = PopupProperties(focusable = true),
			) {
				AppMenuPanel(Modifier.widthIn(min = 210.dp, max = 280.dp)) {
					AppMenuHeader(tr("canvas.hierarchy.display"))
					AppMenuItem(
						text = tr("canvas.hierarchy.toggleDrawOrderNumbers"),
						icon = { tint -> IconDrawOrderNumber(tint) },
						isChecked = showDrawOrderNumbers,
						onClick = { onToggleDrawOrderNumbers(!showDrawOrderNumbers) },
					)
					AppMenuItem(
						text = tr("canvas.hierarchy.toggleRelations"),
						icon = { tint -> IconRelationTraces(tint = tint) },
						isChecked = showRelations,
						onClick = { onToggleRelations(!showRelations) },
					)
					AppMenuItem(
						text = tr("canvas.hierarchy.toggleDrawOrderRuler"),
						icon = { tint -> IconDrawOrder(modifier = Modifier.size(13.dp), tint = tint) },
						isChecked = showDrawOrderRuler,
						onClick = { onToggleDrawOrderRuler(!showDrawOrderRuler) },
					)
					AppMenuItem(
						text = tr("canvas.hierarchy.toggleCompactDeformers"),
						icon = { tint -> IconCompactChain(tint) },
						isChecked = compactSingleChildDeformers,
						onClick = { onToggleCompactDeformers(!compactSingleChildDeformers) },
					)
					AppMenuSeparator()
					AppMenuItem(
						text = tr("canvas.hierarchy.showAll"),
						icon = { tint -> IconEye(visible = true, modifier = Modifier.size(13.dp), tint = tint) },
						onClick = {
							onShowAll()
							open = false
						},
					)
					AppMenuItem(
						text = tr("canvas.hierarchy.hideAll"),
						icon = { tint -> IconEye(visible = false, modifier = Modifier.size(13.dp), tint = tint) },
						onClick = {
							onHideAll()
							open = false
						},
					)
				}
			}
		}
	}
}

/** Draw order number badge glyph: a crisp `#` sign on the 18-unit grid. */
@Composable
private fun IconDrawOrderNumber(tint: Color) {
	GridIcon(Modifier.size(13.dp), tint) {
		line(6.8f, 3f, 5.2f, 15f)
		line(12.8f, 3f, 11.2f, 15f)
		line(3.2f, 6.8f, 14.8f, 6.8f)
		line(2.8f, 11.2f, 14.4f, 11.2f)
	}
}

/** Compact single-child deformer chain glyph: two small frames linked by a backslash `\`. */
@Composable
private fun IconCompactChain(tint: Color) {
	GridIcon(Modifier.size(13.dp), tint) {
		panel(2f, 5.5f, 4.8f, 7f, r = 0.8f, width = ICON_FINE)
		line(8f, 4f, 10.2f, 14f)
		panel(11.2f, 5.5f, 4.8f, 7f, r = 0.8f, width = ICON_FINE)
	}
}
