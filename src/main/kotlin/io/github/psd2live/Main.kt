/**
 * Desktop application entry point launching GUI, companion MCP server, or headless CLI execution paths.
 */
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
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import androidx.compose.ui.window.application
import io.github.psd2live.agent.AgentCapabilityScope
import io.github.psd2live.agent.AgentMcpConfig
import io.github.psd2live.agent.AgentMcpController
import io.github.psd2live.agent.AgentMcpCredentials
import io.github.psd2live.agent.AgentMcpService
import io.github.psd2live.agent.AgentToolShape
import io.github.psd2live.application.AppInstanceRegistry
import io.github.psd2live.application.RunningInstanceInfo
import io.github.psd2live.application.StageWindowSpec
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.application.WorkspaceViewCaptureSandbox
import io.github.psd2live.core.CubismSdkPreviewSession
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.state.DesktopStageWindowController
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.views.StageWindowsHost
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.rememberAppIconPainter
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JOptionPane
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.Alignment
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly

fun main(arguments: Array<String>) {
	WindowsProgramSearch.excludeWorkingDirectory()
	// Opt-in JBR 25 native Wayland toolkit on Linux (must be set before AWT initializes).
	if (System.getProperty("os.name").orEmpty().contains("linux", ignoreCase = true) &&
		System.getProperty("awt.toolkit.name").isNullOrBlank() &&
		io.github.psd2live.util.P2lEnv.env("P2L_WAYLAND", "PSD2LIVE_WAYLAND")?.equals("1", ignoreCase = true) == true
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
	val companionLaunch = parseDesktopCompanionLaunch(command)
	if (companionLaunch != null) {
		if (companionLaunch.helpRequested) {
			println(COMPANION_USAGE)
			return
		}
		if (companionLaunch.errorMessage != null) {
			System.err.println(companionLaunch.errorMessage)
			exitProcess(CLI_EXIT_USAGE_ERROR)
		}
		prepareDesktopGraphics(armRecovery = false)
		runGui(companionOptions = companionLaunch.options, companionOpenFile = companionLaunch.openFile)
		return
	}
	val filesToOpen = io.github.psd2live.ui.utils.MacShell.guiFiles(command)
	if (filesToOpen != null) {
		prepareDesktopGraphics(armRecovery = true)
		try {
			filesToOpen.forEach { io.github.psd2live.ui.utils.MacShell.enqueue(it) }
			runGui()
		} finally {
			// Reached only on normal/Java-exception exits; native GPU driver crashes terminate the OS process directly.
			runBestEffort("Main.finishGraphicsStartup") { AppSettings.finishGraphicsStartupSession() }
		}
		return
	}
	// CLI and headless MCP paths render images on the CPU and never open a window.
	runHeadlessCli(command)
}

private const val COMPANION_USAGE = """Usage:
  p2l companion [--port N] [--token T] [--store DIR] [--profile core|full] [--shape minimal|grouped|flat]
                [--scope cubism|p2lrt|all] [--strict-scope] [--capture-dir DIR]
                [--runtime-file FILE] [--pid-file FILE] [--instances-dir DIR] [--no-register-instance]
                [--locale TAG] [--parent-pid PID] [--idle-timeout SEC]

Starts a desktop-capable PSD2Live MCP server without opening the full main editor window.
Agents can selectively pop out interactive preview and Dock module windows via `stage_open` / `stage_close` / `stage_main_window`."""

private data class CompanionLaunch(
	val options: HeadlessMcp.Options? = null,
	val openFile: Path? = null,
	val helpRequested: Boolean = false,
	val errorMessage: String? = null,
)

private fun parseDesktopCompanionLaunch(rawCommand: List<String>): CompanionLaunch? {
	val global = runCatching { extractGlobalCliOptions(rawCommand) }.getOrNull() ?: return null
	val command = global.command
	if (command.isEmpty()) return null
	if (command.first() == "companion") {
		return try {
			val parsed = HeadlessMcp.parseOptions(command)
			if (parsed == null) CompanionLaunch(helpRequested = true)
			else CompanionLaunch(options = parsed)
		} catch (failure: IllegalArgumentException) {
			CompanionLaunch(errorMessage = failure.message ?: COMPANION_USAGE)
		}
	}
	if (command.first() == "server" && command.getOrNull(1) == "start") {
		val subArgs = command.drop(2)
		if ("--companion" !in subArgs || "--daemon" in subArgs || "--help" in subArgs || "-h" in subArgs) {
			return null
		}
		return try {
			val startOpts = ServerCli.parseStartOptions(subArgs, defaultJson = global.jsonOutput)
				?: return CompanionLaunch(helpRequested = true)
			val locale = startOpts.locale?.let { raw ->
				Locale.forLanguageTag(raw.replace('_', '-')).takeIf { it.language.isNotEmpty() }
			}
			CompanionLaunch(
				options = HeadlessMcp.Options(
					port = startOpts.port,
					token = startOpts.token,
					store = startOpts.store,
					profile = startOpts.profile,
					shape = startOpts.shape,
					scope = startOpts.scope,
					strictScope = startOpts.strictScope,
					captureDir = startOpts.captureDir,
					instancesDir = startOpts.instancesDir,
					registerInstance = true,
					locale = locale,
					idleTimeoutSeconds = startOpts.idleTimeoutSeconds,
				),
				openFile = startOpts.openFile,
			)
		} catch (failure: Exception) {
			CompanionLaunch(errorMessage = failure.message ?: ServerCli.USAGE)
		}
	}
	return null
}

@OptIn(androidx.compose.ui.InternalComposeUiApi::class)
private fun prepareDesktopGraphics(armRecovery: Boolean = true) {
	androidx.compose.ui.platform.registerSkikoComposeImplementation()
	SessionLog.install(Path.of(System.getProperty("user.home"), ".psd2live", "logs"))
	io.github.psd2live.render.NativeLibraryPaths.configureBeforeGraphics()
	// Canvases draw on the GPU in Skia's own context, so Skia must start with the user's graphics settings
	// (or progressive safe-mode fallback after an unfinished native GPU startup) before its first window.
	// Companion mode applies stored settings read-only so background MCP sessions never downgrade GUI prefs.
	val startupGraphics = if (armRecovery) AppSettings.beginGraphicsStartupSession() else AppSettings.graphics
	io.github.psd2live.render.GraphicsSettings.applyAtStartup(startupGraphics)
	val effectiveSummary = buildString {
		append("Graphics: path=${startupGraphics.renderPath}")
		if (io.github.psd2live.render.GraphicsSettings.isWindows && startupGraphics.renderPath != io.github.psd2live.render.RenderPath.SOFTWARE) {
			append(", api=${startupGraphics.windowsGraphicsApi}")
		}
		append(", windowCache=${if (io.github.psd2live.render.GraphicsSettings.compositing) "ON" else "OFF"}")
		append(", vsync=${startupGraphics.vsync}")
		if (startupGraphics.canvasAntialiasing != io.github.psd2live.render.CanvasAntialiasing.OFF) {
			append(", canvasAA=${startupGraphics.canvasAntialiasing}")
		}
	}
	println(effectiveSummary)
}

/** The Dock shows the Java icon on macOS: the window icon only reaches the title bar and taskbar elsewhere. */
private fun useAppIconInDock() {
	if (!java.awt.Taskbar.isTaskbarSupported()) return
	val taskbar = java.awt.Taskbar.getTaskbar()
	if (!taskbar.isSupported(java.awt.Taskbar.Feature.ICON_IMAGE)) return
	runBestEffort("Main.dockIcon") {
		val loader = Thread.currentThread().contextClassLoader
		val mac = System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)
		val stream = (if (mac) loader.getResourceAsStream("icons/psd2live-macos.png") else null)
			?: loader.getResourceAsStream("icons/psd2live.png")
		stream?.use { javax.imageio.ImageIO.read(it) }?.let { taskbar.iconImage = it }
	}
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun runGui(
	companionOptions: HeadlessMcp.Options? = null,
	companionOpenFile: Path? = null,
) {
	val companionMode = companionOptions != null
	companionOptions?.locale?.let { Locale.setDefault(it) }
	FreezeWatchdog().start()
	val instanceKind = if (companionMode) RunningInstanceInfo.KIND_COMPANION else RunningInstanceInfo.KIND_GUI
	val instanceId = AppInstanceRegistry.newInstanceId(instanceKind)
	val storeRoot = if (companionOptions != null) {
		(companionOptions.store ?: Path.of(System.getProperty("user.home"), "psd2live-mcp").toAbsolutePath()).also {
			Files.createDirectories(it)
		}
	} else {
		WorkspaceStore.defaultRoot()
	}
	val instanceLock = if (companionMode) {
		null
	} else {
		try {
			AppInstanceLock.acquireInstance(storeRoot, instanceId)
		} catch (failure: IOException) {
			System.err.println("Instance lock unavailable, continuing without it: ${failure.message}")
			null
		}
	}
	val instanceRegistry = if (companionOptions == null || companionOptions.registerInstance) {
		AppInstanceRegistry(
			directory = companionOptions?.instancesDir ?: AppInstanceRegistry.defaultDirectory(),
			currentInstanceId = instanceId,
			kind = instanceKind,
		)
	} else {
		null
	}
	val mainFrameRef = java.util.concurrent.atomic.AtomicReference<java.awt.Frame?>()
	val stageControllerRef = java.util.concurrent.atomic.AtomicReference<DesktopStageWindowController?>()
	val ipcServer = io.github.psd2live.application.InstanceIpcServer(onFocusRequested = {
		val controller = stageControllerRef.get()
		if (controller != null && !controller.mainWindowState().visible) {
			controller.focusActiveOrShowMain()
			return@InstanceIpcServer
		}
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
		instanceRegistry?.updateIpc(port, ipcServer.token)
	}.onFailure { failure ->
		System.err.println("Instance IPC unavailable: ${failure.message}")
	}
	instanceRegistry?.publish()

	AppSettings.beginCanvasBackgroundSession()
	val viewModel = PSD2LiveViewModel()
	val failureReports = UiFailureReports()
	val agentWorkspace = DesktopWorkspace(viewModel, storeRoot = storeRoot, instanceId = instanceId, instanceRegistry = instanceRegistry)
	viewModel.attachWorkspace(agentWorkspace)
	instanceRegistry?.let(viewModel::attachInstanceRegistry)
	if (companionMode) {
		// Companion mode is agent-driven: bypass human onboarding / Start page by default.
		viewModel.leaveStartPage()
	}
	val stageController = DesktopStageWindowController(
		viewModel = viewModel,
		initialMainWindowVisible = !companionMode,
	)
	stageControllerRef.set(stageController)

	var agentMcp: AgentMcpController? = null
	var companionOperations: WorkspaceOperations? = null
	var companionService: AgentMcpService? = null
	if (companionOptions != null) {
		val captureDir = companionOptions.captureDir ?: WorkspaceViewCaptureSandbox.defaultCaptureDirectory()
		val ops = WorkspaceOperations(
			workspace = agentWorkspace,
			instanceRegistry = instanceRegistry,
			captureDirectory = captureDir,
			stageController = stageController,
		)
		companionOperations = ops
		val shape = AgentToolShape.fromKey(companionOptions.shape) ?: AgentToolShape.fromProfile(companionOptions.profile)
		val scope = AgentCapabilityScope.fromKey(companionOptions.scope) ?: AgentCapabilityScope.ALL
		val svc = AgentMcpService(
			workspace = agentWorkspace,
			config = AgentMcpConfig(
				port = companionOptions.port,
				token = companionOptions.token ?: AgentMcpCredentials.generateToken(),
				profile = companionOptions.profile,
				runtimeFile = companionOptions.runtimeFile,
				shape = shape,
				scope = scope,
				strictScope = companionOptions.strictScope,
				captureDirectory = companionOptions.captureDir,
			),
			operations = ops,
			observer = viewModel.agentCallObserver,
		)
		val connection = svc.start()
		companionService = svc
		instanceRegistry?.writeToken(connection.token)
		instanceRegistry?.updateMcp(connection.endpoint, companionOptions.profile.key)
		companionOptions.pidFile?.let { file ->
			file.parent?.let { Files.createDirectories(it) }
			Files.writeString(file, ProcessHandle.current().pid().toString())
		}
		viewModel.operationDocs = { io.github.psd2live.agent.agentOperationDocs(ops.registry.definitions()) }
		println("endpoint ${connection.endpoint}")
		println("token ${connection.token}")
		println("profile ${companionOptions.profile.key}")
		println("store $storeRoot")
		println("capabilities view_sample_motion=${if (CubismSdkPreviewSession.coreAvailable()) "yes" else "no"} stage_windows=yes")
		println("instance $instanceId")
		System.out.flush()
		companionOpenFile?.let { file ->
			kotlinx.coroutines.runBlocking {
				runCatching {
					val target = file.toAbsolutePath().normalize()
					if (target.fileName.toString().endsWith(".psd", ignoreCase = true)) {
						val state = agentWorkspace.snapshot().state
						io.github.psd2live.application.WorkspaceCommands(agentWorkspace).invoke(
							"asset_import_psd",
							kotlinx.serialization.json.buildJsonObject {
								put("path", kotlinx.serialization.json.JsonPrimitive(target.toString()))
								put("discard_unsaved", kotlinx.serialization.json.JsonPrimitive(true))
								put("project_id", kotlinx.serialization.json.JsonNull)
								put("state", kotlinx.serialization.json.JsonPrimitive(state))
								put("request_id", kotlinx.serialization.json.JsonPrimitive("companion-open-${java.util.UUID.randomUUID().toString().replace("-", "")}"))
							},
						)
					} else {
						agentWorkspace.open(target, discardUnsaved = true)
					}
				}.onFailure { err ->
					System.err.println("Failed to open initial file $file: ${err.message}")
				}
				viewModel.leaveStartPage()
			}
		}
	} else {
		val controller = AgentMcpController(
			agentWorkspace,
			observer = viewModel.agentCallObserver,
			instanceRegistry = instanceRegistry,
			stageController = stageController,
		)
		controller.start()
		agentMcp = controller
		viewModel.operationDocs = controller::operationDocs
		viewModel.watchAgentMcp(controller.status)
	}

	val companionExitRequested = MutableStateFlow(false)

	// Both close() calls are idempotent, so the hook (Ctrl+C, SIGTERM, logoff) and the normal exit can race.
	val shutdown = {
		runQuietly { stageController.close() }
		runQuietly { viewModel.close() }
		runQuietly { agentMcp?.close() }
		runQuietly { companionService?.close() }
		runQuietly { companionOperations?.close() }
		runQuietly { ipcServer.close() }
		runQuietly { if (companionMode) instanceRegistry?.deleteToken() }
		runQuietly { instanceRegistry?.close() }
		companionOptions?.pidFile?.let { runQuietly { Files.deleteIfExists(it) } }
		Unit
	}
	val watchdog = ExitWatchdog()
	val shutdownHook = Thread({
		watchdog.arm()
		// A JVM shutdown hook runs on SIGTERM/Ctrl+C/logoff and never runs on a native GPU crash (SIGSEGV/AV).
		runQuietly { AppSettings.finishGraphicsStartupSession() }
		runQuietly { io.github.psd2live.util.AppPreferences.flushAll() }
		shutdown()
	}, "psd2live-shutdown-hook")
	Runtime.getRuntime().addShutdownHook(shutdownHook)

	if (companionOptions != null && (companionOptions.parentPid != null || companionOptions.idleTimeoutSeconds != null)) {
		val svc = companionService
		val idleNanos = companionOptions.idleTimeoutSeconds?.let { it * 1_000_000_000L }
		Thread({
			while (!companionExitRequested.value) {
				try {
					Thread.sleep(1_000L)
				} catch (_: InterruptedException) {
					return@Thread
				}
				val parentPid = companionOptions.parentPid
				if (parentPid != null) {
					val alive = ProcessHandle.of(parentPid).map { it.isAlive }.orElse(false)
					if (!alive) {
						System.err.println("Parent process $parentPid exited; shutting down companion.")
						companionExitRequested.value = true
						return@Thread
					}
				}
				if (idleNanos != null && svc != null &&
					!svc.hasInFlightRequests() &&
					!agentWorkspace.snapshot().busy &&
					!stageController.mainWindowState().visible &&
					stageController.listWindows().none { it.open }
				) {
					val idleFor = System.nanoTime() - svc.lastActivityNanos
					if (idleFor >= idleNanos) {
						System.err.println("Companion MCP idle for ${companionOptions.idleTimeoutSeconds}s; shutting down.")
						companionExitRequested.value = true
						return@Thread
					}
				}
			}
		}, "psd2live-companion-lifecycle-monitor").apply { isDaemon = true }.start()
	}

	val useGlfwHost = System.getProperty("psd2live.host")?.equals("glfw", ignoreCase = true) == true ||
		System.getenv("PSD2LIVE_HOST")?.equals("glfw", ignoreCase = true) == true
	if (useGlfwHost && !companionMode) {
		val quitByUser = AtomicBoolean(false)
		try {
			io.github.psd2live.ui.host.GlfwComposeHost.runEditor(
				viewModel = viewModel,
				agentMcp = agentMcp,
				width = AppSettings.windowWidth.toInt().coerceAtLeast(800),
				height = AppSettings.windowHeight.toInt().coerceAtLeast(600),
				title = tr("app.title"),
				vsync = AppSettings.graphics.vsync != io.github.psd2live.render.VsyncMode.OFF,
			)
			quitByUser.set(true)
		} finally {
			agentWorkspace.prepareClose(
				if (viewModel.state.value.projectDirty) io.github.psd2live.application.WorkspaceCloseReason.DISCARDED
				else io.github.psd2live.application.WorkspaceCloseReason.SAVED,
			)
			if (quitByUser.get()) runQuietly { viewModel.close() }
		}
		return
	}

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
				if (!stageController.mainWindowState().visible && viewModel.state.value.projectDirty) {
					stageController.setMainWindow(visible = true, focus = true)
				}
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
			val mainVisible by stageController.mainWindowVisible.collectAsState()
			val focusMainRequests by stageController.focusMainRequests.collectAsState()
			val stageWindows by stageController.windows.collectAsState()
			val exitRequested by companionExitRequested.collectAsState()

			LaunchedEffect(companionMode) {
				if (companionMode) {
					// Mark startup healthy even if companion runs with zero visible windows.
					AppSettings.finishGraphicsStartupSession()
				}
			}

			LaunchedEffect(exitRequested) {
				if (exitRequested) {
					watchdog.arm()
					try {
						viewModel.closeCubismBeforeWindowDisposal()
						SkiaGpu.disposeAllWindows()
					} finally {
						exitApplication()
					}
				}
			}

			val mainCloseAction: () -> Unit = {
				if (companionMode) {
					stageController.setMainWindow(visible = false)
				} else {
					closeApp()
				}
			}

			CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides exceptionHandlers) {
				StageWindowsHost(
					controller = stageController,
					viewModel = viewModel,
					onExpandMainEditor = { stageController.setMainWindow(visible = true, focus = true) },
				)

				val traySupported = remember { runCatching { java.awt.SystemTray.isSupported() }.getOrDefault(false) }
				if (companionMode || !mainVisible) {
					if (traySupported) {
						Tray(
							icon = rememberAppIconPainter(),
							tooltip = tr("stage.tray.tooltip"),
							onAction = { stageController.setMainWindow(visible = true, focus = true) },
						) {
							Item(
								text = if (mainVisible) tr("stage.tray.hideEditor") else tr("stage.action.openEditor"),
								onClick = { stageController.setMainWindow(visible = !mainVisible, focus = true) },
							)
							Item(
								text = tr("stage.tray.openPreview"),
								onClick = {
									stageController.openWindow(
										StageWindowSpec(
											windowId = "preview",
											module = "preview",
											forceReopen = true,
										),
									)
								},
							)
							if (stageWindows.any { it.snapshot.open }) {
								Item(
									text = tr("stage.tray.closeAllWindows"),
									onClick = { stageController.closeWindow(closeAll = true) },
								)
							}
							Separator()
							Item(
								text = tr("stage.tray.quit"),
								onClick = closeApp,
							)
						}
					} else if (!mainVisible && stageWindows.none { it.snapshot.open }) {
						// Keeps Compose application{} alive when no visible window is mounted and SystemTray is unavailable.
						Window(
							onCloseRequest = {},
							visible = false,
							undecorated = true,
							state = androidx.compose.ui.window.rememberWindowState(size = DpSize(1.dp, 1.dp)),
						) {}
					}
				}

				if (mainVisible) {
					key(windowTransparent, windowLanguage) {
						Window(
							onCloseRequest = mainCloseAction,
							title = tr("app.title"),
							icon = rememberAppIconPainter(),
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
							LaunchedEffect(window, focusMainRequests) {
								if (focusMainRequests > 0L) {
									DesktopStageWindowController.raiseAwtWindow(window)
								}
							}
							DisposableEffect(window) {
								mainFrame.set(window)
								stageController.attachMainWindow(window)
								val focusListener = object : java.awt.event.WindowFocusListener {
									override fun windowGainedFocus(e: java.awt.event.WindowEvent?) {
										stageController.noteMainWindowFocus(true)
										instanceRegistry?.markActive()
									}
									override fun windowLostFocus(e: java.awt.event.WindowEvent?) {
										stageController.noteMainWindowFocus(false)
									}
								}
								window.addWindowFocusListener(focusListener)
								val uninstall = MainWindowModes.install(window)
								onDispose {
									window.removeWindowFocusListener(focusListener)
									stageController.noteMainWindowFocus(false)
									stageController.detachMainWindow(window)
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
									onCloseRequest = mainCloseAction,
									agentMcp = agentMcp,
								)
							}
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
	// Any graceful JVM return (including caught Java exceptions) was not a native GPU driver crash.
	runCatching { AppSettings.finishGraphicsStartupSession() }.onFailure { it.printStackTrace() }
	if (status == 0 && (quitByUser.get() || companionMode)) {
		runCatching { AppSettings.finishCanvasBackgroundSession() }.onFailure { it.printStackTrace() }
	}
	runQuietly { io.github.psd2live.util.AppPreferences.flushAll() }
	runQuietly { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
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
