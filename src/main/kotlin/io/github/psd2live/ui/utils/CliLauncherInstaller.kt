/** Detects and manages the user-level `p2l` CLI symlink under `~/.local/bin/p2l`. */
package io.github.psd2live.ui.utils

import io.github.psd2live.util.runQuietly
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Inspects and (on macOS/Linux) manages a user-level `p2l` CLI symlink under `~/.local/bin/p2l`
 * without requiring root or administrator privileges.
 */
internal object CliLauncherInstaller {
	enum class StatusKind {
		/** Installed via a user-managed symlink (`~/.local/bin/p2l`) that this UI can remove. */
		INSTALLED_USER,
		/** Installed via system package or Windows PATH (e.g. `/usr/bin/p2l` or `bin\p2l.exe` on PATH). */
		INSTALLED_SYSTEM,
		/** Packaged executable is available, not yet on PATH / symlinked. */
		NOT_INSTALLED,
		/** Target symlink path is occupied by an unrelated file; refuse to overwrite. */
		CONFLICT,
	}

	data class State(
		val kind: StatusKind,
		val displayPath: Path,
		val openDirectory: Path?,
		val executableTarget: Path,
		val canManageSymlink: Boolean,
		val userBinOnPath: Boolean,
	)

	fun detect(
		osName: String = System.getProperty("os.name").orEmpty(),
		jpackageAppPath: String? = System.getProperty("jpackage.app-path"),
		userHome: String? = System.getProperty("user.home"),
		envPath: String? = System.getenv("PATH"),
	): State? {
		val rawAppPath = jpackageAppPath?.trim()?.takeIf { it.isNotEmpty() }
			?.let { runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull() }
			?: return null
		val appPath = canonicalizeExisting(rawAppPath)
		val os = osName.lowercase()
		val pathDirs = parsePathDirs(envPath)

		if (os.contains("win")) {
			val installDir = appPath.parent ?: return null
			val binDir = installDir.resolve("bin").normalize()
			val shim = listOf("p2l.exe", "p2l.cmd", "psd2live.cmd")
				.map { binDir.resolve(it).normalize() }
				.firstOrNull { Files.isRegularFile(it) }
				?: return null
			val onPath = pathDirs.any { samePath(canonicalizeExisting(it), binDir, caseInsensitive = true) }
			return State(
				kind = if (onPath) StatusKind.INSTALLED_SYSTEM else StatusKind.NOT_INSTALLED,
				displayPath = shim,
				openDirectory = binDir,
				executableTarget = shim,
				canManageSymlink = false,
				userBinOnPath = onPath,
			)
		}

		// macOS & Linux: packaged launcher itself supports CLI subcommands directly.
		if (!Files.isRegularFile(appPath)) return null
		val caseInsensitive = os.contains("mac")
		val home = userHome?.trim()?.takeIf { it.isNotEmpty() }
			?.let { canonicalizeExisting(Path.of(it).toAbsolutePath().normalize()) }
			?: return null
		val userBin = home.resolve(".local").resolve("bin").normalize()
		val userLink = userBin.resolve("p2l").normalize()
		val userBinOnPath = pathDirs.any { samePath(canonicalizeExisting(it), userBin, caseInsensitive = caseInsensitive) }

		// Check user-managed symlink first.
		if (Files.isSymbolicLink(userLink)) {
			val resolved = resolveLinkTarget(userLink)
			if (resolved != null && samePath(resolved, appPath, caseInsensitive = caseInsensitive)) {
				return State(
					kind = StatusKind.INSTALLED_USER,
					displayPath = userLink,
					openDirectory = userBin,
					executableTarget = appPath,
					canManageSymlink = true,
					userBinOnPath = userBinOnPath,
				)
			}
			// Symlink pointing to another PSD2Live version can be safely updated; anything else is a conflict.
			if (!isPsd2LiveTarget(resolved, expectedTarget = appPath, caseInsensitive = caseInsensitive)) {
				return State(
					kind = StatusKind.CONFLICT,
					displayPath = userLink,
					openDirectory = userBin,
					executableTarget = appPath,
					canManageSymlink = false,
					userBinOnPath = userBinOnPath,
				)
			}
		} else if (Files.exists(userLink)) {
			return State(
				kind = StatusKind.CONFLICT,
				displayPath = userLink,
				openDirectory = userBin,
				executableTarget = appPath,
				canManageSymlink = false,
				userBinOnPath = userBinOnPath,
			)
		}

		// Check if already installed on PATH (for example /usr/bin/p2l or /usr/bin/psd2live from the Linux .deb package).
		val existingOnPath = pathDirs.asSequence()
			.flatMap { dir -> sequenceOf(dir.resolve("p2l").normalize(), dir.resolve("psd2live").normalize()) }
			.firstOrNull { candidate ->
				Files.exists(candidate) &&
					(samePath(canonicalizeExisting(candidate), appPath, caseInsensitive = caseInsensitive) ||
						(Files.isSymbolicLink(candidate) && resolveLinkTarget(candidate)?.let { samePath(it, appPath, caseInsensitive = caseInsensitive) } == true))
			}
		if (existingOnPath != null) {
			return State(
				kind = StatusKind.INSTALLED_SYSTEM,
				displayPath = existingOnPath,
				openDirectory = existingOnPath.parent,
				executableTarget = appPath,
				canManageSymlink = false,
				userBinOnPath = true,
			)
		}

		return State(
			kind = StatusKind.NOT_INSTALLED,
			displayPath = userLink,
			openDirectory = userBin.takeIf { Files.isDirectory(it) },
			executableTarget = appPath,
			canManageSymlink = true,
			userBinOnPath = userBinOnPath,
		)
	}

	/** Installs or updates `~/.local/bin/psd2live` pointing to [state.executableTarget] atomically. */
	fun installUserSymlink(state: State): Result<Path> = runCatching {
		require(state.canManageSymlink) { "CLI symlink installation is not supported in this state." }
		val link = state.displayPath.toAbsolutePath().normalize()
		val parent = link.parent ?: error("Invalid CLI link path: $link")
		val target = canonicalizeExisting(state.executableTarget.toAbsolutePath().normalize())
		val caseInsensitive = System.getProperty("os.name").orEmpty().lowercase().let { it.contains("win") || it.contains("mac") }
		check(!samePath(link, target, caseInsensitive = caseInsensitive)) {
			"Refusing to create self-referential CLI symlink: $link"
		}
		Files.createDirectories(parent)
		if (Files.isSymbolicLink(link)) {
			val existing = resolveLinkTarget(link)
			check(isPsd2LiveTarget(existing, expectedTarget = target, caseInsensitive = caseInsensitive)) {
				"Refusing to overwrite unrelated symlink: $link"
			}
		} else if (Files.exists(link)) {
			error("Refusing to overwrite existing file: $link")
		}
		val tempLink = parent.resolve(".psd2live.link.${ProcessHandle.current().pid()}.${System.nanoTime()}.tmp")
		try {
			Files.createSymbolicLink(tempLink, target)
			try {
				Files.move(tempLink, link, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
			} catch (_: AtomicMoveNotSupportedException) {
				Files.move(tempLink, link, StandardCopyOption.REPLACE_EXISTING)
			}
		} finally {
			runQuietly { Files.deleteIfExists(tempLink) }
		}
		link
	}

	/** Removes `~/.local/bin/psd2live` only when it is a symlink pointing to PSD2Live. */
	fun removeUserSymlink(state: State): Result<Boolean> = runCatching {
		val link = state.displayPath.toAbsolutePath().normalize()
		if (!Files.isSymbolicLink(link)) return@runCatching false
		val existing = resolveLinkTarget(link)
		val target = canonicalizeExisting(state.executableTarget.toAbsolutePath().normalize())
		val caseInsensitive = System.getProperty("os.name").orEmpty().lowercase().let { it.contains("win") || it.contains("mac") }
		check(isPsd2LiveTarget(existing, expectedTarget = target, caseInsensitive = caseInsensitive)) {
			"Refusing to delete unrelated symlink: $link"
		}
		Files.deleteIfExists(link)
	}

	private fun parsePathDirs(envPath: String?): List<Path> =
		envPath.orEmpty()
			.split(File.pathSeparatorChar)
			.mapNotNull { entry ->
				val unquoted = entry.trim().trim('"')
				// Trim trailing directory separators (including Windows `\` when tested on POSIX) before Path.of so
				// `toRealPath()` resolves symlinks like macOS `/var` -> `/private/var` instead of treating `\` as a filename char.
				val trimmed = if (unquoted.length > 1 && !(unquoted.length == 3 && unquoted[1] == ':' && (unquoted[2] == '\\' || unquoted[2] == '/'))) {
					unquoted.trimEnd('/', '\\').ifEmpty { unquoted }
				} else {
					unquoted
				}
				if (trimmed.isEmpty()) null else runCatching { Path.of(trimmed).toAbsolutePath().normalize() }.getOrNull()
			}

	private fun canonicalizeExisting(path: Path): Path =
		runCatching { path.toRealPath() }.getOrDefault(path.toAbsolutePath().normalize())

	private fun resolveLinkTarget(link: Path): Path? = runCatching {
		val raw = Files.readSymbolicLink(link)
		val resolved = if (raw.isAbsolute) raw else (link.parent?.resolve(raw) ?: raw)
		canonicalizeExisting(resolved.toAbsolutePath().normalize())
	}.getOrNull()

	private fun isPsd2LiveTarget(target: Path?, expectedTarget: Path? = null, caseInsensitive: Boolean = false): Boolean {
		if (target == null) return false
		if (expectedTarget != null && samePath(target, expectedTarget, caseInsensitive = caseInsensitive)) return true
		val text = target.toString().replace('\\', '/')
		return text.endsWith("/Contents/MacOS/PSD2Live") ||
			text.endsWith("/bin/PSD2Live") ||
			text.contains("PSD2Live.app/Contents/MacOS/")
	}

	private fun samePath(a: Path, b: Path, caseInsensitive: Boolean): Boolean {
		val left = a.toAbsolutePath().normalize().toString().trimEnd('/', '\\')
		val right = b.toAbsolutePath().normalize().toString().trimEnd('/', '\\')
		return left.equals(right, ignoreCase = caseInsensitive)
	}
}
