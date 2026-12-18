package io.github.psd2live

import io.github.psd2live.application.run

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import androidx.compose.ui.window.application
import io.github.psd2live.agent.AgentMcpController
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.I18n
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.UiFailureReports
import io.github.psd2live.ui.state.reportingWindowExceptionHandler
import io.github.psd2live.ui.views.PSD2LiveApp
import io.github.psd2live.ui.utils.LocalNativeTitleBar
import io.github.psd2live.ui.utils.MainWindowModes
import io.github.psd2live.ui.utils.NativeTitleBar
import io.github.psd2live.ui.state.WindowMode
import androidx.compose.ui.window.WindowPlacement
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JOptionPane
import kotlinx.coroutines.launch
import kotlin.io.path.absolutePathString
import kotlin.system.exitProcess

import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.Alignment
import io.github.psd2live.ui.state.AppSettings

fun main(arguments: Array<String>) {
	// Opt-in JBR 25 native Wayland toolkit on Linux (must be set before AWT initializes).
	if (System.getProperty("os.name").orEmpty().contains("linux", ignoreCase = true) &&
		System.getProperty("awt.toolkit.name").isNullOrBlank() &&
		System.getenv("PSD2LIVE_WAYLAND")?.equals("1", ignoreCase = true) == true
	) {
		System.setProperty("awt.toolkit.name", "WLToolkit")
	}
	System.setProperty("sun.java2d.uiScale.enabled", "true")
	// The name macOS shows in the menu bar and Dock instead of the main class; read when AWT starts.
	System.setProperty("apple.awt.application.name", "PSD2Live")
	if (io.github.psd2live.ui.utils.MacShell.active) {
		System.setProperty("apple.laf.useScreenMenuBar", "true")
		System.setProperty("apple.awt.application.appearance", "system")
	}
	installUtf8StdStreams()
	configureLanguage(arguments)
	val command = commandArguments(arguments)
	val filesToOpen = io.github.psd2live.ui.utils.MacShell.guiFiles(command)
	if (filesToOpen != null) {
		SessionLog.install(Path.of(System.getProperty("user.home"), ".psd2live", "logs"))
		io.github.psd2live.render.NativeLibraryPaths.configureBeforeGraphics()
		// Canvases draw on the GPU in Skia's own OpenGL context, so Skia must draw the window with OpenGL; the editor
		// starts with the user's graphics settings (or progressive safe-mode fallback after an unfinished GPU startup),
		// before its first window.
		val startupGraphics = AppSettings.beginGraphicsStartupSession()
		io.github.psd2live.render.GraphicsSettings.applyAtStartup(startupGraphics)
		filesToOpen.forEach { io.github.psd2live.ui.utils.MacShell.enqueue(it) }
		runGui()
		return
	}
	// CLI and headless MCP paths render images on the CPU and never open a window.
	runHeadlessCli(command)
}

/** The Dock shows the Java icon on macOS: the window icon only reaches the title bar and taskbar elsewhere. */
private fun useAppIconInDock() {
	if (!java.awt.Taskbar.isTaskbarSupported()) return
	val taskbar = java.awt.Taskbar.getTaskbar()
	if (!taskbar.isSupported(java.awt.Taskbar.Feature.ICON_IMAGE)) return
	runCatching {
		Thread.currentThread().contextClassLoader.getResourceAsStream("icons/psd2live.png")
			?.use { javax.imageio.ImageIO.read(it) }?.let { taskbar.iconImage = it }
	}
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun runGui() {
	FreezeWatchdog().start()
	val instanceId = io.github.psd2live.application.AppInstanceRegistry.newInstanceId()
	val instanceLock = try {
		AppInstanceLock.acquireInstance(WorkspaceStore.defaultRoot(), instanceId)
	} catch (failure: IOException) {
		System.err.println("Instance lock unavailable, continuing without it: ${failure.message}")
		null
	}
	val instanceRegistry = io.github.psd2live.application.AppInstanceRegistry(currentInstanceId = instanceId)
	val mainFrameRef = java.util.concurrent.atomic.AtomicReference<java.awt.Frame?>()
	val ipcServer = io.github.psd2live.application.InstanceIpcServer(onFocusRequested = {
		javax.swing.SwingUtilities.invokeLater {
			val frame = mainFrameRef.get() ?: return@invokeLater
			if ((frame.extendedState and java.awt.Frame.ICONIFIED) != 0) {
				frame.extendedState = frame.extendedState and java.awt.Frame.ICONIFIED.inv()
			}
			frame.isVisible = true
			frame.toFront()
			frame.requestFocus()
			// Brief alwaysOnTop toggle helps raise the window reliably on Windows when another process requests focus.
			if (frame.isAlwaysOnTopSupported && !frame.isAlwaysOnTop) {
				frame.isAlwaysOnTop = true
				frame.isAlwaysOnTop = false
			}
		}
	})
	runCatching { ipcServer.start() }.onSuccess { port ->
		instanceRegistry.updateIpc(port, ipcServer.token)
	}.onFailure { failure ->
		System.err.println("Instance IPC unavailable: ${failure.message}")
	}
	instanceRegistry.publish()

	AppSettings.beginCanvasBackgroundSession()
	val viewModel = PSD2LiveViewModel()
	val failureReports = UiFailureReports()
	val agentWorkspace = DesktopWorkspace(viewModel, instanceId = instanceId, instanceRegistry = instanceRegistry)
	viewModel.attachWorkspace(agentWorkspace)
	viewModel.attachInstanceRegistry(instanceRegistry)
	val agentMcp = AgentMcpController(agentWorkspace, observer = viewModel.agentCallObserver, instanceRegistry = instanceRegistry)
	agentMcp.start()
	viewModel.operationDocs = agentMcp::operationDocs
	viewModel.watchAgentMcp(agentMcp.status)

	// Both close() calls are idempotent, so the hook (Ctrl+C, SIGTERM, logoff) and the normal exit can race.
	val shutdown = {
		runCatching { viewModel.close() }
		runCatching { agentMcp.close() }
		runCatching { ipcServer.close() }
		runCatching { instanceRegistry.close() }
		Unit
	}
	val watchdog = ExitWatchdog()
	val shutdownHook = Thread({
		watchdog.arm()
		shutdown()
	}, "psd2live-shutdown-hook")
	Runtime.getRuntime().addShutdownHook(shutdownHook)

	useAppIconInDock()
	var status = 0
	// Set when the user quits through the save-or-discard prompt; any other end (a crash, a kill) keeps the
	// recovery marker so the next start offers the unsaved edits back.
	val quitByUser = AtomicBoolean(false)
	try {
		// Exit from main rather than letting Compose call System.exit on the EDT, which would block
		// the EDT while the shutdown hooks run.
		application(exitProcessOnExit = false) {
			// Application lifetime: replacing a window for language/transparency must not cancel an open.
			LaunchedEffect(viewModel) {
				io.github.psd2live.ui.utils.MacShell.consumeFiles(viewModel::openExternalFile)
			}
			val defaultExceptionHandlers = LocalWindowExceptionHandlerFactory.current
			val exceptionHandlers = remember(defaultExceptionHandlers) {
				WindowExceptionHandlerFactory { window ->
					reportingWindowExceptionHandler(defaultExceptionHandlers.exceptionHandler(window)) { failure ->
						failureReports.record(failure, "compose-window")
						viewModel.addLog(failure.message ?: failure.javaClass.name,
							level = io.github.psd2live.ui.state.LogLevel.ERROR,
							source = io.github.psd2live.ui.state.LogSource.SYSTEM, tag = "UI",
							detail = "${failureReports.path}\n${failure.stackTraceToString()}")
					}
				}
			}
			// Opens in the mode it last closed in, already at that mode's bounds; windowed is the saved size centred. A
			// native frame maximizes the system's way, restoring to the windowed bounds.
			val windowState = remember {
				val nativeMaximized = AppSettings.windowMode == WindowMode.MAXIMIZED && (NativeTitleBar.supported || MainWindowModes.isLinux) &&
					!viewModel.uiState.value.canvasBackground.windowTransparent
				val bounds = MainWindowModes.initialBounds(if (nativeMaximized || MainWindowModes.isLinux) WindowMode.WINDOWED else AppSettings.windowMode,
					AppSettings.windowWidth, AppSettings.windowHeight)
				val placement = if (nativeMaximized) WindowPlacement.Maximized else WindowPlacement.Floating
				if (bounds == null) WindowState(placement, position = WindowPosition(Alignment.Center), size = DpSize(AppSettings.windowWidth.dp, AppSettings.windowHeight.dp))
				else WindowState(placement, position = WindowPosition(bounds.x.dp, bounds.y.dp), size = DpSize(bounds.width.dp, bounds.height.dp))
			}
			val mainFrame = remember { mainFrameRef }
			val closeScope = rememberCoroutineScope()
			val closeApp: () -> Unit = {
				viewModel.withSavedChanges {
					if (!quitByUser.compareAndSet(false, true)) return@withSavedChanges
					mainFrame.get()?.let { MainWindowModes.windowedSize(it) }?.let { AppSettings.rememberWindowSize(it.width.toFloat(), it.height.toFloat()) }
                    agentWorkspace.prepareClose(if (viewModel.state.value.projectDirty)
                        io.github.psd2live.application.WorkspaceCloseReason.DISCARDED
                        else io.github.psd2live.application.WorkspaceCloseReason.SAVED)
					watchdog.arm()
					closeScope.launch {
						try {
							viewModel.closeCubismBeforeWindowDisposal()
							SkiaGpu.disposeAllWindows()
						} finally {
							exitApplication()
						}
					}
				}
			}
			// macOS quits through the app menu and Cmd+Q, which would otherwise exit without asking to save.
			val currentCloseApp by rememberUpdatedState(closeApp)
			DisposableEffect(Unit) {
				val desktop = if (java.awt.Desktop.isDesktopSupported()) java.awt.Desktop.getDesktop()
					.takeIf { it.isSupported(java.awt.Desktop.Action.APP_QUIT_HANDLER) } else null
				desktop?.setQuitHandler { _, response ->
					response.cancelQuit()
					javax.swing.SwingUtilities.invokeLater { currentCloseApp() }
				}
				if (io.github.psd2live.ui.utils.MacShell.active) {
					desktop?.takeIf { it.isSupported(java.awt.Desktop.Action.APP_ABOUT) }?.setAboutHandler {
						javax.swing.SwingUtilities.invokeLater {
							javax.swing.JOptionPane.showMessageDialog(null, "PSD2Live ${io.github.psd2live.AppVersion.value}", tr("app.title"),
								javax.swing.JOptionPane.INFORMATION_MESSAGE)
						}
					}
					desktop?.takeIf { it.isSupported(java.awt.Desktop.Action.APP_PREFERENCES) }?.setPreferencesHandler {
						javax.swing.SwingUtilities.invokeLater { io.github.psd2live.ui.utils.MacShell.actions.onShowSettings() }
					}
					desktop?.takeIf { it.isSupported(java.awt.Desktop.Action.APP_OPEN_FILE) }?.setOpenFileHandler { event ->
						event.files.forEach { io.github.psd2live.ui.utils.MacShell.enqueue(it.absolutePath) }
					}
				}
				onDispose { desktop?.setQuitHandler(null) }
			}
			val transparent by remember {
				derivedStateOf { viewModel.uiState.value.canvasBackground.windowTransparent }
			}
			val language by remember {
				derivedStateOf { viewModel.uiState.value.currentLanguage }
			}
			var windowPresentation by remember { mutableStateOf(transparent to language) }
			LaunchedEffect(viewModel) {
				snapshotFlow { transparent to language }.collect { requested ->
					if (quitByUser.get() || requested == windowPresentation) return@collect
					viewModel.replacePreviewWindow {
						if (quitByUser.get()) false else {
							// Keep the old context current until Cubism has released its native handles there.
							val latest = transparent to language
							if (latest != windowPresentation) {
								mainFrame.get()?.let(SkiaGpu::releasePrimary)
								SkiaGpu.disposeAllWindows()
								windowPresentation = latest
							}
							true
						}
					}
				}
			}
			val (windowTransparent, windowLanguage) = windowPresentation
			// A window's transparency cannot change once it is shown, so switching the canvas
			// background to or from transparent replaces the window; windowState keeps its bounds. The system only
			// lets an undecorated window be transparent, so that one draws its whole title bar. Otherwise the window
			// keeps its native frame: the JetBrains runtime draws under a custom title bar, and the Mac shell draws
			// the app bar in the system title-bar area.
			// A language switch replaces it too: text is read through tr() wherever it is composed,
			// remembered, or handed to Swing, so only a fresh composition shows none of the old language.
			CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides exceptionHandlers) {
				key(windowTransparent, windowLanguage) {
					Window(
						onCloseRequest = closeApp,
						title = tr("app.title"),
						icon = painterResource("icons/psd2live.png"),
						state = windowState,
						undecorated = windowTransparent || (!NativeTitleBar.supported && !io.github.psd2live.ui.utils.MacShell.active &&
							!NativeTitleBar.useSystemTitleBar(windowTransparent)),
						transparent = windowTransparent,
					) {
						if (io.github.psd2live.ui.utils.MacShell.active && !window.isUndecorated && !NativeTitleBar.supported) {
							io.github.psd2live.ui.utils.MacShell.installChrome(window)
						}
						val titleBar = remember(window) {
							if (window.isUndecorated || MainWindowModes.isLinux || !NativeTitleBar.supported) null else NativeTitleBar.install(window)
						}
						DisposableEffect(window) {
							mainFrame.set(window)
							val focusListener = object : java.awt.event.WindowFocusListener {
								override fun windowGainedFocus(e: java.awt.event.WindowEvent?) {
									instanceRegistry.markActive()
								}
								override fun windowLostFocus(e: java.awt.event.WindowEvent?) = Unit
							}
							window.addWindowFocusListener(focusListener)
							val uninstall = MainWindowModes.install(window)
							onDispose {
								window.removeWindowFocusListener(focusListener)
								SkiaGpu.disposeWindow(window)
								uninstall()
								mainFrame.compareAndSet(window, null)
							}
						}
						val windowMode by AppSettings.windowModeFlow.collectAsState()
						LaunchedEffect(window, windowMode) { MainWindowModes.apply(window, windowMode) }
						androidx.compose.runtime.CompositionLocalProvider(io.github.psd2live.ui.views.LocalAwtWindow provides window,
							LocalNativeTitleBar provides titleBar) {
							PSD2LiveApp(
								viewModel = viewModel,
								window = window,
								windowState = windowState,
								onCloseRequest = closeApp,
								agentMcp = agentMcp,
							)
						}
					}
				}
			}
		}
	} catch (failure: Throwable) {
		runCatching { failureReports.record(failure, "application") }.onFailure { it.printStackTrace() }
		failure.printStackTrace()
		status = 1
	}
	watchdog.arm()
	shutdown()
	if (status == 0 && quitByUser.get()) {
		runCatching { AppSettings.finishGraphicsStartupSession() }.onFailure { it.printStackTrace() }
		runCatching { AppSettings.finishCanvasBackgroundSession() }.onFailure { it.printStackTrace() }
	}
	runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
	instanceLock?.close()
	// AWT, Skiko and pooled threads would otherwise keep the JVM alive.
	exitProcess(status)
}

/**
 * Halts the JVM when an exit stalls, since a hung hook or window would otherwise keep the process,
 * and with it the instance lock, alive until it is killed by hand. Built at startup, so arming it
 * loads nothing.
 */
private class ExitWatchdog {
	private val thread = Thread({
		try {
			Thread.sleep(EXIT_TIMEOUT_MILLIS)
		} catch (_: InterruptedException) {
		}
		System.err.println("PSD2Live did not exit within ${EXIT_TIMEOUT_MILLIS / 1000} s; halting.")
		Runtime.getRuntime().halt(1)
	}, "psd2live-exit-watchdog").apply { isDaemon = true }
	private val armed = AtomicBoolean(false)

	fun arm() {
		if (armed.compareAndSet(false, true)) thread.start()
	}

	private companion object {
		// Above the longest clean exit: MCP stop, the recovery-write flush and the Cubism shutdown.
		const val EXIT_TIMEOUT_MILLIS = 15_000L
	}
}
