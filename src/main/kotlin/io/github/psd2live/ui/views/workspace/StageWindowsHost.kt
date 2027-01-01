/**
 * Hosts detached companion stage windows backed by the shared view model with custom native-resizable titlebar chrome.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconPin
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.rememberAppIconPainter
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.DesktopStageWindowController
import io.github.psd2live.ui.state.ManagedStageWindow
import io.github.psd2live.ui.state.PRIMARY_CANVAS_ID
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TabCamera
import io.github.psd2live.ui.state.defaultViewOptions
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.utils.LocalNativeTitleBar
import io.github.psd2live.ui.utils.MacShell
import io.github.psd2live.ui.utils.MainWindowModes
import io.github.psd2live.ui.utils.NativeTitleBar
import io.github.psd2live.ui.utils.WindowsWindowChrome
import java.awt.GraphicsEnvironment
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent

/**
 * Hosts every open companion stage window managed by [controller] directly inside the desktop [ApplicationScope].
 * Each window wraps a single Dock module in a native-resizable custom titlebar shell, sharing [viewModel] live.
 */
@Composable
internal fun ApplicationScope.StageWindowsHost(
    controller: DesktopStageWindowController,
    viewModel: PSD2LiveViewModel,
    onExpandMainEditor: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val windows by controller.windows.collectAsState()
    val mainVisible by controller.mainWindowVisible.collectAsState()
    val openWindows = windows.filter { it.snapshot.open }

    for (entry in openWindows) {
        val snap = entry.snapshot
        // Transparency is fixed at AWT window creation, so key on (windowId, transparent).
        key(snap.windowId, snap.transparent) {
            StageCompanionWindow(
                entry = entry,
                state = state,
                viewModel = viewModel,
                controller = controller,
                mainVisible = mainVisible,
                onExpandMainEditor = onExpandMainEditor,
            )
        }
    }
}

private fun initialStagePosition(width: Int, height: Int, staggerIndex: Int): WindowPosition {
    val bounds = runCatching {
        GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
    }.getOrNull() ?: return WindowPosition(Alignment.Center)
    val baseX = bounds.x + ((bounds.width - width) / 2).coerceAtLeast(24)
    val baseY = bounds.y + ((bounds.height - height) / 2).coerceAtLeast(24)
    val step = 44 * (staggerIndex % 6)
    val offsetX = if (staggerIndex == 0) 0 else if (staggerIndex % 2 == 1) 240 + step else -240 - step
    val x = (baseX + offsetX).coerceIn(bounds.x + 16, (bounds.x + bounds.width - width - 16).coerceAtLeast(bounds.x + 16))
    val y = (baseY + step / 2).coerceIn(bounds.y + 16, (bounds.y + bounds.height - height - 16).coerceAtLeast(bounds.y + 16))
    return WindowPosition(x.dp, y.dp)
}

@Composable
private fun ApplicationScope.StageCompanionWindow(
    entry: ManagedStageWindow,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    controller: DesktopStageWindowController,
    mainVisible: Boolean,
    onExpandMainEditor: () -> Unit,
) {
    val snap = entry.snapshot
    val windowState = rememberWindowState(
        position = remember(snap.windowId) { initialStagePosition(snap.width, snap.height, entry.staggerIndex) },
        size = DpSize(snap.width.dp, snap.height.dp),
    )
    LaunchedEffect(entry.sizeRevision) {
        windowState.size = DpSize(snap.width.dp, snap.height.dp)
    }

    val undecorated = snap.transparent || (
        !NativeTitleBar.supported &&
            !MacShell.active &&
            !NativeTitleBar.useSystemTitleBar(snap.transparent)
        )

    Window(
        onCloseRequest = { controller.dismissWindowByUser(snap.windowId) },
        title = snap.title,
        icon = rememberAppIconPainter(),
        state = windowState,
        undecorated = undecorated,
        transparent = snap.transparent,
        alwaysOnTop = snap.alwaysOnTop,
    ) {
        if (MacShell.active && !window.isUndecorated && !NativeTitleBar.supported) {
            MacShell.installChrome(window)
        }
        val nativeTitleBar = remember(window) {
            if (window.isUndecorated || MainWindowModes.isLinux || !NativeTitleBar.supported) null
            else NativeTitleBar.install(window)
        }

        DisposableEffect(window, snap.windowId, snap.module) {
            controller.attachStageWindow(snap.windowId, window, snap.module)
            val resizeListener = object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent?) {
                    if (window.width > 0 && window.height > 0) {
                        controller.noteUserResized(snap.windowId, window.width, window.height)
                    }
                }
            }
            window.addComponentListener(resizeListener)
            onDispose {
                window.removeComponentListener(resizeListener)
                controller.detachStageWindow(snap.windowId, window)
                SkiaGpu.disposeWindow(window)
            }
        }

        LaunchedEffect(window) {
            withFrameNanos { }
            kotlinx.coroutines.delay(500L)
            AppSettings.finishGraphicsStartupSession()
        }

        LaunchedEffect(entry.focusToken) {
            if (entry.focusToken > 0L) {
                DesktopStageWindowController.raiseAwtWindow(window)
            }
        }

        CompositionLocalProvider(
            LocalAwtWindow provides window,
            LocalNativeTitleBar provides nativeTitleBar,
        ) {
            CompactToolTheme(
                colors = state.toolColors,
                uiScale = AppSettings.uiScale,
                fontScale = AppSettings.fontScale,
            ) {
                val colors = LocalToolColors.current
                val bgArgb = colors.panelBackground.toSkiaArgb()
                val borderArgb = colors.border.toSkiaArgb()
                val gpuPrimary by SkiaGpu.primaryFlow.collectAsState()
                val gpuChanges by SkiaGpu.contextChanges.collectAsState()

                val syncChrome: () -> Unit = {
                    SkiaGpu.setBackdrop(window, if (snap.transparent) 0 else bgArgb)
                    if (window.isDisplayable) {
                        WindowsWindowChrome.apply(
                            window = window,
                            rounded = !snap.transparent,
                            darkTheme = state.darkTheme,
                            windowBackgroundArgb = bgArgb,
                            borderArgb = borderArgb,
                            transparent = snap.transparent,
                        )
                    }
                }

                DisposableEffect(window) {
                    val listener = object : WindowAdapter() {
                        override fun windowOpened(e: WindowEvent?) = syncChrome()
                    }
                    window.addWindowListener(listener)
                    onDispose { window.removeWindowListener(listener) }
                }

                LaunchedEffect(window, gpuPrimary, gpuChanges, state.darkTheme, bgArgb, borderArgb, snap.transparent) {
                    syncChrome()
                    java.awt.EventQueue.invokeLater { syncChrome() }
                }

                val outerBg = if (snap.transparent) colors.panelBackground.copy(alpha = 0f) else colors.panelBackground
                val needsOuterBorder = window.isUndecorated && !snap.transparent
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(outerBg)
                        .then(if (needsOuterBorder) Modifier.border(1.dp, colors.border) else Modifier),
                ) {
                    StageTitleBarShell(
                        title = snap.title,
                        alwaysOnTop = snap.alwaysOnTop,
                        darkTheme = state.darkTheme,
                        mainVisible = mainVisible,
                        nativeTitleBar = nativeTitleBar,
                        onExpandMainEditor = onExpandMainEditor,
                        onTogglePin = { controller.toggleAlwaysOnTop(snap.windowId) },
                        onClose = { controller.dismissWindowByUser(snap.windowId) },
                    )

                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        StageModulePane(
                            moduleId = snap.module,
                            state = state,
                            viewModel = viewModel,
                            controller = controller,
                            transparent = snap.transparent,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FrameWindowScope.StageTitleBarShell(
    title: String,
    alwaysOnTop: Boolean,
    darkTheme: Boolean,
    mainVisible: Boolean,
    nativeTitleBar: NativeTitleBar?,
    onExpandMainEditor: () -> Unit,
    onTogglePin: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val density = LocalDensity.current
    val systemTitleBar = !window.isUndecorated && NativeTitleBar.useSystemTitleBar(transparent = false)

    var nativeInsets by remember(nativeTitleBar) { mutableStateOf(0.dp to 0.dp) }
    if (nativeTitleBar != null) {
        LaunchedEffect(nativeTitleBar, darkTheme) {
            nativeTitleBar.setDarkControls(darkTheme)
            nativeTitleBar.height = 32f
            val scale = window.graphicsConfiguration?.defaultTransform?.scaleX?.toFloat() ?: 1f
            val toDp = { inset: Float -> with(density) { (inset * scale).toDp() } }
            nativeInsets = toDp(nativeTitleBar.leftInset) to toDp(nativeTitleBar.rightInset)
        }
    }

    fun Modifier.nativeBarHitTest(client: Boolean): Modifier = if (nativeTitleBar == null) {
        this
    } else {
        pointerInput(nativeTitleBar, client) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type != PointerEventType.Exit && event.type != PointerEventType.Scroll) {
                        nativeTitleBar.forceHitTest(client)
                    }
                }
            }
        }
    }

    val headerRow: @Composable () -> Unit = {
        Row(
            Modifier
                .fillMaxWidth()
                .height(32.dp)
                .background(colors.panelElevated)
                .nativeBarHitTest(client = false)
                .padding(horizontal = Spacing.Margin),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
        ) {
            if (nativeInsets.first > 0.dp) {
                Spacer(Modifier.width(nativeInsets.first))
            }
            Text(
                text = title,
                style = typography.header,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(
                Modifier.nativeBarHitTest(client = true),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
            ) {
                if (!mainVisible) {
                    CompactButton(
                        text = tr("stage.action.openEditor"),
                        onClick = onExpandMainEditor,
                        height = 22.dp,
                    )
                }
                CompactIconButton(
                    onClick = onTogglePin,
                    tooltip = tr("stage.action.pin"),
                    size = 22.dp,
                ) {
                    IconPin(
                        pinned = alwaysOnTop,
                        modifier = Modifier.size(13.dp),
                        tint = if (alwaysOnTop) colors.accent else colors.textMuted,
                    )
                }
                if (nativeTitleBar == null && !systemTitleBar) {
                    CompactIconButton(
                        onClick = onClose,
                        tooltip = tr("stage.action.close"),
                        size = 22.dp,
                    ) {
                        IconClose(
                            modifier = Modifier.size(12.dp),
                            tint = colors.textMuted,
                        )
                    }
                }
            }
            if (nativeInsets.second > 0.dp) {
                Spacer(Modifier.width(nativeInsets.second))
            }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        if (nativeTitleBar == null && !systemTitleBar) {
            WindowDraggableArea { headerRow() }
        } else {
            headerRow()
        }
        Divider(color = colors.divider, thickness = 1.dp)
    }
}

@Composable
private fun StageModulePane(
    moduleId: String,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    controller: DesktopStageWindowController,
    transparent: Boolean,
) {
    val colors = LocalToolColors.current
    if (moduleId == "preview") {
        // Bind to an actual CanvasMode.PREVIEW canvas so requestSdkFrame drives live p2lrt/Cubism rendering.
        val previewCanvas = state.activeWorkspace.canvases.firstOrNull { it.mode == CanvasMode.PREVIEW }
        LaunchedEffect(state.projectOpenGeneration, state.activeWorkspace.id, previewCanvas == null) {
            if (previewCanvas == null) {
                controller.ensurePreviewCanvasId()
            }
        }
        val activePreviewCanvas = previewCanvas
            ?: state.activeWorkspace.canvases.firstOrNull { it.id == PRIMARY_CANVAS_ID }
        val canvasId = activePreviewCanvas?.id ?: PRIMARY_CANVAS_ID
        val previewSession = activePreviewCanvas?.previewSession
        val camera = previewSession?.camera ?: TabCamera()
        val viewOptions = previewSession?.view ?: CanvasMode.PREVIEW.defaultViewOptions()
        Box(
            Modifier
                .fillMaxSize()
                .then(if (transparent) Modifier else Modifier.background(colors.panelBackground)),
        ) {
            CanvasViewportComposable(
                mode = CanvasMode.PREVIEW,
                state = state,
                viewModel = viewModel,
                canvasId = canvasId,
                viewOptions = viewOptions,
                cameraZoom = camera.zoom,
                cameraPanX = camera.panX,
                cameraPanY = camera.panY,
                modifier = Modifier.fillMaxSize(),
            )
        }
        return
    }
    Box(Modifier.fillMaxSize().background(colors.panelBackground)) {
        DockModuleContent(moduleId, state, viewModel)
    }
}
