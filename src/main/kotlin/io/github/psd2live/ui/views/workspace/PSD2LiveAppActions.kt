/**
 * File menu actions, root shortcut dispatch, and desktop utility helpers for the main application shell.
 */
package io.github.psd2live.ui.views

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.awt.ComposeWindow
import io.github.psd2live.application.ModelExportMode
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.core.import.Cmo3ImportMode
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.components.AppDataFolders
import io.github.psd2live.ui.components.MenuFolder
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.ExportDialogKind
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.StartSection
import io.github.psd2live.ui.utils.DesktopUtils
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.util.P2lEnv
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.SwingUtilities
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class AppFileActions(
	val menuFolders: List<MenuFolder>,
	val chooseOutputFolder: () -> Unit,
	val onOpenPsdAction: () -> Unit,
	val onOpenProjectAction: () -> Unit,
	val onOpenAnyAction: () -> Unit,
	val onNewCmo3Action: () -> Unit,
	val onReplaceCmo3Action: () -> Unit,
	val onReanalyzeAction: () -> Unit,
	val onReloadPsdAction: () -> Unit,
	val onGenerateAction: () -> Unit,
)

@Composable
internal fun rememberAppFileActions(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	window: ComposeWindow?,
	isBusy: Boolean,
	hasInput: Boolean,
	hasOutput: Boolean,
	canGenerate: Boolean,
): AppFileActions {
	// Folders the File menu opens: the open project's, then the app's own. Checked on each change of path, not on
	// every recomposition, since a missing network share can stall the check.
	val menuFolders = remember(state.projectFile, state.inputPath, state.outputPath, state.currentLanguage) {
		listOf(
			MenuFolder(tr("menu.file.openFolder.project"), existingFolder(state.projectFile?.let { Path.of(it).parent?.toString() })),
			MenuFolder(tr("menu.file.openFolder.source"), existingFolder(state.inputPath.takeIf(String::isNotBlank)?.let { Path.of(it.trim()).parent?.toString() })),
			MenuFolder(tr("menu.file.openFolder.output"), existingFolder(state.outputPath.takeIf { hasOutput })),
			MenuFolder(tr("menu.file.openFolder.workspaces"), existingFolder(AppDataFolders.workspaces.toString()), startsGroup = true),
			MenuFolder(tr("menu.file.openFolder.appData"), existingFolder(AppDataFolders.home.toString())),
		)
	}

	val chooseOutputFolder = {
		if (!isBusy) {
			val selected = NativeFilePicker.chooseDirectory(window, state.outputPath)
			if (!selected.isNullOrBlank()) {
				viewModel.setOutputPath(selected)
			}
		}
	}

	val onOpenPsdAction = {
		if (!isBusy) {
			val selected = NativeFilePicker.choosePsdFile(window, state.inputPath)
			if (!selected.isNullOrBlank()) {
				val path = Path.of(selected)
				if (path.fileName.toString().endsWith(".psd", true)) viewModel.openPsdGuide(path)
				else viewModel.withSavedChanges { viewModel.setInputPath(selected); viewModel.analyze(discardUnsaved = true) }
			}
		}
	}

	val onOpenProjectAction: () -> Unit = {
		if (!isBusy) {
			val selected = NativeFilePicker.chooseProjectFile(window, state.projectFile)
			if (!selected.isNullOrBlank()) {
				viewModel.openProject(Path.of(selected))
			}
		}
	}

	val onOpenAnyAction: () -> Unit = {
		if (!isBusy) {
			val selected = NativeFilePicker.chooseOpenableFile(window, state.projectFile ?: state.inputPath)
			if (!selected.isNullOrBlank()) {
				val path = Path.of(selected)
				val name = path.fileName.toString()
				when {
					P2lEnv.isProjectFileName(name) -> viewModel.openProject(path)
					name.endsWith(".psd", ignoreCase = true) -> viewModel.openPsdGuide(path)
					name.endsWith(".cmo3", ignoreCase = true) -> viewModel.withSavedChanges {
						viewModel.importCmo3(path, Cmo3ImportMode.NEW)
					}
					else -> viewModel.withSavedChanges {
						viewModel.setInputPath(selected)
						viewModel.analyze(discardUnsaved = true)
					}
				}
			}
		}
	}

	val onNewCmo3Action: () -> Unit = {
		if (!isBusy) NativeFilePicker.chooseCmo3File(window, state.inputPath)?.let {
			viewModel.withSavedChanges { viewModel.importCmo3(Path.of(it), Cmo3ImportMode.NEW) }
		}
	}

	val onReplaceCmo3Action: () -> Unit = {
		NativeFilePicker.chooseCmo3File(window, state.inputPath)?.let {
			viewModel.importCmo3(Path.of(it), Cmo3ImportMode.REPLACE)
		}
	}

	val onReanalyzeAction = {
		if (hasInput && !isBusy) {
			viewModel.withSavedChanges { viewModel.analyze(discardUnsaved = true, checkImportedMeshSplits = false) }
		}
	}

	val onReloadPsdAction = {
		if (hasInput && !isBusy) {
			val linked = state.externalPsdPath?.let { raw ->
				try {
					Path.of(raw)
				} catch (_: InvalidPathException) {
					null
				}
			}?.takeIf { Files.isRegularFile(it) }
			val selected = linked ?: NativeFilePicker.choosePsdFile(window, state.externalPsdPath ?: state.inputPath)?.let(Path::of)
			if (selected != null) viewModel.reloadPsd(selected)
		}
	}

	val onGenerateAction = {
		if (canGenerate) {
			val mode = when (state.exportDialogKind) {
				ExportDialogKind.MOC3 -> ModelExportMode.MOC3_ONLY
				ExportDialogKind.CMO3 -> ModelExportMode.CMO3_ONLY
				null -> ModelExportMode.MOC3_ONLY
			}
			viewModel.generateRig(mode = mode)
		}
	}

	return AppFileActions(
		menuFolders = menuFolders,
		chooseOutputFolder = chooseOutputFolder,
		onOpenPsdAction = onOpenPsdAction,
		onOpenProjectAction = onOpenProjectAction,
		onOpenAnyAction = onOpenAnyAction,
		onNewCmo3Action = onNewCmo3Action,
		onReplaceCmo3Action = onReplaceCmo3Action,
		onReanalyzeAction = onReanalyzeAction,
		onReloadPsdAction = onReloadPsdAction,
		onGenerateAction = onGenerateAction,
	)
}

/**
 * Dispatches one application-scope shortcut from keyboard or pointer input.
 * Returns false so unmatched input passes through to canvases, dialogs, and focused text fields.
 */
internal fun dispatchAppShortcutAction(
	action: ShortcutAction,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	actions: AppFileActions,
	hasInput: Boolean,
	isBusy: Boolean,
	canGenerate: Boolean,
	modalOpen: Boolean,
	tutorialActive: Boolean,
	onStopTutorial: () -> Unit,
): Boolean {
	if (action == ShortcutAction.GENERATE) {
		val glueEditor = viewModel.canvasEditor
		if (!modalOpen && !state.showExportDialog &&
			glueEditor.hierarchyMode == EditHierarchyMode.EDIT &&
			glueEditor.glueMeshPair() != null
		) {
			glueEditor.glueSelectedVertices()
			return true
		}
		return when {
			state.showExportDialog && canGenerate -> { actions.onGenerateAction(); true }
			state.showExportDialog -> true
			tutorialActive && hasInput && !isBusy -> { viewModel.openExportDialog(); true }
			modalOpen -> false
			!hasInput || isBusy -> false
			else -> { viewModel.openExportDialog(); true }
		}
	}
	if (tutorialActive) {
		return when (action) {
			ShortcutAction.OPEN_PSD -> { actions.onOpenPsdAction(); true }
			ShortcutAction.OPEN_PROJECT -> { actions.onOpenProjectAction(); true }
			ShortcutAction.OPEN_HELP -> { onStopTutorial(); true }
			else -> true // consume other app shortcuts during the tour
		}
	}
	if (modalOpen) return false
	return when (action) {
		ShortcutAction.OPEN_PROJECT -> { actions.onOpenProjectAction(); true }
		ShortcutAction.OPEN_PSD -> { actions.onOpenPsdAction(); true }
		ShortcutAction.SAVE_PROJECT -> { viewModel.requestProjectSave(false); true }
		ShortcutAction.SAVE_PROJECT_AS -> { viewModel.requestProjectSave(true); true }
		ShortcutAction.REANALYZE -> { actions.onReanalyzeAction(); true }
		ShortcutAction.RELOAD_PSD -> { actions.onReloadPsdAction(); true }
		// Falls through when there is no source PSD, as the old Shift-gated branch did.
		ShortcutAction.REEXPORT_PSD ->
			if (hasInput && !isBusy) { viewModel.openExportPsdDialog(); true } else false
		ShortcutAction.UNDO -> {
			val ed = viewModel.canvasEditor
			if (ed.hierarchyMode == EditHierarchyMode.PAINT && ed.canUndoPaint()) {
				ed.undoPaint()
			} else {
				viewModel.undoHistory()
			}
			true
		}
		ShortcutAction.REDO -> {
			val ed = viewModel.canvasEditor
			if (ed.hierarchyMode == EditHierarchyMode.PAINT && ed.canRedoPaint()) {
				ed.redoPaint()
			} else {
				viewModel.redoHistory()
			}
			true
		}
		ShortcutAction.TEXTURE_ENHANCE ->
			if (hasInput && !isBusy) {
				viewModel.openTextureEnhance(EnhanceScope.AllBitmapLayers)
				true
			} else false
		ShortcutAction.NEW_EDIT_TAB -> { viewModel.addWorkspace(); true }
		ShortcutAction.NEW_PREVIEW_TAB -> { viewModel.addCanvas(CanvasMode.PREVIEW); true }
		ShortcutAction.OPEN_HISTORY_TAB -> { viewModel.showHistoryModule(); true }
		ShortcutAction.DUPLICATE_TAB -> { viewModel.duplicateWorkspace(); true }
		ShortcutAction.CLOSE_TAB -> { viewModel.closeWorkspace(state.activeWorkspace.id); true }
		ShortcutAction.NEXT_TAB -> { viewModel.cycleWorkspace(1); true }
		ShortcutAction.PREV_TAB -> { viewModel.cycleWorkspace(-1); true }
		ShortcutAction.ZOOM_IN -> { viewModel.zoomIn(); true }
		ShortcutAction.ZOOM_OUT -> { viewModel.zoomOut(); true }
		ShortcutAction.ZOOM_RESET -> { viewModel.resetZoom(); true }
		ShortcutAction.OPEN_SETTINGS -> { viewModel.toggleStartSection(StartSection.SETTINGS); true }
		ShortcutAction.OPEN_HELP -> { viewModel.toggleStartSection(StartSection.HELP); true }
		ShortcutAction.TOGGLE_FULLSCREEN -> { AppSettings.toggleFullscreen(); true }
		else -> {
			// The nine tab-jump actions share one body. A null index means this is a
			// canvas action, which this handler does not own.
			val jump = action.jumpIndex
			if (jump == null) false else { viewModel.activateWorkspaceByIndex(jump - 1); true }
		}
	}
}

/** [path] when it names a folder that exists, otherwise null. */
internal fun existingFolder(path: String?): String? = path?.trim()?.takeIf { raw ->
	raw.isNotEmpty() && try {
		Files.isDirectory(Path.of(raw))
	} catch (_: InvalidPathException) {
		false
	} catch (_: SecurityException) {
		false
	}
}

internal fun openFolder(pathString: String) {
	DesktopUtils.openDirectory(pathString)
}

/**
 * Runs [prompt] (a modal dialog) as its own event, after the frame this coroutine resumed in. Effects run inside
 * Skiko's render of a frame, and on Linux it holds the window's drawing-surface lock (the AWT lock) there: a modal
 * loop entered there leaves the dialog blank and the whole application frozen.
 */
internal suspend fun <T> outsideFrame(prompt: () -> T): T = suspendCancellableCoroutine { continuation ->
	SwingUtilities.invokeLater {
		if (!continuation.isActive) return@invokeLater
		try {
			continuation.resume(prompt())
		} catch (t: Throwable) {
			continuation.resumeWithException(t)
		}
	}
}
