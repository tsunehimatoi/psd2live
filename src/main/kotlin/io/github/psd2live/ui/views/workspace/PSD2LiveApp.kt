/**
 * Top-level desktop application shell, root shortcut dispatcher, title bar wiring, and layout framing.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.WindowState
import io.github.psd2live.agent.AgentMcpController
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.GraphicsSettings
import io.github.psd2live.render.GraphicsStartupRecovery
import io.github.psd2live.render.PerformanceOverlay
import io.github.psd2live.render.RenderPath
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.components.AppTitleBar
import io.github.psd2live.ui.components.HistoryCompactionBanner
import io.github.psd2live.ui.components.LocalAgentMcp
import io.github.psd2live.ui.components.SidebarToggle
import io.github.psd2live.ui.state.AppPage
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.ExportDialogKind
import io.github.psd2live.ui.state.LogLevel
import io.github.psd2live.ui.state.Manual
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.StartSection
import io.github.psd2live.ui.state.WindowMode
import io.github.psd2live.ui.state.buttonBindingOf
import io.github.psd2live.ui.state.taskProgress
import io.github.psd2live.ui.state.wheelBindingOf
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.tutorial.InteractiveTutorialState
import io.github.psd2live.ui.tutorial.LocalTutorialTargets
import io.github.psd2live.ui.tutorial.TutorialId
import io.github.psd2live.ui.tutorial.TutorialOverlay
import io.github.psd2live.ui.tutorial.TutorialPath
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.advance
import io.github.psd2live.ui.tutorial.continueNextTutorial
import io.github.psd2live.ui.tutorial.effectiveTargetId
import io.github.psd2live.ui.tutorial.isComplete
import io.github.psd2live.ui.tutorial.prerequisiteMet
import io.github.psd2live.ui.tutorial.rememberTutorialTargetRegistry
import io.github.psd2live.ui.tutorial.retreat
import io.github.psd2live.ui.tutorial.start
import io.github.psd2live.ui.tutorial.stop
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.ui.utils.DesktopDropTarget
import io.github.psd2live.ui.utils.DesktopUtils
import io.github.psd2live.ui.utils.MacShell
import io.github.psd2live.ui.utils.WindowsWindowChrome
import kotlinx.coroutines.delay
import java.awt.EventQueue
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JOptionPane

/**
 * The editor in this window. The canvases find their window's GPU through [LocalAwtWindow]; this window provides it
 * unless an enclosing one already did (the app's main window does), so a window made elsewhere (the development
 * tools' own) draws its canvases on the GPU as the app does instead of quietly in software.
 */
@Composable
fun FrameWindowScope.PSD2LiveApp(
	viewModel: PSD2LiveViewModel,
	window: ComposeWindow? = null,
	windowState: WindowState? = null,
	agentMcp: AgentMcpController? = null,
	onCloseRequest: () -> Unit = {
		viewModel.close()
		window?.dispose()
	},
) {
	CompositionLocalProvider(LocalAwtWindow provides (LocalAwtWindow.current ?: this.window)) {
		PSD2LiveAppContent(viewModel, window, windowState, agentMcp, onCloseRequest)
	}
}

/**
 * Host-agnostic entry point for non-AWT window hosts (such as [io.github.psd2live.ui.host.GlfwComposeHost])
 * mounting the full editor inside a headless `CanvasLayersComposeScene` without `FrameWindowScope`.
 */
@Composable
fun PSD2LiveHeadlessApp(
	viewModel: PSD2LiveViewModel,
	agentMcp: AgentMcpController? = null,
	onCloseRequest: () -> Unit = { viewModel.close() },
) {
	PSD2LiveAppContent(viewModel, window = null, windowState = null, agentMcp = agentMcp, onCloseRequest = onCloseRequest)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PSD2LiveAppContent(
	viewModel: PSD2LiveViewModel,
	window: ComposeWindow?,
	windowState: WindowState?,
	agentMcp: AgentMcpController?,
	onCloseRequest: () -> Unit,
) {
	val state by viewModel.uiState
	val baking by viewModel.simulationBaking.collectAsState()
	val projectProgress by viewModel.projectProgress.collectAsState()
	val guideProgress = if (AppPage.PSD_GUIDE in viewModel.openPages || viewModel.psdGuide.saving) viewModel.psdGuide.taskProgress else null
	val task = taskProgress(state, baking, projectProgress, guideProgress)
	var tutorial by remember { mutableStateOf(InteractiveTutorialState()) }
	val tutorialTargets = rememberTutorialTargetRegistry()
	// The performance overlay draws outside Compose, in the theme's colours.
	val overlayColors = LocalToolColors.current
	LaunchedEffect(overlayColors) {
		PerformanceOverlay.palette = PerformanceOverlay.Palette(
			overlayColors.panelElevated.copy(alpha = 0.92f).toArgb(), overlayColors.border.toArgb(), overlayColors.textPrimary.toArgb(),
			overlayColors.textMuted.toArgb(), overlayColors.accent.toArgb(), overlayColors.warning.toArgb(),
		)
	}

	fun startInteractiveTutorial(id: TutorialId = TutorialId.BASIC, path: TutorialPath = TutorialPath.defaultFor(id)) {
		// The steps point into the dock, which the pages cover.
		viewModel.leaveStartPage()
		tutorial = InteractiveTutorialState().start(id, path, hasModel = state.previewModel != null)
	}

	fun stopInteractiveTutorial() {
		tutorial = tutorial.stop()
	}

	fun advanceTutorial() {
		tutorial = tutorial.advance()
	}

	fun retreatTutorial() {
		tutorial = tutorial.retreat()
	}

	fun continueNextTutorial() {
		tutorial = tutorial.continueNextTutorial(hasModel = state.previewModel != null)
	}

	fun openTutorialCatalog() {
		stopInteractiveTutorial()
		viewModel.showHelpPage(Manual.WORKFLOW)
	}

	viewModel.confirmUnsavedChanges = {
		JOptionPane.showOptionDialog(
			window,
			tr("project.unsaved"),
			tr("project.save"),
			JOptionPane.DEFAULT_OPTION,
			JOptionPane.QUESTION_MESSAGE,
			null,
			arrayOf(tr("project.save"), tr("project.discard"), tr("project.cancel")),
			tr("project.save"),
		)
	}
	val recovery by viewModel.recoveryOffer.collectAsState()
	LaunchedEffect(recovery) {
		val session = recovery ?: return@LaunchedEffect
		val choice = outsideFrame {
			JOptionPane.showOptionDialog(
				window,
				tr("recovery.message", session.name),
				tr("recovery.title"),
				JOptionPane.DEFAULT_OPTION,
				JOptionPane.QUESTION_MESSAGE,
				null,
				arrayOf(tr("recovery.restore"), tr("recovery.discard")),
				tr("recovery.restore"),
			)
		}
		// Closing the prompt throws nothing away: the marker stays until this session's own unsaved edits replace it.
		when (choice) {
			0 -> viewModel.restoreRecoveredSession(session)
			1 -> viewModel.discardRecoveredSession()
			else -> viewModel.recoveryOffer.value = null
		}
	}
	LaunchedEffect(state.projectFile, state.projectDirty) {
		window?.title = "PSD2Live — " + (state.projectFile ?: tr("project.untitled")) + if (state.projectDirty) " *" else ""
		window?.let { MacShell.setDocumentEdited(it, state.projectDirty) }
	}
	// Language key tracking for recomposition
	val currentLanguage = state.currentLanguage

	var isDraggingOver by remember { mutableStateOf(false) }

	// Which renderers draw this window and the editing canvas: a window composited in software makes every
	// panel and animation slow on its own, so the log says so instead of leaving it to be guessed.
	LaunchedEffect(window) {
		// Canvases draw on the GPU in this window's Skia context when it draws with a GPU backend.
		window?.let(SkiaGpu::capturePrimary)
		val api = window?.let {
			try {
				it.renderApi.name
			} catch (_: Exception) {
				null
			}
		}
		if (api != null) {
			viewModel.addLog(tr("log.renderer.window", api), level = if (api.startsWith("SOFTWARE")) LogLevel.WARNING else LogLevel.INFO, tag = "Render")
		}
		if (AppSettings.consumeGraphicsRecoveryNotice() != GraphicsStartupRecovery.Step.NONE) {
			viewModel.addLog(tr("log.renderer.recovery", tr(AppSettings.graphics.renderPath.labelKey)), level = LogLevel.WARNING, tag = "Render")
		}
		GraphicsSettings.appliedEnvironment.takeIf { it.isNotEmpty() }?.let { environment ->
			viewModel.addLog(tr("log.renderer.environment", environment.entries.joinToString(" ") { "${it.key}=${it.value}" }), tag = "Render")
		}
		if (window != null) {
			withFrameNanos { }
			delay(500L)
			AppSettings.finishGraphicsStartupSession()
		}
	}
	val canvasRenderer by SkiaGpu.status.collectAsState()
	val currentGraphics by AppSettings.graphicsFlow.collectAsState()
	LaunchedEffect(canvasRenderer, currentGraphics.renderPath, currentGraphics.windowCache) {
		val softwareCanvas = currentGraphics.renderPath != RenderPath.GPU
		val cacheSuffix = if (!GraphicsSettings.compositing) " · windowCache=OFF" else ""
		when (val status = canvasRenderer) {
			is SkiaGpu.Status.Ready -> {
				if (softwareCanvas) {
					viewModel.addLog(
						tr("log.renderer.canvasSoftware", "${tr(currentGraphics.renderPath.labelKey)} · ${status.description}$cacheSuffix"),
						level = LogLevel.WARNING,
						tag = "Render",
					)
				} else {
					viewModel.addLog(
						tr("log.renderer.canvasGpu", "${status.description}$cacheSuffix"),
						level = if (cacheSuffix.isNotEmpty()) LogLevel.WARNING else LogLevel.INFO,
						tag = "Render",
					)
				}
			}
			is SkiaGpu.Status.Unavailable ->
				viewModel.addLog(tr("log.renderer.canvasSoftware", "${status.reason}$cacheSuffix"), level = LogLevel.WARNING, tag = "Render")
			SkiaGpu.Status.Starting -> Unit
		}
	}

	// Window Drop Target for PSD Drag & Drop and Project Files
	LaunchedEffect(window) {
		if (window != null) {
			DesktopDropTarget.install(
				window = window,
				onDragStateChanged = { dragging ->
					isDraggingOver = dragging
					if (!dragging) viewModel.fileDrops.end()
				},
				// The target under the pointer decides what a drop does; panels register theirs with the router.
				onDragMoved = { files, at -> viewModel.fileDrops.move(files, at.x.toFloat(), at.y.toFloat()) },
				onFilesDropped = { files, at -> viewModel.dropFiles(files, at?.x?.toFloat(), at?.y?.toFloat()) },
			)
		}
	}

	CompactToolTheme(
		colors = state.toolColors,
		uiScale = state.uiScale,
		fontScale = state.fontScale,
	) {
		val colors = LocalToolColors.current

		val isBusy = state.isBusy
		val hasInput = state.inputPath.isNotBlank()
		val hasOutput = state.outputPath.isNotBlank()
		val canGenerate = hasInput && !isBusy
		val actions = rememberAppFileActions(state, viewModel, window, isBusy, hasInput, hasOutput, canGenerate)

		// A modal owns the keyboard: the root dispatcher stands down so shortcuts cannot fire behind
		// a dialog (Ctrl+O with Help open used to raise a file picker behind it). Returning false
		// rather than true is deliberate — the dialogs keep their own key handling and text input.
		val modalOpen = state.lightboxImage != null ||
			state.showProjectLocationDialog ||
			state.showExportDialog ||
			state.showExportPsdDialog ||
			state.svgResolutionMaterialId != null ||
			state.svgSplitRequest != null || state.svgOrderRequest != null || state.hdComparisonLayerId != null ||
			state.otherExportTarget != null ||
			state.projectSaveError != null ||
			state.errorMessage != null ||
			state.exportSuccess != null ||
			isDraggingOver ||
			tutorial.active

		// The start screen that follows an import, like a mesh split offer, is a modal inside the workspace;
		// the tour steps aside until it is answered so neither covers the other.
		val tutorialPaused = viewModel.pendingMeshSplit != null || viewModel.pendingMeshSplitBatch != null
		val tutorialShown = tutorial.active && !tutorialPaused
		val workspaceTutorialStep = tutorial.step.forModifierStack(tutorial.tutorialId, state.rigEdits.modifierStack != null)

		// Tutorial step side-effects and auto-advance
		LaunchedEffect(
			tutorial.active,
			tutorial.tutorialId,
			tutorial.stepIndex,
			state.selectedLayerId,
			state.selectedDeformerId,
			state.hierarchyCollapsed,
			state.rigEdits.modifierStack != null,
		) {
			if (!tutorial.active) return@LaunchedEffect
			val step = workspaceTutorialStep
			step.openWorkspace?.let { preset -> if (state.activeWorkspace.preset != preset) viewModel.openWorkspacePreset(preset) }
			if (step.ensureEditTab) viewModel.ensureEditCanvas()
			if (step.ensureHistoryTab) viewModel.showHistoryModule()
			if (step.ensureHierarchyVisible && state.hierarchyCollapsed) {
				viewModel.setHierarchyView(collapsed = false)
			}
			if ((step.requireSelection || step.requireLayerSelection) && state.hierarchyCollapsed) {
				viewModel.setHierarchyView(collapsed = false)
			}
			step.selectDock?.let { dock ->
				viewModel.setInspectorCollapsed(false)
				viewModel.requestSelectDockModule(dock)
			}
			if (step.expandModelSettings) {
				viewModel.setInspectorCollapsed(false)
			}
			if (step.expandSimulationPresets && !state.simulationPresetsExpanded) {
				viewModel.setSimulationPresetsExpanded(true)
			}
			// Don't force a mode that needs a target until the user finishes selecting.
			if (step.prerequisiteMet(state)) {
				step.setHierarchyMode?.let { mode ->
					viewModel.canvasEditor.setHierarchyMode(mode)
				}
			}
		}
		LaunchedEffect(tutorial.active, tutorial.tutorialId, tutorial.stepIndex, state.previewModel, state.activeCanvas.mode, state.historyPanelShown, state.showExportDialog, tutorial.titleBarMenuOpen, tutorial.reviewing) {
			if (!tutorial.active) return@LaunchedEffect
			val step = workspaceTutorialStep
			if (step.isDone) return@LaunchedEffect
			if (step.isComplete(state, tutorial)) {
				advanceTutorial()
			}
		}

		fun runAppAction(action: ShortcutAction): Boolean = dispatchAppShortcutAction(
			action = action,
			state = state,
			viewModel = viewModel,
			actions = actions,
			hasInput = hasInput,
			isBusy = isBusy,
			canGenerate = canGenerate,
			modalOpen = modalOpen,
			tutorialActive = tutorial.active,
			onStopTutorial = ::stopInteractiveTutorial,
		)

		val windowMode by AppSettings.windowModeFlow.collectAsState()
		val gpuPrimary by SkiaGpu.primaryFlow.collectAsState()
		val gpuContextChanges by SkiaGpu.contextChanges.collectAsState()
		val transparentWindow = state.canvasBackground.windowTransparent
		val windowBgArgb = colors.windowBackground.toSkiaArgb()
		val windowBorderArgb = colors.border.toSkiaArgb()
		var nativeRoundedFrame by remember(window) { mutableStateOf(false) }
		val syncWindowChrome: () -> Unit = {
			if (window != null) {
				SkiaGpu.setBackdrop(window, if (transparentWindow) 0 else windowBgArgb)
				if (window.isDisplayable) {
					nativeRoundedFrame = WindowsWindowChrome.apply(
						window = window,
						rounded = windowMode == WindowMode.WINDOWED,
						darkTheme = state.darkTheme,
						windowBackgroundArgb = windowBgArgb,
						borderArgb = windowBorderArgb,
						transparent = transparentWindow,
					)
				}
			}
		}
		DisposableEffect(window) {
			val listener = if (window == null) null else object : WindowAdapter() {
				override fun windowOpened(e: WindowEvent) {
					syncWindowChrome()
				}
			}
			if (window != null && listener != null) window.addWindowListener(listener)
			onDispose { if (window != null && listener != null) window.removeWindowListener(listener) }
		}
		LaunchedEffect(window, gpuPrimary, gpuContextChanges, windowMode, state.darkTheme, windowBgArgb, windowBorderArgb, transparentWindow) {
			syncWindowChrome()
			EventQueue.invokeLater { syncWindowChrome() }
		}
		if (tutorialTargets.active != tutorialShown) tutorialTargets.active = tutorialShown
		Box(Modifier.fillMaxSize()) {
			CompositionLocalProvider(LocalTutorialTargets provides tutorialTargets, LocalAgentMcp provides agentMcp) {
				Box(
					modifier = Modifier
						.fillMaxSize()
						// The outline marks a window's edge on the desktop when the OS isn't already drawing native rounded borders.
						.then(if (windowMode == WindowMode.WINDOWED && !nativeRoundedFrame) Modifier.border(BorderStroke(1.dp, colors.border)) else Modifier)
						.onPreviewKeyEvent { event ->
							if (tutorialShown && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
								stopInteractiveTutorial()
								return@onPreviewKeyEvent true
							}
							// Recording a shortcut owns the keyboard outright, so the chord being recorded
							// cannot be swallowed by the very action it is about to replace.
							if (state.keyCapture != null) {
								if (event.type == KeyEventType.KeyDown) viewModel.captureKeyEvent(event)
								return@onPreviewKeyEvent true
							}
							if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
							// Load-bearing: an unmatched key must still reach the canvas handler, the open
							// dialogs and any focused text field.
							val action = state.keymap.match(event, ShortcutScope.APP)
								?: return@onPreviewKeyEvent false
							runAppAction(action)
						}
						// A lone Alt released unconsumed puts a Windows window into its menu mode: the system menu takes the
						// keys that follow and the app seems stuck until Alt or Esc is pressed again (after an Alt + drag
						// brush adjustment too). Every view has seen the release by the time it bubbles up here, so taking
						// it now only keeps it from Windows.
						.onKeyEvent { event ->
							when {
								event.type == KeyEventType.KeyUp && (event.key == Key.AltLeft || event.key == Key.AltRight) -> true
								event.type == KeyEventType.KeyDown && event.key == Key.Escape &&
									viewModel.activePage == AppPage.START && viewModel.hasOpenModel && !tutorialShown -> {
									viewModel.showWorkspace()
									true
								}
								else -> false
							}
						}
						// The mouse twin of the key handler above: a wheel notch or a button bound to an application
						// shortcut fires it before any view sees the input, and anything unbound passes untouched.
						// While a shortcut is being recorded the recording cell takes the mouse instead.
						.onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
							if (state.keyCapture != null) return@onPointerEvent
							val change = event.changes.firstOrNull() ?: return@onPointerEvent
							val action = state.keymap.mouseCommand(wheelBindingOf(change.scrollDelta, event.keyboardModifiers), ShortcutScope.APP)
								?: return@onPointerEvent
							if (runAppAction(action)) change.consume()
						}
						.onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
							if (state.keyCapture != null) return@onPointerEvent
							val action = state.keymap.mouseCommand(buttonBindingOf(event.button, event.keyboardModifiers), ShortcutScope.APP)
								?: return@onPointerEvent
							if (runAppAction(action)) event.changes.forEach { it.consume() }
						},
				) {
					Column(
						modifier = Modifier
							.fillMaxSize()
							.background(colors.windowBackground),
					) {
						// Custom Window Title Bar & Tool Menu Bar
						if (windowState != null) {
							val workspace = state.activeWorkspace
							val sidebars = remember(workspace.id, workspace.preset, workspace.layoutJson, workspace.canvases.map { it.id }, workspace.placeModules) {
								workspace.sidebars()
							}
							val sidebarToggles = if (viewModel.activePage != null || !viewModel.hasOpenModel) emptyList() else sidebars.map { (side, modules) ->
								SidebarToggle(
									side = side,
									active = modules.any { it !in workspace.hiddenModules },
									modules = modules.map(::moduleTitle).distinct(),
									hostsHierarchy = "hierarchy" in modules,
								)
							}
							if (MacShell.active && window != null) {
								MacShell.Host(
									window = window,
									isBusy = isBusy,
									hasInput = hasInput,
									recentFiles = state.recentFiles,
									darkTheme = state.darkTheme,
									onStartScreen = { viewModel.showStartPage(StartSection.RECENT) },
									onOpenProject = actions.onOpenProjectAction,
									onOpenPsd = actions.onOpenPsdAction,
									onOpenRecent = viewModel::openRecentFile,
									onClearRecent = viewModel::clearRecentFiles,
									onSave = { viewModel.requestProjectSave() },
									onSaveAs = { viewModel.requestProjectSave(true) },
									onExportMoc3 = { if (hasInput && !isBusy) viewModel.openExportDialog(ExportDialogKind.MOC3) },
									onExportCmo3 = { if (hasInput && !isBusy) viewModel.openExportDialog(ExportDialogKind.CMO3) },
									onExportAs = { if (hasInput && !isBusy) viewModel.openOtherExport(it) },
									onReexportPsd = { if (hasInput && !isBusy) viewModel.openExportPsdDialog() },
									onNewLayout = { viewModel.createLayoutProject(2048, 2048) },
									onAddReferenceImage = { if (hasInput && !isBusy) viewModel.addReferenceImage() },
									onUndo = { runAppAction(ShortcutAction.UNDO) },
									onRedo = { runAppAction(ShortcutAction.REDO) },
									onZoomIn = { viewModel.zoomIn() },
									onZoomOut = { viewModel.zoomOut() },
									onResetZoom = { viewModel.resetZoom() },
									onToggleTheme = { viewModel.toggleDarkTheme() },
									onShowSettings = { viewModel.toggleStartSection(StartSection.SETTINGS) },
									onOpenHelp = { viewModel.showStartPage(StartSection.HELP) },
									onOpenUpdates = { viewModel.showStartPage(StartSection.UPDATES) },
									onCheckUpdates = { viewModel.checkForUpdates(openAbout = true) },
									onShowHistory = { viewModel.showHistoryModule() },
								)
							}
							val adaptiveHdScope = remember(
								state.previewModel,
								state.layout.referenceLayerIds,
								state.layout.hdReports,
								state.layerAssetIds,
								state.assets,
							) {
								projectAdaptiveHdScope(state)
							}
							Box(Modifier.fillMaxWidth().graphicsLayer { clip = true }) {
								AppTitleBar(
									canScanMeshSplits = state.canCheckMeshSplits,
									window = window,
									windowState = windowState,
									isBusy = isBusy,
									hasInput = hasInput,
									folders = actions.menuFolders,
									currentLanguage = currentLanguage,
									darkTheme = state.darkTheme,
									keymap = state.keymap,
									sidebarToggles = sidebarToggles,
									onToggleSidebar = viewModel::toggleSidebar,
									onOpenPsd = actions.onOpenPsdAction,
									onReplaceCmo3 = actions.onReplaceCmo3Action,
									onNewLayout = { viewModel.createLayoutProject(2048, 2048) },
									onNewWindow = viewModel::launchNewWindow,
									onNewCmo3 = actions.onNewCmo3Action,
									onAddReferenceImage = { if (hasInput && !isBusy) viewModel.addReferenceImage() },
									onOpenProject = actions.onOpenProjectAction,
									recentFiles = state.recentFiles,
									onOpenRecent = viewModel::openRecentFile,
									onClearRecent = viewModel::clearRecentFiles,
									onSaveProject = { viewModel.requestProjectSave() },
									onSaveProjectAs = { viewModel.requestProjectSave(true) },
									projectTitle = (state.projectFile ?: tr("project.untitled")) + if (state.projectDirty) " *" else "",
									onReanalyze = actions.onReanalyzeAction,
									onReloadPsd = actions.onReloadPsdAction,
									onReexportPsd = { if (hasInput && !isBusy) viewModel.openExportPsdDialog() },
									onOpenFolder = ::openFolder,
									onExportMoc3 = { if (hasInput && !isBusy) viewModel.openExportDialog(ExportDialogKind.MOC3) },
									onExportCmo3 = { if (hasInput && !isBusy) viewModel.openExportDialog(ExportDialogKind.CMO3) },
									onExportAs = { if (hasInput && !isBusy) viewModel.openOtherExport(it) },
									onClose = onCloseRequest,
									onSetLanguage = { viewModel.setLanguage(it) },
									onZoomIn = { viewModel.zoomIn() },
									onZoomOut = { viewModel.zoomOut() },
									onResetZoom = { viewModel.resetZoom() },
									onToggleTheme = { viewModel.toggleDarkTheme() },
									settingsShown = viewModel.activePage == AppPage.START && viewModel.startSection == StartSection.SETTINGS,
									onShowSettings = { viewModel.toggleStartSection(StartSection.SETTINGS) },
									onStartScreen = { viewModel.showStartPage(StartSection.RECENT) },
									onMeshSplitScan = { viewModel.requestMeshSplitScan() },
									onTextureEnhance = {
										if (hasInput && !isBusy) {
											viewModel.openTextureEnhance(EnhanceScope.AllBitmapLayers)
										}
									},
									hdProjectRasterCount = adaptiveHdScope.rasterIds.size,
									hdProjectRecommendCount = adaptiveHdScope.recommendedIds.size,
									hdProjectActiveCount = adaptiveHdScope.activeHdIds.size,
									onMeasureProjectHd = {
										if (hasInput && !isBusy && adaptiveHdScope.rasterIds.size > 1) {
											viewModel.measureHdLayers(adaptiveHdScope.rasterIds)
										}
									},
									onApplyProjectHd = {
										if (hasInput && !isBusy && adaptiveHdScope.recommendedIds.isNotEmpty()) {
											viewModel.measureHdLayers(adaptiveHdScope.recommendedIds, applyRecommended = true)
										}
									},
									onRestoreProjectHd = {
										if (hasInput && !isBusy && adaptiveHdScope.activeHdIds.isNotEmpty()) {
											viewModel.restoreHdLayers(adaptiveHdScope.activeHdIds)
										}
									},
									onFindReplace = { viewModel.openObjectDialog(PSD2LiveViewModel.ObjectDialog.FIND_REPLACE) },
									onConvertIds = { viewModel.openObjectDialog(PSD2LiveViewModel.ObjectDialog.CONVERT_IDS) },
									canUpdateGeneration = viewModel.canUpdateGeneration(state),
									onUpdateGeneration = { viewModel.updateGeneration() },
									onPreviewGenerationUpdate = { viewModel.previewGenerationUpdate() },
									onShowHistory = { viewModel.showHistoryModule() },
									onNewEditTab = { viewModel.addWorkspace() },
									onNewPreviewTab = { viewModel.addCanvas(CanvasMode.PREVIEW) },
									onDuplicateTab = { viewModel.duplicateWorkspace() },
									onCloseTab = { viewModel.closeWorkspace(state.activeWorkspace.id) },
									onNextTab = { viewModel.cycleWorkspace(1) },
									onPrevTab = { viewModel.cycleWorkspace(-1) },
									onOpenHelp = { viewModel.showStartPage(StartSection.HELP) },
									onOpenUpdates = { viewModel.showStartPage(StartSection.UPDATES) },
									onCheckUpdates = { viewModel.checkForUpdates(openAbout = true) },
									tutorialMenuForce = if (tutorialShown) workspaceTutorialStep.forcesMenu else null,
									tutorialHighlightTarget = if (tutorialShown) {
										workspaceTutorialStep.effectiveTargetId(state)
									} else null,
									tutorialId = if (tutorialShown) tutorial.tutorialId else null,
									tutorialStep = if (tutorialShown) workspaceTutorialStep else null,
									tutorialStepIndex = tutorial.stepIndex,
									tutorialReviewing = tutorial.reviewing,
									tutorialIsFirstStep = tutorial.isFirstStep,
									onTutorialNext = { advanceTutorial() },
									onTutorialPrevious = { retreatTutorial() },
									onTutorialSkip = { advanceTutorial() },
									onTutorialExit = { stopInteractiveTutorial() },
									onTutorialMenuChanged = { menu ->
										if (tutorial.active) {
											tutorial = tutorial.copy(titleBarMenuOpen = menu)
										}
									},
									onOpenUrl = { url -> DesktopUtils.openBrowser(url) },
								)
							}
						}
						Column(
							modifier = Modifier
								.weight(1f)
								.fillMaxWidth()
								.padding(start = Spacing.Margin, end = Spacing.Margin, bottom = Spacing.Gap),
						) {
							DockWorkspaceView(
								state,
								viewModel,
								Modifier.weight(1f).fillMaxWidth(),
								window,
								onOpenTutorialCatalog = { openTutorialCatalog() },
								onStartTutorial = { startInteractiveTutorial(it) },
								onOpenAny = actions.onOpenAnyAction,
								onOpenProject = actions.onOpenProjectAction,
								onOpenPsd = actions.onOpenPsdAction,
								onOpenCmo3 = actions.onNewCmo3Action,
								onReplaceCmo3 = actions.onReplaceCmo3Action,
								onStartTutorialPath = { id, path -> startInteractiveTutorial(id, path) },
								onRevealFile = ::openFolder,
								filesDragging = isDraggingOver,
							)
							// Non-blocking history compaction strip when open project exceeds configured thresholds.
							HistoryCompactionBanner(state, viewModel, window)
							// Selection / tool hint bar
							if (task == null) {
								// The bar shows no pose: a dragged slider or a playing preview leaves it (and its tooltip area, whose
								// positioning callback asks for the whole window again) as it was.
								StatusBar(withoutPose(state), viewModel, Modifier.graphicsLayer { clip = true }.tutorialTarget(TutorialTargetId.STATUS_BAR))
							} else {
								Spacer(Modifier.fillMaxWidth().height(24.dp).tutorialTarget(TutorialTargetId.STATUS_BAR))
							}
						}
					}

					// A material carried from the materials panel follows the pointer until it lands on a canvas.
					MaterialDragGhost(viewModel)
					// The material window: a material to look at and paint, in a window of its own.
					MaterialEditorWindow(state, viewModel)

					if (tutorialShown && !workspaceTutorialStep.coachBesideMenu) {
						// Menu steps render their overlay inside the menu popup.
						val step = workspaceTutorialStep
						val prereqOk = step.prerequisiteMet(state)
						TutorialOverlay(
							tutorialId = tutorial.tutorialId,
							step = step,
							stepIndex = tutorial.stepIndex,
							registry = tutorialTargets,
							keymap = state.keymap,
							reviewing = tutorial.reviewing,
							isFirstStep = tutorial.isFirstStep,
							prerequisiteMet = prereqOk,
							spotlightTargetId = step.effectiveTargetId(state),
							modifierStack = state.rigEdits.modifierStack != null,
							nextTutorialId = tutorial.nextTutorialId,
							onNext = { if (prereqOk) advanceTutorial() },
							onPrevious = { retreatTutorial() },
							onSkip = { if (prereqOk) advanceTutorial() },
							onExit = { stopInteractiveTutorial() },
							onFinish = { stopInteractiveTutorial() },
							onContinueNext = if (tutorial.isDoneStep && tutorial.nextTutorialId != null) {
								{ continueNextTutorial() }
							} else null,
							onOpenCatalog = if (tutorial.isDoneStep) {
								{ openTutorialCatalog() }
							} else null,
						)
					}
				}
			} // CompositionLocalProvider

			PSD2LiveAppDialogs(
				state = state,
				viewModel = viewModel,
				window = window,
				onChooseOutput = actions.chooseOutputFolder,
			)

			// Something carried - files or a material: the pointer says what a drop there does; the start page shows where files land itself.
			if (!viewModel.startPageShown) FileDragLabel(viewModel)
			// Keep the shared task indicator visible above dialog scrims.
			if (task != null) {
				StatusBar(state, viewModel, Modifier.align(Alignment.BottomCenter).background(colors.windowBackground), task)
			}
		} // Dialogs and shared status bar
	}
}
