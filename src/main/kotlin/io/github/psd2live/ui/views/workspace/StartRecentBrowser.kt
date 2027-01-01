/** Recent projects browser supporting grid cards, list table rows, filtering, sorting, and context menus. */
package io.github.psd2live.ui.views

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconTrash
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.RecentFile
import io.github.psd2live.ui.state.RecentFileDetails
import io.github.psd2live.ui.state.RecentFileKind
import io.github.psd2live.ui.state.rememberRecentFileDetails
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.theme.selectOrOpen
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideItem
import io.github.psd2live.ui.views.tooloptions.ContextMenuPopup
import java.time.Instant

/**
 * The projects browser: segmented kind filter, sort toggle, column-count stepper, and grid/list toggle
 * over a column-fitted unified card grid or structured data table.
 */
@Composable
internal fun RecentBrowser(
	recent: List<RecentFile>?,
	activePath: String?,
	model: StartPageModel,
	enabled: Boolean,
	openShortcut: String?,
	onOpenAny: (() -> Unit)?,
	onNewBlankCanvas: () -> Unit,
	onHowToStart: () -> Unit,
	actions: RecentFileActions,
	modifier: Modifier = Modifier,
) {
	val selection = model.selection
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val query = selection.recentFilter.trim()
	val filtering = query.isNotEmpty()
	val filtered = recent.orEmpty().filter { file ->
		val kindMatch = when (selection.kindFilter) {
			RecentKindFilter.ALL -> true
			RecentKindFilter.PROJECT -> file.kind == RecentFileKind.PROJECT
			RecentKindFilter.PSD -> file.kind == RecentFileKind.PSD
		}
		val textMatch = !filtering ||
			file.name.contains(query, ignoreCase = true) ||
			file.directory.contains(query, ignoreCase = true)
		kindMatch && textMatch
	}
	val shown = when (selection.sortOrder) {
		RecentSortOrder.RECENT -> filtered
		RecentSortOrder.NAME -> filtered.sortedBy { it.name.lowercase() }
	}
	Column(modifier) {
		PanelToolbar(
			search = PanelSearch(selection.recentFilter, { selection.recentFilter = it }, tr("start.recent.filter")),
		) {
			KindFilterSegmented(
				selected = selection.kindFilter,
				onSelect = { selection.kindFilter = it },
			)
			SortOrderButton(
				order = selection.sortOrder,
				onToggle = {
					selection.sortOrder = if (selection.sortOrder == RecentSortOrder.RECENT) RecentSortOrder.NAME else RecentSortOrder.RECENT
				},
			)
			Spacer(Modifier.weight(1f))
			if (selection.recentGrid) {
				ColumnCountStepper(
					columns = model.columns,
					onChange = { model.setColumnCount(it) },
				)
			}
			ViewModeSegmented(
				grid = selection.recentGrid,
				onSelectGrid = { selection.recentGrid = it },
			)
		}
		when {
			recent == null -> Spacer(Modifier.weight(1f))
			shown.isEmpty() && (filtering || selection.kindFilter != RecentKindFilter.ALL) -> Box(
				Modifier.weight(1f).fillMaxWidth(),
				contentAlignment = Alignment.Center,
			) {
				Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
					Text(tr("start.recent.noMatch"), style = typography.caption.copy(fontSize = 11.sp), color = colors.textMuted)
					CompactButton(
						text = tr("start.recent.clearFilter"),
						onClick = {
							selection.recentFilter = ""
							selection.kindFilter = RecentKindFilter.ALL
						},
						height = 22.dp,
					)
				}
			}
			selection.recentGrid -> Box(
				Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
			) {
				val cols = model.columns.coerceIn(StartPageModel.MIN_COLUMNS, StartPageModel.MAX_COLUMNS)
				val gridPad = 8.dp
				val gridGap = 8.dp
				val showActions = !filtering && selection.kindFilter == RecentKindFilter.ALL
				val entries = buildList<GridCardItem> {
					if (showActions) {
						add(GridCardItem.OpenAny)
						add(GridCardItem.BlankCanvas)
						if (recent.isEmpty()) add(GridCardItem.HowToStart)
					}
					shown.forEach { add(GridCardItem.Recent(it)) }
				}
				Column(
					modifier = Modifier.fillMaxWidth().padding(gridPad),
					verticalArrangement = Arrangement.spacedBy(gridGap),
				) {
					entries.chunked(cols).forEach { rowItems ->
						Row(
							modifier = Modifier.fillMaxWidth(),
							horizontalArrangement = Arrangement.spacedBy(gridGap),
						) {
							rowItems.forEach { entry ->
								Box(Modifier.weight(1f)) {
									when (entry) {
										GridCardItem.OpenAny -> StartActionTile(
											title = tr("start.tile.open"),
											subtitle = tr("start.tile.open.sub"),
											enabled = enabled && onOpenAny != null,
											onClick = { onOpenAny?.invoke() },
										) { tint, iconW, iconH, strokeScale ->
											IconOpenAny(Modifier.size(iconW, iconH), tint, strokeScale)
										}
										GridCardItem.BlankCanvas -> StartActionTile(
											title = tr("start.tile.blankCanvas"),
											subtitle = tr("start.tile.blankCanvas.sub"),
											enabled = enabled,
											onClick = onNewBlankCanvas,
										) { tint, _, iconH, strokeScale ->
											IconBlankCanvas(Modifier.size(iconH), tint, strokeScale)
										}
										GridCardItem.HowToStart -> StartActionTile(
											title = tr("start.tile.howToStart"),
											subtitle = tr("start.tile.howToStart.sub"),
											enabled = enabled,
											onClick = onHowToStart,
										) { tint, _, iconH, strokeScale ->
											HelpSectionIcon(Modifier.size(iconH), tint, strokeScale)
										}
										is GridCardItem.Recent -> {
											val file = entry.file
											RecentTile(
												file = file,
												selected = file.path == selection.recentPath,
												isEditing = sameFilePath(file.path, activePath),
												enabled = enabled,
												onClick = { selection.recentPath = file.path },
												actions = actions,
											)
										}
									}
								}
							}
							repeat(cols - rowItems.size) {
								Spacer(Modifier.weight(1f))
							}
						}
					}
				}
			}
			else -> Column(Modifier.weight(1f).fillMaxWidth()) {
				RecentTableHeader()
				Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
					MenuGlide(Modifier.fillMaxWidth()) {
						Column(Modifier.fillMaxWidth()) {
							if (!filtering && selection.kindFilter == RecentKindFilter.ALL) {
								StartActionRow(
									title = tr("start.tile.open"),
									description = tr("start.tile.open.desc"),
									meta = tr("start.tile.open.sub"),
									trailing = openShortcut.orEmpty(),
									enabled = enabled && onOpenAny != null,
									onClick = { onOpenAny?.invoke() },
								) { tint -> IconOpenAny(Modifier.size(20.dp, 16.dp), tint, strokeScale = 0.9f) }
								StartActionRow(
									title = tr("start.tile.blankCanvas"),
									description = tr("start.tile.blankCanvas.desc"),
									meta = tr("start.tile.blankCanvas.sub"),
									trailing = "",
									enabled = enabled,
									onClick = onNewBlankCanvas,
								) { tint -> IconBlankCanvas(Modifier.size(14.dp), tint) }
								if (recent.isEmpty()) {
									StartActionRow(
										title = tr("start.tile.howToStart"),
										description = tr("start.tile.howToStart.desc"),
										meta = tr("start.tile.howToStart.sub"),
										trailing = "",
										enabled = enabled,
										onClick = onHowToStart,
									) { tint -> HelpSectionIcon(Modifier.size(14.dp), tint) }
								}
							}
							shown.forEach { file ->
								val isEditing = sameFilePath(file.path, activePath)
								RecentRow(
									file = file,
									selected = file.path == selection.recentPath,
									isEditing = isEditing,
									enabled = enabled,
									onClick = { selection.recentPath = file.path },
									actions = actions,
								)
							}
						}
					}
				}
			}
		}
	}
}

private sealed interface GridCardItem {
	data object OpenAny : GridCardItem
	data object BlankCanvas : GridCardItem
	data object HowToStart : GridCardItem
	data class Recent(val file: RecentFile) : GridCardItem
}

// ---------------------------------------------------------------------------------------------------------------------
// Tiles and rows
// ---------------------------------------------------------------------------------------------------------------------

/** Shared card frame for both action tiles and recent-file tiles in the Projects grid. */
@Composable
private fun StartGridCard(
	title: String,
	subtitle: String,
	titleColor: Color,
	subtitleColor: Color,
	titleWeight: FontWeight,
	fill: Color,
	edge: Color,
	edgeWidth: Dp,
	modifier: Modifier = Modifier,
	thumbnail: @Composable BoxScope.() -> Unit,
) {
	val typography = LocalToolTypography.current
	val cardShape = RoundedCornerShape(Corners.Control)
	val thumbShape = RoundedCornerShape(Corners.Control - 1.dp)
	Column(
		modifier
			.fillMaxWidth()
			.clip(cardShape)
			.background(fill)
			.border(edgeWidth, edge, cardShape)
			.padding(6.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
	) {
		Box(Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(thumbShape)) {
			thumbnail()
		}
		Text(
			text = title,
			color = titleColor,
			fontSize = 11.sp,
			fontWeight = titleWeight,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			textAlign = TextAlign.Center,
			modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
		)
		Text(
			text = subtitle,
			style = typography.monoSmall.copy(fontSize = 9.5.sp),
			color = subtitleColor,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			textAlign = TextAlign.Center,
			modifier = Modifier.fillMaxWidth().padding(top = 1.dp, bottom = 1.dp),
		)
	}
}

/** Action tile in the Projects grid (Open, Blank Canvas, empty-state How to Start), unified with [RecentTile]. */
@Composable
private fun StartActionTile(
	title: String,
	subtitle: String,
	enabled: Boolean,
	onClick: () -> Unit,
	icon: @Composable (tint: Color, iconWidth: Dp, iconHeight: Dp, strokeScale: Float) -> Unit,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val cardBg by animateColorAsState(
		if (hovered && enabled) colors.controlHover.copy(alpha = 0.45f) else colors.panelElevated.copy(alpha = 0.55f),
		tween(Motion.Instant),
	)
	val edge by animateColorAsState(
		if (hovered && enabled) colors.accent.copy(alpha = 0.55f) else colors.divider.copy(alpha = 0.65f),
		tween(Motion.Instant),
	)
	val thumbBg by animateColorAsState(
		if (hovered && enabled) colors.accent.copy(alpha = 0.08f) else colors.panelBackground.copy(alpha = 0.72f),
		tween(Motion.Instant),
	)
	StartGridCard(
		title = title,
		subtitle = subtitle,
		titleColor = if (!enabled) colors.textDisabled else colors.textPrimary,
		subtitleColor = colors.textMuted,
		titleWeight = FontWeight.Medium,
		fill = cardBg,
		edge = edge,
		edgeWidth = 0.5.dp,
		modifier = Modifier
			.hoverable(interaction, enabled)
			.clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
			.handCursor(enabled),
	) {
		BoxWithConstraints(
			Modifier.fillMaxSize().background(thumbBg),
			contentAlignment = Alignment.Center,
		) {
			val iconHeight = (maxHeight * 0.58f).coerceIn(28.dp, 76.dp)
			val iconWidth = (maxWidth * 0.62f).coerceIn(36.dp, 96.dp)
			val strokeScale = (20f / iconHeight.value).coerceIn(0.28f, 0.85f)
			icon(if (hovered && enabled) colors.accent else colors.textMuted, iconWidth, iconHeight, strokeScale)
		}
	}
}

@Composable
private fun StartActionRow(
	title: String,
	description: String,
	meta: String,
	trailing: String,
	enabled: Boolean,
	onClick: () -> Unit,
	icon: @Composable (Color) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(
		Modifier.fillMaxWidth().height(26.dp)
			.glideItem(enabled)
			.drawBehind { drawLine(colors.divider.copy(alpha = 0.45f), Offset(0f, size.height), Offset(size.width, size.height), 0.5.dp.toPx()) }
			.clickable(enabled = enabled, onClick = onClick)
			.handCursor(enabled)
			.padding(horizontal = 6.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(6.dp),
	) {
		Box(Modifier.size(22.dp, 18.dp), contentAlignment = Alignment.Center) {
			icon(if (enabled) colors.accent else colors.textDisabled)
		}
		Text(
			title,
			color = if (!enabled) colors.textDisabled else colors.textPrimary,
			fontSize = 11.sp,
			fontWeight = FontWeight.Medium,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(0.45f),
		)
		Text(
			description,
			style = typography.caption.copy(fontSize = 10.5.sp),
			color = colors.textMuted,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(0.55f),
		)
		Text(
			meta,
			style = typography.monoSmall.copy(fontSize = 10.sp),
			color = colors.textMuted,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.width(120.dp),
		)
		Text(
			trailing,
			style = typography.monoSmall.copy(fontSize = 10.sp),
			color = colors.textMuted,
			modifier = Modifier.width(136.dp),
			textAlign = TextAlign.End,
		)
	}
}

/** Column header for the Recent list table view. */
@Composable
private fun RecentTableHeader() {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(
		Modifier.fillMaxWidth().height(22.dp)
			.background(colors.panelElevated)
			.drawBehind { drawLine(colors.divider, Offset(0f, size.height), Offset(size.width, size.height), 0.5.dp.toPx()) }
			.padding(horizontal = 6.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(6.dp),
	) {
		Spacer(Modifier.width(22.dp))
		Text(tr("start.recent.column.name"), style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted, modifier = Modifier.weight(0.45f))
		Text(tr("start.recent.column.location"), style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted, modifier = Modifier.weight(0.55f))
		Text(tr("start.recent.column.kind"), style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted, modifier = Modifier.width(36.dp))
		Text(tr("start.recent.canvas"), style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted, modifier = Modifier.width(68.dp))
		Text(tr("start.recent.column.modified"), style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted, modifier = Modifier.width(96.dp))
		Text(
			tr("start.recent.column.size"),
			style = typography.caption.copy(fontSize = 10.sp),
			color = colors.textMuted,
			modifier = Modifier.width(56.dp),
			textAlign = TextAlign.End,
		)
	}
}

/**
 * A recent file tile in grid mode: unified rounded card, consistent checkerboard thumbnail for both
 * projects and PSDs, corner badges, filename, and compact technical metadata underneath.
 */
@Composable
private fun RecentTile(
	file: RecentFile,
	selected: Boolean,
	isEditing: Boolean,
	enabled: Boolean,
	onClick: () -> Unit,
	actions: RecentFileActions,
) {
	val colors = LocalToolColors.current
	val details = rememberRecentFileDetails(file)
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val fill by animateColorAsState(when {
		selected -> colors.selection
		hovered && enabled -> colors.controlHover.copy(alpha = 0.45f)
		else -> colors.panelElevated.copy(alpha = 0.55f)
	}, tween(Motion.Instant))
	val edge by animateColorAsState(when {
		selected -> colors.accent
		hovered && enabled -> colors.accent.copy(alpha = 0.5f)
		else -> colors.divider.copy(alpha = 0.65f)
	}, tween(Motion.Instant))
	val (kindTag, tagColor) = recentKindBadge(file.kind, colors)
	RecentFileMenuHost(file, isEditing, enabled, onClick, actions) {
		StartGridCard(
			title = file.name,
			subtitle = buildTileMeta(details).ifEmpty { " " },
			titleColor = if (selected) colors.selectionText else colors.textPrimary,
			subtitleColor = if (selected) colors.selectionText.copy(alpha = 0.78f) else colors.textMuted,
			titleWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
			fill = fill,
			edge = edge,
			edgeWidth = if (selected) 1.dp else 0.5.dp,
			modifier = Modifier
				.hoverable(interaction, enabled)
				.selectOrOpen(enabled, onClick) { actions.open(file) }
				.handCursor(enabled),
		) {
			Thumbnail(details?.thumbnail, file.kind, Modifier.fillMaxSize())
			if (isEditing) {
				Box(Modifier.align(Alignment.TopStart).padding(4.dp)) {
					StatusBadge(tr("start.recent.editing"), colors.highlight, colors.windowBackground.copy(alpha = 0.88f))
				}
			}
			Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) {
				StatusBadge(kindTag, tagColor, colors.windowBackground.copy(alpha = 0.85f))
			}
		}
	}
}

private fun buildTileMeta(details: RecentFileDetails?): String {
	if (details == null) return ""
	val dim = if (details.canvasWidth != null && details.canvasHeight != null) {
		"${details.canvasWidth}×${details.canvasHeight}"
	} else {
		formatRecentBytes(details.sizeBytes)
	}
	val date = RecentShortDateFormat.format(Instant.ofEpochMilli(details.modifiedMillis))
	return "$dim · $date"
}

/**
 * A recent file row in list mode: small thumbnail, name, directory, kind, canvas, modified date, and size.
 */
@Composable
private fun RecentRow(
	file: RecentFile,
	selected: Boolean,
	isEditing: Boolean,
	enabled: Boolean,
	onClick: () -> Unit,
	actions: RecentFileActions,
) {
	val colors = LocalToolColors.current
	val details = rememberRecentFileDetails(file)
	val muted = if (selected) colors.selectionText.copy(alpha = 0.75f) else colors.textMuted
	val fill by animateColorAsState(if (selected) colors.selection else Color.Transparent, tween(Motion.Instant))
	RecentFileMenuHost(file, isEditing, enabled, onClick, actions) {
		RecentRowContent(
			file = file,
			selected = selected,
			isEditing = isEditing,
			details = details,
			muted = muted,
			modifier = Modifier.fillMaxWidth().height(26.dp)
				.glideItem(enabled)
				.background(fill)
				.drawBehind { drawLine(colors.divider.copy(alpha = 0.45f), Offset(0f, size.height), Offset(size.width, size.height), 0.5.dp.toPx()) }
				.selectOrOpen(enabled, onClick) { actions.open(file) }
				.handCursor(enabled)
				.padding(horizontal = 6.dp),
		)
	}
}

@Composable
private fun RecentRowContent(
	file: RecentFile,
	selected: Boolean,
	isEditing: Boolean,
	details: RecentFileDetails?,
	muted: Color,
	modifier: Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(
		modifier,
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(6.dp),
	) {
		Thumbnail(details?.thumbnail, file.kind, Modifier.size(22.dp))
		Row(
			Modifier.weight(0.45f),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(5.dp),
		) {
			Text(
				file.name,
				color = if (selected) colors.selectionText else colors.textPrimary,
				fontSize = 11.sp,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f, fill = false),
			)
			if (isEditing) {
				StatusBadge(tr("start.recent.editing"), colors.highlight, colors.highlightContainer.copy(alpha = 0.65f))
			}
		}
		Text(file.directory, color = muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.55f))
		Text(recentKindLabel(file.kind), color = muted, fontSize = 10.sp, modifier = Modifier.width(36.dp), maxLines = 1)
		Text(
			details?.canvasWidth?.let { "$it×${details.canvasHeight}" } ?: "—",
			style = typography.monoSmall.copy(fontSize = 10.sp),
			color = muted,
			modifier = Modifier.width(68.dp),
			maxLines = 1,
		)
		Text(
			details?.let { RecentDateFormat.format(Instant.ofEpochMilli(it.modifiedMillis)) }.orEmpty(),
			style = typography.monoSmall.copy(fontSize = 10.sp),
			color = muted,
			modifier = Modifier.width(96.dp),
			maxLines = 1,
		)
		Text(
			details?.let { formatRecentBytes(it.sizeBytes) }.orEmpty(),
			style = typography.monoSmall.copy(fontSize = 10.sp),
			color = muted,
			modifier = Modifier.width(56.dp),
			textAlign = TextAlign.End,
		)
	}
}

/** What a recent file's double click and menu do with it. */
internal class RecentFileActions(
	val open: (RecentFile) -> Unit,
	val reveal: (RecentFile) -> Unit,
	val forget: (RecentFile) -> Unit,
)

internal fun recentFileActions(viewModel: PSD2LiveViewModel, activePath: String?, actions: PageActions) = RecentFileActions(
	open = { file ->
		if (sameFilePath(file.path, activePath)) viewModel.showWorkspace()
		else viewModel.openRecentFile(file.path)
	},
	reveal = { actions.onRevealFile(it.directory) },
	forget = { viewModel.forgetRecentFile(it.path) },
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RecentFileMenuHost(
	file: RecentFile,
	isEditing: Boolean,
	enabled: Boolean,
	onSelect: () -> Unit,
	actions: RecentFileActions,
	content: @Composable () -> Unit,
) {
	var menuAt by remember { mutableStateOf<Offset?>(null) }
	Box(Modifier.onPointerEvent(PointerEventType.Press) { event ->
		if (event.button == PointerButton.Secondary) {
			onSelect()
			menuAt = event.changes.firstOrNull()?.position
		}
	}) {
		content()
		val close = { menuAt = null }
		ContextMenuPopup(
			expanded = menuAt != null,
			press = menuAt ?: Offset.Zero,
			onDismissRequest = close,
			width = 204.dp,
		) {
			action(primaryRecentActionLabel(file, isEditing), enabled = enabled, onClick = { close(); actions.open(file) })
			action(tr("start.recent.reveal"), icon = { IconFolder(Modifier.size(12.dp), it) }, onClick = { close(); actions.reveal(file) })
			divider()
			action(tr("start.recent.forget"), enabled = enabled, danger = true, icon = { IconTrash(Modifier.size(12.dp), it) }, onClick = { close(); actions.forget(file) })
		}
	}
}
