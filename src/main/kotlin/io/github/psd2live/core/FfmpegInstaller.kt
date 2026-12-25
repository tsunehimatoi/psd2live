package io.github.psd2live.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.time.Duration
import java.util.ArrayDeque
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

/**
 * Installs, downloads, discovers (including system `PATH`), and validates FFmpeg for video and animated image export
 * (`mp4`, `webm`, `mov`, `apng`, `webp`) without bundling FFmpeg in release packages.
 *
 * Discovery priority (after an explicit per-export `ffmpeg` setting):
 * 1. JVM property `psd2live.ffmpeg` or environment variable `P2L_FFMPEG` / `PSD2LIVE_FFMPEG`
 * 2. User-installed binary under `~/.psd2live/ffmpeg/<platform>/ffmpeg(.exe)`
 * 3. `ffmpeg(.exe)` found on the system `PATH`
 * 4. Standard macOS / Linux package-manager locations (e.g. Homebrew `/opt/homebrew/bin/ffmpeg`)
 *
 * Installation accepts:
 * - Direct one-click download from upstream static builds (with mirror & proxy support)
 * - An unextracted `.zip`, `.tar.xz`, `.tar.gz`, `.tgz`, or `.tar.bz2` archive
 * - An extracted directory containing `ffmpeg(.exe)` (or `bin/ffmpeg(.exe)`)
 * - A standalone `ffmpeg` / `ffmpeg.exe` executable
 */
object FfmpegInstaller {
	const val OFFICIAL_DOWNLOAD_URL: String = "https://ffmpeg.org/download.html"

	val REQUIRED_ENCODERS: List<String> = listOf("libx264", "libvpx-vp9", "prores_ks", "apng", "libwebp_anim")

	private val GITHUB_FALLBACK_MIRRORS: List<String> = listOf(
		"https://ghfast.top/https://github.com",
		"https://mirror.ghproxy.com/https://github.com",
	)

	private const val PROBE_TIMEOUT_SECONDS = 10L
	private const val TAR_TIMEOUT_SECONDS = 120L
	private const val CONNECT_TIMEOUT_MS = 10_000L
	private const val READ_TIMEOUT_MS = 180_000L
	private const val SPEED_SAMPLE_INTERVAL_NS = 200_000_000L
	private const val SPEED_WINDOW_NS = 2_000_000_000L
	private const val MAX_ARCHIVE_BINARY_BYTES = 512L * 1024L * 1024L

	data class Status(
		val installed: Boolean,
		val executablePath: Path?,
		val versionText: String?,
		val platformTag: String,
		val sourceKind: String?,
		val userInstalled: Boolean,
		val missingEncoders: List<String> = emptyList(),
	)

	enum class DownloadPhase {
		IDLE,
		CONNECTING,
		DOWNLOADING,
		VERIFYING,
		EXTRACTING,
		INSTALLING,
		DONE,
		FAILED,
		CANCELLED,
	}

	data class DownloadState(
		val phase: DownloadPhase = DownloadPhase.IDLE,
		val progress: Float = 0f,
		val bytesDownloaded: Long = 0L,
		val totalBytes: Long = 0L,
		val speedBytesPerSec: Long = 0L,
		val sourceHost: String? = null,
		val errorMessage: String? = null,
	) {
		val active: Boolean
			get() = phase == DownloadPhase.CONNECTING ||
				phase == DownloadPhase.DOWNLOADING ||
				phase == DownloadPhase.VERIFYING ||
				phase == DownloadPhase.EXTRACTING ||
				phase == DownloadPhase.INSTALLING
	}

	data class DownloadSource(
		val url: String,
		val sha256: String? = null,
		val archiveExtension: String = ".zip",
	)

	data class ProbeResult(
		val versionText: String?,
		val missingEncoders: List<String>,
	)

	// Fast filesystem-only initial snapshot so reading statusFlow from UI never blocks on a subprocess.
	private val _status = MutableStateFlow(probeStatus(probeBinary = false))
	val statusFlow: StateFlow<Status> = _status.asStateFlow()

	val currentStatus: Status get() = _status.value

	private val _downloadState = MutableStateFlow(DownloadState())
	val downloadStateFlow: StateFlow<DownloadState> = _downloadState.asStateFlow()

	private val activeDownloadCancel = AtomicReference<AtomicBoolean?>(null)
	private val activeDownloadThread = AtomicReference<Thread?>(null)

	fun platformTag(
		osName: String = System.getProperty("os.name").orEmpty(),
		osArch: String = System.getProperty("os.arch").orEmpty(),
	): String = CubismSdkInstaller.platformTag(osName, osArch)

	fun expectedExecutableName(
		osName: String = System.getProperty("os.name").orEmpty(),
	): String = if (osName.lowercase().contains("win")) "ffmpeg.exe" else "ffmpeg"

	fun userInstallRoot(
		userHome: Path = Path.of(System.getProperty("user.home").ifBlank { "." }),
	): Path = userHome.resolve(".psd2live").resolve("ffmpeg")

	fun userPlatformDir(
		userHome: Path = Path.of(System.getProperty("user.home").ifBlank { "." }),
		tag: String = platformTag(),
	): Path = userInstallRoot(userHome).resolve(tag)

	fun defaultDownloadSources(tag: String = platformTag()): List<DownloadSource> = when (tag) {
		"windows-x64" -> listOf(
			DownloadSource(
				url = "https://github.com/GyanD/codexffmpeg/releases/download/9.0.2/ffmpeg-9.0.2-essentials_build.zip",
				sha256 = "60f467265b1e312373dbcd92200c2618a74850f98d3d078e94296bb3fa2047ba",
				archiveExtension = ".zip",
			),
			DownloadSource(
				url = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip",
				sha256 = null,
				archiveExtension = ".zip",
			),
		)
		"windows-arm64" -> listOf(
			DownloadSource(
				url = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-winarm64-gpl.zip",
				sha256 = null,
				archiveExtension = ".zip",
			),
		)
		"linux-x64" -> listOf(
			DownloadSource(
				url = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-linux64-gpl.tar.xz",
				sha256 = null,
				archiveExtension = ".tar.xz",
			),
		)
		"linux-arm64" -> listOf(
			DownloadSource(
				url = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-linuxarm64-gpl.tar.xz",
				sha256 = null,
				archiveExtension = ".tar.xz",
			),
		)
		"macos-arm64" -> listOf(
			DownloadSource(
				url = "https://ffmpeg.martin-riedl.de/redirect/latest/macos/arm64/release/ffmpeg.zip",
				sha256 = null,
				archiveExtension = ".zip",
			),
			DownloadSource(
				url = "https://evermeet.cx/ffmpeg/getrelease/zip",
				sha256 = null,
				archiveExtension = ".zip",
			),
		)
		"macos-x64" -> listOf(
			DownloadSource(
				url = "https://evermeet.cx/ffmpeg/getrelease/zip",
				sha256 = null,
				archiveExtension = ".zip",
			),
			DownloadSource(
				url = "https://ffmpeg.martin-riedl.de/redirect/latest/macos/amd64/release/ffmpeg.zip",
				sha256 = null,
				archiveExtension = ".zip",
			),
		)
		else -> emptyList()
	}

	fun supportsAutoDownload(tag: String = platformTag()): Boolean = defaultDownloadSources(tag).isNotEmpty()

	/** Re-scans user directories, environment variables, and `PATH`, probing the binary version and encoders. */
	@Synchronized
	fun refresh(probeBinary: Boolean = true): Status {
		val next = probeStatus(probeBinary = probeBinary)
		_status.value = next
		return next
	}

	/** Resolves the best available FFmpeg executable path without spawning a subprocess. */
	fun resolveExecutablePath(
		installRoot: Path = userInstallRoot(),
		tag: String = platformTag(),
		exeName: String = expectedExecutableName(),
	): Path? = discoverExecutable(tag = tag, exeName = exeName, installRoot = installRoot)?.first

	/**
	 * Installs FFmpeg from [source] (`.zip`, `.tar.xz`/`.tar.gz`/`.tgz`/`.tar.bz2`, extracted folder, or standalone
	 * `ffmpeg` / `ffmpeg.exe` binary) into [installRoot] (`~/.psd2live/ffmpeg/<platform>/`), verifies it executes
	 * `-version`, and updates [statusFlow].
	 */
	@Synchronized
	fun install(
		source: Path,
		installRoot: Path = userInstallRoot(),
		tag: String = platformTag(),
		exeName: String = expectedExecutableName(),
		verifyBinary: Boolean = true,
	): Status {
		val normalized = source.toAbsolutePath().normalize()
		require(Files.exists(normalized)) { "Path does not exist: $normalized" }

		val destDir = installRoot.resolve(tag)
		Files.createDirectories(destDir)
		val stageSuffix = if (exeName.endsWith(".exe", ignoreCase = true)) ".exe" else ".tmp"
		val staged = Files.createTempFile(destDir, ".ffmpeg-", stageSuffix)
		try {
			val lowerName = normalized.fileName.toString().lowercase()
			when {
				Files.isDirectory(normalized) ->
					extractFromDirectory(normalized, tag, exeName, staged, installRoot)
				lowerName.endsWith(".zip") ->
					extractFromZip(normalized, tag, exeName, staged, installRoot)
				isTarArchiveName(lowerName) ->
					extractFromTar(normalized, tag, exeName, staged, installRoot)
				Files.isRegularFile(normalized) ->
					Files.copy(normalized, staged, StandardCopyOption.REPLACE_EXISTING)
				else -> error("Unsupported FFmpeg source: $normalized")
			}

			makeExecutableBestEffort(staged)
			clearMacQuarantineBestEffort(staged)

			val probe = if (verifyBinary) verifyFfmpegBinary(staged) else ProbeResult(null, emptyList())

			val finalTarget = destDir.resolve(exeName)
			Files.move(staged, finalTarget, StandardCopyOption.REPLACE_EXISTING)
			makeExecutableBestEffort(finalTarget)
			clearMacQuarantineBestEffort(finalTarget)

			val installedStatus = Status(
				installed = true,
				executablePath = finalTarget,
				versionText = probe.versionText,
				platformTag = tag,
				sourceKind = "user",
				userInstalled = true,
				missingEncoders = probe.missingEncoders,
			)
			if (installRoot == userInstallRoot() && tag == platformTag()) {
				_status.value = installedStatus
			}
			return installedStatus
		} finally {
			runCatching { Files.deleteIfExists(staged) }
		}
	}

	/** Removes user-installed FFmpeg files under [installRoot] (`~/.psd2live/ffmpeg`), leaving any system `PATH` FFmpeg intact. */
	@Synchronized
	fun remove(installRoot: Path = userInstallRoot()): Status {
		deleteTree(installRoot)
		return if (installRoot == userInstallRoot()) {
			refresh(probeBinary = true)
		} else {
			probeStatus(installRoot = installRoot, probeBinary = false)
		}
	}

	/** Cancels an in-progress [downloadAndInstall] call, if any. */
	fun cancelDownload() {
		activeDownloadCancel.get()?.set(true)
		activeDownloadThread.get()?.interrupt()
	}

	/** Resets a finished/failed/cancelled download banner back to [DownloadPhase.IDLE]. */
	fun clearDownloadState() {
		if (!_downloadState.value.active) {
			_downloadState.value = DownloadState()
		}
	}

	/**
	 * Downloads and installs a platform static FFmpeg build into [installRoot] (`~/.psd2live/ffmpeg/<platform>/`).
	 * Supports direct URLs, GitHub mirror fallback, HTTP proxy, SHA-256 verification (when pinned), and cancellation.
	 */
	fun downloadAndInstall(
		installRoot: Path = userInstallRoot(),
		tag: String = platformTag(),
		exeName: String = expectedExecutableName(),
		customUrl: String? = null,
		expectedSha256: String? = null,
		proxyUrl: String? = null,
		customMirrorPrefix: String? = null,
		verifyBinary: Boolean = true,
		publishState: Boolean = installRoot == userInstallRoot() && tag == platformTag(),
		onProgress: (DownloadState) -> Unit = {},
	): Status {
		val sources = if (!customUrl.isNullOrBlank()) {
			val trimmed = customUrl.trim()
			listOf(DownloadSource(trimmed, sha256 = expectedSha256?.trim()?.takeIf { it.isNotEmpty() }, archiveExtension = inferArchiveExtension(trimmed)))
		} else {
			defaultDownloadSources(tag)
		}
		require(sources.isNotEmpty()) {
			"Automatic FFmpeg download is not configured for platform `$tag`. Install FFmpeg on PATH or download it from $OFFICIAL_DOWNLOAD_URL."
		}

		val candidates = expandCandidateSources(sources, customMirrorPrefix)
		val cancelFlag = AtomicBoolean(false)
		if (publishState) {
			check(activeDownloadCancel.compareAndSet(null, cancelFlag)) { "An FFmpeg download is already in progress" }
			activeDownloadThread.set(Thread.currentThread())
		}

		fun emit(state: DownloadState) {
			if (publishState) _downloadState.value = state
			onProgress(state)
		}

		fun checkCancelled() {
			if (cancelFlag.get() || Thread.currentThread().isInterrupted) {
				throw InterruptedIOException("FFmpeg download was cancelled")
			}
		}

		Files.createDirectories(installRoot)
		val client = buildHttpClient(proxyUrl)
		val failures = mutableListOf<String>()
		var tmpArchive: Path? = null

		try {
			var downloadedArchive: Path? = null
			var downloadedBytes = 0L
			var winningHost: String? = null

			for ((source, candidateUrl) in candidates) {
				checkCancelled()
				val host = runCatching { URI(candidateUrl).host }.getOrNull() ?: candidateUrl
				emit(DownloadState(phase = DownloadPhase.CONNECTING, progress = 0.02f, sourceHost = host))

				val ext = inferArchiveExtension(candidateUrl).ifEmpty { source.archiveExtension }
				val archiveFile = Files.createTempFile(installRoot, ".ffmpeg-download-", ext)
				tmpArchive = archiveFile
				try {
					downloadedBytes = downloadFile(
						client = client,
						url = candidateUrl,
						host = host,
						dest = archiveFile,
						checkCancelled = ::checkCancelled,
						emit = ::emit,
					)
					val sha = source.sha256?.trim()?.takeIf { it.isNotEmpty() }
					if (sha != null) {
						emit(
							DownloadState(
								phase = DownloadPhase.VERIFYING,
								progress = 0.85f,
								bytesDownloaded = downloadedBytes,
								totalBytes = downloadedBytes,
								sourceHost = host,
							),
						)
						verifySha256(archiveFile, sha, ::checkCancelled)
					}
					downloadedArchive = archiveFile
					winningHost = host
					break
				} catch (cancelled: InterruptedIOException) {
					runCatching { Files.deleteIfExists(archiveFile) }
					throw cancelled
				} catch (interrupted: InterruptedException) {
					Thread.currentThread().interrupt()
					runCatching { Files.deleteIfExists(archiveFile) }
					throw InterruptedIOException("FFmpeg download was cancelled")
				} catch (err: Exception) {
					runCatching { Files.deleteIfExists(archiveFile) }
					failures += "$host: ${err.message ?: err.javaClass.simpleName}"
				}
			}

			val archive = downloadedArchive
				?: error("All FFmpeg download sources failed (${failures.joinToString("; ")})")

			checkCancelled()
			emit(
				DownloadState(
					phase = DownloadPhase.EXTRACTING,
					progress = 0.90f,
					bytesDownloaded = downloadedBytes,
					totalBytes = downloadedBytes,
					sourceHost = winningHost,
				),
			)
			val status = install(
				source = archive,
				installRoot = installRoot,
				tag = tag,
				exeName = exeName,
				verifyBinary = verifyBinary,
			)
			emit(
				DownloadState(
					phase = DownloadPhase.DONE,
					progress = 1.0f,
					bytesDownloaded = downloadedBytes,
					totalBytes = downloadedBytes,
					sourceHost = winningHost,
				),
			)
			return status
		} catch (cancelled: InterruptedIOException) {
			emit(DownloadState(phase = DownloadPhase.CANCELLED, progress = 0f, errorMessage = cancelled.message))
			throw cancelled
		} catch (err: Throwable) {
			val msg = err.message ?: err.javaClass.simpleName
			emit(DownloadState(phase = DownloadPhase.FAILED, progress = 0f, errorMessage = msg))
			throw err
		} finally {
			tmpArchive?.let { runCatching { Files.deleteIfExists(it) } }
			if (publishState) {
				activeDownloadThread.set(null)
				activeDownloadCancel.set(null)
			}
		}
	}

	internal fun expandCandidateSources(
		sources: List<DownloadSource>,
		customMirrorPrefix: String? = null,
	): List<Pair<DownloadSource, String>> {
		val result = ArrayList<Pair<DownloadSource, String>>()
		val seen = HashSet<String>()
		fun add(source: DownloadSource, url: String) {
			if (seen.add(url)) result += source to url
		}
		val custom = customMirrorPrefix?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
		for (source in sources) {
			val url = source.url.trim()
			if (url.startsWith("https://github.com/")) {
				val path = url.removePrefix("https://github.com")
				if (custom != null) {
					add(source, applyMirrorPrefix(custom, url, path))
				}
				add(source, url)
				for (mirror in GITHUB_FALLBACK_MIRRORS) {
					add(source, mirror.trimEnd('/') + path)
				}
			} else {
				add(source, url)
			}
		}
		return result
	}

	private fun applyMirrorPrefix(prefix: String, fullGithubUrl: String, pathAfterHost: String): String = when {
		prefix.endsWith("github.com", ignoreCase = true) -> prefix + pathAfterHost
		else -> "$prefix/$fullGithubUrl"
	}

	/**
	 * Verifies [binary] by executing `ffmpeg -version` and checking available encoders (`-hide_banner -encoders`).
	 */
	internal fun verifyFfmpegBinary(binary: Path): ProbeResult {
		val versionOut = runCommandCapture(listOf(binary.toAbsolutePath().toString(), "-version"))
			?: throw IllegalArgumentException("Failed to execute `${binary.fileName} -version`")
		if (versionOut.first != 0) {
			throw IllegalArgumentException(
				"`${binary.fileName} -version` failed (exit ${versionOut.first}): ${versionOut.second.trim().take(240)}",
			)
		}
		val versionText = parseVersionLine(versionOut.second)
			?: throw IllegalArgumentException("`${binary.fileName}` does not appear to be a valid FFmpeg executable")

		val encodersOut = runCommandCapture(listOf(binary.toAbsolutePath().toString(), "-hide_banner", "-encoders"))
		val missingEncoders = if (encodersOut != null && encodersOut.first == 0) {
			parseMissingEncoders(encodersOut.second)
		} else {
			emptyList()
		}
		return ProbeResult(versionText = versionText, missingEncoders = missingEncoders)
	}

	internal fun parseVersionLine(output: String): String? {
		val firstLine = output.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
		val match = Regex("""^ffmpeg\s+version\s+(\S+)""", RegexOption.IGNORE_CASE).find(firstLine) ?: return null
		val raw = match.groupValues[1]
		// Trim trailing vendor suffix (e.g. "9.0.2-essentials_build-www.gyan.dev" -> "9.0.2") when a clean semver prefix exists.
		val semver = Regex("""^(\d+\.\d+(?:\.\d+)?)""").find(raw)?.groupValues?.get(1)
		return semver ?: raw
	}

	internal fun parseMissingEncoders(encodersOutput: String): List<String> =
		REQUIRED_ENCODERS.filterNot { encoder ->
			Regex("""\s${Regex.escape(encoder)}(\s|$)""").containsMatchIn(encodersOutput)
		}

	internal fun probeStatus(
		installRoot: Path = userInstallRoot(),
		tag: String = platformTag(),
		exeName: String = expectedExecutableName(),
		probeBinary: Boolean = true,
	): Status {
		val userFile = installRoot.resolve(tag).resolve(exeName)
		val userInstalled = Files.isRegularFile(userFile)
		val discovered = discoverExecutable(tag = tag, exeName = exeName, installRoot = installRoot)
		if (discovered != null) {
			val (path, sourceKind) = discovered
			if (!probeBinary) {
				return Status(
					installed = true,
					executablePath = path,
					versionText = null,
					platformTag = tag,
					sourceKind = sourceKind,
					userInstalled = userInstalled,
				)
			}
			val probe = runCatching { verifyFfmpegBinary(path) }.getOrNull()
			if (probe != null) {
				return Status(
					installed = true,
					executablePath = path,
					versionText = probe.versionText,
					platformTag = tag,
					sourceKind = sourceKind,
					userInstalled = userInstalled,
					missingEncoders = probe.missingEncoders,
				)
			}
		}
		return Status(
			installed = false,
			executablePath = null,
			versionText = null,
			platformTag = tag,
			sourceKind = null,
			userInstalled = userInstalled,
		)
	}

	internal fun discoverExecutable(
		tag: String = platformTag(),
		exeName: String = expectedExecutableName(),
		installRoot: Path = userInstallRoot(),
		envPath: String? = System.getenv("PATH"),
		propertyOverride: String? = System.getProperty("psd2live.ffmpeg"),
		p2lEnvOverride: String? = System.getenv("P2L_FFMPEG"),
		legacyEnvOverride: String? = System.getenv("PSD2LIVE_FFMPEG"),
		osName: String = System.getProperty("os.name").orEmpty(),
		pathSeparator: String = File.pathSeparator,
	): Pair<Path, String>? {
		val isWindows = osName.lowercase().contains("win")

		// 1. Explicit JVM property & environment variables
		val explicitCandidates = listOfNotNull(
			propertyOverride?.takeIf { it.isNotBlank() }?.let { it to "property" },
			p2lEnvOverride?.takeIf { it.isNotBlank() }?.let { it to "env" },
			legacyEnvOverride?.takeIf { it.isNotBlank() }?.let { it to "env" },
		)
		for ((raw, kind) in explicitCandidates) {
			resolveExplicitCandidate(raw, exeName, isWindows)?.let { return it to kind }
		}

		// 2. User-installed FFmpeg (~/.psd2live/ffmpeg/<platform>/ffmpeg(.exe))
		val userFile = installRoot.resolve(tag).resolve(exeName)
		if (isExecutableFile(userFile, isWindows)) {
			return userFile.toAbsolutePath().normalize() to "user"
		}

		// 3. System PATH environment variable
		findOnPath(envPath, exeName, isWindows, pathSeparator)?.let { return it to "path" }

		// 4. Standard macOS / Linux system locations (Finder/desktop launchers may omit shell PATH entries)
		val systemCandidates = when {
			osName.lowercase().contains("mac") || osName.lowercase().contains("darwin") ->
				listOf("/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/opt/local/bin/ffmpeg")
			!isWindows ->
				listOf("/usr/bin/ffmpeg", "/usr/local/bin/ffmpeg")
			else -> emptyList()
		}
		for (candidate in systemCandidates) {
			val p = runCatching { Path.of(candidate) }.getOrNull() ?: continue
			if (isExecutableFile(p, isWindows)) {
				return p.toAbsolutePath().normalize() to "system"
			}
		}

		return null
	}

	internal fun findOnPath(
		envPath: String?,
		exeName: String = expectedExecutableName(),
		isWindows: Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("win"),
		pathSeparator: String = File.pathSeparator,
	): Path? {
		if (envPath.isNullOrBlank()) return null
		val userHome = System.getProperty("user.home").orEmpty()
		for (rawEntry in envPath.split(pathSeparator)) {
			var cleaned = rawEntry.trim()
			if (cleaned.length >= 2 && cleaned.startsWith('"') && cleaned.endsWith('"')) {
				cleaned = cleaned.substring(1, cleaned.length - 1).trim()
			}
			if (cleaned.isEmpty()) continue
			if (!isWindows && cleaned.startsWith("~/") && userHome.isNotEmpty()) {
				cleaned = userHome + cleaned.substring(1)
			}
			val dir = runCatching { Path.of(cleaned) }.getOrNull() ?: continue
			val candidate = dir.resolve(exeName)
			if (isExecutableFile(candidate, isWindows)) {
				return candidate.toAbsolutePath().normalize()
			}
		}
		return null
	}

	private fun resolveExplicitCandidate(raw: String, exeName: String, isWindows: Boolean): Path? {
		val p = runCatching { Path.of(raw.trim()).toAbsolutePath().normalize() }.getOrNull() ?: return null
		if (Files.isRegularFile(p)) {
			val name = p.fileName?.toString().orEmpty()
			if ((name.equals("ffmpeg", ignoreCase = true) || name.equals("ffmpeg.exe", ignoreCase = true)) &&
				isExecutableFile(p, isWindows)
			) {
				return p
			}
		}
		if (Files.isDirectory(p)) {
			for (rel in listOf(exeName, "bin/$exeName")) {
				val candidate = p.resolve(rel)
				if (isExecutableFile(candidate, isWindows)) return candidate.toAbsolutePath().normalize()
			}
		}
		return null
	}

	private fun isExecutableFile(path: Path, isWindows: Boolean): Boolean {
		if (!Files.isRegularFile(path)) return false
		return if (isWindows) true else Files.isExecutable(path)
	}

	internal fun selectBestEntry(paths: Collection<String>, tag: String, exeName: String): String? {
		val candidates = paths.filter { p ->
			val normalized = p.replace('\\', '/')
			val segments = normalized.split('/')
			if (segments.any { it == ".." }) return@filter false
			segments.lastOrNull().equals(exeName, ignoreCase = true)
		}
		if (candidates.isEmpty()) return null

		fun score(rawPath: String): Int {
			val p = rawPath.replace('\\', '/').lowercase()
			var s = 0
			if ("/bin/" in p || p.startsWith("bin/")) s += 50
			if (p.count { it == '/' } <= 2) s += 10
			when (tag) {
				"windows-x64" -> {
					if ("win64" in p || "x86_64" in p || "amd64" in p) s += 30
					if ("arm64" in p || "aarch64" in p) s -= 100
				}
				"windows-arm64" -> {
					if ("winarm64" in p || "arm64" in p || "aarch64" in p) s += 30
					if ("win64" in p || "x86_64" in p) s -= 100
				}
				"linux-x64" -> {
					if ("linux64" in p || "x86_64" in p || "amd64" in p) s += 30
					if ("arm64" in p || "aarch64" in p) s -= 100
				}
				"linux-arm64" -> {
					if ("linuxarm64" in p || "arm64" in p || "aarch64" in p) s += 30
					if ("linux64" in p || "x86_64" in p) s -= 100
				}
				"macos-arm64" -> {
					if ("arm64" in p || "aarch64" in p) s += 30
				}
				"macos-x64" -> {
					if ("x86_64" in p || "amd64" in p) s += 30
				}
			}
			return s
		}

		return candidates.maxByOrNull(::score)
	}

	private fun extractFromZip(zipPath: Path, tag: String, exeName: String, staged: Path, installRoot: Path) {
		ZipFile(zipPath.toFile()).use { zip ->
			val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
			val chosen = selectBestEntry(entries.map { it.name }, tag, exeName)
				?: throw IllegalArgumentException(
					"Could not find `$exeName` inside `${zipPath.fileName}`. " +
						"Please choose an FFmpeg build archive or binary for `$tag`.",
				)
			val entry = zip.getEntry(chosen) ?: error("Missing zip entry: $chosen")
			if (entry.size > MAX_ARCHIVE_BINARY_BYTES) {
				throw IllegalArgumentException("FFmpeg binary entry in archive exceeds size limit")
			}
			zip.getInputStream(entry).use { input ->
				copyWithLimit(input, staged, MAX_ARCHIVE_BINARY_BYTES)
			}
			val licenseDir = installRoot.resolve("licenses")
			for (lic in entries) {
				val normalizedName = lic.name.replace('\\', '/')
				if (".." in normalizedName.split('/')) continue
				val base = normalizedName.substringAfterLast('/')
				if (normalizedName.count { it == '/' } <= 2 &&
					isLicenseOrReadmeFile(base) &&
					lic.size in 1..512_000
				) {
					runCatching {
						Files.createDirectories(licenseDir)
						zip.getInputStream(lic).use { input ->
							Files.copy(input, licenseDir.resolve(base), StandardCopyOption.REPLACE_EXISTING)
						}
					}
				}
			}
		}
	}

	private fun extractFromTar(archivePath: Path, tag: String, exeName: String, staged: Path, installRoot: Path) {
		val extractDir = Files.createTempDirectory(installRoot, ".ffmpeg-tar-")
		try {
			val process = try {
				ProcessBuilder("tar", "-xf", archivePath.toAbsolutePath().toString(), "-C", extractDir.toAbsolutePath().toString())
					.redirectErrorStream(true)
					.start()
			} catch (err: Exception) {
				throw IllegalStateException("System `tar` command is required to extract `${archivePath.fileName}`", err)
			}
			val output = StringBuilder()
			val reader = Thread { process.inputStream.bufferedReader().forEachLine { output.appendLine(it) } }
				.apply { isDaemon = true; start() }
			val finished = process.waitFor(TAR_TIMEOUT_SECONDS, TimeUnit.SECONDS)
			if (!finished) {
				process.destroyForcibly()
				throw IllegalStateException("Extracting `${archivePath.fileName}` timed out")
			}
			reader.join(2_000)
			if (process.exitValue() != 0) {
				throw IllegalArgumentException(
					"Failed to extract `${archivePath.fileName}` (tar exit ${process.exitValue()}): ${output.toString().trim().take(240)}",
				)
			}
			extractFromDirectory(extractDir, tag, exeName, staged, installRoot)
		} finally {
			deleteTree(extractDir)
		}
	}

	private fun extractFromDirectory(dir: Path, tag: String, exeName: String, staged: Path, installRoot: Path) {
		val rootReal = dir.toRealPath()
		val files = Files.walk(dir, 6).use { walk ->
			walk.filter { candidate ->
				Files.isRegularFile(candidate) &&
					!Files.isSymbolicLink(candidate) &&
					runCatching { candidate.toRealPath().startsWith(rootReal) }.getOrDefault(false)
			}.toList()
		}
		val relMap = files.associateBy { dir.relativize(it).toString().replace('\\', '/') }
		val chosenRel = selectBestEntry(relMap.keys, tag, exeName)
			?: throw IllegalArgumentException("Could not find `$exeName` under `$dir`.")
		val chosenFile = relMap.getValue(chosenRel)
		if (Files.size(chosenFile) > MAX_ARCHIVE_BINARY_BYTES) {
			throw IllegalArgumentException("FFmpeg binary exceeds size limit")
		}
		Files.copy(chosenFile, staged, StandardCopyOption.REPLACE_EXISTING)

		val licenseDir = installRoot.resolve("licenses")
		for ((rel, file) in relMap) {
			val base = rel.substringAfterLast('/')
			if (rel.count { it == '/' } <= 2 && isLicenseOrReadmeFile(base) && Files.size(file) in 1..512_000) {
				runCatching {
					Files.createDirectories(licenseDir)
					Files.copy(file, licenseDir.resolve(base), StandardCopyOption.REPLACE_EXISTING)
				}
			}
		}
	}

	private fun isLicenseOrReadmeFile(fileName: String): Boolean {
		val upper = fileName.uppercase()
		val isNotice = upper.startsWith("LICENSE") || upper.startsWith("COPYING") || upper.startsWith("README")
		if (!isNotice) return false
		return '.' !in fileName || upper.endsWith(".TXT") || upper.endsWith(".MD") || upper.endsWith(".GPLV3") || upper.endsWith(".LGPLV3")
	}

	private fun isTarArchiveName(lowerName: String): Boolean =
		lowerName.endsWith(".tar.xz") ||
			lowerName.endsWith(".tar.gz") ||
			lowerName.endsWith(".tgz") ||
			lowerName.endsWith(".tar.bz2") ||
			lowerName.endsWith(".txz") ||
			lowerName.endsWith(".tar")

	private fun inferArchiveExtension(url: String): String {
		val path = runCatching { URI(url).path }.getOrNull()?.lowercase().orEmpty()
		return when {
			path.endsWith(".tar.xz") -> ".tar.xz"
			path.endsWith(".tar.gz") -> ".tar.gz"
			path.endsWith(".tgz") -> ".tgz"
			path.endsWith(".tar.bz2") -> ".tar.bz2"
			path.endsWith(".txz") -> ".txz"
			path.endsWith(".tar") -> ".tar"
			path.endsWith(".zip") || path.endsWith("/zip") -> ".zip"
			path.endsWith(".exe") -> ".exe"
			else -> ".zip"
		}
	}

	private fun copyWithLimit(input: java.io.InputStream, dest: Path, maxBytes: Long) {
		var copied = 0L
		Files.newOutputStream(dest).use { out ->
			val buf = ByteArray(64 * 1024)
			while (true) {
				val n = input.read(buf)
				if (n < 0) break
				copied += n
				if (copied > maxBytes) {
					throw IllegalArgumentException("Archive entry exceeds maximum permitted size ($maxBytes bytes)")
				}
				out.write(buf, 0, n)
			}
		}
	}

	private fun downloadFile(
		client: HttpClient,
		url: String,
		host: String,
		dest: Path,
		checkCancelled: () -> Unit,
		emit: (DownloadState) -> Unit,
	): Long {
		val request = HttpRequest.newBuilder(URI.create(url))
			.timeout(Duration.ofMillis(READ_TIMEOUT_MS))
			.header("User-Agent", "PSD2Live-FFmpegInstaller/1.0")
			.GET()
			.build()
		val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
		val status = response.statusCode()
		if (status !in 200..299) {
			response.body().use { /* drain */ }
			throw IllegalStateException("HTTP $status from $url")
		}
		val totalBytes = response.headers().firstValueAsLong("content-length").orElse(0L).coerceAtLeast(0L)
		val samples = ArrayDeque<Pair<Long, Long>>()
		val startNs = System.nanoTime()
		samples.addLast(startNs to 0L)
		var lastEmitNs = 0L
		var downloaded = 0L

		response.body().use { input ->
			Files.newOutputStream(dest).use { out ->
				val buf = ByteArray(64 * 1024)
				while (true) {
					checkCancelled()
					val n = input.read(buf)
					if (n < 0) break
					out.write(buf, 0, n)
					downloaded += n
					if (downloaded > MAX_ARCHIVE_BINARY_BYTES) {
						throw IllegalStateException("Downloaded archive exceeds maximum permitted size")
					}
					val nowNs = System.nanoTime()
					if (lastEmitNs == 0L || nowNs - lastEmitNs >= SPEED_SAMPLE_INTERVAL_NS) {
						samples.addLast(nowNs to downloaded)
						while (samples.size > 2 && nowNs - samples.peekFirst().first > SPEED_WINDOW_NS) {
							samples.removeFirst()
						}
						val oldest = samples.peekFirst()
						val dtNs = (nowNs - oldest.first).coerceAtLeast(1L)
						val delta = (downloaded - oldest.second).coerceAtLeast(0L)
						val speed = (delta.toDouble() * 1_000_000_000.0 / dtNs.toDouble()).toLong().coerceAtLeast(0L)
						val frac = if (totalBytes > 0L) {
							(0.05f + 0.78f * (downloaded.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0)).toFloat()
						} else {
							0.40f
						}
						emit(
							DownloadState(
								phase = DownloadPhase.DOWNLOADING,
								progress = frac,
								bytesDownloaded = downloaded,
								totalBytes = totalBytes,
								speedBytesPerSec = speed,
								sourceHost = host,
							),
						)
						lastEmitNs = nowNs
					}
				}
			}
		}
		if (downloaded <= 0L) {
			throw IllegalStateException("Empty response from $url")
		}
		val elapsedNs = (System.nanoTime() - startNs).coerceAtLeast(1L)
		val avgSpeed = (downloaded.toDouble() * 1_000_000_000.0 / elapsedNs.toDouble()).toLong().coerceAtLeast(0L)
		emit(
			DownloadState(
				phase = DownloadPhase.DOWNLOADING,
				progress = 0.83f,
				bytesDownloaded = downloaded,
				totalBytes = totalBytes.coerceAtLeast(downloaded),
				speedBytesPerSec = avgSpeed,
				sourceHost = host,
			),
		)
		return downloaded
	}

	private fun verifySha256(file: Path, expectedHex: String, checkCancelled: () -> Unit) {
		val digest = MessageDigest.getInstance("SHA-256")
		Files.newInputStream(file).use { input ->
			val buf = ByteArray(64 * 1024)
			while (true) {
				checkCancelled()
				val n = input.read(buf)
				if (n < 0) break
				digest.update(buf, 0, n)
			}
		}
		val actual = HexFormat.of().formatHex(digest.digest())
		if (!actual.equals(expectedHex.trim(), ignoreCase = true)) {
			throw IllegalStateException("FFmpeg archive SHA-256 mismatch: expected ${expectedHex.lowercase()}, got $actual")
		}
	}

	private fun buildHttpClient(proxyUrl: String?): HttpClient {
		val builder = HttpClient.newBuilder()
			.connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS))
			.followRedirects(HttpClient.Redirect.NORMAL)
		val effectiveProxy = proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
			?: System.getenv("HTTPS_PROXY")?.trim()?.takeIf { it.isNotEmpty() }
			?: System.getenv("https_proxy")?.trim()?.takeIf { it.isNotEmpty() }
			?: System.getenv("HTTP_PROXY")?.trim()?.takeIf { it.isNotEmpty() }
			?: System.getenv("http_proxy")?.trim()?.takeIf { it.isNotEmpty() }
		if (effectiveProxy != null) {
			runCatching {
				val uri = URI.create(if ("://" in effectiveProxy) effectiveProxy else "http://$effectiveProxy")
				val host = uri.host
				if (!host.isNullOrBlank()) {
					val port = if (uri.port > 0) uri.port else 8080
					builder.proxy(ProxySelector.of(InetSocketAddress(host, port)))
				}
			}
		}
		return builder.build()
	}

	private fun runCommandCapture(command: List<String>): Pair<Int, String>? = runCatching {
		val process = ProcessBuilder(command).redirectErrorStream(true).start()
		val output = StringBuilder()
		val reader = Thread {
			runCatching {
				process.inputStream.bufferedReader().forEachLine { line ->
					if (output.length < 256_000) output.appendLine(line)
				}
			}
		}.apply { isDaemon = true; start() }
		val finished = process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
		if (!finished) {
			process.destroyForcibly()
			return@runCatching null
		}
		reader.join(2_000)
		process.exitValue() to output.toString()
	}.getOrNull()

	private fun makeExecutableBestEffort(path: Path) {
		runCatching {
			val perms = Files.getPosixFilePermissions(path).toMutableSet()
			perms += PosixFilePermission.OWNER_EXECUTE
			perms += PosixFilePermission.GROUP_EXECUTE
			perms += PosixFilePermission.OTHERS_EXECUTE
			Files.setPosixFilePermissions(path, perms)
		}
		runCatching { path.toFile().setExecutable(true, false) }
	}

	private fun clearMacQuarantineBestEffort(path: Path) {
		val os = System.getProperty("os.name").orEmpty().lowercase()
		if (!os.contains("mac") && !os.contains("darwin")) return
		runCatching {
			val proc = ProcessBuilder("xattr", "-d", "com.apple.quarantine", path.toAbsolutePath().toString())
				.redirectErrorStream(true)
				.start()
			proc.waitFor(3, TimeUnit.SECONDS)
		}
	}

	private fun deleteTree(root: Path) {
		if (!Files.exists(root)) return
		Files.walk(root).use { walk ->
			walk.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
		}
	}

	fun formatBytes(bytes: Long): String = when {
		bytes >= 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
		bytes >= 1024L -> String.format(java.util.Locale.ROOT, "%.0f KB", bytes.toDouble() / 1024.0)
		else -> "$bytes B"
	}

	fun formatSpeed(bytesPerSec: Long): String = when {
		bytesPerSec >= 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f MB/s", bytesPerSec.toDouble() / (1024.0 * 1024.0))
		bytesPerSec >= 1024L -> String.format(java.util.Locale.ROOT, "%.0f KB/s", bytesPerSec.toDouble() / 1024.0)
		else -> "$bytesPerSec B/s"
	}
}
