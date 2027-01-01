/** Settings section for recent files, last export directory, ffmpeg installation, CLI launcher, and app data folders. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.assetbridge.AssetBridgeConstants
import io.github.psd2live.core.FfmpegInstaller
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.utils.CliLauncherInstaller
import io.github.psd2live.ui.utils.DesktopUtils
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.util.AppPreferences
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile

/** Where the app keeps things outside projects: the folders the files topic lists. */
internal object AppDataFolders {
	val workspaces: Path get() = WorkspaceStore.defaultRoot()
	val home: Path get() = Path.of(System.getProperty("user.home"), ".psd2live")
	val logs: Path get() = home.resolve("logs")
	val upscaleRuntime: Path get() = AssetBridgeConstants.defaultRuntimeDir()
	val assetBridgeCache: Path get() = AssetBridgeConstants.defaultCacheDir()
	/** The `mcp` command's default store; a run with `--store` keeps its own elsewhere. */
	val headlessStore: Path get() = Path.of(System.getProperty("user.home"), "psd2live-mcp")
	val temp: Path get() = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()

	/** The active file-backed preferences file, or null when running in temporary memory or platform store. */
	val preferencesFile: Path? get() = AppPreferences.storageFile()

	/** Where settings currently live: `preferences.json` path (default), temporary in-memory, or platform store. */
	val preferences: String get() = AppPreferences.storageLocationDescription(
		memoryLabel = tr("settings.files.data.preferences.memory"),
	)

	/**
	 * What earlier runs left in the system's temporary folder: the preview, download, upscale and motion sample
	 * folders, which a run deletes when done or on exit and an abnormal exit leaves behind. Only entries older than
	 * this process count, so nothing this run is using is touched. Extracted projects (`psd2live-project-`) are
	 * left out: the workspace store keeps track of them, keeps one a recovery still needs, and reclaims the rest.
	 */
	fun tempLeftovers(): List<Path> = runCatching {
		val started = ProcessHandle.current().info().startInstant().orElse(null)?.toEpochMilli() ?: return emptyList()
		Files.list(temp).use { entries ->
			entries.filter { entry ->
				val name = entry.fileName.toString()
				TempPrefixes.any(name::startsWith) &&
					runCatching { Files.getLastModifiedTime(entry).toMillis() < started }.getOrDefault(false)
			}.toList()
		}
	}.getOrDefault(emptyList())

	private val TempPrefixes = listOf(
		"psd2live-preview-model-", "psd2live-cubism-", "psd2live-motion-sample-",
		AssetBridgeConstants.TEMP_DIR_PREFIX,
	)

	/**
	 * Where the app is installed: the packaged launcher's folder, which jpackage names in `jpackage.app-path`. A run
	 * from the sources has no launcher, so it is the folder the app was started in.
	 */
	val install: Path get() = System.getProperty("jpackage.app-path")?.takeIf(String::isNotBlank)
		?.let { runCatching { Path.of(it).toAbsolutePath().parent }.getOrNull() }
		?: Path.of(System.getProperty("user.dir")).toAbsolutePath()
}

/**
 * The files and data topic: the recent files and the last folder exported to, and the folders it keeps
 * outside projects with their sizes. Sizes are walked off the GUI thread and read again after a clear.
 */
@Composable
internal fun SettingsFilesSection(state: PSD2LiveState, viewModel: PSD2LiveViewModel) {
	SettingsSectionDescription(tr("settings.files.desc"))

	SettingsGroup(tr("settings.files.recent")) {
		val psds = state.recentFiles.count { it.endsWith(".psd", ignoreCase = true) }
		EntryRow(
			label = tr("settings.files.recent.list"),
			value = tr("settings.files.recent.count", (state.recentFiles.size - psds).toString(), psds.toString()),
			mono = false,
			clear = RowAction(tr("settings.files.data.clear"), state.recentFiles.isNotEmpty(), viewModel::clearRecentFiles),
		)
	}

	SettingsGroup(tr("settings.files.export")) {
		val lastExport = remember { viewModel.lastExportDirectory }
		EntryRow(
			label = tr("settings.files.export.last"),
			value = lastExport ?: tr("settings.files.export.none"),
			mono = lastExport != null,
			muted = lastExport == null,
			open = RowAction(tr("settings.files.open"), lastExport != null) { lastExport?.let(DesktopUtils::openDirectory) },
		)
	}

	SettingsFfmpegGroup(viewModel)

	SettingsGroup(tr("settings.files.data")) {
		FolderRow(tr("settings.files.data.install"), AppDataFolders.install)
		FolderRow(tr("settings.files.data.workspaces"), AppDataFolders.workspaces)
		FolderRow(tr("settings.files.data.logs"), AppDataFolders.logs, clearable = true)
		FolderRow(tr("settings.files.data.upscaleRuntime"), AppDataFolders.upscaleRuntime, clearable = true)
		FolderRow(tr("settings.files.data.assetBridgeCache"), AppDataFolders.assetBridgeCache, clearable = true)
		FolderRow(tr("settings.files.data.headlessStore"), AppDataFolders.headlessStore)
		TempLeftoversRow()
		val prefsFile = AppDataFolders.preferencesFile
		val prefsDisplay = AppDataFolders.preferences
		EntryRow(
			label = tr("settings.files.data.preferences"),
			value = prefsDisplay,
			open = if (prefsFile != null && prefsFile.parent != null) {
				RowAction(tr("settings.files.open"), Files.isDirectory(prefsFile.parent)) {
					DesktopUtils.openDirectory(prefsFile.parent)
				}
			} else {
				RowAction(tr("dialog.agent.copy")) { DesktopUtils.copyToClipboard(prefsDisplay) }
			},
		)
		CliLauncherRow()
		SettingsHint(tr("settings.files.data.clearHint"))
	}
}

internal fun ffmpegSourceLabel(sourceKind: String?): String = when (sourceKind) {
	"user" -> tr("settings.ffmpeg.source.user")
	"path" -> tr("settings.ffmpeg.source.path")
	"env", "property" -> tr("settings.ffmpeg.source.env")
	else -> tr("settings.ffmpeg.source.system")
}

internal fun formatFfmpegDownloadLabel(state: FfmpegInstaller.DownloadState): String = when (state.phase) {
	FfmpegInstaller.DownloadPhase.CONNECTING ->
		tr("settings.ffmpeg.progress.connecting", state.sourceHost ?: "upstream")
	FfmpegInstaller.DownloadPhase.DOWNLOADING -> {
		val progress = if (state.totalBytes > 0L) {
			"${FfmpegInstaller.formatBytes(state.bytesDownloaded)} / ${FfmpegInstaller.formatBytes(state.totalBytes)}"
		} else {
			FfmpegInstaller.formatBytes(state.bytesDownloaded)
		}
		tr("settings.ffmpeg.progress.downloading", progress, FfmpegInstaller.formatSpeed(state.speedBytesPerSec))
	}
	FfmpegInstaller.DownloadPhase.VERIFYING -> tr("settings.ffmpeg.progress.verifying")
	FfmpegInstaller.DownloadPhase.EXTRACTING,
	FfmpegInstaller.DownloadPhase.INSTALLING,
	-> tr("settings.ffmpeg.progress.extracting")
	else -> ""
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsFfmpegGroup(viewModel: PSD2LiveViewModel) {
	val colors = LocalToolColors.current
	val status by FfmpegInstaller.statusFlow.collectAsState()
	val downloadState by FfmpegInstaller.downloadStateFlow.collectAsState()
	val scope = rememberCoroutineScope()
	var installing by remember { mutableStateOf(false) }
	var errorMessage by remember { mutableStateOf<String?>(null) }

	LaunchedEffect(Unit) {
		withContext(Dispatchers.IO) { FfmpegInstaller.refresh(probeBinary = true) }
	}

	val versionLabel = status.versionText ?: "ffmpeg"
	val pathLabel = status.executablePath?.toString().orEmpty()
	val statusSummary = when {
		!status.installed -> tr("settings.ffmpeg.notInstalled")
		status.sourceKind == "user" -> tr("settings.ffmpeg.installedUser", versionLabel, pathLabel)
		status.sourceKind == "path" -> tr("settings.ffmpeg.detectedPath", versionLabel, pathLabel)
		status.sourceKind == "env" || status.sourceKind == "property" -> tr("settings.ffmpeg.detectedEnv", versionLabel, pathLabel)
		else -> tr("settings.ffmpeg.detectedSystem", versionLabel, pathLabel)
	}

	SettingsGroup(tr("settings.ffmpeg")) {
		SettingsRow(
			label = tr("settings.ffmpeg.binary"),
			description = statusSummary + "\n" + tr("settings.ffmpeg.desc"),
		) {
			FlowRow(
				horizontalArrangement = Arrangement.spacedBy(6.dp),
				verticalArrangement = Arrangement.spacedBy(6.dp),
			) {
				if (FfmpegInstaller.supportsAutoDownload()) {
					if (downloadState.active) {
						CompactButton(
							text = tr("action.cancel"),
							onClick = { viewModel.cancelFfmpegDownload() },
						)
					} else {
						CompactButton(
							text = tr(if (status.userInstalled) "settings.ffmpeg.redownload" else "settings.ffmpeg.downloadInstall"),
							isPrimary = !status.installed,
							enabled = !installing,
							onClick = {
								errorMessage = null
								viewModel.startFfmpegDownload()
							},
						)
					}
				}
				CompactButton(
					text = tr(if (status.userInstalled) "settings.ffmpeg.reinstall" else "settings.ffmpeg.installLocal"),
					isPrimary = !status.installed && !FfmpegInstaller.supportsAutoDownload(),
					enabled = !installing && !downloadState.active,
					onClick = {
						scope.launch(Dispatchers.IO) {
							val picked = NativeFilePicker.chooseFfmpegSource() ?: return@launch
							withContext(Dispatchers.Main) {
								installing = true
								errorMessage = null
							}
							val result = viewModel.installFfmpeg(Path.of(picked))
							withContext(Dispatchers.Main) {
								installing = false
								errorMessage = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
							}
						}
					},
				)
				CompactButton(
					text = tr("settings.ffmpeg.officialPage"),
					onClick = { DesktopUtils.openBrowser(FfmpegInstaller.OFFICIAL_DOWNLOAD_URL) },
				)
				CompactButton(
					text = tr("settings.ffmpeg.rescan"),
					enabled = !installing && !downloadState.active,
					onClick = {
						scope.launch(Dispatchers.IO) { FfmpegInstaller.refresh(probeBinary = true) }
					},
				)
				if (status.userInstalled) {
					CompactButton(
						text = tr("settings.ffmpeg.remove"),
						danger = true,
						enabled = !installing && !downloadState.active,
						onClick = {
							errorMessage = null
							scope.launch(Dispatchers.IO) { viewModel.removeFfmpeg() }
						},
					)
				}
			}
		}
		if (downloadState.active) {
			SettingsIndented {
				if (downloadState.phase == FfmpegInstaller.DownloadPhase.DOWNLOADING && downloadState.totalBytes > 0L) {
					LinearProgressIndicator(progress = downloadState.progress, modifier = Modifier.fillMaxWidth())
				} else {
					LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
				}
				SettingsHint(formatFfmpegDownloadLabel(downloadState), indent = false)
			}
		}
		if (status.installed && status.missingEncoders.isNotEmpty()) {
			SettingsHint(
				tr("settings.ffmpeg.missingEncoders", status.missingEncoders.joinToString(", ")),
				color = colors.warning,
			)
		}
		val activeError = errorMessage ?: downloadState.takeIf { it.phase == FfmpegInstaller.DownloadPhase.FAILED }?.errorMessage
		activeError?.let { msg ->
			SettingsHint(tr("log.ffmpeg.installFailed", msg), color = colors.error)
		}
	}
}

/** Optional user-level `psd2live` CLI symlink management (macOS/Linux) or status display (Windows). */
@Composable
private fun CliLauncherRow() {
	val scope = rememberCoroutineScope()
	var generation by remember { mutableStateOf(0) }
	var cliSnapshot by remember { mutableStateOf<Pair<CliLauncherInstaller.State, Boolean>?>(null) }
	var busy by remember { mutableStateOf(false) }
	var errorMessage by remember { mutableStateOf<String?>(null) }
	LaunchedEffect(generation) {
		cliSnapshot = withContext(Dispatchers.IO) {
			val detected = CliLauncherInstaller.detect() ?: return@withContext null
			val openDirExists = detected.openDirectory?.let { Files.isDirectory(it) } == true
			detected to openDirExists
		}
	}
	val (state, openDirExists) = cliSnapshot ?: return
	val infoText = when (state.kind) {
		CliLauncherInstaller.StatusKind.INSTALLED_USER,
		CliLauncherInstaller.StatusKind.INSTALLED_SYSTEM,
		-> tr("settings.files.data.cli.installed")
		CliLauncherInstaller.StatusKind.NOT_INSTALLED -> tr("settings.files.data.cli.notInstalled")
		CliLauncherInstaller.StatusKind.CONFLICT -> tr("settings.files.data.cli.conflict")
	}
	val primaryAction = when {
		state.canManageSymlink && state.kind == CliLauncherInstaller.StatusKind.NOT_INSTALLED ->
			RowAction(tr("settings.files.data.cli.install"), enabled = !busy) {
				if (busy) return@RowAction
				busy = true
				errorMessage = null
				scope.launch {
					try {
						val outcome = withContext(Dispatchers.IO) { CliLauncherInstaller.installUserSymlink(state) }
						errorMessage = outcome.exceptionOrNull()?.let { formatCliError("settings.files.data.cli.installFailed", it) }
						generation++
					} finally {
						busy = false
					}
				}
			}
		state.openDirectory != null ->
			RowAction(tr("settings.files.open"), openDirExists) {
				DesktopUtils.openDirectory(state.openDirectory)
			}
		else -> null
	}
	val secondaryAction = when {
		state.canManageSymlink && state.kind == CliLauncherInstaller.StatusKind.INSTALLED_USER ->
			RowAction(tr("settings.files.data.cli.remove"), enabled = !busy) {
				if (busy) return@RowAction
				busy = true
				errorMessage = null
				scope.launch {
					try {
						val outcome = withContext(Dispatchers.IO) { CliLauncherInstaller.removeUserSymlink(state) }
						errorMessage = outcome.exceptionOrNull()?.let { formatCliError("settings.files.data.cli.removeFailed", it) }
						generation++
					} finally {
						busy = false
					}
				}
			}
		!state.canManageSymlink ->
			RowAction(tr("dialog.agent.copy")) {
				DesktopUtils.copyToClipboard((state.openDirectory ?: state.displayPath).toString())
			}
		else -> null
	}
	EntryRow(
		label = tr("settings.files.data.cli"),
		value = state.displayPath.toString(),
		info = infoText,
		open = primaryAction,
		clear = secondaryAction,
	)
	if (errorMessage != null) {
		SettingsHint(errorMessage!!, color = LocalToolColors.current.error)
	} else if (state.kind == CliLauncherInstaller.StatusKind.INSTALLED_USER && !state.userBinOnPath) {
		SettingsHint(tr("settings.files.data.cli.pathHint", state.displayPath.parent?.toString() ?: "~/.local/bin"))
	} else if (!state.canManageSymlink && state.kind == CliLauncherInstaller.StatusKind.NOT_INSTALLED) {
		val pathDir = (state.openDirectory ?: state.displayPath.parent ?: state.displayPath).toString()
		SettingsHint(tr("settings.files.data.cli.windowsPathHint", pathDir))
	}
}

private fun formatCliError(baseKey: String, failure: Throwable): String {
	val base = tr(baseKey)
	val detail = failure.message?.trim()?.takeIf { it.isNotEmpty() }
	return if (detail != null) "$base ($detail)" else base
}

/** Formats a byte count for display in the Files & Data settings page. */
private fun formatBytes(bytes: Long): String = when {
	bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
	bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
	else -> "$bytes B"
}

/** A folder with its size, opened in the file manager; [clearable] (null for never) offers deleting what is in it. */
@Composable
private fun FolderRow(label: String, folder: Path, clearable: Boolean? = null) {
	val scope = rememberCoroutineScope()
	var size by remember(folder) { mutableStateOf<Long?>(null) }
	var generation by remember { mutableStateOf(0) }
	LaunchedEffect(folder, generation) { size = withContext(Dispatchers.IO) { folderSize(folder) } }
	val exists = size != null && size!! >= 0
	EntryRow(
		label = label,
		value = folder.toString(),
		info = when (val bytes = size) {
			null -> "…"
			-1L -> tr("settings.files.data.missing")
			else -> formatBytes(bytes)
		},
		open = RowAction(tr("settings.files.open"), exists) { DesktopUtils.openDirectory(folder) },
		clear = clearable?.let { allowed ->
			RowAction(tr("settings.files.data.clear"), allowed && exists && size!! > 0) {
				scope.launch {
					withContext(Dispatchers.IO) { clearFolder(folder) }
					generation++
				}
			}
		},
	)
}

/** The leftovers in the temporary folder: how many and how large, opened at the folder, cleared together. */
@Composable
private fun TempLeftoversRow() {
	val scope = rememberCoroutineScope()
	var found by remember { mutableStateOf<Pair<Int, Long>?>(null) }
	var generation by remember { mutableStateOf(0) }
	LaunchedEffect(generation) {
		found = withContext(Dispatchers.IO) {
			AppDataFolders.tempLeftovers().let { entries -> entries.size to entries.sumOf { maxOf(0L, folderSize(it)) } }
		}
	}
	EntryRow(
		label = tr("settings.files.data.temp"),
		value = AppDataFolders.temp.toString(),
		info = found?.let { (count, bytes) ->
			if (count == 0) tr("settings.files.data.temp.none") else tr("settings.files.data.temp.found", count.toString(), formatBytes(bytes))
		} ?: "…",
		open = RowAction(tr("settings.files.open")) { DesktopUtils.openDirectory(AppDataFolders.temp) },
		clear = RowAction(tr("settings.files.data.clear"), (found?.first ?: 0) > 0) {
			scope.launch {
				withContext(Dispatchers.IO) { AppDataFolders.tempLeftovers().forEach(::deleteEntry) }
				generation++
			}
		},
	)
}

/** A button in one of a row's two action columns. */
private class RowAction(val text: String, val enabled: Boolean = true, val onClick: () -> Unit)

/** Width of a row's size column and of each action column, shared so every row's buttons line up. */
private val InfoColumn = 104.dp
private val ActionColumn = 72.dp

/**
 * One row of the topic: the value, a size column and two action columns, open then clear. A row without an action
 * keeps its column empty, so the buttons of every row stand in the same place.
 */
@Composable
private fun EntryRow(
	label: String,
	value: String,
	mono: Boolean = true,
	muted: Boolean = false,
	info: String? = null,
	open: RowAction? = null,
	clear: RowAction? = null,
) {
	SettingsRow(label) {
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
			Value(value, Modifier.weight(1f), mono = mono, muted = muted)
			Value(info.orEmpty(), Modifier.width(InfoColumn), muted = true, end = true)
			for (action in listOf(open, clear)) Box(Modifier.width(ActionColumn)) {
				if (action != null) CompactButton(action.text, onClick = action.onClick, enabled = action.enabled, height = 22.dp,
					modifier = Modifier.fillMaxWidth())
			}
		}
	}
}

@Composable
private fun Value(text: String, modifier: Modifier = Modifier, mono: Boolean = false, muted: Boolean = false, end: Boolean = false) {
	val typography = LocalToolTypography.current
	Text(
		text,
		style = if (mono) typography.monoSmall.copy(fontSize = 11.sp) else typography.caption.copy(fontSize = 11.sp),
		color = if (muted) LocalToolColors.current.textMuted else LocalToolColors.current.textPrimary,
		maxLines = 1,
		overflow = TextOverflow.Ellipsis,
		textAlign = if (end) TextAlign.End else TextAlign.Start,
		modifier = modifier,
	)
}

/** The bytes of the files under [folder] (or of [folder] when it is a file), or -1 when it does not exist. */
private fun folderSize(folder: Path): Long = runCatching {
	if (Files.isRegularFile(folder)) return Files.size(folder)
	if (!Files.isDirectory(folder)) return -1L
	Files.walk(folder).use { paths -> paths.filter { it.isRegularFile() }.mapToLong { runCatching { Files.size(it) }.getOrDefault(0L) }.sum() }
}.getOrDefault(-1L)

/** Deletes what is inside [folder], keeping the folder itself. */
private fun clearFolder(folder: Path) {
	if (!Files.isDirectory(folder)) return
	Files.walk(folder).use { paths ->
		paths.sorted(Comparator.reverseOrder()).filter { it != folder }.forEach { runQuietly { Files.deleteIfExists(it) } }
	}
}

/** Deletes a file, or a folder with everything in it. */
private fun deleteEntry(entry: Path) {
	if (!Files.exists(entry)) return
	Files.walk(entry).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { runQuietly { Files.deleteIfExists(it) } } }
}
