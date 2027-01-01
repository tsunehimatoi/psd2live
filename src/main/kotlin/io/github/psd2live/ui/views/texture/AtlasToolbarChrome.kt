/**
 * Texture-specific toolbar icons, packing progress pill, and read-only external atlas banner.
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.ICON_FINE
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.frostedGlass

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

/** Local collision avoidance: two tiles nudging apart along a horizontal arrow. */
@Composable
internal fun IconLocalAvoidance(tint: Color, modifier: Modifier = Modifier) = GridIcon(modifier.size(14.dp), tint) {
	panel(2f, 4.2f, 5.2f, 9.6f, 1f)
	panel(10.8f, 4.2f, 5.2f, 9.6f, 1f)
	line(7.8f, 9f, 10.2f, 9f, ICON_FINE)
}

/** Collapsible bottom multi-page thumbnail strip toggle. */
@Composable
internal fun IconPageStrip(tint: Color, modifier: Modifier = Modifier) = GridIcon(modifier.size(14.dp), tint) {
	box(2f, 3f, 14f, 7.5f, 1.2f, ICON_FINE)
	panel(2.2f, 12.2f, 3.6f, 3.2f, 0.6f)
	panel(7.2f, 12.2f, 3.6f, 3.2f, 0.6f)
	panel(12.2f, 12.2f, 3.6f, 3.2f, 0.6f)
}

/** Single-page repack icon: circling arrow around one page tile. */
@Composable
internal fun IconRepackPage(tint: Color, modifier: Modifier = Modifier) = GridIcon(modifier.size(12.dp), tint) {
	arcArrow(9f, 9f, 6.2f, -45f, 240f)
}

/**
 * Floating real-time progress bar with a live Cancel button displayed during atlas packing / re-baking.
 */
@Composable
internal fun AtlasProgressPill(
	label: String,
	progress: Float?,
	onCancel: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val fraction = (progress ?: 0.25f).coerceIn(0.05f, 1f)
	val pct = Math.round(fraction * 100f)
	Row(
		modifier
			.canvasChrome()
			.frostedGlass(RoundedCornerShape(6.dp), elevation = 4.dp, alpha = 0.92f)
			.border(hairlineDp(), colors.accent.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
			.padding(horizontal = 8.dp, vertical = 5.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Column(Modifier.widthIn(min = 140.dp, max = 220.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
			Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
				Text(label, style = typography.captionSmall, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
				Text("$pct%", style = typography.monoSmall.copy(fontSize = 9.5.sp), color = colors.accent, modifier = Modifier.padding(start = 6.dp))
			}
			Box(
				Modifier
					.fillMaxWidth()
					.height(4.dp)
					.clip(RoundedCornerShape(2.dp))
					.background(colors.border.copy(alpha = 0.5f)),
			) {
				Box(
					Modifier
						.fillMaxWidth(fraction)
						.height(4.dp)
						.background(colors.accent),
				)
			}
		}
		BarChip(
			label = tr("action.cancel"),
			selected = false,
			onClick = onCancel,
			tooltip = tr("texture.atlas.cancelHint"),
			icon = { IconClose(Modifier.size(10.dp), it) },
		)
	}
}

/**
 * Non-blocking banner shown when viewing an imported read-only external atlas (e.g. CMO3 raw pages),
 * offering a one-click "Take Over Layout" action to switch to managed Immediate-Mode packing.
 */
@Composable
internal fun ExternalAtlasBanner(
	enabled: Boolean,
	onTakeOver: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(
		modifier
			.canvasChrome()
			.widthIn(max = 520.dp)
			.frostedGlass(RoundedCornerShape(6.dp), elevation = 4.dp, alpha = 0.92f)
			.border(hairlineDp(), colors.accent.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
			.padding(horizontal = 10.dp, vertical = 5.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Text(
			text = tr("texture.atlas.externalReadOnlyBanner"),
			style = typography.captionSmall,
			color = colors.textPrimary,
			maxLines = 2,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f, fill = false),
		)
		AccentButton(
			label = tr("texture.atlas.takeOverLayout"),
			onClick = onTakeOver,
			enabled = enabled,
			tooltip = tr("texture.atlas.takeOverLayoutHint"),
		)
	}
}
