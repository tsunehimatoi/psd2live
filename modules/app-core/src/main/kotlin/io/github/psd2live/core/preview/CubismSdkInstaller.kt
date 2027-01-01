/** Installs, discovers, verifies, and hot-activates user-provided Live2DCubismCore binaries. */
package io.github.psd2live.core

import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.util.SourceCheckout
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/**
 * Installs, discovers, validates and hot-activates a user-downloaded official Live2D Cubism SDK for Native
 * (`Live2DCubismCore`), with zero bundled SDK files and zero compiler/CMake requirements.
 *
 * Accepts any of:
 * 1. An unextracted official `CubismSdkForNative-*.zip` archive
 * 2. An extracted `CubismSdkForNative-*` directory (or its `Core/` directory)
 * 3. A standalone `Live2DCubismCore.{dll,so,dylib}` shared library file
 */
object CubismSdkInstaller {
	const val OFFICIAL_DOWNLOAD_URL: String = "https://www.live2d.com/download/cubism-sdk/download-native/"

	data class Status(
		val installed: Boolean,
		val hostCompiled: Boolean,
		val libraryPath: Path?,
		val versionRaw: Int,
		val versionText: String?,
		val latestMocVersion: Int,
		val platformTag: String,
		val sourceKind: String?,
	)

	private val _status = MutableStateFlow(probeStatus())
	val statusFlow: StateFlow<Status> = _status.asStateFlow()

	val currentStatus: Status get() = _status.value

	fun platformTag(
		osName: String = System.getProperty("os.name").orEmpty(),
		osArch: String = System.getProperty("os.arch").orEmpty(),
	): String {
		val os = osName.lowercase()
		val arch = osArch.lowercase()
		val isArm = arch == "aarch64" || arch == "arm64"
		val isX86 = arch == "x86" || arch == "i386" || arch == "i686"
		return when {
			os.contains("win") -> when {
				isArm -> "windows-arm64"
				isX86 -> "windows-x86"
				else -> "windows-x64"
			}
			os.contains("mac") || os.contains("darwin") -> if (isArm) "macos-arm64" else "macos-x64"
			else -> if (isArm) "linux-arm64" else "linux-x64"
		}
	}

	fun expectedLibraryFileName(
		osName: String = System.getProperty("os.name").orEmpty(),
	): String {
		val os = osName.lowercase()
		return when {
			os.contains("win") -> "Live2DCubismCore.dll"
			os.contains("mac") || os.contains("darwin") -> "libLive2DCubismCore.dylib"
			else -> "libLive2DCubismCore.so"
		}
	}

	fun userInstallRoot(
		userHome: Path = Path.of(System.getProperty("user.home").ifBlank { "." }),
	): Path = userHome.resolve(".psd2live").resolve("cubism")

	fun userPlatformDir(
		userHome: Path = Path.of(System.getProperty("user.home").ifBlank { "." }),
		tag: String = platformTag(),
	): Path = userInstallRoot(userHome).resolve(tag)

	fun formatVersion(raw: Int): String? {
		if (raw == 0) return null
		val major = (raw ushr 24) and 0xFF
		val minor = (raw ushr 16) and 0xFF
		val patch = raw and 0xFFFF
		return "$major.$minor.$patch"
	}

	/** Re-scans user directories and environment variables, updating [statusFlow]. */
	@Synchronized
	fun refresh(): Status {
		val next = probeStatus()
		_status.value = next
		return next
	}

	/**
	 * Ensures `Live2DCubismCore` is bound in [runtime] (auto-discovering from user install or environment).
	 * Returns the active Core version word, or throws [IllegalStateException] with installation guidance.
	 */
	@Synchronized
	fun ensureActivated(runtime: P2lRuntime? = runCatching { P2lRuntime.load() }.getOrNull()): Int {
		val rt = runtime ?: error("The PSD2Live native runtime (p2l_runtime) is not available")
		if (!rt.cubismHostEnabled) {
			error("This p2l_runtime binary was built without cubism-host (manual build with Host layer disabled)")
		}
		val existing = rt.cubismCoreVersion
		if (existing != 0) {
			if (!_status.value.installed) _status.value = probeStatus(rt)
			return existing
		}
		val status = probeStatus(rt)
		val lib = status.libraryPath
			?: error("Live2D Cubism SDK is not installed. Download CubismSdkForNative from $OFFICIAL_DOWNLOAD_URL and install it in Settings -> Graphics or via `psd2live cubism install <path>`.")
		val version = rt.setCubismCore(lib.toAbsolutePath().normalize().toString())
		_status.value = probeStatus(rt)
		return version
	}

	/**
	 * Installs `Live2DCubismCore` from [source] (`.zip`, extracted SDK folder, or shared library file) into
	 * [installRoot] (`~/.psd2live/cubism/<platform>/`), verifies its C ABI symbols, and hot-activates it in `p2lrt`.
	 */
	@Synchronized
	fun install(
		source: Path,
		installRoot: Path = userInstallRoot(),
		tag: String = platformTag(),
		libName: String = expectedLibraryFileName(),
	): Status {
		val normalized = source.toAbsolutePath().normalize()
		require(Files.exists(normalized)) { "Path does not exist: $normalized" }

		val destDir = installRoot.resolve(tag)
		Files.createDirectories(destDir)
		val staged = Files.createTempFile(destDir, ".cubism-core-", ".tmp")
		try {
			when {
				Files.isDirectory(normalized) -> extractFromDirectory(normalized, tag, libName, staged, installRoot)
				normalized.fileName.toString().endsWith(".zip", ignoreCase = true) ->
					extractFromZip(normalized, tag, libName, staged, installRoot)
				Files.isRegularFile(normalized) ->
					Files.copy(normalized, staged, StandardCopyOption.REPLACE_EXISTING)
				else -> error("Unsupported Cubism SDK source: $normalized")
			}

			val (versionRaw, latestMoc) = verifyCoreBinary(staged)
			require(versionRaw != 0) { "Invalid Live2DCubismCore binary (csmGetVersion returned 0)" }

			val finalTarget = destDir.resolve(libName)
			Files.move(staged, finalTarget, StandardCopyOption.REPLACE_EXISTING)

			// Hot-activate in p2l_runtime if loaded in this JVM and targeting the current host platform.
			val runtime = runCatching { P2lRuntime.load() }.getOrNull()
			if (tag == platformTag() && runtime != null && runtime.cubismHostEnabled) {
				runBestEffort("CubismSdkInstaller.activateCore") { runtime.setCubismCore(finalTarget.toString()) }
			}

			val installedStatus = Status(
				installed = true,
				hostCompiled = runtime?.cubismHostEnabled ?: true,
				libraryPath = finalTarget,
				versionRaw = versionRaw,
				versionText = formatVersion(versionRaw),
				latestMocVersion = latestMoc,
				platformTag = tag,
				sourceKind = "user",
			)
			if (installRoot == userInstallRoot() && tag == platformTag()) {
				_status.value = installedStatus
			}
			return installedStatus
		} finally {
			runQuietly { Files.deleteIfExists(staged) }
		}
	}

	/** Removes user-installed Cubism SDK files under [installRoot] (`~/.psd2live/cubism`). */
	@Synchronized
	fun remove(installRoot: Path = userInstallRoot()): Status {
		if (Files.exists(installRoot)) {
			Files.walk(installRoot).use { walk ->
				walk.sorted(Comparator.reverseOrder()).forEach { runQuietly { Files.deleteIfExists(it) } }
			}
		}
		return if (installRoot == userInstallRoot()) refresh() else probeStatus(installRoot = installRoot)
	}

	/**
	 * Verifies that [binary] is a valid `Live2DCubismCore` shared library for the running JVM's OS/arch,
	 * returning `(csmGetVersion(), csmGetLatestMocVersion())`.
	 */
	fun verifyCoreBinary(binary: Path): Pair<Int, Int> {
		// Use a confined arena when probing so validation does not pin the temporary file handle on Windows!
		return Arena.ofConfined().use { arena ->
			val lookup = try {
				SymbolLookup.libraryLookup(binary, arena)
			} catch (err: Throwable) {
				throw IllegalArgumentException("Incompatible or unreadable Live2DCubismCore shared library (${err.message ?: err.javaClass.simpleName})", err)
			}
			val required = listOf("csmGetVersion", "csmReviveMocInPlace", "csmGetSizeofModel", "csmInitializeModelInPlace", "csmUpdateModel")
			for (sym in required) {
				if (lookup.find(sym).isEmpty) {
					throw IllegalArgumentException("Library is missing required Live2DCubismCore symbol `$sym`")
				}
			}
			if (lookup.find("csmGetRenderOrders").isEmpty && lookup.find("csmGetDrawableRenderOrders").isEmpty) {
				throw IllegalArgumentException("Library exports neither `csmGetRenderOrders` nor `csmGetDrawableRenderOrders`")
			}
			val linker = Linker.nativeLinker()
			val getVersion = linker.downcallHandle(
				lookup.find("csmGetVersion").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT),
			)
			val version = getVersion.invokeExact() as Int
			val latestMoc = lookup.find("csmGetLatestMocVersion").orElse(null)?.let { sym ->
				val fn = linker.downcallHandle(sym, FunctionDescriptor.of(ValueLayout.JAVA_INT))
				fn.invokeExact() as Int
			} ?: 0
			version to latestMoc
		}
	}

	private const val MAX_LIBRARY_BYTES = 64L * 1024L * 1024L
	private const val MAX_LICENSE_BYTES = 512L * 1024L

	private fun copyWithLimit(input: java.io.InputStream, target: Path, maxBytes: Long) {
		Files.newOutputStream(target).use { out ->
			val buf = ByteArray(16 * 1024)
			var total = 0L
			while (true) {
				val n = input.read(buf)
				if (n < 0) break
				total += n
				if (total > maxBytes) {
					throw IllegalArgumentException("ZIP entry exceeds maximum allowed size ($maxBytes bytes)")
				}
				out.write(buf, 0, n)
			}
		}
	}

	private fun extractFromZip(zipPath: Path, tag: String, libName: String, staged: Path, installRoot: Path) {
		ZipFile(zipPath.toFile()).use { zip ->
			val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
			val chosen = selectBestEntry(entries.map { it.name }, tag, libName)
				?: throw IllegalArgumentException(
					"Could not find `$libName` for platform `$tag` inside `${zipPath.fileName}`. " +
						"Please download the matching Cubism SDK for Native package from $OFFICIAL_DOWNLOAD_URL."
				)
			val entry = zip.getEntry(chosen) ?: error("Missing zip entry: $chosen")
			zip.getInputStream(entry).use { input ->
				copyWithLimit(input, staged, MAX_LIBRARY_BYTES)
			}
			// Preserve the SDK's own license files locally for the user's reference (never redistributed).
			val licenseDir = installRoot.resolve("licenses").toAbsolutePath().normalize()
			for (lic in entries) {
				val normalized = lic.name.replace('\\', '/')
				if (normalized.startsWith("/") || normalized.contains(':') || normalized.split('/').any { it == ".." }) {
					continue
				}
				val base = normalized.substringAfterLast('/')
				if (base.isBlank() || base == "." || base == "..") continue
				if (normalized.count { it == '/' } <= 2 &&
					(base.startsWith("LICENSE", ignoreCase = true) || base.contains("License", ignoreCase = true)) &&
					(base.endsWith(".txt", ignoreCase = true) || base.endsWith(".md", ignoreCase = true)) &&
					lic.size in 1..MAX_LICENSE_BYTES
				) {
					runBestEffort("CubismSdkInstaller.copyLicense") {
						val target = licenseDir.resolve(base).normalize()
						require(target.startsWith(licenseDir) && target != licenseDir) { "Unsafe license path: $base" }
						Files.createDirectories(licenseDir)
						zip.getInputStream(lic).use { input ->
							copyWithLimit(input, target, MAX_LICENSE_BYTES)
						}
					}
				}
			}
		}
	}

	private fun extractFromDirectory(dir: Path, tag: String, libName: String, staged: Path, installRoot: Path) {
		val files = Files.walk(dir, 6).use { walk ->
			walk.filter { Files.isRegularFile(it) }.toList()
		}
		val relMap = files.associateBy { dir.relativize(it).toString().replace('\\', '/') }
		val chosenRel = selectBestEntry(relMap.keys, tag, libName)
			?: throw IllegalArgumentException(
				"Could not find `$libName` for platform `$tag` under `$dir`."
			)
		Files.copy(relMap.getValue(chosenRel), staged, StandardCopyOption.REPLACE_EXISTING)

		val licenseDir = installRoot.resolve("licenses")
		for ((rel, file) in relMap) {
			val base = rel.substringAfterLast('/')
			if (rel.count { it == '/' } <= 2 &&
				(base.startsWith("LICENSE", ignoreCase = true) || base.contains("License", ignoreCase = true)) &&
				(base.endsWith(".txt", ignoreCase = true) || base.endsWith(".md", ignoreCase = true))
			) {
				runBestEffort("CubismSdkInstaller.copyLicense") {
					Files.createDirectories(licenseDir)
					Files.copy(file, licenseDir.resolve(base), StandardCopyOption.REPLACE_EXISTING)
				}
			}
		}
	}

	/**
	 * Ranks candidate relative paths inside an official `CubismSdkForNative` archive/folder so the exact
	 * OS + CPU architecture shared library (`Core/dll/...`) wins unambiguously.
	 */
	fun selectBestEntry(paths: Collection<String>, tag: String, libName: String): String? {
		val candidates = paths.filter { p ->
			p.substringAfterLast('/').equals(libName, ignoreCase = true)
		}
		if (candidates.isEmpty()) return null

		fun score(rawPath: String): Int {
			val p = rawPath.replace('\\', '/').lowercase()
			var s = 0
			if ("/core/dll/" in p || p.startsWith("core/dll/")) s += 50
			else if ("/dll/" in p) s += 30
			when (tag) {
				"windows-x64" -> {
					if ("/windows/x86_64/" in p || "/x86_64/" in p) s += 100
					if ("/x86/" in p && "/x86_64/" !in p) s -= 200
					if ("/arm64/" in p) s -= 200
				}
				"windows-x86" -> {
					if ("/windows/x86/" in p || ("/x86/" in p && "/x86_64/" !in p)) s += 100
					if ("/x86_64/" in p || "/arm64/" in p) s -= 200
				}
				"windows-arm64" -> {
					if ("/arm64/" in p || "/aarch64/" in p) s += 100
					if ("/x86_64/" in p || "/x86/" in p) s -= 200
				}
				"linux-x64" -> {
					if ("/linux/x86_64/" in p || "/x86_64/" in p) s += 100
					if ("/arm64/" in p || "/aarch64/" in p) s -= 200
				}
				"linux-arm64" -> {
					if ("/arm64/" in p || "/aarch64/" in p) s += 100
					if ("/x86_64/" in p) s -= 200
				}
				"macos-arm64" -> {
					if ("/macos/arm64/" in p || "/macos/universal/" in p || "/macos/" in p) s += 100
				}
				"macos-x64" -> {
					if ("/macos/x86_64/" in p || "/macos/universal/" in p || "/macos/" in p) s += 100
				}
			}
			return s
		}

		return candidates
			.map { it to score(it) }
			.filter { it.second >= 0 }
			.maxByOrNull { it.second }
			?.first
	}

	private fun probeStatus(
		runtime: P2lRuntime? = runCatching { P2lRuntime.load() }.getOrNull(),
		installRoot: Path = userInstallRoot(),
	): Status {
		val tag = platformTag()
		val libName = expectedLibraryFileName()
		val hostCompiled = runtime?.cubismHostEnabled ?: true

		val discovered = discoverInstalledLibrary(tag, libName, installRoot)
		if (discovered != null) {
			val (path, sourceKind) = discovered
			val verified = runCatching { verifyCoreBinary(path) }.getOrNull()
			if (verified != null && verified.first != 0) {
				return Status(
					installed = true,
					hostCompiled = hostCompiled,
					libraryPath = path,
					versionRaw = verified.first,
					versionText = formatVersion(verified.first),
					latestMocVersion = verified.second,
					platformTag = tag,
					sourceKind = sourceKind,
				)
			}
		}

		val activeVer = if (hostCompiled) runtime?.cubismCoreVersion ?: 0 else 0
		return Status(
			installed = activeVer != 0,
			hostCompiled = hostCompiled,
			libraryPath = null,
			versionRaw = activeVer,
			versionText = formatVersion(activeVer),
			latestMocVersion = 0,
			platformTag = tag,
			sourceKind = if (activeVer != 0) "linked" else null,
		)
	}

	fun discoverInstalledLibrary(tag: String, libName: String, installRoot: Path = userInstallRoot()): Pair<Path, String>? {
		// 1. User install directory (~/.psd2live/cubism/<platform>/Live2DCubismCore.*)
		val userFile = installRoot.resolve(tag).resolve(libName)
		if (Files.isRegularFile(userFile)) return userFile to "user"

		// 2. Explicit JVM properties & environment variables
		val envCandidates = listOfNotNull(
			System.getProperty("psd2live.cubism.core")?.takeIf { it.isNotBlank() }?.let { it to "property" },
			System.getProperty("psd2live.cubism.path")?.takeIf { it.isNotBlank() }?.let { it to "property" },
			System.getenv("CUBISM_CORE_LIBRARY")?.takeIf { it.isNotBlank() }?.let { it to "env" },
			System.getenv("PSD2LIVE_CUBISM_CORE")?.takeIf { it.isNotBlank() }?.let { it to "env" },
			System.getenv("CUBISM_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { it to "env" },
			System.getenv("CUBISM_SDK_PATH")?.takeIf { it.isNotBlank() }?.let { it to "env" },
			System.getenv("LIVE2D_SDK_PATH")?.takeIf { it.isNotBlank() }?.let { it to "env" },
		)
		for ((raw, kind) in envCandidates) {
			val p = runCatching { Path.of(raw).toAbsolutePath().normalize() }.getOrNull() ?: continue
			if (Files.isRegularFile(p) && p.fileName.toString().equals(libName, ignoreCase = true)) {
				return p to kind
			}
			if (Files.isDirectory(p)) {
				val direct = p.resolve(libName)
				if (Files.isRegularFile(direct)) return direct to kind
				val found = runCatching {
					val files = Files.walk(p, 5).use { walk -> walk.filter { Files.isRegularFile(it) }.toList() }
					val rels = files.associateBy { p.relativize(it).toString().replace('\\', '/') }
					selectBestEntry(rels.keys, tag, libName)?.let { rels[it] }
				}.getOrNull()
				if (found != null) return found to kind
			}
		}

		// 3. The .cubism-sdk directory of the source checkout a development build runs from
		val checkout = SourceCheckout.root
		for (local in listOfNotNull(checkout?.resolve("runtime/.cubism-sdk"), checkout?.resolve(".cubism-sdk"))) {
			if (Files.isDirectory(local)) {
				val found = runCatching {
					val files = Files.walk(local, 5).use { walk -> walk.filter { Files.isRegularFile(it) }.toList() }
					val rels = files.associateBy { local.relativize(it).toString().replace('\\', '/') }
					selectBestEntry(rels.keys, tag, libName)?.let { rels[it] }
				}.getOrNull()
				if (found != null) return found.toAbsolutePath().normalize() to "workspace"
			}
		}
		return null
	}
}
