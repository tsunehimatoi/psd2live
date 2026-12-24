package io.github.psd2live.ui.utils

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Inspects and (on macOS/Linux) manages a user-level `psd2live` CLI symlink under `~/.local/bin/psd2live`
 * without requiring root or administrator privileges.
 */
internal object CliLauncherInstaller {
	enum class StatusKind {
		/** Installed via a user-managed symlink (`~/.local/bin/psd2live`) that this UI can remove. */
		INSTALLED_USER,
		/** Installed via system package or Windows PATH (e.g. `/usr/bin/psd2live` or `bin\psd2live.cmd` on PATH). */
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
		val appPath = jpackageAppPath?.trim()?.takeIf { it.isNotEmpty() }
			?.let { runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull() }
			?: return null
		val os = osName.lowercase()
		val pathDirs = parsePathDirs(envPath)

		if (os.contains("win")) {
			val installDir = appPath.parent ?: return null
			val binDir = installDir.resolve("bin").normalize()
			val shim = binDir.resolve("psd2live.cmd").normalize()
			if (!Files.isRegularFile(shim)) return null
			val onPath = pathDirs.any { samePath(it, binDir, caseInsensitive = true) }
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
		val home = userHome?.trim()?.takeIf { it.isNotEmpty() }?.let { Path.of(it).toAbsolutePath().normalize() }
			?: return null
		val userBin = home.resolve(".local").resolve("bin").normalize()
		val userLink = userBin.resolve("psd2live").normalize()
		val userBinOnPath = pathDirs.any { samePath(it, userBin, caseInsensitive = false) }

		// Check user-managed symlink first.
		if (Files.isSymbolicLink(userLink)) {
			val resolved = resolveLinkTarget(userLink)
			if (resolved != null && samePath(resolved, appPath, caseInsensitive = false)) {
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
			if (!isPsd2LiveTarget(resolved)) {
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

		// Check if already installed on PATH (for example /usr/bin/psd2live from the Linux .deb package).
		val existingOnPath = pathDirs.asSequence()
			.map { it.resolve("psd2live").normalize() }
			.firstOrNull { candidate ->
				Files.exists(candidate) &&
					(samePath(candidate, appPath, caseInsensitive = false) ||
						(Files.isSymbolicLink(candidate) && resolveLinkTarget(candidate)?.let { samePath(it, appPath, caseInsensitive = false) } == true))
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

	/** Installs or updates `~/.local/bin/psd2live` pointing to [state.executableTarget]. */
	fun installUserSymlink(state: State): Result<Path> = runCatching {
		require(state.canManageSymlink) { "CLI symlink installation is not supported in this state." }
		val link = state.displayPath
		val parent = link.parent ?: error("Invalid CLI link path: $link")
		Files.createDirectories(parent)
		if (Files.isSymbolicLink(link)) {
			val existing = resolveLinkTarget(link)
			check(isPsd2LiveTarget(existing)) { "Refusing to overwrite unrelated symlink: $link" }
			Files.delete(link)
		} else if (Files.exists(link)) {
			error("Refusing to overwrite existing file: $link")
		}
		Files.createSymbolicLink(link, state.executableTarget)
		link
	}

	/** Removes `~/.local/bin/psd2live` only when it is a symlink pointing to PSD2Live. */
	fun removeUserSymlink(state: State): Result<Boolean> = runCatching {
		val link = state.displayPath
		if (!Files.isSymbolicLink(link)) return@runCatching false
		val existing = resolveLinkTarget(link)
		check(isPsd2LiveTarget(existing)) { "Refusing to delete unrelated symlink: $link" }
		Files.deleteIfExists(link)
	}

	private fun parsePathDirs(envPath: String?): List<Path> =
		envPath.orEmpty()
			.split(File.pathSeparatorChar)
			.mapNotNull { entry ->
				val trimmed = entry.trim().trim('"')
				if (trimmed.isEmpty()) null else runCatching { Path.of(trimmed).toAbsolutePath().normalize() }.getOrNull()
			}

	private fun resolveLinkTarget(link: Path): Path? = runCatching {
		val raw = Files.readSymbolicLink(link)
		val resolved = if (raw.isAbsolute) raw else (link.parent?.resolve(raw) ?: raw)
		resolved.toAbsolutePath().normalize()
	}.getOrNull()

	private fun isPsd2LiveTarget(target: Path?): Boolean {
		if (target == null) return false
		val text = target.toString().replace('\\', '/').lowercase()
		return text.endsWith("/psd2live") || text.contains("psd2live.app/") || text.contains("/psd2live/")
	}

	private fun samePath(a: Path, b: Path, caseInsensitive: Boolean): Boolean {
		val left = a.toAbsolutePath().normalize().toString().trimEnd('/', '\\')
		val right = b.toAbsolutePath().normalize().toString().trimEnd('/', '\\')
		return left.equals(right, ignoreCase = caseInsensitive)
	}
}
