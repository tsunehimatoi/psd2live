/** Cross-platform native file and directory picker dialogs with single-instance focus guarding. */
package io.github.psd2live.ui.utils

import io.github.psd2live.i18n.tr
import io.github.psd2live.util.P2lEnv
import java.awt.Component
import java.awt.Dialog
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.Window
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.UIManager
import javax.swing.filechooser.FileNameExtensionFilter
import javax.swing.plaf.metal.MetalFileChooserUI

object NativeFilePicker {

	private val isPicking = AtomicBoolean(false)
	private val isLinux = System.getProperty("os.name").orEmpty().contains("linux", ignoreCase = true)
	private val isMac = System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)

	private sealed interface DialogResult {
		data class Selected(val file: File) : DialogResult
		data object Cancelled : DialogResult
		data object Unavailable : DialogResult
	}

	/** Includes callers on Dispatchers.IO as well as menu callbacks already on the EDT. */
	internal fun <T> onPickerThread(action: () -> T): T {
		if (EventQueue.isDispatchThread()) return action()
		val task = FutureTask<T> { action() }
		EventQueue.invokeLater(task)
		return task.get()
	}

	internal fun withExtension(file: File, extension: String): File =
		if (file.name.endsWith(".$extension", ignoreCase = true)) file else File(file.parentFile, "${file.name}.$extension")

	/**
	 * GTK's in-process FileDialog can fail to paint after Skia is loaded (GTK reports FreeType drawing errors).
	 * It still opens successfully, so exception-based fallback cannot help. Use Swing on Linux, including folder
	 * and multi-select pickers; a local Java UI delegate avoids GTK without changing the process's look and feel.
	 */
	internal fun linuxChooser(
		title: String,
		extensions: List<String>,
		filterLabel: String,
		initialPath: String?,
		defaultName: String?,
		selectionMode: Int,
		multiple: Boolean,
	): JFileChooser = object : JFileChooser() {
		override fun updateUI() { setUI(MetalFileChooserUI(this)) }
		override fun createDialog(parent: Component?): JDialog = super.createDialog(parent).also { openPicker = it }
		override fun approveSelection() {
			if (dialogType == SAVE_DIALOG && extensions.size == 1) {
				selectedFile?.takeIf { it.isDirectory }?.let { currentDirectory = it; return }
				val target = selectedFile?.let { withExtension(it, extensions.single()) } ?: return
				if (target.isDirectory) { currentDirectory = target; return }
				if (target.exists() && JOptionPane.showConfirmDialog(
						this,
						"${target.absolutePath}\n${tr("project.overwriteTitle")}",
						tr("project.overwriteTitle"),
						JOptionPane.YES_NO_OPTION,
						JOptionPane.WARNING_MESSAGE,
					) != JOptionPane.YES_OPTION
				) return
				selectedFile = target
			}
			super.approveSelection()
		}
	}.apply {
		dialogTitle = title
		fileSelectionMode = selectionMode
		isMultiSelectionEnabled = multiple
		if (extensions.isNotEmpty()) {
			fileFilter = FileNameExtensionFilter(filterLabel, *extensions.toTypedArray())
			isAcceptAllFileFilterUsed = false
		}
		resolveInitialDirectory(initialPath, requireExists = false)?.let { currentDirectory = it }
		if (!defaultName.isNullOrBlank()) {
			selectedFile = File(defaultName).let { if (it.isAbsolute) it else File(currentDirectory, defaultName) }
		}
	}

	private fun chooseLinux(
		window: Window?,
		title: String,
		extensions: List<String> = emptyList(),
		filterLabel: String = "",
		initialPath: String? = null,
		defaultName: String? = null,
		saveExtension: String? = null,
		selectionMode: Int = JFileChooser.FILES_ONLY,
		multiple: Boolean = false,
	): List<File> = onPickerThread {
		withPickerGuard(emptyList()) {
			try {
				val chooser = linuxChooser(title, extensions, filterLabel, initialPath, defaultName, selectionMode, multiple)
				val parent = owner(window)
				val result = if (saveExtension != null) chooser.showSaveDialog(parent) else chooser.showOpenDialog(parent)
				if (result != JFileChooser.APPROVE_OPTION) emptyList()
				else {
					val files = if (multiple) chooser.selectedFiles.toList() else listOfNotNull(chooser.selectedFile)
					files.map { if (saveExtension == null) it else withExtension(it, saveExtension) }
						.filter { file ->
							when {
								saveExtension != null -> true
								file.isDirectory -> selectionMode != JFileChooser.FILES_ONLY
								!file.isFile || selectionMode == JFileChooser.DIRECTORIES_ONLY -> false
								else -> extensions.isEmpty() || file.name.hasAnyExtension(extensions)
							}
						}
				}
			} finally {
				openPicker?.dispose()
			}
		}
	}

	private inline fun <T> withPickerGuard(alreadyOpenValue: T, action: () -> T): T {
		if (!isPicking.compareAndSet(false, true)) {
			focusOpenPicker()
			return alreadyOpenValue
		}
		return try {
			action()
		} finally {
			openPicker = null
			isPicking.set(false)
		}
	}

	private fun normalizePath(file: File): String = file.toPath().toAbsolutePath().normalize().toString()

	private fun List<File>.singlePath(): String? = firstOrNull()?.let(::normalizePath)

	private fun String.hasAnyExtension(extensions: List<String>): Boolean =
		extensions.any { endsWith(".$it", ignoreCase = true) }

	private fun defaultSaveName(defaultName: String?, fallbackStem: String, extension: String): String =
		withExtension(File(defaultName?.takeIf { it.isNotBlank() } ?: fallbackStem), extension).name

	private fun defaultLinuxSavePath(defaultName: String?, fallbackStem: String, extension: String): String =
		withExtension(File(defaultName?.takeIf { it.isNotBlank() } ?: fallbackStem), extension).path

	private fun resolveInitialDirectory(initialPath: String?, requireExists: Boolean = true): File? {
		if (initialPath.isNullOrBlank()) return null
		val file = File(initialPath)
		if (requireExists && !file.exists()) return null
		return if (file.isDirectory) file else file.parentFile?.takeIf { it.isDirectory }
	}

	/** The picker window on screen, while one is. */
	@Volatile private var openPicker: Window? = null

	/** Whether a picker is open; a second request raises it instead of opening another. */
	val isOpen: Boolean get() = isPicking.get()

	/**
	 * The window a picker belongs to: [window], or else the application's active or first showing frame. A picker
	 * without an owner is a top-level window of its own that can open behind the main window and look like a hang.
	 */
	internal fun owner(window: Window?): Window? = window
		?: KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
		?: Window.getWindows().firstOrNull { it is Frame && it.isShowing }

	/**
	 * A picker is already open (one at a time, so two requests cannot stack dialogs): raises it and gives it focus,
	 * or beeps when it has no window yet. Returns whether one was raised.
	 */
	fun focusOpenPicker(): Boolean {
		val picker = openPicker?.takeIf { it.isShowing }
			?: Window.getWindows().firstOrNull {
				it.isShowing && (it is FileDialog || it is JDialog && it.contentPane.components.any { c -> c is JFileChooser })
			}
		val raise = Runnable {
			if (picker == null) Toolkit.getDefaultToolkit().beep()
			else {
				picker.toFront()
				picker.requestFocus()
			}
		}
		if (EventQueue.isDispatchThread()) raise.run() else EventQueue.invokeLater(raise)
		return picker != null
	}

	/** A file chooser whose dialog is registered as the open picker. */
	private fun chooser(): JFileChooser = object : JFileChooser() {
		override fun createDialog(parent: Component?): JDialog = super.createDialog(parent).also { openPicker = it }
	}

	private fun createFileDialog(window: Window?, title: String, mode: Int): FileDialog =
		when (val owner = owner(window)) {
			is Dialog -> FileDialog(owner, title, mode)
			is Frame -> FileDialog(owner, title, mode)
			else -> FileDialog(null as Frame?, title, mode)
		}

	private fun showNativeFileDialog(
		window: Window?,
		title: String,
		mode: Int,
		initialPath: String? = null,
		filePattern: String? = null,
		filenameFilter: ((String) -> Boolean)? = null,
		macDirectoriesOnly: Boolean = false,
	): DialogResult = try {
		if (macDirectoriesOnly) System.setProperty("apple.awt.fileDialogForDirectories", "true")
		val dialog = createFileDialog(window, title, mode).apply {
			if (filenameFilter != null) setFilenameFilter { _, name -> filenameFilter(name) }
			if (filePattern != null) file = filePattern
			resolveInitialDirectory(initialPath)?.let { directory = it.absolutePath }
			openPicker = this
			isVisible = true
		}
		val dir = dialog.directory
		val selectedFile = dialog.file
		if (!dir.isNullOrBlank() && !selectedFile.isNullOrBlank()) DialogResult.Selected(File(dir, selectedFile))
		else DialogResult.Cancelled
	} catch (_: Throwable) {
		DialogResult.Unavailable
	} finally {
		if (macDirectoriesOnly) System.setProperty("apple.awt.fileDialogForDirectories", "false")
	}

	private fun showSystemChooser(
		window: Window?,
		title: String,
		saveDialog: Boolean = false,
		extensions: List<String> = emptyList(),
		filterLabel: String = "",
		acceptAll: Boolean = false,
		initialPath: String? = null,
		defaultFileName: String? = null,
		selectionMode: Int = JFileChooser.FILES_ONLY,
		multiple: Boolean = false,
		selectInitialDir: Boolean = false,
	): List<File>? = try {
		UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
		val initialDir = resolveInitialDirectory(initialPath)
		val chooser = chooser().apply {
			dialogTitle = title
			fileSelectionMode = selectionMode
			isMultiSelectionEnabled = multiple
			if (extensions.isNotEmpty()) {
				fileFilter = FileNameExtensionFilter(filterLabel, *extensions.toTypedArray())
				if (acceptAll) isAcceptAllFileFilterUsed = true
			}
			if (initialDir != null) {
				currentDirectory = initialDir
				if (selectInitialDir) selectedFile = initialDir
			}
			if (defaultFileName != null) selectedFile = File(defaultFileName)
		}
		val result = if (saveDialog) chooser.showSaveDialog(owner(window)) else chooser.showOpenDialog(owner(window))
		if (result != JFileChooser.APPROVE_OPTION) emptyList()
		else if (multiple) chooser.selectedFiles?.toList().orEmpty()
		else listOfNotNull(chooser.selectedFile)
	} catch (_: Throwable) {
		null
	}

	private fun pickOpenFile(
		window: Window?,
		title: String,
		extensions: List<String>,
		filterLabel: String,
		initialPath: String? = null,
		filePattern: String = extensions.joinToString(";") { "*.$it" },
		acceptName: (String) -> Boolean = { it.hasAnyExtension(extensions) },
	): String? {
		if (isLinux) return chooseLinux(window, title, extensions, filterLabel, initialPath).singlePath()
		return withPickerGuard(null) {
			when (val result = showNativeFileDialog(window, title, FileDialog.LOAD, initialPath, filePattern, acceptName)) {
				is DialogResult.Selected -> result.file.takeIf { acceptName(it.name) }?.let(::normalizePath)
				DialogResult.Cancelled -> null
				DialogResult.Unavailable -> showSystemChooser(
					window = window,
					title = title,
					extensions = extensions,
					filterLabel = filterLabel,
					initialPath = initialPath,
				)?.singlePath()
			}
		}
	}

	private fun pickSaveFile(
		window: Window?,
		title: String,
		defaultName: String?,
		fallbackStem: String,
		extension: String,
		filterLabel: String,
		initialDir: String? = null,
	): String? {
		if (isLinux) {
			return chooseLinux(
				window = window,
				title = title,
				extensions = listOf(extension),
				filterLabel = filterLabel,
				initialPath = initialDir,
				defaultName = defaultLinuxSavePath(defaultName, fallbackStem, extension),
				saveExtension = extension,
			).singlePath()
		}
		return withPickerGuard(null) {
			val fileName = defaultSaveName(defaultName, fallbackStem, extension)
			when (
				val result = showNativeFileDialog(
					window = window,
					title = title,
					mode = FileDialog.SAVE,
					initialPath = initialDir,
					filePattern = fileName,
					filenameFilter = { it.endsWith(".$extension", ignoreCase = true) },
				)
			) {
				is DialogResult.Selected -> normalizePath(withExtension(result.file, extension))
				DialogResult.Cancelled -> null
				DialogResult.Unavailable -> showSystemChooser(
					window = window,
					title = title,
					saveDialog = true,
					extensions = listOf(extension),
					filterLabel = filterLabel,
					initialPath = initialDir,
					defaultFileName = fileName,
				)?.firstOrNull()?.let { normalizePath(withExtension(it, extension)) }
			}
		}
	}

	private fun pickChooserFiles(
		window: Window?,
		title: String,
		extensions: List<String>,
		filterLabel: String,
		initialPath: String? = null,
		selectionMode: Int = JFileChooser.FILES_ONLY,
		multiple: Boolean = false,
		acceptAll: Boolean = false,
		filesOnlyResult: Boolean = false,
	): List<File> {
		val files = if (isLinux) {
			chooseLinux(window, title, extensions, filterLabel, initialPath, selectionMode = selectionMode, multiple = multiple)
		} else {
			withPickerGuard(emptyList()) {
				showSystemChooser(
					window = window,
					title = title,
					extensions = extensions,
					filterLabel = filterLabel,
					acceptAll = acceptAll,
					initialPath = initialPath,
					selectionMode = selectionMode,
					multiple = multiple,
				).orEmpty()
			}
		}
		return if (filesOnlyResult) files.filter { it.isFile } else files
	}

	/** Opens the native OS file picker for any supported project or model file (.psd2live, .p2l, .psd, .cmo3). */
	fun chooseOpenableFile(window: Window? = null, initialPath: String? = null): String? =
		pickOpenFile(
			window = window,
			title = tr("dialog.chooseAnyFile"),
			extensions = listOf("psd2live", "p2l", "psd", "cmo3", "json", "zip"),
			filterLabel = tr("dialog.anyFileFilter"),
			initialPath = initialPath,
		)

	/** Opens the modern native OS file picker for selecting a PSD file or a layout manifest (JSON, or a zip holding one). */
	fun choosePsdFile(window: Window? = null, initialPath: String? = null): String? =
		pickOpenFile(window, tr("dialog.choosePsd"), listOf("psd", "json", "zip"), tr("dialog.psdFilter"), initialPath)

	fun chooseModelSvg(): String? =
		pickOpenFile(null, tr("svg.order.openRaw"), listOf("svg"), "SVG (*.svg)")

	fun chooseJsonFile(window: Window? = null, title: String): String? =
		pickOpenFile(window, title, listOf("json"), "JSON (*.json)")

	fun chooseAudioWavFile(window: Window? = null, title: String = tr("animation.lipSync.chooseWav")): String? =
		pickOpenFile(window, title, listOf("wav"), "WAV (*.wav)")

	fun choosePluginFile(window: Window? = null, title: String): String? =
		pickOpenFile(window, title, listOf("zip"), "ZIP (*.zip)")

	fun chooseZipFile(window: Window? = null, title: String): String? =
		pickOpenFile(window, title, listOf("zip"), "ZIP (*.zip)")

	fun chooseSaveJsonFile(window: Window? = null, title: String, defaultName: String? = null): String? =
		pickSaveFile(window, title, defaultName, "preset", "json", "JSON (*.json)")

	fun chooseCmo3File(window: Window? = null, initialPath: String? = null): String? =
		pickOpenFile(window, tr("cmo3.chooseFile"), listOf("cmo3"), "Cubism model (*.cmo3)", initialPath)

	/** Opens the native OS file picker for a Cubism physics3.json to import. */
	fun choosePhysicsFile(window: Window? = null): String? =
		pickOpenFile(
			window = window,
			title = tr("dialog.choosePhysics"),
			extensions = listOf("json"),
			filterLabel = tr("dialog.physicsFilter"),
			filePattern = "*.physics3.json",
		)

	/** Opens the native OS file picker for selecting an existing .psd2live project file. */
	fun chooseProjectFile(window: Window? = null, initialPath: String? = null): String? =
		pickOpenFile(
			window = window,
			title = tr("project.open"),
			extensions = listOf("psd2live", "p2l"),
			filterLabel = "PSD2Live (*.psd2live, *.p2l)",
			initialPath = initialPath,
			acceptName = P2lEnv::isProjectFileName,
		)

	/** Opens the native OS file picker for saving a single .psd2live project file. */
	fun chooseSaveProjectFile(window: Window? = null, defaultName: String? = null, initialDir: String? = null): String? =
		pickSaveFile(window, tr("project.saveAs"), defaultName, "project", "psd2live", "PSD2Live (*.psd2live)", initialDir)

	/** Opens the native OS file picker for saving a PSD (.psd) file. */
	fun chooseSavePsdFile(window: Window? = null, defaultName: String? = null, initialDir: String? = null): String? =
		pickSaveFile(window, tr("menu.file.reexportPsd"), defaultName, "export", "psd", "Photoshop Document (*.psd)", initialDir)

	/** Opens the native OS file picker for saving a PNG image; the name gets ".png" when it lacks it. */
	fun chooseSavePngFile(window: Window? = null, title: String, defaultName: String? = null): String? =
		pickSaveFile(window, title, defaultName, "image", "png", "PNG (*.png)")

	/** Opens the modern native OS directory picker. */
	fun chooseDirectory(window: Window? = null, initialPath: String? = null, title: String? = null): String? {
		val dialogTitle = title ?: tr("dialog.chooseOutput")
		if (isLinux) {
			return chooseLinux(
				window = window,
				title = dialogTitle,
				initialPath = initialPath,
				selectionMode = JFileChooser.DIRECTORIES_ONLY,
			).singlePath()
		}
		return withPickerGuard(null) {
			if (isMac) {
				when (val result = showNativeFileDialog(window, dialogTitle, FileDialog.LOAD, initialPath, macDirectoriesOnly = true)) {
					is DialogResult.Selected -> return@withPickerGuard result.file.takeIf { it.isDirectory }?.let(::normalizePath)
					DialogResult.Cancelled -> return@withPickerGuard null
					DialogResult.Unavailable -> Unit
				}
			}
			showSystemChooser(
				window = window,
				title = dialogTitle,
				initialPath = initialPath,
				selectionMode = JFileChooser.DIRECTORIES_ONLY,
				selectInitialDir = true,
			)?.singlePath()
		}
	}

	/**
	 * Opens a picker for a user-downloaded official Live2D Cubism SDK source:
	 * an unextracted `CubismSdkForNative-*.zip`, an extracted SDK directory, or a `Live2DCubismCore.{dll,so,dylib}` library.
	 */
	fun chooseCubismSdkSource(window: Window? = null): String? =
		pickChooserFiles(
			window = window,
			title = tr("dialog.chooseCubismSdk"),
			extensions = listOf("zip", "dll", "so", "dylib"),
			filterLabel = tr("dialog.cubismSdkFilter"),
			selectionMode = JFileChooser.FILES_AND_DIRECTORIES,
			acceptAll = true,
		).singlePath()

	/**
	 * Opens a picker for a user-supplied FFmpeg source:
	 * an unextracted `.zip` / `.tar.xz` / `.tar.gz` archive, an extracted folder, or an `ffmpeg` / `ffmpeg.exe` binary.
	 */
	fun chooseFfmpegSource(window: Window? = null): String? =
		pickChooserFiles(
			window = window,
			title = tr("dialog.chooseFfmpeg"),
			extensions = listOf("zip", "xz", "gz", "tgz", "bz2", "tar", "exe"),
			filterLabel = tr("dialog.ffmpegFilter"),
			selectionMode = JFileChooser.FILES_AND_DIRECTORIES,
			acceptAll = true,
		).singlePath()

	/**
	 * Opens a multi-select picker for material files and folders: images, PSD, CMO3, SVG and layout manifests
	 * ([io.github.psd2live.application.WorkspaceMaterialFiles.fileExtensions]).
	 */
	fun chooseMaterialFiles(window: Window? = null): List<File> =
		pickChooserFiles(
			window = window,
			title = tr("materials.import.title"),
			extensions = io.github.psd2live.application.WorkspaceMaterialFiles.fileExtensions.toList(),
			filterLabel = tr("materials.import.filter"),
			selectionMode = JFileChooser.FILES_AND_DIRECTORIES,
			multiple = true,
		)

	/** Opens a multi-select picker for transparent raster images and SVG files (PNG / WebP / TIFF / BMP / SVG). */
	fun chooseTransparentImages(window: Window? = null, initialPath: String? = null): List<File> =
		pickChooserFiles(
			window = window,
			title = tr("dialog.chooseTransparentImages"),
			extensions = listOf("png", "webp", "tif", "tiff", "bmp", "svg"),
			filterLabel = tr("dialog.transparentImageFilter"),
			initialPath = initialPath,
			multiple = true,
			filesOnlyResult = true,
		)
}


