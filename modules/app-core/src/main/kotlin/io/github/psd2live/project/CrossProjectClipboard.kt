/** Cross-process persistent clipboard store under `~/.psd2live/clipboard/` for rig objects, keyforms, and motion keys. */
package io.github.psd2live.project

import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * Cross-process persistent clipboard store under `~/.psd2live/clipboard/`.
 *
 * Keeps three independent slots (`rig_objects`, `keyforms`, `motion_keys`) so copying a keyform or motion
 * key never clobbers copied Rig objects, and never overwrites the OS plain-text clipboard.
 * Rig object packages store their manifest JSON plus PNG raster blobs under `packages/<clipId>/` so
 * pasting works even after the source PSD2Live window has closed.
 */
class CrossProjectClipboard(
    val root: Path = defaultDirectory(),
) {
    data class SlotMeta(
        val clipId: String,
        val sourceProjectId: String?,
        val copiedAt: Long,
    )

    data class ObjectPackage(
        val meta: SlotMeta,
        val manifest: JsonObject,
        val rasters: Map<String, ByteArray>,
    )

    data class SlotEnvelope(
        val meta: SlotMeta,
        val payload: JsonObject,
    )

    private val packagesDir = root.resolve("packages")
    private val latestObjectsFile = root.resolve("latest-objects.json")
    private val latestKeyformFile = root.resolve("latest-keyform.json")
    private val latestMotionFile = root.resolve("latest-motion.json")

    @Synchronized
    fun writeObjectPackage(
        sourceProjectId: String?,
        manifest: JsonObject,
        rasters: Map<String, ByteArray>,
    ): SlotMeta {
        val now = System.currentTimeMillis()
        val clipId = "clip-${ProcessHandle.current().pid()}-$now-${counter.incrementAndGet()}"
        val pkgDir = packagesDir.resolve(clipId)
        val rastersDir = pkgDir.resolve("rasters")
        Files.createDirectories(rastersDir)
        for ((key, pngBytes) in rasters) {
            val safeName = sanitizeKey(key)
            Files.write(rastersDir.resolve("$safeName.png"), pngBytes)
        }
        writeAtomically(pkgDir.resolve("manifest.json"), manifest.toString())
        val index = buildJsonObject {
            put("version", 1)
            put("clipId", clipId)
            sourceProjectId?.let { put("sourceProjectId", it) }
            put("copiedAt", now)
        }
        writeAtomically(latestObjectsFile, index.toString())
        pruneOldPackages(keepId = clipId)
        return SlotMeta(clipId, sourceProjectId, now)
    }

    @Synchronized
    fun latestObjectMeta(): SlotMeta? = readMeta(latestObjectsFile)?.takeIf { meta ->
        Files.isRegularFile(packagesDir.resolve(meta.clipId).resolve("manifest.json"))
    }

    @Synchronized
    fun readLatestObjectPackage(): ObjectPackage? {
        val meta = latestObjectMeta() ?: return null
        val pkgDir = packagesDir.resolve(meta.clipId)
        val manifestFile = pkgDir.resolve("manifest.json")
        val manifest = runCatching {
            Json.parseToJsonElement(Files.readString(manifestFile, Charsets.UTF_8)).jsonObject
        }.getOrNull() ?: return null
        val rasters = LinkedHashMap<String, ByteArray>()
        val rastersDir = pkgDir.resolve("rasters")
        if (Files.isDirectory(rastersDir)) {
            runBestEffort("CrossProjectClipboard.readRasters") {
                Files.list(rastersDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".png") }.forEach { png ->
                        val key = png.fileName.toString().removeSuffix(".png")
                        rasters[key] = Files.readAllBytes(png)
                    }
                }
            }
        }
        return ObjectPackage(meta, manifest, rasters)
    }

    @Synchronized
    fun writeKeyformClip(sourceProjectId: String?, payload: JsonObject): SlotMeta =
        writeEnvelope(latestKeyformFile, sourceProjectId, payload)

    @Synchronized
    fun readLatestKeyformClip(): SlotEnvelope? = readEnvelope(latestKeyformFile)

    @Synchronized
    fun writeMotionClip(sourceProjectId: String?, payload: JsonObject): SlotMeta =
        writeEnvelope(latestMotionFile, sourceProjectId, payload)

    @Synchronized
    fun readLatestMotionClip(): SlotEnvelope? = readEnvelope(latestMotionFile)

    private fun writeEnvelope(target: Path, sourceProjectId: String?, payload: JsonObject): SlotMeta {
        val now = System.currentTimeMillis()
        val clipId = "slot-${ProcessHandle.current().pid()}-$now-${counter.incrementAndGet()}"
        val envelope = buildJsonObject {
            put("version", 1)
            put("clipId", clipId)
            sourceProjectId?.let { put("sourceProjectId", it) }
            put("copiedAt", now)
            put("payload", payload)
        }
        writeAtomically(target, envelope.toString())
        return SlotMeta(clipId, sourceProjectId, now)
    }

    private fun readEnvelope(target: Path): SlotEnvelope? {
        if (!Files.isRegularFile(target)) return null
        return runCatching {
            val json = Json.parseToJsonElement(Files.readString(target, Charsets.UTF_8)).jsonObject
            val meta = SlotMeta(
                clipId = json.getValue("clipId").jsonPrimitive.content,
                sourceProjectId = json["sourceProjectId"]?.jsonPrimitive?.contentOrNull,
                copiedAt = json["copiedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
            SlotEnvelope(meta, json.getValue("payload").jsonObject)
        }.getOrNull()
    }

    private fun readMeta(target: Path): SlotMeta? {
        if (!Files.isRegularFile(target)) return null
        return runCatching {
            val json = Json.parseToJsonElement(Files.readString(target, Charsets.UTF_8)).jsonObject
            SlotMeta(
                clipId = json.getValue("clipId").jsonPrimitive.content,
                sourceProjectId = json["sourceProjectId"]?.jsonPrimitive?.contentOrNull,
                copiedAt = json["copiedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }.getOrNull()
    }

    private fun pruneOldPackages(keepId: String) {
        if (!Files.isDirectory(packagesDir)) return
        runBestEffort("CrossProjectClipboard.pruneOldPackages") {
            val dirs = Files.list(packagesDir).use { stream ->
                stream.filter(Files::isDirectory)
                    .sorted(compareByDescending<Path> { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) })
                    .toList()
            }
            dirs.drop(MAX_PACKAGES).forEach { dir ->
                if (dir.fileName.toString() != keepId) {
                    ProjectArchive.deleteTemporaryDirectory(dir)
                }
            }
        }
    }

    private fun writeAtomically(target: Path, content: String) {
        Files.createDirectories(target.parent)
        val temp = Files.createTempFile(target.parent, ".clip-", ".tmp")
        try {
            Files.writeString(temp, content, Charsets.UTF_8)
            retryWindowsMove(temp, target)
        } finally {
            runQuietly { Files.deleteIfExists(temp) }
        }
    }

    private fun retryWindowsMove(source: Path, target: Path) {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val delays = longArrayOf(15L, 30L, 60L, 100L)
        var attempt = 0
        while (true) {
            try {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                return
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (failure: java.nio.file.FileSystemException) {
                if (!isWindows || attempt >= delays.size) throw failure
                Thread.sleep(delays[attempt++])
            }
        }
    }

    companion object {
        private const val MAX_PACKAGES = 5
        private val counter = AtomicLong(0L)
        val shared = CrossProjectClipboard()

        fun defaultDirectory(): Path = Path.of(System.getProperty("user.home"), ".psd2live", "clipboard")

        fun sanitizeKey(raw: String): String =
            raw.map { ch -> if (ch.isLetterOrDigit() || ch == '_' || ch == '-') ch else '_' }.joinToString("")
    }
}
