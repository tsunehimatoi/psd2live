/** Recent file inspector panel and shared thumbnail, badge, and metadata formatting helpers for the Start hub. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconPsd
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.RecentFile
import io.github.psd2live.ui.state.RecentFileKind
import io.github.psd2live.ui.state.rememberRecentFileDetails
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.texture.BarTooltip
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal val RecentDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
internal val RecentShortDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())

@Composable
internal fun RecentInspector(
	file: RecentFile?,
	isEditing: Boolean,
	enabled: Boolean,
	viewModel: PSD2LiveViewModel,
	onRevealFile: (String) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	if (file == null) {
		Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
			Text(
				text = tr("start.recent.pick"),
				style = typography.caption.copy(fontSize = 11.sp),
				color = colors.textMuted,
				textAlign = TextAlign.Center,
			)
		}
		return
	}
	val details = rememberRecentFileDetails(file)
	val cardShape = RoundedCornerShape(Corners.Control)
	val (kindTag, tagColor) = recentKindBadge(file.kind, colors)
	val primaryLabel = primaryRecentActionLabel(file, isEditing)

	Column(
		modifier = Modifier
			.fillMaxSize()
			.verticalScroll(rememberScrollState())
			.padding(10.dp),
		verticalArrangement = Arrangement.spacedBy(10.dp),
	) {
		Thumbnail(
			details?.thumbnail,
			file.kind,
			Modifier.fillMaxWidth()
				.aspectRatio(4f / 3f)
				.clip(cardShape)
				.border(0.5.dp, colors.divider.copy(alpha = 0.75f), cardShape),
		)

		Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
			Text(
				text = file.name,
				style = typography.body.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 16.sp),
				color = colors.textPrimary,
				maxLines = 2,
				overflow = TextOverflow.Ellipsis,
			)
			Row(
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(5.dp),
			) {
				StatusBadge(kindTag, tagColor, colors.panelElevated)
				if (isEditing) {
					StatusBadge(tr("start.recent.editing"), colors.highlight, colors.highlightContainer.copy(alpha = 0.65f))
				}
			}
		}

		Column(
			modifier = Modifier
				.fillMaxWidth()
				.clip(cardShape)
				.background(colors.panelElevated.copy(alpha = 0.6f))
				.border(0.5.dp, colors.divider.copy(alpha = 0.7f), cardShape),
		) {
			InspectorMetaRow(
				label = tr("start.recent.column.kind"),
				value = recentKindLabel(file.kind),
				mono = false,
				showDivider = false,
			)
			if (details?.canvasWidth != null && details.canvasHeight != null) {
				InspectorMetaRow(
					label = tr("start.recent.canvas"),
					value = "${details.canvasWidth} × ${details.canvasHeight}",
					mono = true,
					showDivider = true,
				)
			}
			InspectorMetaRow(
				label = tr("start.recent.column.modified"),
				value = details?.let { RecentDateFormat.format(Instant.ofEpochMilli(it.modifiedMillis)) } ?: "—",
				mono = true,
				showDivider = true,
			)
			InspectorMetaRow(
				label = tr("start.recent.column.size"),
				value = details?.let { formatRecentBytes(it.sizeBytes) } ?: "—",
				mono = true,
				showDivider = true,
			)
			Box(Modifier.fillMaxWidth().height(0.5.dp).background(colors.divider.copy(alpha = 0.55f)))
			Column(
				modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
				verticalArrangement = Arrangement.spacedBy(3.dp),
			) {
				Text(
					text = tr("start.recent.column.location"),
					style = typography.caption.copy(fontSize = 10.sp),
					color = colors.textMuted,
				)
				BarTooltip(file.directory) {
					Text(
						text = file.directory,
						style = typography.monoSmall.copy(fontSize = 10.sp, lineHeight = 14.sp),
						color = colors.textPrimary.copy(alpha = 0.85f),
						maxLines = 3,
						overflow = TextOverflow.Ellipsis,
					)
				}
			}
		}

		Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
			CompactButton(
				text = primaryLabel,
				onClick = {
					if (isEditing) viewModel.showWorkspace()
					else viewModel.openRecentFile(file.path)
				},
				enabled = enabled,
				isPrimary = true,
				height = 26.dp,
				modifier = Modifier.fillMaxWidth(),
			)
			Row(
				modifier = Modifier.fillMaxWidth(),
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				CompactButton(
					text = tr("start.recent.reveal"),
					onClick = { onRevealFile(file.directory) },
					height = 24.dp,
					modifier = Modifier.weight(1f),
				)
				CompactButton(
					text = tr("start.recent.forget"),
					onClick = { viewModel.forgetRecentFile(file.path) },
					enabled = enabled,
					height = 24.dp,
					modifier = Modifier.weight(1f),
				)
			}
		}
	}
}

@Composable
private fun InspectorMetaRow(
	label: String,
	value: String,
	mono: Boolean,
	showDivider: Boolean,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	if (showDivider) {
		Box(Modifier.fillMaxWidth().height(0.5.dp).background(colors.divider.copy(alpha = 0.55f)))
	}
	Row(
		modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Text(
			text = label,
			style = typography.caption.copy(fontSize = 10.5.sp),
			color = colors.textMuted,
			maxLines = 1,
		)
		Text(
			text = value,
			style = if (mono) typography.monoSmall.copy(fontSize = 10.5.sp) else typography.body.copy(fontSize = 10.5.sp),
			color = colors.textPrimary,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			textAlign = TextAlign.End,
			modifier = Modifier.weight(1f),
		)
	}
}

// ---------------------------------------------------------------------------------------------------------------------
// Shared recent-file presentation helpers
// ---------------------------------------------------------------------------------------------------------------------

/** A file's picture over a unified subtle checkerboard backdrop, or its kind's icon while loading. */
@Composable
internal fun Thumbnail(image: ImageBitmap?, kind: RecentFileKind, modifier: Modifier) {
	val colors = LocalToolColors.current
	Box(
		modifier.drawBehind {
			drawChecker(Offset.Zero, size, colors.checkerLight, colors.checkerDark, 5.dp.toPx())
		},
		contentAlignment = Alignment.Center,
	) {
		if (image != null) {
			Image(image, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(3.dp))
		} else {
			when (kind) {
				RecentFileKind.PROJECT -> IconFolder(modifier = Modifier.size(18.dp), tint = colors.warning.copy(alpha = 0.8f))
				RecentFileKind.PSD -> IconPsd(Modifier.size(18.dp), colors.accent.copy(alpha = 0.85f))
			}
		}
	}
}

private fun DrawScope.drawChecker(origin: Offset, area: Size, light: Color, dark: Color, cell: Float) {
	drawRect(light, origin, area)
	var y = 0f
	var row = 0
	while (y < area.height) {
		var x = if (row % 2 == 0) 0f else cell
		while (x < area.width) {
			drawRect(dark, Offset(origin.x + x, origin.y + y), Size(minOf(cell, area.width - x), minOf(cell, area.height - y)))
			x += cell * 2
		}
		y += cell
		row++
	}
}

/** Styled keyboard shortcut keycap pill. */
@Composable
internal fun KeycapBadge(text: String) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val shape = RoundedCornerShape(Corners.Control - 1.dp)
	Box(
		Modifier.clip(shape)
			.background(colors.panelBackground)
			.border(0.5.dp, colors.border, shape)
			.padding(horizontal = 5.dp, vertical = 1.5.dp),
	) {
		Text(text, style = typography.monoSmall.copy(fontSize = 9.5.sp), color = colors.textMuted, maxLines = 1)
	}
}

/** Technical status / type / version pill. */
@Composable
internal fun StatusBadge(text: String, color: Color, background: Color) {
	val typography = LocalToolTypography.current
	val shape = RoundedCornerShape(Corners.Control - 1.dp)
	Box(
		Modifier.clip(shape)
			.background(background)
			.padding(horizontal = 5.dp, vertical = 1.5.dp),
	) {
		Text(text, style = typography.monoSmall.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Medium), color = color, maxLines = 1)
	}
}

/** Localized label for the primary open/continue action on a recent file. */
internal fun primaryRecentActionLabel(file: RecentFile?, isEditing: Boolean): String = when {
	isEditing -> tr("start.action.recent.continue")
	file?.kind == RecentFileKind.PSD -> tr("psdGuide.start.open")
	else -> tr("start.action.recent.open")
}

/** Short badge text and accent tint for a recent file kind. */
internal fun recentKindBadge(kind: RecentFileKind, colors: ToolColors): Pair<String, Color> =
	if (kind == RecentFileKind.PSD) "PSD" to colors.accent else "PROJ" to colors.warning

internal fun recentKindLabel(kind: RecentFileKind) = tr(when (kind) {
	RecentFileKind.PROJECT -> "canvas.start.kind.project"
	RecentFileKind.PSD -> "canvas.start.kind.psd"
})

internal fun formatRecentBytes(bytes: Long): String = when {
	bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
	bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
	bytes >= 1L shl 10 -> "%.0f KB".format(bytes / (1L shl 10).toDouble())
	else -> "$bytes B"
}
