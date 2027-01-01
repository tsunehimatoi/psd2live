/** Start hub panels, shared state, and action icons for browsing projects and launching new documents. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.HelpNav
import io.github.psd2live.ui.components.HelpPanel
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconPen
import io.github.psd2live.ui.components.SettingsNav
import io.github.psd2live.ui.components.SettingsPanel
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.cmo3File
import io.github.psd2live.ui.components.folder
import io.github.psd2live.ui.components.psdFile
import io.github.psd2live.ui.components.resetAllSettings
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.Manual
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.RecentFile
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.StartSection
import io.github.psd2live.ui.state.rememberExistingRecentFiles
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.views.texture.AccentButton
import io.github.psd2live.util.runQuietly
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

private const val DEFAULT_BLANK_CANVAS_SIZE = 2048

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
internal fun sameFilePath(a: String?, b: String?): Boolean {
	if (a.isNullOrBlank() || b.isNullOrBlank()) return false
	return try {
		File(a).canonicalFile == File(b).canonicalFile
	} catch (_: IOException) {
		a == b
	} catch (_: SecurityException) {
		a == b
	}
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
	LaunchedEffect(Unit) { runQuietly { focus.requestFocus() } }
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
				drawRoundRect(
					colors.accent,
					Offset(inset, inset),
					Size(size.width - inset * 2, size.height - inset * 2),
					CornerRadius(2.dp.toPx()),
					style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 4.dp.toPx()))),
				)
			},
		contentAlignment = Alignment.Center,
	) {
		Text(
			text,
			style = LocalToolTypography.current.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
			color = colors.accent,
			modifier = Modifier.padding(16.dp),
		)
	}
}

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
	val actionLabel = primaryRecentActionLabel(selectedRecent, isEditing)
	Row(
		Modifier.fillMaxWidth().height(36.dp)
			.background(colors.panelElevated)
			.drawBehind { drawLine(colors.divider, Offset(0f, 0f), Offset(size.width, 0f), 0.5.dp.toPx()) }
			.padding(horizontal = 10.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Text(
			hint,
			style = typography.body.copy(fontSize = 11.sp),
			color = colors.textMuted,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f),
		)
		KeycapBadge("Enter")
		AccentButton(
			actionLabel,
			primary,
			enabled = enabled && selectedRecent != null,
			emphasis = true,
		) { IconFolder(modifier = Modifier.size(12.dp), tint = it) }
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

// ---------------------------------------------------------------------------------------------------------------------
// Start hub icons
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
internal fun IconOpenAny(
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
			withTransform({
				translate(left = -side * 0.28f, top = -side * 0.10f)
				rotate(degrees = -11f, pivot = Offset(cx, cy))
				scale(scaleX = subScale, scaleY = subScale, pivot = Offset(cx, cy))
			}) {
				IconPen(this, rearTint, strokeScale).psdFile()
			}
			withTransform({
				translate(left = side * 0.28f, top = -side * 0.10f)
				rotate(degrees = 11f, pivot = Offset(cx, cy))
				scale(scaleX = subScale, scaleY = subScale, pivot = Offset(cx, cy))
			}) {
				IconPen(this, rearTint, strokeScale).cmo3File()
			}
		}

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
internal fun IconBlankCanvas(modifier: Modifier, tint: Color, strokeScale: Float = 1f) {
	GridIcon(modifier, tint, strokeScale) {
		val frame = rectPath(2.4f, 3.0f, 13.2f, 12.0f, 1.8f)
		fill(frame, soft)
		outline(frame)
		line(9.0f, 6.4f, 9.0f, 11.6f)
		line(6.4f, 9.0f, 11.6f, 9.0f)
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
