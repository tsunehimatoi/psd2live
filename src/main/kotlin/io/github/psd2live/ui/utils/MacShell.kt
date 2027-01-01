/** macOS app-bundle host integration for native screen menu bar, chrome, and file open requests. */
package io.github.psd2live.ui.utils

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.awt.ComposeWindow
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.ExportMenuAction
import io.github.psd2live.ui.components.ExportMenuLeaf
import io.github.psd2live.ui.components.ExportMenuNode
import io.github.psd2live.ui.components.exportMenuNodes
import io.github.psd2live.ui.state.AppSettings
import java.awt.Window
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.channels.Channel
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.RootPaneContainer

/**
 * The Swift app bundle hosts this process and sets `psd2live.macShell`. The JVM owns the AppKit
 * run loop, so the macOS menu bar is a Swing bar (moved to the screen by `apple.laf.useScreenMenuBar`)
 * rather than a second Swift menu. Commands call the same actions as the in-window menus.
 */
internal object MacShell {
	val active: Boolean = System.getProperty("psd2live.macShell") == "true"

	val actions = Actions()
	private val pending = FileOpenRequests()

	fun enqueue(path: String) {
		pending.enqueue(path)
	}

	suspend fun consumeFiles(open: suspend (String) -> Unit) = pending.consume(open)

	/**
	 * Draws the app bar in the system title-bar area: traffic lights stay, the extra title strip goes.
	 * Homebrew's JDK has no JetBrains custom title bar, so this is the AppKit fallback.
	 */
	fun installChrome(window: Window) {
		val pane = (window as? RootPaneContainer)?.rootPane ?: return
		pane.putClientProperty("apple.awt.fullWindowContent", true)
		pane.putClientProperty("apple.awt.transparentTitleBar", true)
		pane.putClientProperty("apple.awt.windowTitleVisible", false)
	}

	/** The close button's dot: macOS shows unsaved work there, the way other document windows do. */
	fun setDocumentEdited(window: Window, edited: Boolean) {
		if (!active) return
		val pane = (window as? RootPaneContainer)?.rootPane ?: return
		if (pane.getClientProperty("Window.documentModified") == edited) return
		pane.putClientProperty("Window.documentModified", edited)
	}

	private val CLI_SUBCOMMANDS = setOf("mcp", "companion", "server", "call", "help", "export", "targets", "animation", "cubism", "ffmpeg")

	/** Existing paths to open in the GUI, an empty list for a normal launch, or null when [command] is a CLI invocation. */
	fun guiFiles(command: List<String>): List<String>? {
		if (command.isEmpty()) return emptyList()
		if (command.first() in CLI_SUBCOMMANDS) return null
		if (command.any { it.startsWith("-") }) return null
		val paths = command.map { runCatching { Path.of(it) }.getOrNull() ?: return null }
		if (paths.any { !Files.isRegularFile(it) ||
			!(it.fileName.toString().endsWith(".psd", true) ||
				it.fileName.toString().endsWith(".psd2live", true) ||
				it.fileName.toString().endsWith(".p2l", true)) }) return null
		return paths.map { it.toAbsolutePath().normalize().toString() }
	}

	class Actions {
		var onStartScreen: () -> Unit = {}
		var onOpenProject: () -> Unit = {}
		var onOpenPsd: () -> Unit = {}
		var onOpenRecent: (String) -> Unit = {}
		var onClearRecent: () -> Unit = {}
		var onSave: () -> Unit = {}
		var onSaveAs: () -> Unit = {}
		var onExportMoc3: () -> Unit = {}
		var onExportCmo3: () -> Unit = {}
		var onExportAs: (String) -> Unit = {}
		var onReexportPsd: () -> Unit = {}
		var onNewLayout: () -> Unit = {}
		var onAddReferenceImage: () -> Unit = {}
		var onUndo: () -> Unit = {}
		var onRedo: () -> Unit = {}
		var onZoomIn: () -> Unit = {}
		var onZoomOut: () -> Unit = {}
		var onResetZoom: () -> Unit = {}
		var onToggleTheme: () -> Unit = {}
		var onShowSettings: () -> Unit = {}
		var onOpenHelp: () -> Unit = {}
		var onOpenUpdates: () -> Unit = {}
		var onCheckUpdates: () -> Unit = {}
		var onShowHistory: () -> Unit = {}
	}

	@Composable
	fun Host(
		window: ComposeWindow,
		isBusy: Boolean,
		hasInput: Boolean,
		recentFiles: List<String>,
		darkTheme: Boolean,
		onStartScreen: () -> Unit,
		onOpenProject: () -> Unit,
		onOpenPsd: () -> Unit,
		onOpenRecent: (String) -> Unit,
		onClearRecent: () -> Unit,
		onSave: () -> Unit,
		onSaveAs: () -> Unit,
		onExportMoc3: () -> Unit,
		onExportCmo3: () -> Unit,
		onExportAs: (String) -> Unit,
		onReexportPsd: () -> Unit,
		onNewLayout: () -> Unit,
		onAddReferenceImage: () -> Unit = {},
		onUndo: () -> Unit,
		onRedo: () -> Unit,
		onZoomIn: () -> Unit,
		onZoomOut: () -> Unit,
		onResetZoom: () -> Unit,
		onToggleTheme: () -> Unit,
		onShowSettings: () -> Unit,
		onOpenHelp: () -> Unit,
		onOpenUpdates: () -> Unit = {},
		onCheckUpdates: () -> Unit = {},
		onShowHistory: () -> Unit,
	) {
		DisposableEffect(window) {
			val menu = ScreenMenu(window)
			menu.install()
			onDispose {
				window.jMenuBar = null
				if (ScreenMenu.current === menu) ScreenMenu.current = null
			}
		}
		SideEffect {
			actions.onStartScreen = onStartScreen
			actions.onOpenProject = onOpenProject
			actions.onOpenPsd = onOpenPsd
			actions.onOpenRecent = onOpenRecent
			actions.onClearRecent = onClearRecent
			actions.onSave = onSave
			actions.onSaveAs = onSaveAs
			actions.onExportMoc3 = onExportMoc3
			actions.onExportCmo3 = onExportCmo3
			actions.onExportAs = onExportAs
			actions.onReexportPsd = onReexportPsd
			actions.onNewLayout = onNewLayout
			actions.onAddReferenceImage = onAddReferenceImage
			actions.onUndo = onUndo
			actions.onRedo = onRedo
			actions.onZoomIn = onZoomIn
			actions.onZoomOut = onZoomOut
			actions.onResetZoom = onResetZoom
			actions.onToggleTheme = onToggleTheme
			actions.onShowSettings = onShowSettings
			actions.onOpenHelp = onOpenHelp
			actions.onOpenUpdates = onOpenUpdates
			actions.onCheckUpdates = onCheckUpdates
			actions.onShowHistory = onShowHistory
			ScreenMenu.current?.update(isBusy, hasInput, recentFiles, darkTheme)
		}
	}

	private class ScreenMenu(private val window: ComposeWindow) {
		private var recent: JMenu? = null
		private val enabled = HashMap<String, JMenuItem>()
		private val exportItems = ArrayList<JMenuItem>()

		private fun exportLeafItem(leaf: ExportMenuLeaf): JMenuItem =
			JMenuItem(tr(leaf.labelKey)).apply {
				addActionListener {
					when (val action = leaf.action) {
						ExportMenuAction.Moc3 -> actions.onExportMoc3()
						ExportMenuAction.Cmo3 -> actions.onExportCmo3()
						ExportMenuAction.SourcePsd -> actions.onReexportPsd()
						is ExportMenuAction.Target -> actions.onExportAs(action.targetId)
					}
				}
				exportItems += this
			}

		private fun buildExportMenu(): JMenu = JMenu(tr("menu.file.export")).apply {
			for (node in exportMenuNodes) when (node) {
				ExportMenuNode.Separator -> addSeparator()
				is ExportMenuNode.Item -> add(exportLeafItem(node.leaf))
				is ExportMenuNode.Group -> add(JMenu(tr(node.labelKey)).apply {
					node.items.forEach { add(exportLeafItem(it)) }
				})
			}
		}

		fun install() {
			val bar = JMenuBar()
			bar.add(menu(tr("menu.file"),
				item("start", tr("menu.file.startPage")) { actions.onStartScreen() },
				item("openProject", tr("project.open")) { actions.onOpenProject() },
				item("openPsd", tr("menu.file.openPsd")) { actions.onOpenPsd() },
				JMenu(tr("menu.file.recent")).also { recent = it },
				null,
				item("save", tr("project.save")) { actions.onSave() },
				item("saveAs", tr("project.saveAs")) { actions.onSaveAs() },
				null,
				buildExportMenu(),
				null,
				item("layout", tr("menu.file.newLayout")) { actions.onNewLayout() },
				item("addReferenceImage", tr("references.add")) { actions.onAddReferenceImage() },
			))
			bar.add(menu(tr("menu.edit"),
				item("undo", tr("editor.undo")) { actions.onUndo() },
				item("redo", tr("editor.redo")) { actions.onRedo() },
				null,
				item("history", tr("tab.new.history")) { actions.onShowHistory() },
			))
			bar.add(menu(tr("menu.view"),
				item("zoomIn", tr("menu.view.zoomIn")) { actions.onZoomIn() },
				item("zoomOut", tr("menu.view.zoomOut")) { actions.onZoomOut() },
				item("zoomReset", tr("menu.view.zoomReset")) { actions.onResetZoom() },
				null,
				item("fullscreen", tr("menu.view.fullscreen")) { AppSettings.toggleFullscreen() },
				item("theme", tr("theme.toggle.toLight")) { actions.onToggleTheme() },
			))
			bar.add(menu(tr("menu.help"),
				item("help", tr("menu.help.open")) { actions.onOpenHelp() },
				item("updates", tr("start.nav.updates")) { actions.onOpenUpdates() },
				item("checkUpdates", tr("menu.help.checkUpdates")) { actions.onCheckUpdates() },
				item("settings", tr("dialog.settings.title")) { actions.onShowSettings() },
			))
			window.jMenuBar = bar
			current = this
		}

		fun update(isBusy: Boolean, hasInput: Boolean, recentFiles: List<String>, darkTheme: Boolean) {
			fun allow(id: String, value: Boolean) { enabled[id]?.isEnabled = value }
			allow("openProject", !isBusy)
			allow("openPsd", !isBusy)
			allow("save", hasInput)
			allow("saveAs", hasInput)
			exportItems.forEach { it.isEnabled = hasInput && !isBusy }
			allow("layout", !isBusy)
			allow("addReferenceImage", hasInput && !isBusy)
			allow("undo", !isBusy)
			allow("redo", !isBusy)
			enabled["theme"]?.text = tr(if (darkTheme) "theme.toggle.toLight" else "theme.toggle.toDark")
			enabled["fullscreen"]?.text = tr(if (AppSettings.windowMode == io.github.psd2live.ui.state.WindowMode.FULLSCREEN)
				"menu.view.exitFullscreen" else "menu.view.fullscreen")
			val menu = recent ?: return
			val shown = recentFiles.filter { runCatching { Files.isRegularFile(Path.of(it)) }.getOrDefault(false) }
			if (shown == lastRecent) return
			lastRecent = shown
			menu.removeAll()
			if (shown.isEmpty()) {
				menu.add(JMenuItem(tr("menu.file.recent.empty")).apply { isEnabled = false })
			} else {
				shown.take(12).forEach { path ->
					val name = runCatching { Path.of(path).fileName.toString() }.getOrDefault(path)
					menu.add(JMenuItem(name).apply { addActionListener { actions.onOpenRecent(path) } })
				}
				menu.addSeparator()
				menu.add(JMenuItem(tr("menu.file.recent.clear")).apply { addActionListener { actions.onClearRecent() } })
			}
		}

		private var lastRecent: List<String>? = null

		private fun item(id: String, title: String, action: () -> Unit): JMenuItem =
			JMenuItem(title).apply {
				addActionListener { action() }
				enabled[id] = this
			}

		private fun menu(title: String, vararg entries: Any?): JMenu = JMenu(title).apply {
			entries.forEach { entry ->
				when (entry) {
					null -> addSeparator()
					is JMenuItem -> add(entry)
					is JMenu -> add(entry)
				}
			}
		}

		companion object {
			var current: ScreenMenu? = null
		}
	}
}

/** One consumer awaits each open (including save prompts) before accepting the next file. */
internal class FileOpenRequests {
	private val pending = Channel<String>(Channel.UNLIMITED)
	fun enqueue(path: String) { check(pending.trySend(path).isSuccess) }
	suspend fun consume(open: suspend (String) -> Unit) {
		for (path in pending) open(path)
	}
}
