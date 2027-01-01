/** Tracks per-instance and legacy session markers for recovering unsaved edits after abnormal exits. */
package io.github.psd2live.application

import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Tracks sessions that ended with unsaved edits they never got to save or discard.
 *
 * When [instanceId] is provided (multi-instance GUI), each instance writes only its own marker under
 * `[root]/sessions/<instanceId>.json` so concurrent editors never overwrite each other. When scanning for
 * recoverable sessions, markers owned by currently alive instances (according to [isInstanceAlive]) are skipped.
 * Legacy single-instance `session.json` is still read for seamless upgrades and single-instance tests.
 */
class SessionRecovery(
    private val root: Path,
    private val instanceId: String? = null,
    private val isInstanceAlive: (String) -> Boolean = { false },
) {
    data class Session(
        val storeRoot: Path,
        val projectId: String,
        val projectFile: String?,
        val inputPath: String,
        val name: String,
        val markerFile: Path? = null,
        val ownerInstanceId: String? = null,
    ) {
        /** Where the project's history lives; without it there is nothing to restore. */
        val head: Path get() = storeRoot.resolve(projectId).resolve("HEAD.json")
    }

    private val legacyFile = root.resolve("session.json")
    private val sessionsDir = root.resolve("sessions")
    private val ownFile: Path = if (instanceId != null) sessionsDir.resolve("$instanceId.json") else legacyFile

    private fun <T> retryWindowsLock(action: () -> T): T {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val delays = longArrayOf(15L, 30L, 60L, 100L, 150L, 200L)
        var attempt = 0
        while (true) {
            try { return action() } catch (failure: java.nio.file.FileSystemException) {
                if (!isWindows || attempt >= delays.size) throw failure
                try { Thread.sleep(delays[attempt++]) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
            }
        }
    }

    @Synchronized
    fun record(session: Session) {
        run {
            val targetDir = ownFile.parent ?: root
            Files.createDirectories(targetDir)
            val json = buildJsonObject {
                put("version", 1); put("storeRoot", session.storeRoot.toString()); put("projectId", session.projectId)
                session.projectFile?.let { put("projectFile", it) }
                put("inputPath", session.inputPath); put("name", session.name)
                if (instanceId != null) put("instanceId", instanceId)
            }
            val staged = Files.createTempFile(targetDir, "session", ".tmp")
            try {
                Files.writeString(staged, json.toString())
                retryWindowsLock { Files.move(staged, ownFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
            } finally { Files.deleteIfExists(staged) }
        }
    }

    @Synchronized
    fun forget() {
        retryWindowsLock { Files.deleteIfExists(ownFile) }
    }

    /** Removes a specific recovered/dismissed session marker (from a dead instance or legacy file). */
    @Synchronized
    fun forget(session: Session) {
        val target = session.markerFile ?: ownFile
        retryWindowsLock { Files.deleteIfExists(target) }
    }

    /**
     * All recoverable sessions (excluding other currently alive instances).
     * When [includeSelf] is false, this instance's own active marker is also excluded (used at startup
     * or when checking for crashed peer sessions).
     */
    @Synchronized
    fun pendingAll(includeSelf: Boolean = true): List<Session> {
        val candidates = ArrayList<Path>()
        if (Files.isRegularFile(legacyFile)) candidates.add(legacyFile)
        if (Files.isDirectory(sessionsDir)) {
            runBestEffort("SessionRecovery.pendingAll") {
                Files.list(sessionsDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                        .sorted(compareByDescending<Path> { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) })
                        .forEach { candidates.add(it) }
                }
            }
        }
        val result = ArrayList<Session>()
        for (file in candidates.distinct()) {
            val parsed = parseMarker(file)
            if (parsed == null || !Files.isRegularFile(parsed.head)) {
                runQuietly { retryWindowsLock { Files.deleteIfExists(file) } }
                continue
            }
            val owner = parsed.ownerInstanceId
            if (owner != null) {
                if (owner == instanceId) {
                    if (!includeSelf) continue
                } else if (isInstanceAlive(owner)) {
                    continue
                }
            }
            result += parsed
        }
        return result
    }

    /** The most recent recoverable session (including own marker for single-instance/test callers), or null. */
    @Synchronized
    fun pending(): Session? = pendingAll(includeSelf = true).firstOrNull()

    /** The most recent crashed session from another dead instance (or legacy marker), excluding this instance's own active marker. */
    @Synchronized
    fun pendingForRecovery(): Session? = pendingAll(includeSelf = false).firstOrNull()

    /** All store roots referenced by any pending or live session marker (protects active temp directories during orphan reclamation). */
    @Synchronized
    fun protectedStoreRoots(): Set<Path> {
        val roots = LinkedHashSet<Path>()
        if (Files.isRegularFile(legacyFile)) parseMarker(legacyFile)?.let { roots.add(it.storeRoot) }
        if (Files.isDirectory(sessionsDir)) {
            runBestEffort("SessionRecovery.protectedStoreRoots") {
                Files.list(sessionsDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                        .forEach { parseMarker(it)?.let { s -> roots.add(s.storeRoot) } }
                }
            }
        }
        return roots
    }

    private fun parseMarker(file: Path): Session? = runCatching {
        val json = Json.parseToJsonElement(Files.readString(file)).jsonObject
        val owner = json["instanceId"]?.jsonPrimitive?.contentOrNull
            ?: file.fileName.toString().takeIf { file.parent == sessionsDir && it.endsWith(".json") }?.removeSuffix(".json")
        Session(
            storeRoot = Path.of(json.getValue("storeRoot").jsonPrimitive.content),
            projectId = json.getValue("projectId").jsonPrimitive.content,
            projectFile = json["projectFile"]?.jsonPrimitive?.contentOrNull,
            inputPath = json.getValue("inputPath").jsonPrimitive.content,
            name = json.getValue("name").jsonPrimitive.content,
            markerFile = file,
            ownerInstanceId = owner,
        )
    }.getOrNull()
}
