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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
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

private const val DEFAULT_BLANK_CANVAS_SIZE = 2048

private val DateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
private val ShortDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())

/** What the projects browser has picked and filtered while the start page shows. */
@Stable
internal class StartSelection {
	var recentPath by mutableStateOf<String?>(null)
	var recentFilter by mutableStateOf("")
	var showProjects by mutableStateOf(true)
	var showPsds by mutableStateOf(true)
	var recentGrid by mutableStateOf(true)
}

/**
 * What the start page's panels share while the app runs: what the list picked and card size.
 * The panels dock, float and redock on their own, so none of it may live in one panel's composition.
 */
@Stable
internal class StartPageModel {
	val selection = StartSelection()
	var card by mutableStateOf(AppSettings.startPanelSize("card", 168f, CARD))
	/** Where the release notes are scrolled, shared with the version list that jumps through them. */
	val updates = LazyListState()

	fun saveSizes() {
		AppSettings.setStartPanelSize("card", card)
	}

	companion object {
		val CARD = 120f..300f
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
 * with crisp foreground occlusion.
 */
@Composable
private fun IconOpenAny(
	modifier: Modifier,
	tint: Color,
	backdrop: Color,
	strokeScale: Float = 1f,
) {
	Canvas(modifier) {
		if (size.width <= 0f || size.height <= 0f) return@Canvas
		val side = size.minDimension
		val cx = size.width / 2f
		val cy = size.height / 2f
		val subScale = 0.66f
		val frontScale = 0.72f
		val rearTint = tint.copy(alpha = tint.alpha * 0.80f)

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

		// Foreground center-bottom: solid backdrop knock-out + authentic Project folder.
		withTransform({
			translate(left = 0f, top = side * 0.15f)
			scale(scaleX = frontScale, scaleY = frontScale, pivot = Offset(cx, cy))
		}) {
			val maskPen = IconPen(this, backdrop, strokeScale)
			maskPen.fill(
				maskPen.path {
					m(2.0f, 4.8f); q(2.0f, 3.2f, 3.6f, 3.2f); l(6.8f, 3.2f); l(8.4f, 5.0f)
					l(14.4f, 5.0f); q(16.0f, 5.0f, 16.0f, 6.6f); l(16.0f, 13.4f)
					q(16.0f, 15.0f, 14.4f, 15.0f); l(3.6f, 15.0f); q(2.0f, 15.0f, 2.0f, 13.4f); z()
				},
				backdrop,
			)
			IconPen(this, tint, strokeScale).folder()
		}
	}
}

/** Blank canvas icon: framed blueprint canvas with rule-of-thirds guides, registration brackets, and centered plus. */
@Composable
private fun IconBlankCanvas(modifier: Modifier, tint: Color, strokeScale: Float = 1f) {
	GridIcon(modifier, tint, strokeScale) {
		val guideTint = color.copy(alpha = color.alpha * 0.22f)
		// Soft canvas body + dashed inner border
		fillBox(2.6f, 2.6f, 12.8f, 12.8f, 1.0f, soft)
		box(2.6f, 2.6f, 12.8f, 12.8f, 1.0f, ICON_FINE, color.copy(alpha = color.alpha * 0.55f), dash = floatArrayOf(1.4f, 1.4f))
		// Subtle rule-of-thirds grid lines
		line(6.86f, 2.8f, 6.86f, 15.2f, ICON_FINE * 0.8f, guideTint)
		line(11.14f, 2.8f, 11.14f, 15.2f, ICON_FINE * 0.8f, guideTint)
		line(2.8f, 6.86f, 15.2f, 6.86f, ICON_FINE * 0.8f, guideTint)
		line(2.8f, 11.14f, 15.2f, 11.14f, ICON_FINE * 0.8f, guideTint)
		// Crisp registration corner brackets
		brackets(1.8f, 1.8f, 16.2f, 16.2f, arm = 2.6f)
		// Centered plus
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
	if (viewModel.startSection == StartSection.UPDATES) {
		WhatsNewVersions(state.currentLanguage, model.updates)
		return
	}
	Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
		when (viewModel.startSection) {
			StartSection.RECENT -> RecentInspector(
				file = files.selectedRecent,
				enabled = enabled,
				viewModel = viewModel,
				onRevealFile = actions.onRevealFile,
			)
			StartSection.UPDATES, StartSection.HELP, StartSection.SETTINGS -> {}
		}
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
 * The projects browser: filter/kind/view toolbar over a thumbnail grid or structured data table.
 * Always leads with unified Open (.psd2live/.psd/.cmo3) and Start from Blank Canvas tiles, plus a
 * "How to Start?" tile pointing to Help when no recent projects exist.
 */
@OptIn(ExperimentalLayoutApi::class)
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
	val filtering = selection.recentFilter.isNotBlank()
	val shown = recent.orEmpty().filter { file ->
		(if (file.kind == RecentFileKind.PROJECT) selection.showProjects else selection.showPsds) &&
			(!filtering || file.name.contains(selection.recentFilter.trim(), ignoreCase = true))
	}
	Column(modifier) {
		val kinds = listOf(tr("canvas.start.kind.project"), tr("canvas.start.kind.psd"))
		PanelToolbar(labels = kinds, iconCount = 4, search = PanelSearch(selection.recentFilter, { selection.recentFilter = it }, tr("start.recent.filter")),
			reservedWidth = 96.dp) { labelsShown ->
			PanelToolButton(kinds[0], showLabel = labelsShown > 0, onClick = { selection.showProjects = !selection.showProjects },
				enabled = true, tooltip = tr("start.recent.showProjects"), active = selection.showProjects) {
				IconFolder(Modifier.size(12.dp), if (selection.showProjects) colors.accent else colors.textMuted)
			}
			PanelToolButton(kinds[1], showLabel = labelsShown > 1, onClick = { selection.showPsds = !selection.showPsds },
				enabled = true, tooltip = tr("start.recent.showPsds"), active = selection.showPsds) {
				IconPsd(Modifier.size(12.dp), if (selection.showPsds) colors.accent else colors.textMuted)
			}
			Spacer(Modifier.weight(1f))
			if (selection.recentGrid) CompactSlider(
				value = model.card,
				onValueChange = { model.card = it },
				onValueChangeFinished = { model.saveSizes() },
				valueRange = StartPageModel.CARD,
				height = 12.dp,
				modifier = Modifier.width(72.dp),
			)
			PanelToolButton(tr("start.recent.grid"), showLabel = false, onClick = { selection.recentGrid = true }, enabled = true,
				tooltip = tr("start.recent.grid"), active = selection.recentGrid) { GridGlyph(colors.textPrimary) }
			PanelToolButton(tr("start.recent.list"), showLabel = false, onClick = { selection.recentGrid = false }, enabled = true,
				tooltip = tr("start.recent.list"), active = !selection.recentGrid) { ListGlyph(colors.textPrimary) }
		}
		when {
			recent == null -> Spacer(Modifier.weight(1f))
			shown.isEmpty() && filtering -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
				Text(tr("start.recent.noMatch"), style = typography.caption.copy(fontSize = 11.sp), color = colors.textDisabled)
			}
			selection.recentGrid -> Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
				MenuGlide(Modifier.fillMaxWidth().padding(4.dp)) {
					FlowRow(Modifier.fillMaxWidth()) {
						if (!filtering) {
							StartActionTile(
								size = model.card.dp,
								title = tr("start.tile.open"),
								subtitle = tr("start.tile.open.sub"),
								enabled = enabled && onOpenAny != null,
								onClick = { onOpenAny?.invoke() },
							) { tint, bg, iconW, iconH, strokeScale ->
								IconOpenAny(Modifier.size(iconW, iconH), tint, bg, strokeScale)
							}
							StartActionTile(
								size = model.card.dp,
								title = tr("start.tile.blankCanvas"),
								subtitle = tr("start.tile.blankCanvas.sub"),
								enabled = enabled,
								onClick = onNewBlankCanvas,
							) { tint, _, _, iconH, strokeScale ->
								IconBlankCanvas(Modifier.size(iconH), tint, strokeScale)
							}
							if (recent.isEmpty()) {
								StartActionTile(
									size = model.card.dp,
									title = tr("start.tile.howToStart"),
									subtitle = tr("start.tile.howToStart.sub"),
									enabled = enabled,
									onClick = onHowToStart,
								) { tint, _, _, iconH, strokeScale ->
									HelpSectionIcon(Modifier.size(iconH), tint, strokeScale)
								}
							}
						}
						shown.forEach { file ->
							val isEditing = sameFilePath(file.path, activePath)
							RecentTile(file, file.path == selection.recentPath, isEditing, model.card.dp, enabled, onClick = { selection.recentPath = file.path }, actions)
						}
					}
				}
			}
			else -> Column(Modifier.weight(1f).fillMaxWidth()) {
				RecentTableHeader()
				Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
					MenuGlide(Modifier.fillMaxWidth()) {
						Column(Modifier.fillMaxWidth()) {
							if (!filtering) {
								StartActionRow(
									title = tr("start.tile.open"),
									description = tr("start.tile.open.desc"),
									meta = tr("start.tile.open.sub"),
									trailing = openShortcut.orEmpty(),
									enabled = enabled && onOpenAny != null,
									onClick = { onOpenAny?.invoke() },
								) { tint -> IconOpenAny(Modifier.size(20.dp, 16.dp), tint, colors.panelBackground, strokeScale = 0.9f) }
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

/** Action tile in the Projects grid (Open, Blank Canvas, empty-state How to Start). */
@Composable
private fun StartActionTile(
	size: Dp,
	title: String,
	subtitle: String,
	enabled: Boolean,
	onClick: () -> Unit,
	icon: @Composable (tint: Color, backdrop: Color, iconWidth: Dp, iconHeight: Dp, strokeScale: Float) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val edge by animateColorAsState(
		if (hovered && enabled) colors.accent.copy(alpha = 0.55f) else colors.divider,
		tween(Motion.Instant),
	)
	val thumbBg by animateColorAsState(
		if (hovered && enabled) colors.accent.copy(alpha = 0.10f) else colors.panelElevated,
		tween(Motion.Instant),
	)
	val thumbHeight = size * 0.75f
	val iconHeight = thumbHeight * 0.76f
	val iconWidth = size * 0.80f
	val strokeScale = (22f / iconHeight.value).coerceIn(0.24f, 0.85f)
	Column(
		Modifier.padding(3.dp).glideItem(enabled)
			.border(0.5.dp, edge)
			.hoverable(interaction, enabled)
			.clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
			.handCursor(enabled)
			.padding(4.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
	) {
		Box(
			Modifier.size(size, thumbHeight).background(thumbBg),
			contentAlignment = Alignment.Center,
		) {
			icon(if (hovered && enabled) colors.accent else colors.textMuted, thumbBg, iconWidth, iconHeight, strokeScale)
		}
		Text(
			title,
			color = if (!enabled) colors.textDisabled else colors.textPrimary,
			fontSize = 10.5.sp,
			fontWeight = FontWeight.Medium,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			textAlign = TextAlign.Center,
			modifier = Modifier.width(size).padding(top = 3.dp),
		)
		Text(
			subtitle,
			style = typography.monoSmall.copy(fontSize = 9.5.sp),
			color = colors.textMuted,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			textAlign = TextAlign.Center,
			modifier = Modifier.width(size).padding(top = 1.dp),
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
 * A recent file tile in grid mode: checkerboard thumbnail with a corner type badge, filename, and compact technical
 * metadata underneath.
 */
@Composable
private fun RecentTile(file: RecentFile, selected: Boolean, isEditing: Boolean, size: Dp, enabled: Boolean, onClick: () -> Unit, actions: RecentFileActions) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val details = rememberRecentFileDetails(file)
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val fill by animateColorAsState(selectionFill(selected), tween(Motion.Instant))
	val edge by animateColorAsState(when {
		selected -> colors.accent.copy(alpha = 0.7f)
		hovered && enabled -> colors.accent.copy(alpha = 0.35f)
		else -> Color.Transparent
	}, tween(Motion.Instant))
	RecentFileMenuHost(file, isEditing, enabled, onClick, actions) {
		Column(
			Modifier.padding(3.dp).glideItem(enabled)
				.background(fill)
				.border(0.5.dp, edge)
				.hoverable(interaction, enabled)
				.selectOrOpen(enabled, onClick) { actions.open(file) }
				.handCursor(enabled)
				.padding(4.dp),
			horizontalAlignment = Alignment.CenterHorizontally,
		) {
			Box(Modifier.size(size, size * 0.75f)) {
				Thumbnail(details?.thumbnail, file.kind, Modifier.fillMaxSize())
				if (isEditing) {
					Box(Modifier.align(Alignment.TopStart).padding(3.dp)) {
						StatusBadge(tr("start.recent.editing"), colors.highlight, colors.windowBackground.copy(alpha = 0.88f))
					}
				}
				val kindTag = if (file.kind == RecentFileKind.PSD) "PSD" else "PROJ"
				val tagColor = if (file.kind == RecentFileKind.PSD) colors.accent else colors.warning
				Box(Modifier.align(Alignment.TopEnd).padding(3.dp)) {
					StatusBadge(kindTag, tagColor, colors.windowBackground.copy(alpha = 0.85f))
				}
			}
			Text(file.name, color = if (selected) colors.selectionText else colors.textPrimary, fontSize = 10.5.sp,
				fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal, maxLines = 1,
				overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
				modifier = Modifier.width(size).padding(top = 3.dp))
			val meta = buildTileMeta(details)
			if (meta.isNotEmpty()) {
				Text(meta, style = typography.monoSmall.copy(fontSize = 9.5.sp),
					color = if (selected) colors.selectionText.copy(alpha = 0.75f) else colors.textMuted,
					maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
					modifier = Modifier.width(size).padding(top = 1.dp))
			}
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

/** A file's picture (without background for PSDs), or its kind's icon while it has none. */
@Composable
private fun Thumbnail(image: ImageBitmap?, kind: RecentFileKind, modifier: Modifier) {
	val colors = LocalToolColors.current
	Box(
		if (kind == RecentFileKind.PSD) modifier
		else modifier.drawBehind {
			drawChecker(Offset.Zero, size, colors.checkerLight, colors.checkerDark, 5.dp.toPx())
		},
		contentAlignment = Alignment.Center,
	) {
		if (image != null) Image(image, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(2.dp))
		else when (kind) {
			RecentFileKind.PROJECT -> IconFolder(modifier = Modifier.size(16.dp), tint = colors.warning.copy(alpha = 0.8f))
			RecentFileKind.PSD -> IconPsd(Modifier.size(16.dp), colors.accent.copy(alpha = 0.85f))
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
	enabled: Boolean,
	viewModel: PSD2LiveViewModel,
	onRevealFile: (String) -> Unit,
) {
	if (file == null) {
		InspectorNote(tr("start.recent.pick"))
		return
	}
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val details = rememberRecentFileDetails(file)
	val previewHeight = if (file.kind == RecentFileKind.PSD) 128.dp else 172.dp
	Column(Modifier.fillMaxWidth()) {
		Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
			Thumbnail(details?.thumbnail, file.kind, Modifier.fillMaxWidth().height(previewHeight).border(0.5.dp, colors.divider))
			InspectorFormRow(tr("start.recent.column.kind")) { Text(kindLabel(file.kind), fontSize = 11.sp, color = colors.textPrimary) }
			if (details?.canvasWidth != null && details.canvasHeight != null) InspectorFormRow(tr("start.recent.canvas")) {
				Text("${details.canvasWidth} × ${details.canvasHeight}", style = typography.monoSmall, color = colors.textPrimary)
			}
			InspectorFormRow(tr("start.recent.column.modified")) {
				Text(details?.let { DateFormat.format(Instant.ofEpochMilli(it.modifiedMillis)) }.orEmpty(), style = typography.monoSmall, color = colors.textPrimary)
			}
			InspectorFormRow(tr("start.recent.column.size")) {
				Text(details?.let { formatBytes(it.sizeBytes) }.orEmpty(), style = typography.monoSmall, color = colors.textPrimary)
			}
			InspectorFormRow(tr("start.recent.column.location")) {
				Text(file.directory, fontSize = 10.5.sp, color = colors.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
			}
			Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
				CompactButton(tr("start.recent.reveal"), { onRevealFile(file.directory) }, height = 22.dp)
				CompactButton(tr("start.recent.forget"), { viewModel.forgetRecentFile(file.path) }, enabled = enabled, height = 22.dp)
			}
		}
	}
}

@Composable
private fun InspectorNote(text: String) {
	Text(text, style = LocalToolTypography.current.caption.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
		color = LocalToolColors.current.textMuted, modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp))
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
	Box(
		Modifier.background(colors.panelElevated)
			.border(0.5.dp, colors.border)
			.padding(horizontal = 4.dp, vertical = 1.dp),
	) {
		Text(text, style = typography.monoSmall.copy(fontSize = 9.5.sp), color = colors.textMuted, maxLines = 1)
	}
}

/** Technical status / type / version pill. */
@Composable
private fun StatusBadge(text: String, color: Color, background: Color) {
	val typography = LocalToolTypography.current
	Box(
		Modifier.background(background)
			.padding(horizontal = 5.dp, vertical = 1.dp),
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
