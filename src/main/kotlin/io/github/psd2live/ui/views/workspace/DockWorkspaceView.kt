/** Dockable workspace UI root hosting split trees, floating windows, page docks, and module routing. */
package io.github.psd2live.ui.views

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.ConvertIdsDialog
import io.github.psd2live.ui.components.DepthSplitDialog
import io.github.psd2live.ui.components.FindReplaceDialog
import io.github.psd2live.ui.components.KeyformDialogHost
import io.github.psd2live.ui.components.MeshFillStrokeDialog
import io.github.psd2live.ui.components.MeshSplitBatchDialog
import io.github.psd2live.ui.components.MeshSplitDialog
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.AppPage
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.DEFAULT_DOCK_MODULES
import io.github.psd2live.ui.state.EditorWorkspace
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.StartSection
import io.github.psd2live.ui.state.WorkspacePreset
import io.github.psd2live.ui.state.WorkspaceTabLayout
import io.github.psd2live.ui.state.displayName
import io.github.psd2live.ui.state.isCanvasModule
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.tutorial.TutorialId
import io.github.psd2live.ui.tutorial.TutorialPath
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.ui.utils.WindowsWindowChrome
import io.github.psd2live.ui.views.physics.PhysicsPanelView
import io.github.psd2live.ui.views.shadow.ShadowPanelView
import io.github.psd2live.ui.views.simulation.SimulationPanelView
import io.github.psd2live.ui.views.texture.AtlasPageView
import io.github.psd2live.ui.views.texture.TextureInspectorPanel
import io.github.psd2live.util.runBestEffort
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.Window as AwtWindow
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
internal fun DockWorkspaceView(
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    modifier: Modifier = Modifier,
    mainWindow: AwtWindow? = null,
    onOpenTutorialCatalog: (() -> Unit)? = null,
    onStartTutorial: ((TutorialId) -> Unit)? = null,
    onOpenAny: (() -> Unit)? = null,
    onOpenProject: (() -> Unit)? = null,
    onOpenPsd: (() -> Unit)? = null,
    onOpenCmo3: (() -> Unit)? = null,
    onReplaceCmo3: (() -> Unit)? = null,
    onStartTutorialPath: ((TutorialId, TutorialPath) -> Unit)? = null,
    onRevealFile: (String) -> Unit = {},
    /** A file is being dragged over the window; the start page shows where it will land. */
    filesDragging: Boolean = false,
) {
    val sessions = remember(state.projectOpenGeneration) { mutableMapOf<String, DockSession>() }
    val workspace = state.activeWorkspace
    val session = sessions.getOrPut(workspace.id) { DockSession(workspaceDockRoot(workspace)) }
    val parametersMinWidth = rememberParametersMinWidth(state)
    // Layouts already checked for legacy canvas docking, by workspace: switching back to a workspace must not
    // decode its layout again on the UI thread.
    val repairChecked = remember(state.projectOpenGeneration) { mutableMapOf<String, String>() }
    LaunchedEffect(workspace.id, workspace.layoutJson) {
        val json = workspace.layoutJson ?: return@LaunchedEffect
        if (repairChecked[workspace.id] == json) return@LaunchedEffect
        repairChecked[workspace.id] = json
        var decoded: DockNode? = null
        runBestEffort("DockWorkspaceView.decodeLayout") {
            decoded = dockJson.decodeFromString<DockNode>(json)
        }
        val saved = decoded ?: return@LaunchedEffect
        val repaired = repairLegacyCanvasDocking(saved)
        if (repaired != saved) viewModel.setWorkspaceLayout(workspace.id, dockJson.encodeToString(repaired))
    }
    val canvasIds = workspace.canvases.map { it.id }
    val reconciledRoot = remember(session.root, canvasIds, workspace.placeModules) {
        reconcileDockModules(session.root, canvasIds, workspace.placeModules)
    }
    val hiddenModules = workspace.hiddenModules
    // Visibility is a projection of the saved layout: toggling a panel must not remove
    // its tab group, split ratio, or floating-window placement from the layout.
    val visibleRoot = hiddenModules.fold(reconciledRoot) { layout, module -> layout?.remove(module) }
    SideEffect {
        session.hiddenModules = hiddenModules
        session.minWidthOf = { if (it == "parameters") parametersMinWidth else null }
        session.setModuleVisible = viewModel::setModuleVisible
        session.canvases = workspace.canvases
        if (session.root != reconciledRoot) session.root = reconciledRoot
    }
    LaunchedEffect(state.workspaces.map { it.id }) {
        sessions.keys.retainAll(state.workspaces.map { it.id }.toSet())
    }
    LaunchedEffect(workspace.layoutJson, workspace.placeModules) {
        val pending = workspace.placeModules.filter { module ->
            val json = workspace.layoutJson
            val placed = if (json == null) module in DEFAULT_DOCK_MODULES || module in presetDockLayout(workspace).allModules()
            else "\"$module\"" in json
            !placed
        }
        if (pending != workspace.placeModules) viewModel.setPlaceModules(pending)
    }
    // Debounce splitter updates. Floating panels are written back into the tree so none are lost.
    // The first pass is the layout just loaded; writing it back would dirty an unchanged project.
    var layoutReady by remember(state.projectOpenGeneration, workspace.id) { mutableStateOf(false) }
    val floatingKeys by remember(session) { derivedStateOf { session.floating.keys.toList() } }
    LaunchedEffect(workspace.id, session.root, floatingKeys) {
        if (!layoutReady) {
            layoutReady = true
            return@LaunchedEffect
        }
        delay(400)
        var saved = session.root
        session.floating.keys.forEach { saved = dockModule(saved, it, null, DockSide.RIGHT) }
        saved?.let { viewModel.setWorkspaceLayout(workspace.id, dockJson.encodeToString(it)) }
    }
    // A module's composition belongs to its current dock leaf. Moving a canvas creates a
    // fresh viewport while its durable session and editor stay keyed by workspace/canvas id.
    // Reusing movableContent across a changing split tree retained stale pointer/focus nodes,
    // especially for the canvas that existed before a second canvas was added.
    // Modules read the state where they are composed, so the dock around them (headers, tabs, splitters) only
    // takes the state without the pose and skips its composition while the pose alone changes.
    val latestState = rememberUpdatedState(state)
    val dockState = withoutPose(state)
    val content: (String) -> @Composable () -> Unit = remember(workspace.id, viewModel) {
        { id -> { key(workspace.id, id) { DockModuleContent(id, latestState.value, viewModel) } } }
    }
    DisposableEffect(session) { onDispose { session.cancel() } }
    // Tutorial / programmatic focus: select a dock module tab and bring floating modules back.
    LaunchedEffect(state.requestedDockModule, workspace.id) {
        val module = state.requestedDockModule ?: return@LaunchedEffect
        if (module in workspace.hiddenModules) viewModel.setModuleVisible(module, true)
        if (module in session.floating) {
            session.returnToDock(module)
        }
        val node = session.root?.containing(module)
        if (node != null) {
            session.root = session.root?.update(node.id) { it.copy(selected = module) }
        }
        viewModel.clearDockModuleRequest()
    }
    LaunchedEffect(session, session.dragging) {
        while (session.dragging != null) {
            session.track()
            delay(16)
        }
    }
    val colors = LocalToolColors.current
    val page = viewModel.activePage
    val pageSessions = remember { mutableMapOf<AppPage, DockSession>() }
    val startModel = remember { StartPageModel() }
    val pageActions = PageActions(
        onOpenTutorialCatalog, onStartTutorial, onStartTutorialPath, onOpenAny ?: onOpenProject, onOpenProject,
        onOpenPsd, onOpenCmo3, onReplaceCmo3, onRevealFile, filesDragging, startModel,
    )
    val tabLayout by AppSettings.workspaceTabLayoutFlow.collectAsState()
    val railExpanded by AppSettings.workspaceTabRailExpandedFlow.collectAsState()
    val railWidth by animateDpAsState(
        targetValue = if (railExpanded) WorkspaceRailExpandedWidth else WorkspaceRailCollapsedWidth,
        animationSpec = tween(Motion.Expand, easing = FastOutSlowInEasing),
    )
    val layoutModules = session.root?.allModules()?.toSet().orEmpty()
    val onResetLayout: () -> Unit = {
        if (page != null) {
            pageSessions[page]?.let { pageSession ->
                pageSession.floating.clear()
                pageSession.root = pageDockLayout(page)
            }
            viewModel.resetPageArrangement(page)
        } else {
            session.floating.clear()
            session.root = presetDockLayout(workspace)
            viewModel.resetWorkspaceArrangement()
        }
    }
    val workspaceBody: @Composable (Modifier) -> Unit = { bodyModifier ->
        Box(bodyModifier) {
            if (page != null) key(page) {
                val pageSession = pageSessions.getOrPut(page) { DockSession(pageDockRoot(page, viewModel.pageArrangement(page))) }
                if (page == AppPage.START) {
                    StartHubWorkspace(pageSession, Modifier.fillMaxSize(), mainWindow, state, viewModel, pageActions)
                } else {
                    PageDock(page, pageSession, Modifier.fillMaxSize(), mainWindow, state, viewModel, pageActions)
                }
            } else key(workspace.id) {
                Box(
                    Modifier.fillMaxSize().tutorialTarget(TutorialTargetId.DOCK_AREA).onGloballyPositioned { coordinates ->
                        session.workspaceBounds = { screenBounds(coordinates, mainWindow) }
                    },
                ) {
                    visibleRoot?.let {
                        DockTree(it, session, Modifier.fillMaxSize(), mainWindow, dockState, viewModel, content)
                        DockJunctionOverlay(it, session, mainWindow)
                    }
                        ?: Box(
                            Modifier.fillMaxSize().background(
                                if (session.target?.node == "empty") colors.accent.copy(alpha = .08f) else Color.Transparent,
                            ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (session.floating.keys.any { it !in hiddenModules }) {
                                Text(tr("dock.empty"), color = colors.textMuted, fontSize = 11.sp)
                            } else {
                                EmptyDockPrompt(viewModel)
                            }
                        }
                }
            }
            if (page == null) key(state.projectOpenGeneration, workspace.id) {
                WorkspaceEditPanels(state, viewModel, Modifier.align(Alignment.BottomStart).padding(10.dp))
            }
        }
    }
    // Overlay the rebuild prompt on a Box so its fillMaxSize scrim cannot compete for
    // Column height with the dock (which would collapse the workspace to solid black).
    Box(modifier) {
        if (tabLayout == WorkspaceTabLayout.LEFT) {
            Row(Modifier.fillMaxSize().background(colors.windowBackground)) {
                // The rail shares the window background with the title bar, with no card frame around it.
                WorkspaceTabRail(
                    state = withoutPose(state),
                    viewModel = viewModel,
                    layoutModules = layoutModules,
                    expanded = railExpanded,
                    onToggleExpanded = { AppSettings.workspaceTabRailExpanded = !railExpanded },
                    onExpand = { AppSettings.workspaceTabRailExpanded = true },
                    onResetLayout = onResetLayout,
                    modifier = Modifier.width(railWidth).fillMaxHeight().graphicsLayer { clip = true }.tutorialTarget(TutorialTargetId.WORKSPACE_STRIP),
                )
                Spacer(Modifier.width(Spacing.Margin))
                workspaceBody(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxSize().background(colors.windowBackground)) {
                Row(
                    Modifier.fillMaxWidth().height(26.dp).graphicsLayer { clip = true }.tutorialTarget(TutorialTargetId.WORKSPACE_STRIP),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // The strip shows no pose; its chips' positioning callbacks would ask for the whole window on each.
                    WorkspaceStrip(
                        withoutPose(state),
                        viewModel,
                        layoutModules = layoutModules,
                        onResetLayout = onResetLayout,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                // The tabs (22 dp in the 26 dp strip) end 2 dp above the strip's edge: the rest of the margin to the panels.
                Spacer(Modifier.height(Spacing.Margin - 2.dp))
                workspaceBody(Modifier.weight(1f).fillMaxWidth())
            }
        }
        viewModel.pendingDepthSplit?.takeIf { it.workspaceId == workspace.id }?.let { offer ->
            DepthSplitDialog(
                offer,
                onConfirm = viewModel::confirmDepthSplit,
                onDismiss = viewModel::dismissDepthSplit,
            )
        }
        viewModel.pendingMeshFillStroke?.takeIf { it.workspaceId == workspace.id }?.let { offer ->
            MeshFillStrokeDialog(
                offer = offer,
                onSample = { offer.editor.samplePaintDominantColor() },
                onConfirm = viewModel::applyPaintFillStroke,
                onDismiss = viewModel::dismissMeshFillStroke,
            )
        }
        KeyformDialogHost()

        if (state.activeWorkspace.id == workspace.id) when (viewModel.objectDialog) {
            PSD2LiveViewModel.ObjectDialog.FIND_REPLACE -> FindReplaceDialog(state, viewModel)
            PSD2LiveViewModel.ObjectDialog.CONVERT_IDS -> ConvertIdsDialog(state, viewModel)
            null -> Unit
        }
        viewModel.pendingMeshSplit?.let { offer ->
            MeshSplitDialog(
                offer = offer,
                onSplit = viewModel::confirmMeshSplit,
                onDismiss = viewModel::dismissMeshSplit,
                mutedOnImport = !state.autoDetectMeshSplitsOnImport,
                onPromptMutedChange = { prompt, muted -> viewModel.setPromptEnabled(prompt, !muted) },
            )
        }
        viewModel.pendingMeshSplitBatch?.let { offer ->
            MeshSplitBatchDialog(
                offer = offer,
                onApply = viewModel::applyMeshSplitBatch,
                onDismiss = viewModel::dismissMeshSplitBatch,
                mutedOnImport = !state.autoDetectMeshSplitsOnImport,
                onPromptMutedChange = { prompt, muted -> viewModel.setPromptEnabled(prompt, !muted) },
            )
        }
    }
    // Transparency is fixed at window creation, so a floating canvas is rebuilt when it toggles.
    val transparent = state.canvasBackground.windowTransparent
    session.floating.toMap().forEach { (id, windowState) ->
        key(workspace.id, id, transparent) {
            FloatingDockWindow(
                id, windowState, session, floatingTitle(id, state, viewModel), transparent,
                visible = id !in hiddenModules && page == null, state, viewModel, content(id),
            )
        }
    }
    // A page's floating panels show while the page does.
    pageSessions.forEach { (floatingPage, pageSession) ->
        pageSession.floating.toMap().forEach { (id, windowState) ->
            key(floatingPage, id) {
                FloatingDockWindow(
                    id, windowState, pageSession, pageModuleTitle(id, viewModel), transparent = false,
                    visible = page == floatingPage && id !in viewModel.pageArrangement(floatingPage).hiddenModules, state, viewModel,
                ) {
                    PageModuleContent(id, state, viewModel, pageActions)
                }
            }
        }
    }
}

/** A panel torn off its dock: an undecorated window holding its header and content, on the main window's theme. */
@Composable
private fun FloatingDockWindow(
    id: String,
    windowState: WindowState,
    session: DockSession,
    title: String,
    transparent: Boolean,
    visible: Boolean,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    content: @Composable () -> Unit,
) {
    Window(
        onCloseRequest = { session.returnToDock(id) },
        state = windowState,
        title = title,
        undecorated = true,
        transparent = transparent,
        visible = visible,
    ) {
        DisposableEffect(window) {
            session.floatingWindows[id] = window
            onDispose {
                SkiaGpu.disposeWindow(window)
                session.floatingWindows.remove(id)
            }
        }
        // Match the main window's custom density and theme.
        CompositionLocalProvider(LocalAwtWindow provides window) {
            CompactToolTheme(
                colors = state.toolColors,
                uiScale = AppSettings.uiScale,
                fontScale = AppSettings.fontScale,
            ) {
                val dockColors = LocalToolColors.current
                val dockBgArgb = dockColors.panelBackground.toSkiaArgb()
                val dockBorderArgb = dockColors.border.toSkiaArgb()
                val gpuPrimary by SkiaGpu.primaryFlow.collectAsState()
                val gpuChanges by SkiaGpu.contextChanges.collectAsState()
                val syncDockChrome: () -> Unit = {
                    SkiaGpu.setBackdrop(window, if (transparent) 0 else dockBgArgb)
                    if (window.isDisplayable) {
                        WindowsWindowChrome.apply(
                            window = window,
                            rounded = !transparent,
                            darkTheme = state.darkTheme,
                            windowBackgroundArgb = dockBgArgb,
                            borderArgb = dockBorderArgb,
                            transparent = transparent,
                        )
                    }
                }
                DisposableEffect(window) {
                    val listener = object : WindowAdapter() {
                        override fun windowOpened(e: WindowEvent) {
                            syncDockChrome()
                        }
                    }
                    window.addWindowListener(listener)
                    onDispose { window.removeWindowListener(listener) }
                }
                LaunchedEffect(window, gpuPrimary, gpuChanges, state.darkTheme, dockBgArgb, dockBorderArgb, transparent) {
                    syncDockChrome()
                    EventQueue.invokeLater { syncDockChrome() }
                }
                val minWidth = if (id == "parameters") (rememberParametersMinWidth(state).value * AppSettings.uiScale).roundToInt() else null
                LaunchedEffect(window, minWidth) { if (minWidth != null) window.minimumSize = Dimension(minWidth, 0) }
                Column(Modifier.fillMaxSize().background(dockColors.panelBackground)) {
                    DockHeader(id, session, Modifier.fillMaxWidth(), state, viewModel, floating = true, floatingWindow = window)
                    Box(Modifier.weight(1f).fillMaxWidth()) { content() }
                }
            }
        }
    }
}

/**
 * An app page's dock: the same tree, tabs, splitters and floating panels as the editor's, over the page's own panels.
 * Its arrangement goes to the preferences, never to a project.
 */
@Composable
private fun StartHubWorkspace(
    pageSession: DockSession,
    modifier: Modifier,
    mainWindow: AwtWindow?,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    actions: PageActions,
) {
    val splitContent = viewModel.startSection == StartSection.HELP || viewModel.startSection == StartSection.SETTINGS
    Box(modifier) {
        if (splitContent) {
            StartHubSplitContent(state, viewModel, actions, Modifier.fillMaxSize())
        } else {
            PageDock(AppPage.START, pageSession, Modifier.fillMaxSize(), mainWindow, state, viewModel, actions)
        }
    }
}

@Composable
private fun PageDock(
    page: AppPage,
    session: DockSession,
    modifier: Modifier,
    mainWindow: AwtWindow?,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    actions: PageActions,
) {
    val colors = LocalToolColors.current
    val hidden = viewModel.pageArrangement(page).hiddenModules
    SideEffect {
        session.hiddenModules = hidden
        session.setModuleVisible = { id, visible -> viewModel.setPageModuleVisible(page, id, visible) }
        session.canvases = emptyList()
        session.titleOf = { pageModuleTitle(it, viewModel) }
    }
    // The first pass is the layout just read; writing it back would change nothing.
    var layoutReady by remember { mutableStateOf(false) }
    val floatingKeys by remember(session) { derivedStateOf { session.floating.keys.toList() } }
    LaunchedEffect(session.root, floatingKeys) {
        if (!layoutReady) {
            layoutReady = true
            return@LaunchedEffect
        }
        delay(400)
        var saved = session.root
        session.floating.keys.forEach { saved = dockModule(saved, it, null, DockSide.RIGHT) }
        saved?.let { viewModel.setPageArrangement(page, viewModel.pageArrangement(page).copy(layoutJson = dockJson.encodeToString(it))) }
    }
    LaunchedEffect(viewModel.requestedPageModule) {
        val module = viewModel.requestedPageModule?.takeIf { it in page.modules } ?: return@LaunchedEffect
        if (module in viewModel.pageArrangement(page).hiddenModules) viewModel.setPageModuleVisible(page, module, true)
        if (module in session.floating) session.returnToDock(module)
        session.root?.containing(module)?.let { node -> session.root = session.root?.update(node.id) { it.copy(selected = module) } }
        viewModel.clearPageModuleRequest()
    }
    LaunchedEffect(session, session.dragging) {
        while (session.dragging != null) {
            session.track()
            delay(16)
        }
    }
    DisposableEffect(session) { onDispose { session.cancel() } }
    val visibleRoot = hidden.fold(session.root) { layout, module -> layout?.remove(module) }
    Box(modifier.onGloballyPositioned { coordinates -> session.workspaceBounds = { screenBounds(coordinates, mainWindow) } }) {
        if (visibleRoot != null) {
            DockTree(visibleRoot, session, Modifier.fillMaxSize(), mainWindow, state, viewModel) { id ->
                { key(page, id) { PageModuleContent(id, state, viewModel, actions) } }
            }
            DockJunctionOverlay(visibleRoot, session, mainWindow)
        } else {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(tr("dock.empty"), color = colors.textMuted, fontSize = 11.sp)
                Spacer(Modifier.height(8.dp))
                CompactButton(tr("dock.reset"), {
                    session.floating.clear()
                    session.root = pageDockLayout(page)
                    viewModel.resetPageArrangement(page)
                })
            }
        }
    }
}

private fun floatingTitle(id: String, state: PSD2LiveState, viewModel: PSD2LiveViewModel): String {
    val canvas = state.activeWorkspace.canvases.firstOrNull { it.id == id }
    val name = canvas?.let { viewModel.canvasTitle(it) } ?: moduleTitle(id)
    return "${state.activeWorkspace.displayName()} · $name"
}

/** Modules that read neither the authored nor the published pose; see [withoutPose]. */
private val POSELESS_MODULES = setOf("hierarchy", "skeleton", "history", "storage", "log", "settings", "layers")

/**
 * [state], or the instance given last time when the two differ only in pose values (the preview publishing its
 * pose, a slider being dragged), so a panel that does not show the pose skips its composition.
 */
@Composable
internal fun withoutPose(state: PSD2LiveState): PSD2LiveState {
    val held = remember { arrayOfNulls<PSD2LiveState>(1) }
    val previous = held[0]
    val shown = if (previous != null && previous !== state && previous.withPoseOf(state) == state) previous else state
    held[0] = shown
    return shown
}

/**
 * This state with [other]'s pose values wherever they are kept: the state, each workspace's pose and canvas, and the
 * edit count each authored value bumps. Equal to [other] when the two differ only in the pose. What is the same
 * object in both stays so, which keeps the comparison from walking into it.
 */
private fun PSD2LiveState.withPoseOf(other: PSD2LiveState): PSD2LiveState {
    val shared = workspaces.size == other.workspaces.size
    val workspaces = if (!shared || workspaces === other.workspaces) workspaces
    else workspaces.mapIndexed { index, workspace -> workspace.withPoseOf(other.workspaces[index]) }
    return copy(
        parameterValues = other.parameterValues,
        previewParameterValues = other.previewParameterValues,
        projectEditVersion = other.projectEditVersion,
        workspaces = if (shared && workspaces.indices.all { workspaces[it] === other.workspaces[it] }) other.workspaces else workspaces,
    )
}

private fun EditorWorkspace.withPoseOf(other: EditorWorkspace): EditorWorkspace {
    if (this === other) return other
    if (id != other.id || canvases.size != other.canvases.size) return this
    val pose = if (pose == null || other.pose == null) pose
    else pose.copy(parameterValues = other.pose.parameterValues, previewParameterValues = other.pose.previewParameterValues)
    val canvases = canvases.mapIndexed { index, canvas ->
        val next = other.canvases[index]
        if (canvas === next) next else canvas.copy(
            editSession = canvas.editSession.copy(
                presentation = canvas.editSession.presentation.copy(
                    parameterValues = next.editSession.presentation.parameterValues,
                    previewParameterValues = next.editSession.presentation.previewParameterValues,
                ),
            ),
            previewSession = canvas.previewSession.copy(
                presentation = canvas.previewSession.presentation.copy(
                    parameterValues = next.previewSession.presentation.parameterValues,
                    previewParameterValues = next.previewSession.presentation.previewParameterValues,
                ),
            ),
        )
    }
    val result = copy(pose = pose, canvases = canvases)
    return if (result == other) other else result
}

@Composable
internal fun DockModuleContent(
    id: String,
    state: PSD2LiveState,
    vm: PSD2LiveViewModel,
) {
    if (isCanvasModule(id)) {
        val canvas = state.activeWorkspace.canvases.firstOrNull { it.id == id } ?: return
        CanvasViewportComposable(
            mode = canvas.mode,
            state = state,
            viewModel = vm,
            canvasId = canvas.id,
            viewOptions = canvas.view,
            cameraZoom = canvas.camera.zoom,
            cameraPanX = canvas.camera.panX,
            cameraPanY = canvas.camera.panY,
            modifier = Modifier.fillMaxSize(),
        )
        return
    }
    // Panels that show nothing of the pose keep the state they had while only the pose changes: playback publishes
    // it ten times a second and a slider drag on every pointer move, and each would compose every row again.
    val poseless = if (id in POSELESS_MODULES) withoutPose(state) else state
    when (id) {
        "hierarchy" -> DockHierarchyView(
            poseless,
            vm,
            state.activeCanvas.mode,
            onRequestOpenDeformPaths = { vm.selectLayer(it); vm.requestCanvasPathTool() },
            onRequestCreate = { kind, relation, isDeformer, target ->
                vm.editorForFocusedCanvas().beginTreeCreate(kind, relation, isDeformer, target)
            },
        )
        "skeleton" -> Box(Modifier.fillMaxSize().graphicsLayer { clip = true }) { SkeletonTreeView(poseless, vm) }
        "history" -> HistoryTreeView(poseless, vm, Modifier.fillMaxSize().graphicsLayer { clip = true })
        "storage" -> ProjectStoragePanelView(poseless, vm, Modifier.fillMaxSize().graphicsLayer { clip = true })
        "log" -> BottomLogDock(poseless, vm, Modifier.fillMaxSize().graphicsLayer { clip = true }, fillDock = true)
        "animationEditor" -> AnimationEditorView(state, vm)
        "logicGraph" -> LogicGraphPanel(state, vm)
        "settings" -> Box(Modifier.fillMaxSize().graphicsLayer { clip = true }) {
            if (poseless.rigEdits.modifierStack != null) ModelPresetsSection(poseless, vm)
            else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                ModelPresetsSection(poseless, vm)
            }
        }
        "layers" -> Box(Modifier.fillMaxSize().graphicsLayer { clip = true }) { LayersTableView(poseless, vm) }
        "parameters" -> ParametersListView(state, vm)
        "tools" -> ToolDetailsView(vm.canvasEditorFor(state.activeCanvas.id), vm, state)
        "mesh" -> MeshPanelView(state, vm)
        "inspector" -> InspectorPanelView(vm.canvasEditorFor(state.activeCanvas.id), vm, state)
        "animation" -> AnimationPanelView(vm, state)
        "physics" -> PhysicsPanelView(vm, state)
        "simulation" -> SimulationPanelView(vm, state)
        "interior" -> InteriorPanelView(vm, state)
        "shadow" -> ShadowPanelView(vm, state)
        "atlas" -> AtlasPageView(state, vm)
        "texture" -> TextureInspectorPanel(state, vm)
        "materials" -> Box(Modifier.fillMaxSize().graphicsLayer { clip = true }) { MaterialsPanel(state, vm) }
    }
}

/** A dock with nothing shown (a blank workspace, or every panel hidden): offer a canvas to start from. */
@Composable
private fun EmptyDockPrompt(viewModel: PSD2LiveViewModel) {
    val colors = LocalToolColors.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WorkspacePresetIcon(WorkspacePreset.BLANK, colors.textMuted, Modifier.size(28.dp))
        Text(tr("dock.blank"), color = colors.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Text(tr("dock.blank.hint"), color = colors.textMuted, fontSize = 11.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompactButton(tr("dock.blank.editCanvas"), { viewModel.showCanvas(CanvasMode.EDIT) }, isPrimary = true)
            CompactButton(tr("dock.blank.previewCanvas"), { viewModel.showCanvas(CanvasMode.PREVIEW) })
        }
    }
}
