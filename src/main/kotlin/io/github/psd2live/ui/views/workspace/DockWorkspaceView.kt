/** Dockable workspace UI: split trees, tab strips, drag-and-drop docking, floating windows, and module hosting. */
package io.github.psd2live.ui.views

import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.Motion
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import io.github.psd2live.ui.views.physics.PhysicsPanelView
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.style.TextOverflow
import io.github.psd2live.ui.components.CanvasBackgroundMenuItems
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.views.tooloptions.ContextMenuPopup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import kotlin.math.abs
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.CanvasViewContent
import io.github.psd2live.ui.state.*
import io.github.psd2live.ui.theme.*
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.TutorialId
import io.github.psd2live.ui.tutorial.tutorialTarget
import kotlinx.coroutines.delay
import java.awt.MouseInfo
import java.awt.Cursor
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.util.runQuietly

/** How far a pressed tab or header must travel before it starts dragging. */
private val DockDragSlop = 16.dp

private data class DockHitArea(val body: Rect, val header: Rect, val edge: Float)

/** Where a dragged module would land: a split on [side] of leaf [node], or a tab before [before] (last when null). */
private data class DockDrop(val node: String, val side: DockSide, val before: String? = null)

private class DockSession(initial: DockNode) {
    var root by mutableStateOf<DockNode?>(initial)
    var hiddenModules: Set<String> = emptySet()
    /** Closes or reopens a panel of this dock: the workspace's, or the page's. */
    var setModuleVisible: (String, Boolean) -> Unit = { _, _ -> }
    /** The canvases docked here; a page has none. */
    var canvases: List<CanvasWindowState> = emptyList()
    /** A panel's name on its header and tab. */
    var titleOf: (String) -> String = ::moduleTitle
    val visibleRoot: DockNode?
        get() = hiddenModules.fold(root) { layout, module -> layout?.remove(module) }
    /** The width a panel is not dragged below, for a panel whose controls would no longer show. */
    var minWidthOf: (String) -> androidx.compose.ui.unit.Dp? = { null }
    val floating = mutableStateMapOf<String, WindowState>()
    val bounds = mutableMapOf<String, () -> DockHitArea?>()
    /** Screen bounds of each tab, by leaf and module, for placing a drop between tabs. */
    val tabs = mutableMapOf<Pair<String, String>, () -> Rect?>()
    var workspaceBounds: (() -> Rect?)? = null
    private val returnTargets = mutableMapOf<String, String>()
    val floatingWindows = mutableMapOf<String, java.awt.Window>()
    var junctionHighlights by mutableStateOf<Set<String>>(emptySet())
    var dragging by mutableStateOf<String?>(null)
    /** The leaf whose whole tab group is being dragged, its selected tab standing in as [dragging]. */
    var group by mutableStateOf<String?>(null)
    var target by mutableStateOf<DockDrop?>(null)
    private var dragPreview: javax.swing.JWindow? = null
    private var dragWindow: java.awt.Window? = null
    private var grabOffset = java.awt.Point()

    fun begin(module: String, title: String, window: java.awt.Window?, colors: io.github.psd2live.ui.theme.ToolColors,
              group: String? = null) {
        cancel()
        dragging = module
        this.group = group
        val point = MouseInfo.getPointerInfo()?.location ?: return
        dragWindow = window
        if (window != null) {
            grabOffset = java.awt.Point(point.x - window.x, point.y - window.y)
        } else {
            // A non-focusable preview follows the pointer without moving/remounting the panel
            // during the gesture, preserving pointer capture and editor state.
            val area = (group ?: root?.containing(module)?.id)?.let { bounds[it]?.invoke()?.body }
            val text = colors.textPrimary
            val panel = colors.panelBackground
            val accent = colors.accent
            dragPreview = javax.swing.JWindow().apply {
                focusableWindowState = false
                isAlwaysOnTop = true
                val label = javax.swing.JLabel(title).apply {
                    foreground = java.awt.Color(text.red, text.green, text.blue)
                    background = java.awt.Color(panel.red, panel.green, panel.blue)
                    isOpaque = true
                    verticalAlignment = javax.swing.SwingConstants.TOP
                    border = javax.swing.BorderFactory.createCompoundBorder(
                        javax.swing.BorderFactory.createLineBorder(
                            java.awt.Color(accent.red, accent.green, accent.blue),
                        ),
                        javax.swing.BorderFactory.createEmptyBorder(5, 8, 5, 8))
                }
                contentPane.add(label)
                setSize(area?.width?.toInt()?.coerceIn(160, 520) ?: 260,
                    area?.height?.toInt()?.coerceIn(80, 420) ?: 160)
                setLocation(point.x + 16, point.y + 16)
                runQuietly { opacity = .72f }
                isVisible = true
            }
        }
        track()
    }

    fun cancel() {
        dragPreview?.dispose()
        dragPreview = null
        dragWindow = null
        dragging = null
        group = null
        target = null
    }

    fun track() {
        val point = MouseInfo.getPointerInfo()?.location ?: return
        val p = Offset(point.x.toFloat(), point.y.toFloat())
        target = null
        val module = dragging ?: return
        dragPreview?.setLocation(point.x + 16, point.y + 16)
        dragWindow?.setLocation(point.x - grabOffset.x, point.y - grabOffset.y)
        target = dropAt(module, p)
        // Over a tab strip the insertion mark shows where the tab goes; the ghost would only cover it.
        val ghost = target?.side != DockSide.CENTER || target?.node == "empty"
        dragPreview?.let { if (it.isVisible != ghost) it.isVisible = ghost }
    }

    private fun dropAt(module: String, p: Offset): DockDrop? {
        // A floating window covering a dock is not a dock target.
        if (floatingWindows.any { (id, window) -> id != module && window.isShowing &&
                window.bounds.contains(p.x.toInt(), p.y.toInt()) }) return null
        if (visibleRoot == null && workspaceBounds?.invoke()?.contains(p) == true) return DockDrop("empty", DockSide.CENTER)
        for ((id, read) in bounds) {
            val area = read() ?: continue
            val node = visibleRoot?.find(id) ?: continue
            if (!area.body.contains(p)) continue
            val moving = group
            if (if (moving != null) id == moving else node.modules == listOf(module)) return null
            // The tab strip takes the module (or the group) as tabs, between the tabs either side of the pointer.
            if (area.header.contains(p)) {
                val others = node.modules - module
                val before = others.firstOrNull { tabs[id to it]?.invoke()?.let { r -> p.x < r.center.x } == true }
                val unchanged = moving == null && module in node.modules &&
                    node.modules.getOrNull(node.modules.indexOf(module) + 1) == before
                return if (unchanged) null else DockDrop(id, DockSide.CENTER, before)
            }
            // A band along each edge splits the panel; the band grows with the panel so it is easy to
            // hit, and the middle of the content never takes a drop.
            val r = area.body
            val bandX = (r.width * .22f).coerceIn(area.edge, area.edge * 8)
            val bandY = (r.height * .22f).coerceIn(area.edge, area.edge * 8)
            val reach = buildMap {
                if (r.width >= 320f) {
                    put(DockSide.LEFT, (p.x - r.left) / bandX)
                    put(DockSide.RIGHT, (r.right - p.x) / bandX)
                }
                if (r.height >= 200f) {
                    put(DockSide.TOP, (p.y - area.header.bottom) / bandY)
                    put(DockSide.BOTTOM, (r.bottom - p.y) / bandY)
                }
            }
            val side = reach.filterValues { it < 1f }.minByOrNull { it.value }?.key ?: return null
            return DockDrop(id, side)
        }
        return null
    }

    fun detach(module: String) {
        val point = MouseInfo.getPointerInfo()?.location
        root?.containing(module)?.let { returnTargets[module] = it.id }
        root = root?.remove(module)
        floating[module] = WindowState(width = 520.dp, height = 620.dp,
            position = if (point == null) WindowPosition.PlatformDefault
                else WindowPosition(point.x.dp - 60.dp, point.y.dp - 15.dp))
    }

    fun finish() {
        val module = dragging ?: return
        val destination = target
        val moving = group
        if (moving != null) {
            // A group only moves between docks; let go anywhere else and it stays put.
            val layout = root
            if (destination != null && layout != null && destination.node != "empty")
                root = dockGroup(layout, moving, destination.node, destination.side, destination.before)
        } else if (destination != null) {
            root = dockModule(root, module, destination.node, destination.side, destination.before)
            io.github.psd2live.render.SkiaGpu.disposeWindow(floatingWindows.remove(module))
            floating.remove(module)
        } else if (module !in floating) {
            val point = MouseInfo.getPointerInfo()?.location
            val inside = point != null && workspaceBounds?.invoke()?.contains(Offset(point.x.toFloat(), point.y.toFloat())) == true
            // An invalid location inside the workspace cancels; only outside detaches.
            if (!inside) detach(module)
        }
        cancel()
    }

    fun returnToDock(module: String) {
        val previous = returnTargets.remove(module)?.takeIf { root?.find(it) != null }
        root = dockModule(root, module, previous, if (previous != null) DockSide.CENTER else DockSide.RIGHT)
        io.github.psd2live.render.SkiaGpu.disposeWindow(floatingWindows.remove(module))
        floating.remove(module)
    }
}

@Composable
internal fun DockWorkspaceView(
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    modifier: Modifier = Modifier,
    mainWindow: java.awt.Window? = null,
	onOpenTutorialCatalog: (() -> Unit)? = null,
	onStartTutorial: ((TutorialId) -> Unit)? = null,
	onOpenAny: (() -> Unit)? = null,
	onOpenProject: (() -> Unit)? = null,
	onOpenPsd: (() -> Unit)? = null,
	onOpenCmo3: (() -> Unit)? = null,
	onReplaceCmo3: (() -> Unit)? = null,
	onStartTutorialPath: ((TutorialId, io.github.psd2live.ui.tutorial.TutorialPath) -> Unit)? = null,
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
        val saved = runCatching { dockJson.decodeFromString<DockNode>(json) }.getOrNull()
            ?: return@LaunchedEffect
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
    val pageActions = PageActions(onOpenTutorialCatalog, onStartTutorial, onStartTutorialPath, onOpenAny ?: onOpenProject, onOpenProject, onOpenPsd, onOpenCmo3,
        onReplaceCmo3, onRevealFile, filesDragging, startModel)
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
                Box(Modifier.fillMaxSize().tutorialTarget(TutorialTargetId.DOCK_AREA).onGloballyPositioned { coordinates ->
                    session.workspaceBounds = { screenBounds(coordinates, mainWindow) }
                }) {
                    visibleRoot?.let {
                        DockTree(it, session, Modifier.fillMaxSize(), mainWindow, dockState, viewModel, content)
                        DockJunctionOverlay(it, session, mainWindow)
                    }
                        ?: Box(Modifier.fillMaxSize().background(
                            if (session.target?.node == "empty") colors.accent.copy(alpha = .08f) else Color.Transparent),
                            contentAlignment = Alignment.Center) {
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
            io.github.psd2live.ui.components.DepthSplitDialog(offer,
                onConfirm = viewModel::confirmDepthSplit, onDismiss = viewModel::dismissDepthSplit)
        }
        viewModel.pendingMeshFillStroke?.takeIf { it.workspaceId == workspace.id }?.let { offer ->
            io.github.psd2live.ui.components.MeshFillStrokeDialog(
                offer = offer,
                onSample = { offer.editor.samplePaintDominantColor() },
                onConfirm = viewModel::applyPaintFillStroke,
                onDismiss = viewModel::dismissMeshFillStroke,
            )
        }
        io.github.psd2live.ui.components.KeyformDialogHost()

        if (state.activeWorkspace.id == workspace.id) when (viewModel.objectDialog) {
            PSD2LiveViewModel.ObjectDialog.FIND_REPLACE -> io.github.psd2live.ui.components.FindReplaceDialog(state, viewModel)
            PSD2LiveViewModel.ObjectDialog.CONVERT_IDS -> io.github.psd2live.ui.components.ConvertIdsDialog(state, viewModel)
            null -> Unit
        }
        viewModel.pendingMeshSplit?.let { offer ->
            io.github.psd2live.ui.components.MeshSplitDialog(
                offer = offer,
                onSplit = viewModel::confirmMeshSplit,
                onDismiss = viewModel::dismissMeshSplit,
                mutedOnImport = !state.autoDetectMeshSplitsOnImport,
                onPromptMutedChange = { prompt, muted -> viewModel.setPromptEnabled(prompt, !muted) },
            )
        }
        viewModel.pendingMeshSplitBatch?.let { offer ->
            io.github.psd2live.ui.components.MeshSplitBatchDialog(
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
            FloatingDockWindow(id, windowState, session, floatingTitle(id, state, viewModel), transparent,
                visible = id !in hiddenModules && page == null, state, viewModel, content(id))
        }
    }
    // A page's floating panels show while the page does.
    pageSessions.forEach { (floatingPage, pageSession) ->
        pageSession.floating.toMap().forEach { (id, windowState) ->
            key(floatingPage, id) {
                FloatingDockWindow(id, windowState, pageSession, pageModuleTitle(id, viewModel), transparent = false,
                    visible = page == floatingPage && id !in viewModel.pageArrangement(floatingPage).hiddenModules, state, viewModel) {
                    PageModuleContent(id, state, viewModel, pageActions)
                }
            }
        }
    }
}

/** A panel torn off its dock: an undecorated window holding its header and content, on the main window's theme. */
@Composable
private fun FloatingDockWindow(id: String, windowState: WindowState, session: DockSession, title: String, transparent: Boolean,
                               visible: Boolean, state: PSD2LiveState, viewModel: PSD2LiveViewModel, content: @Composable () -> Unit) {
    Window(onCloseRequest = { session.returnToDock(id) }, state = windowState,
        title = title, undecorated = true, transparent = transparent, visible = visible) {
        DisposableEffect(window) {
            session.floatingWindows[id] = window
            onDispose {
                io.github.psd2live.render.SkiaGpu.disposeWindow(window)
                session.floatingWindows.remove(id)
            }
        }
        // Match the main window's custom density and theme.
        androidx.compose.runtime.CompositionLocalProvider(LocalAwtWindow provides window) {
        CompactToolTheme(
            colors = state.toolColors,
            uiScale = AppSettings.uiScale,
            fontScale = AppSettings.fontScale,
        ) {
            val dockColors = LocalToolColors.current
            val dockBgArgb = dockColors.panelBackground.toSkiaArgb()
            val dockBorderArgb = dockColors.border.toSkiaArgb()
            val gpuPrimary by io.github.psd2live.render.SkiaGpu.primaryFlow.collectAsState()
            val gpuChanges by io.github.psd2live.render.SkiaGpu.contextChanges.collectAsState()
            val syncDockChrome: () -> Unit = {
                io.github.psd2live.render.SkiaGpu.setBackdrop(window, if (transparent) 0 else dockBgArgb)
                if (window.isDisplayable) {
                    io.github.psd2live.ui.utils.WindowsWindowChrome.apply(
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
                val listener = object : java.awt.event.WindowAdapter() {
                    override fun windowOpened(e: java.awt.event.WindowEvent) {
                        syncDockChrome()
                    }
                }
                window.addWindowListener(listener)
                onDispose { window.removeWindowListener(listener) }
            }
            LaunchedEffect(window, gpuPrimary, gpuChanges, state.darkTheme, dockBgArgb, dockBorderArgb, transparent) {
                syncDockChrome()
                java.awt.EventQueue.invokeLater { syncDockChrome() }
            }
            val minWidth = if (id == "parameters") (rememberParametersMinWidth(state).value * AppSettings.uiScale).roundToInt() else null
            LaunchedEffect(window, minWidth) { if (minWidth != null) window.minimumSize = java.awt.Dimension(minWidth, 0) }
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
    mainWindow: java.awt.Window?,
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
private fun PageDock(page: AppPage, session: DockSession, modifier: Modifier, mainWindow: java.awt.Window?,
                     state: PSD2LiveState, viewModel: PSD2LiveViewModel, actions: PageActions) {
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
                io.github.psd2live.ui.components.CompactButton(tr("dock.reset"), {
                    session.floating.clear()
                    session.root = pageDockLayout(page)
                    viewModel.resetPageArrangement(page)
                })
            }
        }
    }
}

@Composable
private fun DockTree(node: DockNode, session: DockSession, modifier: Modifier, window: java.awt.Window?,
                     state: PSD2LiveState, viewModel: PSD2LiveViewModel,
                     content: (String) -> @Composable () -> Unit) {
    val colors = LocalToolColors.current
    val density = LocalDensity.current
    if (node.first != null && node.second != null) {
        // Plain Box instead of BoxWithConstraints: split nodes do not read constraints, and 4 nested levels of
        // SubcomposeLayout inside DockTree previously re-subcomposed every dock leaf on every 1px splitter drag.
        Box(modifier) {
            val splitter = Modifier.panelDivider(node.horizontal, node.id in session.junctionHighlights) { movement ->
                session.resizeDividers(mapOf(node.id to movement), window, with(density) { Spacing.Gap.toPx() }, density)
            }
            if (node.horizontal) Row(Modifier.fillMaxSize()) {
                DockTree(node.first, session, Modifier.weight(node.ratio).fillMaxHeight(), window, state, viewModel, content)
                Box(splitter.width(Spacing.Gap).fillMaxHeight().graphicsLayer { clip = true })
                DockTree(node.second, session, Modifier.weight(1f - node.ratio).fillMaxHeight(), window, state, viewModel, content)
            } else Column(Modifier.fillMaxSize()) {
                DockTree(node.first, session, Modifier.weight(node.ratio).fillMaxWidth(), window, state, viewModel, content)
                Box(splitter.height(Spacing.Gap).fillMaxWidth().graphicsLayer { clip = true })
                DockTree(node.second, session, Modifier.weight(1f - node.ratio).fillMaxWidth(), window, state, viewModel, content)
            }
        }
        return
    }
    DisposableEffect(node.id) { onDispose { session.bounds.remove(node.id) } }
    Box(modifier
		.then(
			when (node.selected) {
				"layers" -> Modifier.tutorialTarget(TutorialTargetId.LAYERS_DOCK)
				"settings" -> Modifier.tutorialTarget(TutorialTargetId.MODEL_SETTINGS)
				"parameters" -> Modifier.tutorialTarget(TutorialTargetId.PARAMETERS_DOCK)
				"inspector" -> Modifier.tutorialTarget(TutorialTargetId.INSPECTOR_DOCK)
				"tools" -> Modifier.tutorialTarget(TutorialTargetId.TOOLS_DOCK)
				"hierarchy" -> Modifier.tutorialTarget(TutorialTargetId.HIERARCHY_DOCK)
				"skeleton" -> Modifier.tutorialTarget(TutorialTargetId.SKELETON_DOCK)
				"animation" -> Modifier.tutorialTarget(TutorialTargetId.ANIMATION_DOCK)
				"animationEditor" -> Modifier.tutorialTarget(TutorialTargetId.ANIMATION_EDITOR_DOCK)
				"physics" -> Modifier.tutorialTarget(TutorialTargetId.PHYSICS_DOCK)
				"simulation" -> Modifier.tutorialTarget(TutorialTargetId.SIMULATION_DOCK)
				"materials" -> Modifier.tutorialTarget(TutorialTargetId.MATERIALS_DOCK)
				else -> Modifier
			},
		)
		.onGloballyPositioned { coordinates ->
        session.bounds[node.id] = {
            screenBounds(coordinates, window)?.let { r ->
                val scale = window?.graphicsConfiguration?.defaultTransform?.scaleX?.toFloat() ?: 1f
                val headerHeight = with(density) { 22.dp.toPx() } / scale
                DockHitArea(r, Rect(r.left, r.top, r.right, r.top + headerHeight),
                    with(density) { 8.dp.toPx() } / scale)
            }
        }
    }) {
        val cornerMaskColor = if (state.canvasBackground.windowTransparent) Color.Transparent else colors.windowBackground
        Column(Modifier
            .fillMaxSize()
            .then(if (!isCanvasModule(node.selected)) Modifier.graphicsLayer { clip = true } else Modifier)
            .panelCardWithoutLayer(
                cornerRadius = Corners.Panel,
                panelBackground = colors.panelBackground,
                maskBackground = cornerMaskColor,
                borderColor = colors.divider,
            )) {
            val single = node.modules.size == 1
            if (single) {
                DockHeader(node.selected, session, Modifier.fillMaxWidth(), state, viewModel, standalone = true)
            } else {
                DockTabStrip(node, session, window, state, viewModel)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) { content(node.selected)() }
        }
        val target = session.target
        if (target?.node == node.id && session.dragging != null) {
            // The half the new panel would take; a drop onto a tab strip is marked between its tabs instead.
            val highlight = when (target.side) {
                DockSide.LEFT -> Modifier.fillMaxHeight().fillMaxWidth(.5f).align(Alignment.CenterStart)
                DockSide.RIGHT -> Modifier.fillMaxHeight().fillMaxWidth(.5f).align(Alignment.CenterEnd)
                DockSide.TOP -> Modifier.fillMaxWidth().fillMaxHeight(.5f).align(Alignment.TopCenter)
                DockSide.BOTTOM -> Modifier.fillMaxWidth().fillMaxHeight(.5f).align(Alignment.BottomCenter)
                DockSide.CENTER -> if (node.modules.size == 1) Modifier.fillMaxWidth().height(22.dp).align(Alignment.TopCenter) else null
            }
            if (highlight != null) {
                Box(highlight.padding(3.dp).clip(RoundedCornerShape(Corners.Control))
                    .background(colors.accent.copy(alpha = .14f))
                    .border(1.dp, colors.accent.copy(alpha = .85f), RoundedCornerShape(Corners.Control)))
            }
        }
    }
}

/**
 * The tabs of a leaf holding several modules. Tabs drag within the strip to reorder and out of it to
 * dock elsewhere; a mark between tabs shows where a dragged tab would land. The strip's blank space and
 * the faint grip at its end drag the whole group, to split beside another panel or merge into its tabs,
 * and offer closing every tab. When the tabs overflow, a list button at the end reaches every tab.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DockTabStrip(node: DockNode, session: DockSession, window: java.awt.Window?,
                         state: PSD2LiveState, viewModel: PSD2LiveViewModel) {
    val colors = LocalToolColors.current
    val scroll = rememberScrollState()
    // Each tab's left edge and width in the scrolled content, to keep the selected tab in view.
    val offsets = remember(node.id) { mutableStateMapOf<String, Pair<Int, Int>>() }
    var listMenu by remember(node.id) { mutableStateOf(false) }
    fun select(id: String) {
        session.root = session.root?.update(node.id) { it.copy(selected = id) }
    }
    LaunchedEffect(node.selected, offsets[node.selected], scroll.viewportSize) {
        val (left, width) = offsets[node.selected] ?: return@LaunchedEffect
        val viewport = scroll.viewportSize
        when {
            left < scroll.value -> scroll.animateScrollTo(left)
            left + width > scroll.value + viewport -> scroll.animateScrollTo(left + width - viewport)
        }
    }
    val drop = session.target?.takeIf { it.node == node.id && it.side == DockSide.CENTER && session.dragging != null }
    val shown = node.modules.filter { it != session.dragging || drop == null }
    val groupDragged = session.group == node.id
    // The blank space and the grip hover, press and drag as one.
    val blankInteraction = remember(node.id) { MutableInteractionSource() }
    val blankHovered by blankInteraction.collectIsHoveredAsState()
    var groupMenu by remember(node.id) { mutableStateOf(false) }
    val groupTitle = node.modules.joinToString(" · ") { id ->
        session.canvases.firstOrNull { it.id == id }?.let { canvasHeaderTitle(it, state.activeWorkspace) } ?: session.titleOf(id)
    }
    val groupSource = Modifier
        .hoverable(blankInteraction)
        .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(if (groupDragged) Cursor.MOVE_CURSOR else Cursor.DEFAULT_CURSOR)))
        .onPointerEvent(PointerEventType.Press) { event ->
            if (event.button == PointerButton.Secondary) {
                groupMenu = true
                event.changes.forEach { it.consume() }
            }
        }
        .dockDragSource(session, node.id, window, groupTitle) {
            session.begin(node.selected, groupTitle, null, colors, group = node.id)
        }
    // Same surface as a single module's header; the selected tab takes the content color
    // and covers the strip's baseline so it reads as part of its panel.
    Row(Modifier.fillMaxWidth().height(22.dp)
        .background(colors.panelElevated)
        .drawBehind {
            drawLine(colors.divider, Offset(0f, size.height - .5.dp.toPx()),
                Offset(size.width, size.height - .5.dp.toPx()), 1.dp.toPx())
        }, verticalAlignment = Alignment.CenterVertically) {
        // The scrolled row is at least as wide as the strip, so the blank box after the tabs takes what they leave.
        Row(Modifier.weight(1f).fillMaxHeight().horizontalScroll(scroll)) {
            node.modules.forEachIndexed { index, id -> key(id) {
                DisposableEffect(node.id, id) { onDispose { session.tabs.remove(node.id to id) } }
                val selected = id == node.selected
                val next = node.modules.getOrNull(index + 1)
                val markBefore = drop != null && drop.before == id
                val markAfter = drop != null && drop.before == null && id == shown.lastOrNull()
                DockHeader(id, session,
                    Modifier
                        .onGloballyPositioned { coordinates ->
                            val nextOffset = coordinates.positionInParent().x.roundToInt() to coordinates.size.width
                            if (offsets[id] != nextOffset) offsets[id] = nextOffset
                            session.tabs[node.id to id] = { screenBounds(coordinates, window) }
                        }
                        .graphicsLayer { alpha = if (session.dragging == id || groupDragged) .4f else 1f }
                        .drawWithContent {
                            drawContent()
                            // A short divider parts two unselected tabs; the selected tab needs none.
                            if (!selected && next != null && next != node.selected) {
                                val inset = size.height * .28f
                                drawLine(colors.textMuted.copy(alpha = .28f), Offset(size.width - .5f, inset),
                                    Offset(size.width - .5f, size.height - inset), 1.dp.toPx())
                            }
                            val stroke = 2.dp.toPx()
                            if (markBefore) drawRect(colors.accent, Offset(0f, 0f),
                                androidx.compose.ui.geometry.Size(stroke, size.height))
                            if (markAfter) drawRect(colors.accent, Offset(size.width - stroke, 0f),
                                androidx.compose.ui.geometry.Size(stroke, size.height))
                        },
                    state, viewModel, selected = selected, standalone = false, siblings = node.modules,
                    onSelect = { select(id) })
            } }
            Box(Modifier.weight(1f).fillMaxHeight().then(groupSource).background(
                if (blankHovered || groupDragged) colors.controlHover.copy(alpha = .35f) else Color.Transparent))
        }
        Box(Modifier.width(12.dp).fillMaxHeight().then(groupSource).drawBehind {
            // Two columns of three dots, faint until the strip's blank space is hovered.
            val dot = colors.textMuted.copy(alpha = if (blankHovered || groupDragged) .75f else .3f)
            val step = 3.dp.toPx()
            val radius = .75.dp.toPx()
            for (column in 0..1) for (row in -1..1) {
                drawCircle(dot, radius, Offset(center.x + (column - .5f) * step, center.y + row * step))
            }
        }) {
            ContextMenuPopup(expanded = groupMenu, onDismissRequest = { groupMenu = false }, width = 184.dp) {
                action(tr("dock.closeAll"), icon = { IconClose(Modifier.size(10.dp), it) }, onClick = {
                    groupMenu = false
                    node.modules.forEach { session.setModuleVisible(it, false) }
                })
            }
        }
        if (scroll.maxValue > 0) {
            Box {
                Box(Modifier.size(22.dp)
                    .handCursor()
                    .clickable { listMenu = true }, contentAlignment = Alignment.Center) {
                    io.github.psd2live.ui.components.IconChevron(expanded = true, tint = colors.textMuted,
                        modifier = Modifier.size(10.dp))
                }
                TabStripDropdown(expanded = listMenu, onDismissRequest = { listMenu = false }) {
                    node.modules.forEach { id ->
                        io.github.psd2live.ui.components.AppMenuItem(
                            text = session.canvases.firstOrNull { it.id == id }?.let { canvasHeaderTitle(it, state.activeWorkspace) }
                                ?: session.titleOf(id),
                            isChecked = id == node.selected,
                            onClick = {
                                listMenu = false
                                select(id)
                                session.canvases.firstOrNull { it.id == id }?.let { viewModel.focusCanvas(it.id) }
                            },
                        )
                    }
                }
            }
        }
    }
}

private fun DockSession.resizeDividers(movements: Map<String, Float>, window: java.awt.Window?, gap: Float,
                                       density: androidx.compose.ui.unit.Density) {
    val visible = visibleRoot ?: return
    val bounds = workspaceBounds?.invoke() ?: return
    val scale = window?.graphicsConfiguration?.defaultTransform
    val width = bounds.width * (scale?.scaleX?.toFloat() ?: 1f)
    val height = bounds.height * (scale?.scaleY?.toFloat() ?: 1f)
    root = resizedDividers(root, visible, movements, width, height, gap) { module ->
        minWidthOf(module)?.let { with(density) { it.toPx() } }
    }
}

/** The parameters panel's minimum for the folders of the open model. */
@Composable
private fun rememberParametersMinWidth(state: PSD2LiveState): androidx.compose.ui.unit.Dp {
    val puppet = state.previewModel?.rig?.puppet
    return remember(puppet) { parametersPanelMinWidth(parameterFolderDepth(puppet)) }
}

/**
 * [root] after its dividers [movements] (by node, in pixels) in a [width] by [height] workspace showing [visible].
 * Untouched dividers keep their absolute coordinates instead of scaling with their parents. A pane beside a moved
 * divider keeps eight gaps, or the [minWidth] of a panel in it; one already smaller can only grow. Dividers moved
 * together, as the handle where they meet does, stay in line: they all go as far as the tightest of them can.
 */
internal fun resizedDividers(root: DockNode?, visible: DockNode, movements: Map<String, Float>, width: Float, height: Float,
                             gap: Float, minWidth: (String) -> Float?): DockNode? {
    val positions = mutableMapOf<String, Float>()
    val together = mutableListOf<Pair<DockNode, Rect>>()
    val movement = movements.toMutableMap()
    fun capture(node: DockNode, rect: Rect) {
        val a = node.first ?: return
        val b = node.second ?: return
        val start = if (node.horizontal) rect.left else rect.top
        val extent = ((if (node.horizontal) rect.width else rect.height) - gap).coerceAtLeast(1f)
        val position = start + extent * node.ratio
        positions[node.id] = position
        if (node.id in movements) together += node to rect
        if (node.horizontal) {
            capture(a, Rect(rect.left, rect.top, position, rect.bottom))
            capture(b, Rect(position + gap, rect.top, rect.right, rect.bottom))
        } else {
            capture(a, Rect(rect.left, rect.top, rect.right, position))
            capture(b, Rect(rect.left, position + gap, rect.right, rect.bottom))
        }
    }
    val workspace = Rect(0f, 0f, width, height)
    capture(visible, workspace)
    /** Where the divider of [node] goes in [rect]. */
    fun destination(node: DockNode, rect: Rect): Float {
        val a = node.first!!
        val b = node.second!!
        val start = if (node.horizontal) rect.left else rect.top
        val extent = ((if (node.horizontal) rect.width else rect.height) - gap).coerceAtLeast(1f)
        fun moved(child: DockNode) = positions.getValue(child.id) + (movement[child.id] ?: 0f)
        fun minimum(leaf: DockNode) = maxOf(gap * 8f, if (node.horizontal) leaf.modules.maxOfOrNull { minWidth(it) ?: 0f } ?: 0f else 0f)
        // How far the divider can go toward each side: every pane touching it keeps its minimum.
        fun lowest(child: DockNode, edge: Float): Float = when {
            child.first == null || child.second == null -> edge + minimum(child)
            child.horizontal == node.horizontal -> lowest(child.second, moved(child) + gap)
            else -> maxOf(lowest(child.first, edge), lowest(child.second, edge))
        }
        fun highest(child: DockNode, edge: Float): Float = when {
            child.first == null || child.second == null -> edge - gap - minimum(child)
            child.horizontal == node.horizontal -> highest(child.first, moved(child))
            else -> minOf(highest(child.first, edge), highest(child.second, edge))
        }
        val current = positions.getValue(node.id)
        val by = movement[node.id] ?: return current
        return (current + by).coerceIn(minOf(lowest(a, start), current), maxOf(highest(b, start + extent + gap), current))
    }
    for (parallel in together.groupBy { it.first.horizontal }.values) if (parallel.size > 1) {
        val by = parallel.map { (node, rect) -> destination(node, rect) - positions.getValue(node.id) }.minBy { kotlin.math.abs(it) }
        parallel.forEach { (node, _) -> movement[node.id] = by }
    }
    var updated = root
    fun apply(node: DockNode, rect: Rect) {
        val a = node.first ?: return
        val b = node.second ?: return
        val start = if (node.horizontal) rect.left else rect.top
        val extent = ((if (node.horizontal) rect.width else rect.height) - gap).coerceAtLeast(1f)
        val ratio = ((destination(node, rect) - start) / extent).coerceIn(.001f, .999f)
        val position = start + ratio * extent
        updated = updated?.update(node.id) { it.copy(ratio = ratio) }
        if (node.horizontal) {
            apply(a, Rect(rect.left, rect.top, position, rect.bottom))
            apply(b, Rect(position + gap, rect.top, rect.right, rect.bottom))
        } else {
            apply(a, Rect(rect.left, rect.top, rect.right, position))
            apply(b, Rect(rect.left, position + gap, rect.right, rect.bottom))
        }
    }
    apply(visible, workspace)
    return updated
}

/** Geometry uses the same gap and weight allocation as DockTree, in workspace pixels. */
private data class DockDivider(val id: String, val vertical: Boolean, val rect: Rect, val extent: Float)
private data class DockJunction(val center: Offset, val dividers: List<DockDivider>)

private fun dockJunctions(root: DockNode, width: Float, height: Float, gap: Float): List<DockJunction> {
    val dividers = mutableListOf<DockDivider>()
    fun collect(node: DockNode, rect: Rect) {
        val first = node.first ?: return
        val second = node.second ?: return
        if (node.horizontal) {
            val x = rect.left + ((rect.width - gap).coerceAtLeast(0f) * node.ratio).roundToInt()
            dividers += DockDivider(node.id, true, Rect(x, rect.top, x + gap, rect.bottom), (rect.width - gap).coerceAtLeast(1f))
            collect(first, Rect(rect.left, rect.top, x, rect.bottom))
            collect(second, Rect(x + gap, rect.top, rect.right, rect.bottom))
        } else {
            val y = rect.top + ((rect.height - gap).coerceAtLeast(0f) * node.ratio).roundToInt()
            dividers += DockDivider(node.id, false, Rect(rect.left, y, rect.right, y + gap), (rect.height - gap).coerceAtLeast(1f))
            collect(first, Rect(rect.left, rect.top, rect.right, y))
            collect(second, Rect(rect.left, y + gap, rect.right, rect.bottom))
        }
    }
    collect(root, Rect(0f, 0f, width, height))
    val result = mutableListOf<DockJunction>()
    for (v in dividers.filter { it.vertical }) for (h in dividers.filter { !it.vertical }) {
        val x = v.rect.center.x
        val y = h.rect.center.y
        val tolerance = gap / 2 + 1f
        if (x < h.rect.left - tolerance || x > h.rect.right + tolerance ||
            y < v.rect.top - tolerance || y > v.rect.bottom + tolerance) continue
        val index = result.indexOfFirst { abs(it.center.x - x) <= 1f && abs(it.center.y - y) <= 1f }
        if (index < 0) result += DockJunction(Offset(x, y), listOf(v, h))
        else result[index] = result[index].copy(dividers = (result[index].dividers + v + h).distinctBy { it.id })
    }
    return result
}

@Composable
private fun DockJunctionOverlay(root: DockNode, session: DockSession, window: java.awt.Window?) {
    val density = LocalDensity.current
    val colors = LocalToolColors.current
    var overlaySize by remember { mutableStateOf(IntSize.Zero) }
    Box(Modifier.fillMaxSize().onSizeChanged { if (overlaySize != it) overlaySize = it }) {
        if (overlaySize.width <= 0 || overlaySize.height <= 0) return@Box
        val gap = with(density) { Spacing.Gap.roundToPx().toFloat() }
        val handle = 12.dp
        val halfHandle = with(density) { handle.toPx() / 2 }
        val junctions = dockJunctions(root, overlaySize.width.toFloat(), overlaySize.height.toFloat(), gap)
        junctions.forEach { junction ->
            val ids = junction.dividers.map { it.id }.toSet()
            val junctionKey = ids.sorted().joinToString()
            key(junctionKey) {
                val currentJunction by rememberUpdatedState(junction)
                val batchKey = remember(session, junctionKey) { Any() }
                val interaction = remember { MutableInteractionSource() }
                val hovered by interaction.collectIsHoveredAsState()
                var dragging by remember { mutableStateOf(false) }
                LaunchedEffect(hovered, dragging) {
                    if (hovered || dragging) session.junctionHighlights = ids
                    else if (session.junctionHighlights == ids) session.junctionHighlights = emptySet()
                }
                DisposableEffect(batchKey) {
                    onDispose {
                        io.github.psd2live.render.FrameInputBatcher.cancelKey(batchKey)
                        if (session.junctionHighlights == ids) session.junctionHighlights = emptySet()
                    }
                }
                Box(Modifier.offset {
                    IntOffset((junction.center.x - halfHandle).roundToInt(), (junction.center.y - halfHandle).roundToInt())
                }.size(handle)
                    .graphicsLayer { clip = true }
                    .hoverable(interaction)
                    .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)))
                    .drawBehind {
                        if (hovered || dragging) {
                            drawCircle(colors.accent.copy(alpha = .16f))
                            val c = center
                            drawLine(colors.accent, Offset(0f, c.y), Offset(size.width, c.y), 1.dp.toPx())
                            drawLine(colors.accent, Offset(c.x, 0f), Offset(c.x, size.height), 1.dp.toPx())
                        }
                    }
                    // Keep gesture identity stable as both splitters move underneath the pointer.
                    .pointerInput(ids) {
                        var start: java.awt.Point? = null
                        var axes = emptyList<DockDivider>()
                        var scaleX = 1f
                        var scaleY = 1f
                        detectDragGestures(
                            onDragStart = {
                                start = MouseInfo.getPointerInfo()?.location
                                axes = currentJunction.dividers
                                scaleX = window?.graphicsConfiguration?.defaultTransform?.scaleX?.toFloat() ?: 1f
                                scaleY = window?.graphicsConfiguration?.defaultTransform?.scaleY?.toFloat() ?: 1f
                                dragging = true
                            },
                            onDragEnd = {
                                io.github.psd2live.render.FrameInputBatcher.flushKey(batchKey)
                                dragging = false
                            },
                            onDragCancel = {
                                io.github.psd2live.render.FrameInputBatcher.flushKey(batchKey)
                                dragging = false
                            },
                        ) { change, _ ->
                            change.consume()
                            val origin = start
                            val pointer = MouseInfo.getPointerInfo()?.location
                            if (origin != null && pointer != null && (pointer.x != origin.x || pointer.y != origin.y)) {
                                val deltas = axes.associate { divider ->
                                    divider.id to if (divider.vertical) (pointer.x - origin.x) * scaleX else (pointer.y - origin.y) * scaleY
                                }
                                start = pointer
                                io.github.psd2live.render.FrameInputBatcher.accumulateMapDelta(batchKey, deltas) { batched ->
                                    session.resizeDividers(batched, window, gap, density)
                                }
                            }
                        }
                    })
            }
        }
    }
}

private fun screenBounds(coordinates: androidx.compose.ui.layout.LayoutCoordinates, window: java.awt.Window?): Rect? {
    if (window == null || !window.isShowing || !coordinates.isAttached) return null
    val r = coordinates.boundsInWindow()
    val transform = window.graphicsConfiguration.defaultTransform
    val origin = window.locationOnScreen
    return Rect(origin.x + r.left / transform.scaleX.toFloat(), origin.y + r.top / transform.scaleY.toFloat(),
        origin.x + r.right / transform.scaleX.toFloat(), origin.y + r.bottom / transform.scaleY.toFloat())
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DockHeader(id: String, session: DockSession, modifier: Modifier,
                       state: PSD2LiveState, viewModel: PSD2LiveViewModel,
                       selected: Boolean = true, floating: Boolean = false, standalone: Boolean = true,
                       floatingWindow: java.awt.Window? = null, siblings: List<String> = listOf(id),
                       onSelect: () -> Unit = {}) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var menu by remember { mutableStateOf(false) }
    var viewMenu by remember { mutableStateOf(false) }
    var backgroundMenu by remember { mutableStateOf(false) }
    val workspace = state.activeWorkspace
    val canvas = session.canvases.firstOrNull { it.id == id }
    val title = canvas?.let { canvasHeaderTitle(it, workspace) } ?: if (id == "settings" && state.rigEdits.modifierStack != null) tr("modifier.title") else session.titleOf(id)
    val showCanvasTools = canvas != null && (standalone || floating || selected)
    // Closing (menu or middle-click) hides a panel, which the window menu brings back; it removes a
    // canvas, never the last.
    val canClose = canvas == null || workspace.canvases.size > 1
    val close = {
        if (canvas != null) viewModel.closeCanvas(canvas.id) else session.setModuleVisible(id, false)
    }
    val tab = !standalone && !floating
    Row(modifier.height(22.dp)
        .then(if (id == "history") Modifier.tutorialTarget(TutorialTargetId.HISTORY_TAB) else Modifier)
        .clip(if (standalone) RoundedCornerShape(0.dp) else RoundedCornerShape(topStart = Corners.Control, topEnd = Corners.Control))
        .hoverable(interaction)
        .background(when {
            standalone -> if (hovered) colors.controlHover else colors.panelElevated
            selected -> colors.panelBackground
            hovered -> colors.controlHover.copy(alpha = .6f)
            else -> Color.Transparent
        })
        .drawBehind {
            if (!standalone && selected) {
                drawLine(colors.accent, Offset(0f, 1.dp.toPx()),
                    Offset(size.width, 1.dp.toPx()), 2.dp.toPx())
            } else if (standalone) {
                drawLine(colors.divider, Offset(0f, size.height - .5.dp.toPx()),
                    Offset(size.width, size.height - .5.dp.toPx()), .5.dp.toPx())
            }
        }, verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = if (selected || hovered) colors.textPrimary else colors.textMuted,
            style = typography.body.copy(fontSize = if (standalone || floating) 11.sp else 10.5.sp,
                fontWeight = if (standalone || selected) FontWeight.Medium else FontWeight.Normal),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = (if (tab) Modifier.widthIn(max = 120.dp) else Modifier.weight(1f))
                // The move cursor appears only once a drag passes the slop; until then the
                // cursor reflects what a click does (switch tab vs. nothing).
                .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(when {
                    session.dragging == id -> Cursor.MOVE_CURSOR
                    tab && !selected -> Cursor.HAND_CURSOR
                    else -> Cursor.DEFAULT_CURSOR
                })))
                .onPointerEvent(PointerEventType.Press) { event ->
                    when (event.button) {
                        PointerButton.Secondary -> { menu = true; event.changes.forEach { it.consume() } }
                        PointerButton.Tertiary -> { if (canClose) close(); event.changes.forEach { it.consume() } }
                        else -> {}
                    }
                }
                .dockDragSource(session, id, floatingWindow, title) { session.begin(id, title, floatingWindow, colors) }
                .clickable(indication = null, interactionSource = null) {
                    onSelect()
                    if (canvas != null) viewModel.focusCanvas(canvas.id)
                }
                .padding(horizontal = if (tab) 10.dp else 7.dp, vertical = 2.dp))
        if (showCanvasTools) {
            // Edit / Preview is picked from the canvas's own mode menu, with the editing modes.
            Box(Modifier.tutorialTarget(TutorialTargetId.VIEW_OPTIONS_MENU)) {
                CanvasModeChip(
                    label = "${tr("tab.options.short")} \u25BE",
                    active = canvas.view != canvas.mode.defaultViewOptions(),
                    modifier = Modifier,
                    onClick = {
                        viewModel.focusCanvas(canvas.id)
                        viewMenu = true
                    },
                )
                TabStripDropdown(expanded = viewMenu, onDismissRequest = { viewMenu = false }) {
                    val editor = viewModel.canvasEditorFor(canvas.id)
                    val pins by AppSettings.canvasRailFlow.collectAsState()
                    CanvasViewMenuItems(
                        options = canvas.view,
                        onOptionsChange = { viewModel.setCanvasViewOptions(canvas.id, it, canvas.mode) },
                        onDismiss = { viewMenu = false },
                        content = CanvasViewContent.of(state, canvas.mode,
                            skeleton = canvas.mode == CanvasMode.EDIT && editor.committedSkeleton != null),
                        pins = pins,
                        onPinsChange = { AppSettings.canvasRail = it },
                        skinWeights = editor.showSkeletonWeights,
                        onSkinWeightsChange = { editor.showSkeletonWeights = it },
                        onReset = {
                            viewMenu = false
                            viewModel.resetCanvasViewOptions(canvas.id, canvas.mode)
                        },
                    )
                }
            }
            Box {
                CanvasModeChip(
                    label = "${tr("canvas.background.short")} \u25BE",
                    active = state.canvasBackground != CanvasBackground(),
                    modifier = Modifier,
                    onClick = { backgroundMenu = true },
                )
                TabStripDropdown(expanded = backgroundMenu, onDismissRequest = { backgroundMenu = false }) {
                    CanvasBackgroundMenuItems(state.canvasBackground, viewModel::setCanvasBackground)
                }
            }
        }
        if (floating) {
            DockHeaderIcon({ session.returnToDock(id) }) {
                Text("↙", color = colors.textMuted, fontSize = 11.sp)
            }
        }
        ContextMenuPopup(expanded = menu, onDismissRequest = { menu = false }, width = 196.dp) {
            section(title)
            action(tr(if (floating) "dock.return" else "dock.detach"), onClick = {
                menu = false
                if (floating) session.returnToDock(id) else session.detach(id)
            })
            if (canClose || siblings.size > 1) {
                divider()
                if (canClose) {
                    action(
                        label = tr(if (canvas != null) "window.closeCanvas" else "dock.close"),
                        icon = { IconClose(Modifier.size(10.dp), it) },
                        onClick = { menu = false; close() },
                    )
                }
                if (siblings.size > 1) {
                    // Other tabs of the group are hidden, not destroyed, so a canvas among them keeps its view.
                    action(tr("dock.closeOthers"), onClick = {
                        menu = false
                        siblings.filter { it != id }.forEach { session.setModuleVisible(it, false) }
                        onSelect()
                    })
                    action(tr("dock.closeAll"), onClick = {
                        menu = false
                        siblings.forEach { session.setModuleVisible(it, false) }
                    })
                }
            }
        }
    }
}

/**
 * Presses that travel past [DockDragSlop] drag a dock tab or group: [begin] starts the session's drag, which then
 * follows the pointer and drops on release.
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.dockDragSource(session: DockSession, vararg keys: Any?, begin: () -> Unit): Modifier =
    pointerInput(session, *keys) {
        val slop = DockDragSlop.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (currentEvent.button != null && currentEvent.button != PointerButton.Primary) return@awaitEachGesture
            // A press only becomes a drag once it travels well past the usual slop, so a
            // slightly shaky click still switches tabs instead of tearing one off.
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                if (!change.pressed) return@awaitEachGesture
                if ((change.position - down.position).getDistance() > slop) {
                    change.consume()
                    break
                }
            }
            begin()
            try {
                val released = drag(down.id) { it.consume(); session.track() }
                if (released) { session.track(); session.finish() } else session.cancel()
            } catch (e: kotlinx.coroutines.CancellationException) {
                session.cancel()
                throw e
            }
        }
    }

/** A small square button at the end of a floating dock header. */
@Composable
private fun DockHeaderIcon(onClick: () -> Unit, content: @Composable () -> Unit) {
    val colors = LocalToolColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(Modifier.size(14.dp).clip(RoundedCornerShape(3.dp))
        .background(if (hovered) colors.controlHover else Color.Transparent)
        .hoverable(interaction)
        .handCursor()
        .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center) {
        content()
    }
}

@Composable
private fun CanvasModeChip(label: String, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    Text(
        text = label,
        color = if (active) colors.textPrimary else colors.textMuted,
        style = typography.body.copy(fontSize = 10.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal),
        maxLines = 1,
        modifier = modifier
            .handCursor()
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp),
    )
}

private fun canvasHeaderTitle(canvas: CanvasWindowState, workspace: EditorWorkspace): String {
    val index = workspace.canvases.indexOfFirst { it.id == canvas.id }
    val base = tr("dock.canvas")
    return if (workspace.canvases.size > 1 && index >= 0) "$base ${index + 1}" else base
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
			editSession = canvas.editSession.copy(presentation = canvas.editSession.presentation.copy(
				parameterValues = next.editSession.presentation.parameterValues, previewParameterValues = next.editSession.presentation.previewParameterValues)),
			previewSession = canvas.previewSession.copy(presentation = canvas.previewSession.presentation.copy(
				parameterValues = next.previewSession.presentation.parameterValues, previewParameterValues = next.previewSession.presentation.previewParameterValues)),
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
		"simulation" -> io.github.psd2live.ui.views.simulation.SimulationPanelView(vm, state)
        "interior" -> InteriorPanelView(vm,state)
		"shadow" -> io.github.psd2live.ui.views.shadow.ShadowPanelView(vm, state)
		"atlas" -> io.github.psd2live.ui.views.texture.AtlasPageView(state, vm)
		"texture" -> io.github.psd2live.ui.views.texture.TextureInspectorPanel(state, vm)
		"materials" -> Box(Modifier.fillMaxSize().graphicsLayer { clip = true }) { MaterialsPanel(state, vm) }
	}
}

private class PanelCornerSpandrels {
	val tl = Path()
	val tr = Path()
	val br = Path()
	val bl = Path()
	var cachedW = -1f
	var cachedH = -1f
	var cachedR = -1f

	fun ensure(w: Float, h: Float, r: Float) {
		if (w == cachedW && h == cachedH && r == cachedR) return
		cachedW = w
		cachedH = h
		cachedR = r
		val d = r * 2f

		tl.reset()
		tl.fillType = PathFillType.EvenOdd
		tl.addRect(Rect(0f, 0f, r, r))
		tl.moveTo(0f, r)
		tl.arcTo(Rect(0f, 0f, d, d), 180f, 90f, false)
		tl.lineTo(r, r)
		tl.close()

		tr.reset()
		tr.fillType = PathFillType.EvenOdd
		tr.addRect(Rect(w - r, 0f, w, r))
		tr.moveTo(w - r, 0f)
		tr.arcTo(Rect(w - d, 0f, w, d), 270f, 90f, false)
		tr.lineTo(w - r, r)
		tr.close()

		br.reset()
		br.fillType = PathFillType.EvenOdd
		br.addRect(Rect(w - r, h - r, w, h))
		br.moveTo(w, h - r)
		br.arcTo(Rect(w - d, h - d, w, h), 0f, 90f, false)
		br.lineTo(w - r, h - r)
		br.close()

		bl.reset()
		bl.fillType = PathFillType.EvenOdd
		bl.addRect(Rect(0f, h - r, r, h))
		bl.moveTo(r, h)
		bl.arcTo(Rect(0f, h - d, d, h), 90f, 90f, false)
		bl.lineTo(r, h - r)
		bl.close()
	}
}

/**
 * Rounded dock card without promoting a RenderNode ([Modifier.clip] leaves child [LiveCompositedHole] coordinates
 * stale when a sibling dock collapses) AND without `SkCanvas.clipPath` (`clipPath` on `samples = 0` rasterizes and
 * uploads a full-panel CPU software alpha clip mask on every frame). Uses hardware-scissor `clipRect`, four cached
 * tiny `r × r` corner spandrel masks when the window backdrop is opaque (or analytic `SkCanvas.clipRRect` when
 * transparent), and draws the 1dp rounded border in one pass.
 */
@Composable
private fun Modifier.panelCardWithoutLayer(
	cornerRadius: Dp,
	panelBackground: Color,
	maskBackground: Color,
	borderColor: Color,
): Modifier {
	val spandrels = remember { PanelCornerSpandrels() }
	return drawWithContent {
		val w = size.width
		val h = size.height
		if (w <= 0f || h <= 0f) return@drawWithContent
		val r = cornerRadius.toPx().coerceAtMost(minOf(w, h) * 0.5f)
		val stroke = 1.dp.toPx()
		val halfStroke = stroke * 0.5f
		if (maskBackground.alpha >= 0.999f) {
			clipRect(0f, 0f, w, h) {
				drawRect(panelBackground)
				this@drawWithContent.drawContent()
				if (r > 0.5f) {
					spandrels.ensure(w, h, r)
					drawPath(spandrels.tl, maskBackground)
					drawPath(spandrels.tr, maskBackground)
					drawPath(spandrels.br, maskBackground)
					drawPath(spandrels.bl, maskBackground)
				}
				if (w > stroke && h > stroke) {
					val borderRadius = (r - halfStroke).coerceAtLeast(0f)
					drawRoundRect(
						color = borderColor,
						topLeft = Offset(halfStroke, halfStroke),
						size = Size(w - stroke, h - stroke),
						cornerRadius = CornerRadius(borderRadius, borderRadius),
						style = Stroke(width = stroke),
					)
				}
			}
		} else {
			val skCanvas = drawContext.canvas.skiaCanvas
			val saved = skCanvas.save()
			try {
				skCanvas.clipRRect(org.jetbrains.skia.RRect.makeXYWH(0f, 0f, w, h, r), org.jetbrains.skia.ClipMode.INTERSECT, true)
				drawRect(panelBackground)
				this@drawWithContent.drawContent()
			} finally {
				skCanvas.restoreToCount(saved)
			}
			if (w > stroke && h > stroke) {
				val borderRadius = (r - halfStroke).coerceAtLeast(0f)
				drawRoundRect(
					color = borderColor,
					topLeft = Offset(halfStroke, halfStroke),
					size = Size(w - stroke, h - stroke),
					cornerRadius = CornerRadius(borderRadius, borderRadius),
					style = Stroke(width = stroke),
				)
			}
		}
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
            io.github.psd2live.ui.components.CompactButton(tr("dock.blank.editCanvas"), { viewModel.showCanvas(CanvasMode.EDIT) }, isPrimary = true)
            io.github.psd2live.ui.components.CompactButton(tr("dock.blank.previewCanvas"), { viewModel.showCanvas(CanvasMode.PREVIEW) })
        }
    }
}
