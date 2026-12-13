package io.github.psd2live.ui.views

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.AppVersion
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.HelpNav
import io.github.psd2live.ui.components.HelpPanel
import io.github.psd2live.ui.components.ICON_FINE
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconPen
import io.github.psd2live.ui.components.IconPsd
import io.github.psd2live.ui.components.SettingsNav
import io.github.psd2live.ui.components.SettingsPanel
import io.github.psd2live.ui.components.brackets
import io.github.psd2live.ui.components.cmo3File
import io.github.psd2live.ui.components.folder
import io.github.psd2live.ui.components.psdFile
import io.github.psd2live.ui.components.resetAllSettings
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.Manual
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.RecentFile
import io.github.psd2live.ui.state.RecentFileDetails
import io.github.psd2live.ui.state.RecentFileKind
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.StartSection
import io.github.psd2live.ui.state.rememberExistingRecentFiles
import io.github.psd2live.ui.state.rememberRecentFileDetails
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.theme.selectOrOpen
import io.github.psd2live.ui.views.texture.AccentButton
import io.github.psd2live.ui.views.texture.BarTooltip
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideItem
import io.github.psd2live.ui.views.tooloptions.GlidingColumn
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private const val DEFAULT_BLANK_CANVAS_SIZE = 2048

private val DateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
private val ShortDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())

internal enum class RecentKindFilter { ALL, PROJECT, PSD }
internal enum class RecentSortOrder { RECENT, NAME }

/** What the projects browser has picked and filtered while the start page shows. */
@Stable
internal class StartSelection {
	var recentPath by mutableStateOf<String?>(null)
	var recentFilter by mutableStateOf("")
	var kindFilter by mutableStateOf(RecentKindFilter.ALL)
	var sortOrder by mutableStateOf(RecentSortOrder.RECENT)
	var recentGrid by mutableStateOf(true)
}

/**
 * What the start page's panels share while the app runs: what the list picked and grid column count.
 * The panels dock, float and redock on their own, so none of it may live in one panel's composition.
 */
@Stable
internal class StartPageModel {
	val selection = StartSelection()
	var columns by mutableStateOf(AppSettings.startPanelSize("columns", 5f, COLUMNS).roundToInt().coerceIn(MIN_COLUMNS, MAX_COLUMNS))
	/** Where the release notes are scrolled, shared with the version list that jumps through them. */
	val updates = LazyListState()

	fun setColumnCount(count: Int) {
		val clamped = count.coerceIn(MIN_COLUMNS, MAX_COLUMNS)
		if (columns == clamped) return
		columns = clamped
		AppSettings.setStartPanelSize("columns", clamped.toFloat())
	}

	companion object {
		const val MIN_COLUMNS = 2
		const val MAX_COLUMNS = 8
		val COLUMNS = MIN_COLUMNS.toFloat()..MAX_COLUMNS.toFloat()
	}
}

/** The files the start page's panels show, read the same way by each. */
private class StartFiles(val recent: List<RecentFile>?, selection: StartSelection) {
	val selectedRecent = recent.orEmpty().firstOrNull { it.path == selection.recentPath }
}

@Composable
private fun rememberStartFiles(state: PSD2LiveState, selection: StartSelection): StartFiles {
	val recent = rememberExistingRecentFiles(state.recentFiles)
	LaunchedEffect(recent) {
		if (recent != null && recent.none { it.path == selection.recentPath }) selection.recentPath = recent.firstOrNull()?.path
	}
	return StartFiles(recent, selection)
}

/** Normalized path comparison helper for matching the currently open document against recent entries. */
private fun sameFilePath(a: String?, b: String?): Boolean {
	if (a.isNullOrBlank() || b.isNullOrBlank()) return false
	return runCatching { File(a).canonicalFile == File(b).canonicalFile }.getOrElse { a == b }
}

/** The path of the currently open project/source if a model is loaded in the editor. */
private fun activeOpenFilePath(state: PSD2LiveState): String? {
	if (state.previewModel == null) return null
	return state.projectFile?.takeIf { it.isNotBlank() } ?: state.inputPath.takeIf { it.isNotBlank() }
}

/** What the main panel's action does for the section shown; Enter does the same. */
private fun startPrimary(section: StartSection, files: StartFiles, activePath: String?, viewModel: PSD2LiveViewModel) {
	when (section) {
		StartSection.RECENT -> files.selectedRecent?.let { file ->
			if (sameFilePath(file.path, activePath)) viewModel.showWorkspace()
			else viewModel.openRecentFile(file.path)
		}
		StartSection.UPDATES, StartSection.HELP, StartSection.SETTINGS -> {}
	}
}

internal fun startSectionTitle(section: StartSection) = when (section) {
	StartSection.RECENT -> tr("start.nav.recent")
	StartSection.UPDATES -> tr("start.nav.updates")
	StartSection.HELP -> tr("page.help")
	StartSection.SETTINGS -> tr("page.settings")
}

/** The details panel follows the selected section or file. */
internal fun startDetailsTitle(section: StartSection) = when (section) {
	StartSection.RECENT -> tr("start.details.file")
	StartSection.UPDATES -> tr("start.details.versions")
	StartSection.HELP -> tr("page.help")
	StartSection.SETTINGS -> tr("page.settings")
}

// ---------------------------------------------------------------------------------------------------------------------
// Panels
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun HelpSectionIcon(modifier: Modifier, tint: Color, strokeScale: Float = 1f) {
	GridIcon(modifier, tint, strokeScale) {
		shape(circlePath(9f, 9f, 6.8f))
		outline(path {
			m(7.1f, 6.9f)
			q(7.1f, 4.9f, 9.1f, 4.9f)
			q(11.1f, 4.9f, 11.1f, 6.7f)
			q(11.1f, 8.0f, 9.6f, 8.8f)
			q(9.0f, 9.2f, 9.0f, 10.2f)
		})
		dot(9.0f, 12.7f, 0.9f * strokeScale.coerceAtLeast(0.55f))
	}
}

/**
 * Composite icon reusing the exact app glyphs for PSD ([psdFile] with "Ps" monogram),
 * Cubism CMO3 ([cmo3File] notched shield with ribbon wings), and Project ([folder]) fanned cleanly
 * with true geometric Difference clipping so rear strokes never bleed through on hover or transparent fills.
 */
@Composable
private fun IconOpenAny(
	modifier: Modifier,
	tint: Color,
	strokeScale: Float = 1f,
) {
	Canvas(modifier) {
		if (size.width <= 0f || size.height <= 0f) return@Canvas
		val side = size.minDimension
		val cx = size.width / 2f
		val cy = size.height / 2f
		val subScale = 0.66f
		val frontScale = 0.72f
		val frontOffsetY = side * 0.15f
		val rearTint = tint.copy(alpha = tint.alpha * 0.78f)

		// Build the foreground folder silhouette in canvas coordinates for exact ClipOp.Difference knockout.
		val cell = side / 18f
		val ox = (size.width - side) / 2f
		val oy = (size.height - side) / 2f
		fun fx(u: Float): Float = cx + (ox + u * cell - cx) * frontScale
		fun fy(v: Float): Float = cy + (oy + v * cell - cy) * frontScale + frontOffsetY
		val folderCutout = ComposePath().apply {
			moveTo(fx(1.5f), fy(4.8f))
			quadraticTo(fx(1.5f), fy(2.7f), fx(3.6f), fy(2.7f))
			lineTo(fx(7.0f), fy(2.7f))
			lineTo(fx(8.6f), fy(4.5f))
			lineTo(fx(14.4f), fy(4.5f))
			quadraticTo(fx(16.5f), fy(4.5f), fx(16.5f), fy(6.6f))
			lineTo(fx(16.5f), fy(13.4f))
			quadraticTo(fx(16.5f), fy(15.5f), fx(14.4f), fy(15.5f))
			lineTo(fx(3.6f), fy(15.5f))
			quadraticTo(fx(1.5f), fy(15.5f), fx(1.5f), fy(13.4f))
			close()
		}

		// Clip out the foreground folder silhouette before drawing the rear documents so zero lines bleed through.
		clipPath(folderCutout, clipOp = ClipOp.Difference) {
			// Left-rear: authentic Ps folded document.
			withTransform({
				translate(left = -side * 0.28f, top = -side * 0.10f)
				rotate(degrees = -11f, pivot = Offset(cx, cy))
				scale(scaleX = subScale, scaleY = subScale, pivot = Offset(cx, cy))
			}) {
				IconPen(this, rearTint, strokeScale).psdFile()
			}

			// Right-rear: authentic Cubism CMO3 notched shield with folded ribbon wings.
			withTransform({
				translate(left = side * 0.28f, top = -side * 0.10f)
				rotate(degrees = 11f, pivot = Offset(cx, cy))
				scale(scaleX = subScale, scaleY = subScale, pivot = Offset(cx, cy))
			}) {
				IconPen(this, rearTint, strokeScale).cmo3File()
			}
		}

		// Foreground center-bottom: authentic Project folder.
		withTransform({
			translate(left = 0f, top = frontOffsetY)
			scale(scaleX = frontScale, scaleY = frontScale, pivot = Offset(cx, cy))
		}) {
			IconPen(this, tint, strokeScale).folder()
		}
	}
}

/** Blank canvas icon: clean rounded document frame with a crisp centered plus. */
@Composable
private fun IconBlankCanvas(modifier: Modifier, tint: Color, strokeScale: Float = 1f) {
	GridIcon(modifier, tint, strokeScale) {
		val frame = rectPath(2.4f, 3.0f, 13.2f, 12.0f, 1.8f)
		fill(frame, soft)
		outline(frame)
		line(9.0f, 6.4f, 9.0f, 11.6f)
		line(6.4f, 9.0f, 11.6f, 9.0f)
	}
}

/**
 * Dual-pane Help or Settings content shown full-width when [StartSection.HELP] or [StartSection.SETTINGS] is active.
 */
@Composable
internal fun StartHubSplitContent(state: PSD2LiveState, viewModel: PSD2LiveViewModel, actions: PageActions, modifier: Modifier = Modifier) {
	val section = viewModel.startSection
	val navTitle = tr(if (section == StartSection.HELP) "page.help" else "page.settings")
	val bodyTitle = if (section == StartSection.HELP) helpContentTitle(viewModel) else tr(viewModel.settingsTopic.labelKey)
	Row(modifier.fillMaxSize()) {
		StartHubPanelFrame(navTitle, Modifier.weight(0.22f).fillMaxHeight()) {
			if (section == StartSection.HELP) {
				HelpNav(viewModel.helpTab, viewModel.helpPage, viewModel::setHelpTab, viewModel::showHelpPage)
			} else {
				SettingsNav(viewModel.settingsTopic, viewModel::setSettingsTopic, onResetAll = { resetAllSettings(viewModel) })
			}
		}
		Spacer(Modifier.width(Spacing.Gap))
		StartHubPanelFrame(bodyTitle, Modifier.weight(0.78f).fillMaxHeight()) {
			if (section == StartSection.HELP) {
				HelpPanel(
					tab = viewModel.helpTab,
					page = viewModel.helpPage,
					keymap = state.keymap,
					onOpenPage = viewModel::showHelpPage,
					onStartInteractiveTutorial = actions.onStartTutorialPath,
					operationDocs = viewModel.operationDocs,
					updateCheckState = viewModel.updateCheckState,
					onCheckUpdates = { viewModel.checkForUpdates(openAbout = false) },
				)
			} else {
				SettingsPanel(viewModel.settingsTopic, state, viewModel)
			}
		}
	}
}

@Composable
internal fun StartHubPanelFrame(title: String?, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val shape = RoundedCornerShape(Corners.Panel)
	Column(modifier.clip(shape).background(colors.panelBackground).border(1.dp, colors.divider, shape)) {
		if (title != null) {
			Row(
				Modifier.fillMaxWidth().height(22.dp)
					.background(colors.panelElevated)
					.drawBehind { drawLine(colors.divider, Offset(0f, size.height), Offset(size.width, size.height), 0.5.dp.toPx()) }
					.padding(horizontal = 8.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Text(title, style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium), color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
			}
		}
		Box(Modifier.weight(1f).fillMaxWidth()) { content() }
	}
}

/**
 * The main workbench: in RECENT mode, the projects browser with unified Open, Blank Canvas, and empty-state
 * How to Start tiles; in UPDATES mode, the release notes list.
 */
@Composable
internal fun StartMainPanel(state: PSD2LiveState, viewModel: PSD2LiveViewModel, actions: PageActions) {
	val model = actions.start
	val section = viewModel.startSection
	val enabled = !state.isBusy
	val files = rememberStartFiles(state, model.selection)
	val activePath = activeOpenFilePath(state)
	val primary = { startPrimary(section, files, activePath, viewModel) }
	val focus = remember { FocusRequester() }
	LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
	Column(
		Modifier.fillMaxSize()
			.focusRequester(focus)
			.focusable()
			.onKeyEvent { event ->
				if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter) && enabled) {
					primary()
					true
				} else false
			},
	) {
		Box(Modifier.weight(1f).fillMaxWidth()) {
			when (section) {
				StartSection.RECENT -> RecentBrowser(
					recent = files.recent,
					activePath = activePath,
					model = model,
					enabled = enabled,
					openShortcut = state.keymap.labelFor(ShortcutAction.OPEN_PROJECT),
					onOpenAny = actions.onOpenAny ?: actions.onOpenProject,
					onNewBlankCanvas = { viewModel.createLayoutProject(DEFAULT_BLANK_CANVAS_SIZE, DEFAULT_BLANK_CANVAS_SIZE) },
					onHowToStart = { viewModel.showHelpPage(Manual.FIRST_MANUAL) },
					actions = recentFileActions(viewModel, activePath, actions),
					modifier = Modifier.fillMaxSize(),
				)
				StartSection.UPDATES -> WhatsNewPanel(state.currentLanguage, model.updates, enabled, actions.onStartTutorial)
				StartSection.HELP, StartSection.SETTINGS -> {}
			}
			if (actions.filesDragging) DropHighlight(tr("psdGuide.start.drop"))
		}
		if (section == StartSection.RECENT) {
			StartActionBar(files, activePath, enabled, primary)
		}
	}
}

@Composable
internal fun StartDetailsPanel(state: PSD2LiveState, viewModel: PSD2LiveViewModel, actions: PageActions) {
	val model = actions.start
	val enabled = !state.isBusy
	val files = rememberStartFiles(state, model.selection)
	val activePath = activeOpenFilePath(state)
	if (viewModel.startSection == StartSection.UPDATES) {
		WhatsNewVersions(state.currentLanguage, model.updates)
		return
	}
	if (viewModel.startSection == StartSection.RECENT) {
		RecentInspector(
			file = files.selectedRecent,
			isEditing = sameFilePath(files.selectedRecent?.path, activePath),
			enabled = enabled,
			viewModel = viewModel,
			onRevealFile = actions.onRevealFile,
		)
	}
}

/** What a file carried over the page will do on release, over the area it covers. */
@Composable
private fun DropHighlight(text: String) {
	val colors = LocalToolColors.current
	Box(
		Modifier.fillMaxSize().padding(6.dp)
			.background(colors.accent.copy(alpha = 0.10f))
			.drawBehind {
				val inset = 1.dp.toPx()
				drawRoundRect(colors.accent, Offset(inset, inset), Size(size.width - inset * 2, size.height - inset * 2), CornerRadius(2.dp.toPx()),
					style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 4.dp.toPx()))))
			},
		contentAlignment = Alignment.Center,
	) {
		Text(text, style = LocalToolTypography.current.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = colors.accent,
			modifier = Modifier.padding(16.dp))
	}
}

// ---------------------------------------------------------------------------------------------------------------------
// Projects browser
// ---------------------------------------------------------------------------------------------------------------------

/**
 * The projects browser: segmented kind filter, sort toggle, column-count stepper, and grid/list toggle
 * over a column-fitted unified card grid or structured data table.
 */
@Composable
private fun RecentBrowser(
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
			selection.recentGrid -> BoxWithConstraints(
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
											val isEditing = sameFilePath(file.path, activePath)
											RecentTile(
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
								RecentRow(file, file.path == selection.recentPath, isEditing, enabled, onClick = { selection.recentPath = file.path }, actions)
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

/** Three-way segmented filter control: All / Projects / PSD. */
@Composable
private fun KindFilterSegmented(
	selected: RecentKindFilter,
	onSelect: (RecentKindFilter) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val shape = RoundedCornerShape(Corners.Control)
	val items = listOf(
		RecentKindFilter.ALL to tr("start.recent.filter.all"),
		RecentKindFilter.PROJECT to tr("canvas.start.kind.project"),
		RecentKindFilter.PSD to tr("canvas.start.kind.psd"),
	)
	Row(
		modifier = Modifier
			.height(22.dp)
			.clip(shape)
			.background(colors.panelBackground)
			.border(0.5.dp, colors.divider, shape)
			.padding(1.5.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(1.dp),
	) {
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
private fun SortOrderButton(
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
private fun ColumnCountStepper(
	columns: Int,
	onChange: (Int) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val shape = RoundedCornerShape(Corners.Control)
	val canDecrease = columns > StartPageModel.MIN_COLUMNS
	val canIncrease = columns < StartPageModel.MAX_COLUMNS
	Row(
		modifier = Modifier
			.height(22.dp)
			.clip(shape)
			.background(colors.panelBackground)
			.border(0.5.dp, colors.divider, shape)
			.padding(1.5.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		StepperIconButton(
			tooltip = tr("start.recent.columns.fewer"),
			enabled = canDecrease,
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
			enabled = canIncrease,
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
private fun ViewModeSegmented(
	grid: Boolean,
	onSelectGrid: (Boolean) -> Unit,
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
		horizontalArrangement = Arrangement.spacedBy(1.dp),
	) {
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
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val cardShape = RoundedCornerShape(Corners.Control)
	val thumbShape = RoundedCornerShape(Corners.Control - 1.dp)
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
	Column(
		Modifier.fillMaxWidth()
			.clip(cardShape)
			.background(cardBg)
			.border(0.5.dp, edge, cardShape)
			.hoverable(interaction, enabled)
			.clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
			.handCursor(enabled)
			.padding(6.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
	) {
		BoxWithConstraints(
			Modifier.fillMaxWidth()
				.aspectRatio(4f / 3f)
				.clip(thumbShape)
				.background(thumbBg),
			contentAlignment = Alignment.Center,
		) {
			val iconHeight = (maxHeight * 0.58f).coerceIn(28.dp, 76.dp)
			val iconWidth = (maxWidth * 0.62f).coerceIn(36.dp, 96.dp)
			val strokeScale = (20f / iconHeight.value).coerceIn(0.28f, 0.85f)
			icon(if (hovered && enabled) colors.accent else colors.textMuted, iconWidth, iconHeight, strokeScale)
		}
		Text(
			title,
			color = if (!enabled) colors.textDisabled else colors.textPrimary,
			fontSize = 11.sp,
			fontWeight = FontWeight.Medium,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			textAlign = TextAlign.Center,
			modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
		)
		Text(
			subtitle,
			style = typography.monoSmall.copy(fontSize = 9.5.sp),
			color = colors.textMuted,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			textAlign = TextAlign.Center,
			modifier = Modifier.fillMaxWidth().padding(top = 1.dp, bottom = 1.dp),
		)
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
		Text(title, color = if (!enabled) colors.textDisabled else colors.textPrimary, fontSize = 11.sp,
			fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.45f))
		Text(description, style = typography.caption.copy(fontSize = 10.5.sp), color = colors.textMuted,
			maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.55f))
		Text(meta, style = typography.monoSmall.copy(fontSize = 10.sp), color = colors.textMuted, maxLines = 1,
			overflow = TextOverflow.Ellipsis, modifier = Modifier.width(120.dp))
		Text(trailing, style = typography.monoSmall.copy(fontSize = 10.sp), color = colors.textMuted,
			modifier = Modifier.width(136.dp), textAlign = TextAlign.End)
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
		Text(tr("start.recent.column.size"), style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted,
			modifier = Modifier.width(56.dp), textAlign = TextAlign.End)
	}
}

/**
 * A recent file tile in grid mode: unified rounded card, consistent checkerboard thumbnail for both
 * projects and PSDs, corner badges, filename, and compact technical metadata underneath.
 */
@Composable
private fun RecentTile(file: RecentFile, selected: Boolean, isEditing: Boolean, enabled: Boolean, onClick: () -> Unit, actions: RecentFileActions) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val details = rememberRecentFileDetails(file)
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val cardShape = RoundedCornerShape(Corners.Control)
	val thumbShape = RoundedCornerShape(Corners.Control - 1.dp)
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
	RecentFileMenuHost(file, isEditing, enabled, onClick, actions) {
		Column(
			Modifier.fillMaxWidth()
				.clip(cardShape)
				.background(fill)
				.border(if (selected) 1.dp else 0.5.dp, edge, cardShape)
				.hoverable(interaction, enabled)
				.selectOrOpen(enabled, onClick) { actions.open(file) }
				.handCursor(enabled)
				.padding(6.dp),
			horizontalAlignment = Alignment.CenterHorizontally,
		) {
			Box(Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(thumbShape)) {
				Thumbnail(details?.thumbnail, file.kind, Modifier.fillMaxSize())
				if (isEditing) {
					Box(Modifier.align(Alignment.TopStart).padding(4.dp)) {
						StatusBadge(tr("start.recent.editing"), colors.highlight, colors.windowBackground.copy(alpha = 0.88f))
					}
				}
				val kindTag = if (file.kind == RecentFileKind.PSD) "PSD" else "PROJ"
				val tagColor = if (file.kind == RecentFileKind.PSD) colors.accent else colors.warning
				Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) {
					StatusBadge(kindTag, tagColor, colors.windowBackground.copy(alpha = 0.85f))
				}
			}
			Text(file.name, color = if (selected) colors.selectionText else colors.textPrimary, fontSize = 11.sp,
				fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal, maxLines = 1,
				overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
				modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
			val meta = buildTileMeta(details)
			Text(meta.ifEmpty { " " }, style = typography.monoSmall.copy(fontSize = 9.5.sp),
				color = if (selected) colors.selectionText.copy(alpha = 0.78f) else colors.textMuted,
				maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
				modifier = Modifier.fillMaxWidth().padding(top = 1.dp, bottom = 1.dp))
		}
	}
}

private fun buildTileMeta(details: RecentFileDetails?): String {
	if (details == null) return ""
	val dim = if (details.canvasWidth != null && details.canvasHeight != null) "${details.canvasWidth}×${details.canvasHeight}" else formatBytes(details.sizeBytes)
	val date = ShortDateFormat.format(Instant.ofEpochMilli(details.modifiedMillis))
	return "$dim · $date"
}

/**
 * A recent file row in list mode: small thumbnail, name, directory, kind, canvas, modified date, and size.
 */
@Composable
private fun RecentRow(file: RecentFile, selected: Boolean, isEditing: Boolean, enabled: Boolean, onClick: () -> Unit, actions: RecentFileActions) {
	val colors = LocalToolColors.current
	val details = rememberRecentFileDetails(file)
	val muted = if (selected) colors.selectionText.copy(alpha = 0.75f) else colors.textMuted
	val fill by animateColorAsState(selectionFill(selected), tween(Motion.Instant))
	RecentFileMenuHost(file, isEditing, enabled, onClick, actions) { RecentRowContent(file, selected, isEditing, details, muted,
		Modifier.fillMaxWidth().height(26.dp)
			.glideItem(enabled)
			.background(fill)
			.drawBehind { drawLine(colors.divider.copy(alpha = 0.45f), Offset(0f, size.height), Offset(size.width, size.height), 0.5.dp.toPx()) }
			.selectOrOpen(enabled, onClick) { actions.open(file) }
			.handCursor(enabled)
			.padding(horizontal = 6.dp)) }
}

@Composable
private fun RecentRowContent(file: RecentFile, selected: Boolean, isEditing: Boolean, details: RecentFileDetails?, muted: Color, modifier: Modifier) {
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
			Text(file.name, color = if (selected) colors.selectionText else colors.textPrimary, fontSize = 11.sp, maxLines = 1,
				overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
			if (isEditing) {
				StatusBadge(tr("start.recent.editing"), colors.highlight, colors.highlightContainer.copy(alpha = 0.65f))
			}
		}
		Text(file.directory, color = muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.55f))
		Text(kindLabel(file.kind), color = muted, fontSize = 10.sp, modifier = Modifier.width(36.dp), maxLines = 1)
		Text(details?.canvasWidth?.let { "$it×${details.canvasHeight}" } ?: "—", style = typography.monoSmall.copy(fontSize = 10.sp),
			color = muted, modifier = Modifier.width(68.dp), maxLines = 1)
		Text(details?.let { DateFormat.format(Instant.ofEpochMilli(it.modifiedMillis)) }.orEmpty(), style = typography.monoSmall.copy(fontSize = 10.sp),
			color = muted, modifier = Modifier.width(96.dp), maxLines = 1)
		Text(details?.let { formatBytes(it.sizeBytes) }.orEmpty(), style = typography.monoSmall.copy(fontSize = 10.sp),
			color = muted, modifier = Modifier.width(56.dp), textAlign = TextAlign.End)
	}
}

/** A file's picture over a unified subtle checkerboard backdrop, or its kind's icon while loading. */
@Composable
private fun Thumbnail(image: ImageBitmap?, kind: RecentFileKind, modifier: Modifier) {
	val colors = LocalToolColors.current
	Box(
		modifier.drawBehind {
			drawChecker(Offset.Zero, size, colors.checkerLight, colors.checkerDark, 5.dp.toPx())
		},
		contentAlignment = Alignment.Center,
	) {
		if (image != null) Image(image, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(3.dp))
		else when (kind) {
			RecentFileKind.PROJECT -> IconFolder(modifier = Modifier.size(18.dp), tint = colors.warning.copy(alpha = 0.8f))
			RecentFileKind.PSD -> IconPsd(Modifier.size(18.dp), colors.accent.copy(alpha = 0.85f))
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

/** The fill behind a pickable item: the selection, or nothing; hover is the gliding highlight under it. */
@Composable
private fun selectionFill(selected: Boolean): Color = if (selected) LocalToolColors.current.selection else Color.Transparent

/** What a recent file's double click and menu do with it. */
private class RecentFileActions(
	val open: (RecentFile) -> Unit,
	val reveal: (RecentFile) -> Unit,
	val forget: (RecentFile) -> Unit,
)

private fun recentFileActions(viewModel: PSD2LiveViewModel, activePath: String?, actions: PageActions) = RecentFileActions(
	open = { file ->
		if (sameFilePath(file.path, activePath)) viewModel.showWorkspace()
		else viewModel.openRecentFile(file.path)
	},
	reveal = { actions.onRevealFile(it.directory) },
	forget = { viewModel.forgetRecentFile(it.path) },
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RecentFileMenuHost(file: RecentFile, isEditing: Boolean, enabled: Boolean, onSelect: () -> Unit, actions: RecentFileActions, content: @Composable () -> Unit) {
	var menuAt by remember { mutableStateOf<Offset?>(null) }
	Box(Modifier.onPointerEvent(PointerEventType.Press) { event ->
		if (event.button == PointerButton.Secondary) {
			onSelect()
			menuAt = event.changes.firstOrNull()?.position
		}
	}) {
		content()
		val close = { menuAt = null }
		val primaryLabel = when {
			isEditing -> tr("start.action.recent.continue")
			file.kind == RecentFileKind.PSD -> tr("psdGuide.start.open")
			else -> tr("start.action.recent.open")
		}
		PressMenu(menuAt != null, menuAt ?: Offset.Zero, onDismissRequest = close) {
			GlidingColumn(Modifier.width(200.dp), 4, highlights = { i -> i == 1 || (i != 2 && enabled) }) { i ->
				when (i) {
					0 -> FloatingMenuRow(primaryLabel, { close(); actions.open(file) }, enabled = enabled)
					1 -> FloatingMenuRow(tr("start.recent.reveal"), { close(); actions.reveal(file) })
					2 -> FloatingMenuDivider()
					else -> FloatingMenuRow(tr("start.recent.forget"), { close(); actions.forget(file) }, enabled = enabled)
				}
			}
		}
	}
}

private fun kindLabel(kind: RecentFileKind) = tr(when (kind) {
	RecentFileKind.PROJECT -> "canvas.start.kind.project"
	RecentFileKind.PSD -> "canvas.start.kind.psd"
})

private fun formatBytes(bytes: Long): String = when {
	bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
	bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
	bytes >= 1L shl 10 -> "%.0f KB".format(bytes / (1L shl 10).toDouble())
	else -> "$bytes B"
}

// ---------------------------------------------------------------------------------------------------------------------
// Inspector
// ---------------------------------------------------------------------------------------------------------------------

@Composable
private fun RecentInspector(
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
	val kindTag = if (file.kind == RecentFileKind.PSD) "PSD" else "PROJ"
	val tagColor = if (file.kind == RecentFileKind.PSD) colors.accent else colors.warning
	val primaryLabel = when {
		isEditing -> tr("start.action.recent.continue")
		file.kind == RecentFileKind.PSD -> tr("psdGuide.start.open")
		else -> tr("start.action.recent.open")
	}

	Column(
		modifier = Modifier
			.fillMaxSize()
			.verticalScroll(rememberScrollState())
			.padding(10.dp),
		verticalArrangement = Arrangement.spacedBy(10.dp),
	) {
		// 1. Preview thumbnail aligned cleanly with the cards below.
		Thumbnail(
			details?.thumbnail,
			file.kind,
			Modifier.fillMaxWidth()
				.aspectRatio(4f / 3f)
				.clip(cardShape)
				.border(0.5.dp, colors.divider.copy(alpha = 0.75f), cardShape),
		)

		// 2. Identity header: file name + type / editing badges.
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

		// 3. Structured key-value metadata card with crisp left-key / right-value alignment.
		Column(
			modifier = Modifier
				.fillMaxWidth()
				.clip(cardShape)
				.background(colors.panelElevated.copy(alpha = 0.6f))
				.border(0.5.dp, colors.divider.copy(alpha = 0.7f), cardShape),
		) {
			InspectorMetaRow(
				label = tr("start.recent.column.kind"),
				value = kindLabel(file.kind),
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
				value = details?.let { DateFormat.format(Instant.ofEpochMilli(it.modifiedMillis)) } ?: "—",
				mono = true,
				showDivider = true,
			)
			InspectorMetaRow(
				label = tr("start.recent.column.size"),
				value = details?.let { formatBytes(it.sizeBytes) } ?: "—",
				mono = true,
				showDivider = true,
			)
			// Full-width location block so long paths align cleanly with the table edges.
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

		// 4. Full-width aligned action buttons.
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
// Action bar
// ---------------------------------------------------------------------------------------------------------------------

@Composable
private fun StartActionBar(
	files: StartFiles,
	activePath: String?,
	enabled: Boolean,
	primary: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val selectedRecent = files.selectedRecent
	val isEditing = sameFilePath(selectedRecent?.path, activePath)
	val hint = selectedRecent?.path ?: tr("start.recent.pick")
	val actionLabel = when {
		isEditing -> tr("start.action.recent.continue")
		selectedRecent?.kind == RecentFileKind.PSD -> tr("psdGuide.start.open")
		else -> tr("start.action.recent.open")
	}
	Row(
		Modifier.fillMaxWidth().height(36.dp)
			.background(colors.panelElevated)
			.drawBehind { drawLine(colors.divider, Offset(0f, 0f), Offset(size.width, 0f), 0.5.dp.toPx()) }
			.padding(horizontal = 10.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Text(hint, style = typography.body.copy(fontSize = 11.sp), color = colors.textMuted, maxLines = 1,
			overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
		KeycapBadge("Enter")
		AccentButton(
			actionLabel,
			primary, enabled = enabled && selectedRecent != null, emphasis = true,
		) { IconFolder(modifier = Modifier.size(12.dp), tint = it) }
	}
}

// ---------------------------------------------------------------------------------------------------------------------
// Shared pieces
// ---------------------------------------------------------------------------------------------------------------------

/** Styled keyboard shortcut keycap pill. */
@Composable
private fun KeycapBadge(text: String) {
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
private fun StatusBadge(text: String, color: Color, background: Color) {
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

/** What the canvas shows with nothing open: the drop hint and the way back to the start page. */
@Composable
internal fun EmptyCanvasHint(enabled: Boolean, onShowStart: () -> Unit, modifier: Modifier = Modifier) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Column(
		modifier.padding(16.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
		verticalArrangement = Arrangement.spacedBy(10.dp),
	) {
		Text(tr("start.page.emptyCanvas"), style = typography.caption.copy(fontSize = 11.sp), color = colors.textMuted)
		CompactButton(
			text = tr("start.page.goToStart"),
			onClick = onShowStart,
			enabled = enabled,
			leadingIcon = { StartIcon(tint = colors.textPrimary) },
		)
	}
}

/** A route that forks: a start and two ways on, the fork as a point. The start page's tab icon. */
@Composable
internal fun StartIcon(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color,
) = GridIcon(modifier, tint) {
	val stops = listOf(3.6f to 13f, 14.6f to 3.4f, 14.6f to 13.6f)
	val holes = ComposePath().apply { stops.forEach { (x, y) -> addPath(circlePath(x, y, 2f)) } }
	behind(holes) { stops.forEach { (x, y) -> line(9f, 6.2f, x, y) } }
	stops.forEach { (x, y) ->
		dot(x, y, 2f, soft)
		ring(x, y, 2f)
	}
	dot(9f, 6.2f, 1.7f)
}
