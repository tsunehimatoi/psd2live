/** Utilities for opening validated URLs, directories, and clipboard text on the desktop. */
package io.github.psd2live.ui.utils

import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

object DesktopUtils {
	const val GITHUB_REPO_URL = "https://github.com/tsunehimatoi/psd2live"
	const val GITHUB_ISSUES_URL = "https://github.com/tsunehimatoi/psd2live/issues"
	const val GITHUB_RELEASES_URL = "https://github.com/tsunehimatoi/psd2live/releases"
	const val EXAMPLES_REPO_URL = "https://github.com/tsunehimatoi/psd2live-examples"
	const val EXAMPLES_SUBMIT_URL = "https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose"
	const val GITHUB_DOCS_URL = "https://github.com/tsunehimatoi/psd2live#%E6%96%87%E6%A1%A3%E7%B4%A2%E5%BC%95"

	private val lock = Any()
	private var lastOpenTime: Long = 0L
	private var lastOpenDirectory: String? = null

	private val defaultDirectoryOpener: (Path) -> Boolean = { dir ->
		if (isTestEnvironment()) {
			true
		} else {
			runCatching {
				if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
					Desktop.getDesktop().open(dir.toFile())
					true
				} else {
					val os = System.getProperty("os.name").orEmpty().lowercase()
					when {
						os.contains("win") -> {
							ProcessBuilder("explorer.exe", dir.toString()).start()
							true
						}
						os.contains("mac") -> {
							ProcessBuilder("open", dir.toString()).start()
							true
						}
						else -> {
							ProcessBuilder("xdg-open", dir.toString()).start()
							true
						}
					}
				}
			}.getOrElse { false }
		}
	}

	private val defaultBrowserOpener: (String) -> Boolean = { url ->
		if (isTestEnvironment()) {
			true
		} else {
			runCatching {
				if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
					Desktop.getDesktop().browse(URI(url))
					true
				} else {
					val os = System.getProperty("os.name").orEmpty().lowercase()
					when {
						os.contains("win") -> {
							ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start()
							true
						}
						os.contains("mac") -> {
							ProcessBuilder("open", url).start()
							true
						}
						else -> {
							ProcessBuilder("xdg-open", url).start()
							true
						}
					}
				}
			}.getOrElse { false }
		}
	}

	internal var directoryOpener: (Path) -> Boolean = defaultDirectoryOpener
	internal var browserOpener: (String) -> Boolean = defaultBrowserOpener

	private fun isTestEnvironment(): Boolean {
		return System.getProperty("org.gradle.test.worker") != null ||
			System.getProperty("psd2live.test") == "true"
	}

	/**
	 * Opens an HTTP(S) URL in the user's default system web browser.
	 * Rejects non-HTTP(S) schemes and control characters so callers cannot invoke local protocol handlers.
	 */
	fun openBrowser(url: String): Boolean {
		val sanitized = sanitizeBrowserUrl(url) ?: return false
		return browserOpener(sanitized)
	}

	internal fun sanitizeBrowserUrl(url: String): String? {
		val trimmed = url.trim()
		if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return null
		val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
		val scheme = uri.scheme?.lowercase() ?: return null
		if (scheme != "http" && scheme != "https") return null
		if (uri.host.isNullOrBlank()) return null
		return uri.toASCIIString()
	}

	/**
	 * Opens a directory in the operating system's native file manager (Explorer, Finder, etc.).
	 * Includes debouncing (1000ms window) to prevent duplicate windows when clicked repeatedly.
	 */
	fun openDirectory(path: Path): Boolean = openDirectory(path.toAbsolutePath().normalize().toString())

	/**
	 * Opens a directory path in the operating system's native file manager.
	 * Includes debouncing (1000ms window) to prevent duplicate windows when clicked repeatedly.
	 */
	fun openDirectory(pathString: String): Boolean {
		val raw = pathString.trim()
		if (raw.isEmpty()) return false

		val dir = runCatching { Path.of(raw).toAbsolutePath().normalize() }.getOrNull() ?: return false
		if (!Files.isDirectory(dir)) return false

		val normalized = dir.toString()
		val now = System.currentTimeMillis()
		synchronized(lock) {
			if (normalized.equals(lastOpenDirectory, ignoreCase = true) && (now - lastOpenTime) < 1000L) {
				return true
			}
			lastOpenDirectory = normalized
			lastOpenTime = now
		}

		return directoryOpener(dir)
	}

	/**
	 * Copies plain text to the system clipboard.
	 */
	fun copyToClipboard(text: String): Boolean {
		return runCatching {
			val selection = StringSelection(text)
			Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
			true
		}.getOrElse { false }
	}
}


