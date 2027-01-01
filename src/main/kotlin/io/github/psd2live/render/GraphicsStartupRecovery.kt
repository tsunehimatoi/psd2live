/**
 * Progressive startup crash recovery for native GPU backends and safe LWJGL native extraction path configuration.
 */
package io.github.psd2live.render

import java.nio.file.Files
import java.nio.file.Path
import java.util.prefs.Preferences

/**
 * Guards startup against native OpenGL / MSAA driver crashes (`EXCEPTION_ACCESS_VIOLATION` / `SIGSEGV`) that terminate
 * the JVM before the user can reach Settings > Graphics.
 *
 * A pending marker is flushed to [preferences] before Skiko or AWT initializes any graphics backend, and cleared only
 * once the first window has rendered and settled ([finish]). Consecutive unfinished startups degrade progressively for
 * the current session only without overwriting the user's saved graphics preferences:
 * 1. First interrupted startup ([Step.SAFE_OPENGL]): turns off window/canvas MSAA, [WindowCompositor] offscreen caching,
 *    and GPU editing canvases ([RenderPath.SOFTWARE_CANVAS]) for this session.
 * 2. Second consecutive interrupted startup ([Step.SOFTWARE]): switches the entire window to [RenderPath.SOFTWARE]
 *    (`skiko.renderApi=SOFTWARE`) for this session, bypassing the system GPU driver completely.
 */
class GraphicsStartupRecovery(
	private val preferences: Preferences,
	private val currentPid: Long = ProcessHandle.current().pid(),
	private val isPidAlive: (Long) -> Boolean = { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
) {
	enum class Step {
		NONE,
		SAFE_OPENGL,
		SOFTWARE,
	}

	data class Outcome(
		val options: GraphicsOptions,
		val step: Step,
	)

	@Volatile private var armed = false

	fun begin(): Outcome {
		val stored = GraphicsOptions.stored { key -> preferences.get(key, null) }
		if (stored.renderPath == RenderPath.SOFTWARE) {
			if (!isOwnedByAnotherLiveProcess()) clearMarkers()
			armed = false
			return Outcome(stored, Step.NONE)
		}
		if (preferences.getBoolean(KEY_PENDING, false)) {
			if (isOwnedByAnotherLiveProcess()) {
				// Another live PSD2Live process is currently starting up; never misclassify a concurrent launch as a crash.
				armed = false
				return Outcome(stored, Step.NONE)
			}
			val failures = (preferences.getInt(KEY_FAILURES, 0) + 1).coerceAtMost(2)
			val safeGl = safeOpenGl(stored)
			return if (failures == 1 && stored != safeGl) {
				preferences.putBoolean(KEY_PENDING, true)
				preferences.putInt(KEY_FAILURES, 1)
				preferences.putLong(KEY_PENDING_PID, currentPid)
				preferences.flush()
				armed = true
				Outcome(safeGl, Step.SAFE_OPENGL)
			} else {
				val software = safeSoftware(stored)
				preferences.putBoolean(KEY_PENDING, false)
				preferences.putInt(KEY_FAILURES, 0)
				preferences.remove(KEY_PENDING_PID)
				preferences.flush()
				armed = false
				Outcome(software, Step.SOFTWARE)
			}
		}
		preferences.putBoolean(KEY_PENDING, true)
		preferences.putInt(KEY_FAILURES, 0)
		preferences.putLong(KEY_PENDING_PID, currentPid)
		preferences.flush()
		armed = true
		return Outcome(stored, Step.NONE)
	}

	/** Marks graphics startup healthy once the window has rendered its initial frames (or on clean/graceful exit). */
	fun finish() {
		if (!armed) return
		armed = false
		if (!isOwnedByAnotherLiveProcess()) clearMarkers()
	}

	private fun isOwnedByAnotherLiveProcess(): Boolean {
		val pendingPid = preferences.getLong(KEY_PENDING_PID, -1L)
		return pendingPid > 0L && pendingPid != currentPid && isPidAlive(pendingPid)
	}

	private fun clearMarkers() {
		val dirty = preferences.getBoolean(KEY_PENDING, false) ||
			preferences.getInt(KEY_FAILURES, 0) != 0 ||
			preferences.getLong(KEY_PENDING_PID, -1L) != -1L
		if (!dirty) return
		preferences.putBoolean(KEY_PENDING, false)
		preferences.putInt(KEY_FAILURES, 0)
		preferences.remove(KEY_PENDING_PID)
		preferences.flush()
	}

	companion object {
		internal const val KEY_PENDING = "graphics_startup_pending"
		internal const val KEY_FAILURES = "graphics_startup_failures"
		internal const val KEY_PENDING_PID = "graphics_startup_pending_pid"

		internal fun safeOpenGl(base: GraphicsOptions): GraphicsOptions = base.copy(
			renderPath = RenderPath.SOFTWARE_CANVAS,
			windowAntialiasing = WindowAntialiasing.COVERAGE,
			canvasAntialiasing = CanvasAntialiasing.OFF,
			windowCache = false,
		)

		internal fun safeSoftware(base: GraphicsOptions): GraphicsOptions = base.copy(
			renderPath = RenderPath.SOFTWARE,
			windowAntialiasing = WindowAntialiasing.COVERAGE,
			canvasAntialiasing = CanvasAntialiasing.OFF,
			windowCache = false,
		)
	}
}

/**
 * Ensures LWJGL's shared-library extraction directory is writable and executable before any LWJGL class loads.
 * Hardened Linux installations frequently mount `/tmp` with `noexec`, causing `dlopen` on extracted `.so` files
 * under `/tmp` to throw `UnsatisfiedLinkError: failed to map segment from shared object`.
 */
internal object NativeLibraryPaths {
	private const val LWJGL_EXTRACT_PROP = "org.lwjgl.system.SharedLibraryExtractPath"

	fun configureBeforeGraphics(
		isLinux: Boolean = GraphicsSettings.isLinux,
		mountsText: String? = null,
		tmpDir: Path? = runCatching { System.getProperty("java.io.tmpdir")?.takeIf(String::isNotBlank)?.let(Path::of) }.getOrNull(),
		homeDir: Path? = runCatching { System.getProperty("user.home")?.takeIf(String::isNotBlank)?.let(Path::of) }.getOrNull(),
	): Path? {
		if (!System.getProperty(LWJGL_EXTRACT_PROP).isNullOrBlank()) return null
		val tmpWritable = tmpDir != null && runCatching { Files.isDirectory(tmpDir) && Files.isWritable(tmpDir) }.getOrDefault(false)
		val tmpNoExec = isLinux && tmpDir != null && runCatching {
			val mounts = mountsText ?: Path.of("/proc/mounts").takeIf(Files::isReadable)?.let(Files::readString)
			mounts != null && isMountNoExec(tmpDir, mounts)
		}.getOrDefault(false)
		if (tmpWritable && !tmpNoExec) return null

		val base = homeDir ?: return null
		return runCatching {
			val fallback = base.resolve(".psd2live").resolve("cache").resolve("natives")
			Files.createDirectories(fallback)
			if (!Files.isWritable(fallback)) return@runCatching null
			System.setProperty(LWJGL_EXTRACT_PROP, fallback.toAbsolutePath().normalize().toString())
			fallback
		}.getOrNull()
	}

	internal fun isMountNoExec(targetPath: Path, mountsContent: String): Boolean {
		val normalized = targetPath.toAbsolutePath().normalize().toString().replace('\\', '/').trimEnd('/').ifEmpty { "/" }
		var bestMountLen = -1
		var bestOptions = ""
		for (rawLine in mountsContent.lineSequence()) {
			val line = rawLine.trim()
			if (line.isEmpty() || line.startsWith("#")) continue
			val parts = line.split(' ')
			if (parts.size < 4) continue
			val mountPoint = unescapeMountField(parts[1]).replace('\\', '/').let {
				if (it.length > 1) it.trimEnd('/') else it
			}
			val matches = if (mountPoint == "/") {
				normalized.startsWith("/")
			} else {
				normalized == mountPoint || normalized.startsWith("$mountPoint/")
			}
			if (matches && mountPoint.length > bestMountLen) {
				bestMountLen = mountPoint.length
				bestOptions = parts[3]
			}
		}
		if (bestMountLen < 0) return false
		return bestOptions.split(',').any { it.trim() == "noexec" }
	}

	private fun unescapeMountField(raw: String): String =
		raw.replace("\\040", " ").replace("\\011", "\t").replace("\\012", "\n").replace("\\134", "\\")
}
