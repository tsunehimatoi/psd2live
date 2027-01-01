/**
 * SHA-256 content-addressed disk cache with LRU eviction for asset bridge outputs.
 */
package io.github.psd2live.application.assetbridge

import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * SHA-256 content-addressed disk cache for asset bridge outputs in `~/.psd2live/cache/asset-bridge/`.
 *
 * Prevents duplicate cloud API billing and GPU inference when a batch is partially retried,
 * cancelled mid-run, or adjusted for a subset of layers.
 */
class AssetBridgeCache(
    val cacheDir: Path = AssetBridgeConstants.defaultCacheDir(),
    val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    @Serializable
    private data class CacheMeta(
        val width: Int,
        val height: Int,
        val warnings: List<String> = emptyList(),
        val alignmentDriftPx: Float = 0f,
        val alignmentIoU: Float = 1f,
        val providerMeta: JsonObject? = null,
        val createdAtEpochMs: Long = System.currentTimeMillis(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Computes a deterministic SHA-256 cache key from source pixels and normalized execution parameters. */
    fun computeKey(
        srcRgbaBytes: ByteArray,
        providerId: String,
        modelId: String,
        normalizedParamsJson: String,
        alphaMode: AlphaHandlingMode,
        targetScale: Int,
        targetWidth: Int? = null,
        targetHeight: Int? = null,
    ): String {
        val header = buildString {
            append("v1|")
            append(providerId).append('|')
            append(modelId).append('|')
            append(normalizedParamsJson).append('|')
            append(alphaMode.name).append('|')
            append(targetScale).append('|')
            append(targetWidth ?: 0).append('x').append(targetHeight ?: 0).append('|')
        }
        return AssetBridgeImageIo.sha256Hex(header.encodeToByteArray(), srcRgbaBytes)
    }

    fun contains(key: String): Boolean {
        val safeKey = validateKey(key)
        return pngPath(safeKey).exists() && metaPath(safeKey).exists()
    }

    /** Retrieves a cached result and updates its LRU timestamp, or returns null on miss/corruption. */
    @Synchronized
    fun get(key: String): BridgeItemOutput? {
        val safeKey = validateKey(key)
        val png = pngPath(safeKey)
        val metaFile = metaPath(safeKey)
        if (!png.exists() || !metaFile.exists()) return null
        return try {
            val meta = json.decodeFromString<CacheMeta>(Files.readString(metaFile))
            val raster = AssetBridgeImageIo.decodeImage(Files.readAllBytes(png))
            if (raster.width != meta.width || raster.height != meta.height) {
                deleteEntry(safeKey)
                return null
            }
            val now = FileTime.from(Instant.now())
            runBestEffort("AssetBridgeCache.touchPng") { Files.setLastModifiedTime(png, now) }
            runBestEffort("AssetBridgeCache.touchMeta") { Files.setLastModifiedTime(metaFile, now) }
            BridgeItemOutput(
                raster = AlphaSafePipeline.zeroTransparentRgb(raster),
                providerMeta = meta.providerMeta,
                warnings = meta.warnings,
                alignmentDriftPx = meta.alignmentDriftPx,
                alignmentIoU = meta.alignmentIoU,
                cacheHit = true,
            )
        } catch (_: Exception) {
            deleteEntry(safeKey)
            null
        }
    }

    /** Stores [output] atomically under [key] and enforces the [maxBytes] LRU quota. */
    @Synchronized
    fun put(key: String, output: BridgeItemOutput) {
        val safeKey = validateKey(key)
        Files.createDirectories(cacheDir)
        val clean = AlphaSafePipeline.zeroTransparentRgb(output.raster)
        val pngBytes = AssetBridgeImageIo.encodePng(clean)
        val meta = CacheMeta(
            width = clean.width,
            height = clean.height,
            warnings = output.warnings,
            alignmentDriftPx = output.alignmentDriftPx,
            alignmentIoU = output.alignmentIoU,
            providerMeta = output.providerMeta,
        )
        val metaBytes = json.encodeToString(CacheMeta.serializer(), meta).encodeToByteArray()

        writeAtomically(pngPath(safeKey), pngBytes)
        writeAtomically(metaPath(safeKey), metaBytes)
        evictIfNeeded()
    }

    /** Total bytes currently occupied by all cached entries. */
    @Synchronized
    fun sizeBytes(): Long {
        if (!cacheDir.exists()) return 0L
        return Files.list(cacheDir).use { stream ->
            stream.filter { it.isRegularFile() }.mapToLong { runCatching { it.fileSize() }.getOrDefault(0L) }.sum()
        }
    }

    /** Number of complete cached PNG entries. */
    @Synchronized
    fun entryCount(): Int {
        if (!cacheDir.exists()) return 0
        return Files.list(cacheDir).use { stream ->
            stream.filter { it.isRegularFile() && it.name.endsWith(".png") }.count().toInt()
        }
    }

    /** Evicts least-recently-used entries until total disk usage is at or below [maxBytes]. */
    @Synchronized
    fun evictIfNeeded(): Int {
        if (!cacheDir.exists() || maxBytes <= 0L) return 0
        val entries = Files.list(cacheDir).use { stream ->
            stream.filter { it.isRegularFile() && it.name.endsWith(".png") }
                .map { png ->
                    val key = png.name.removeSuffix(".png")
                    val meta = metaPath(key)
                    val bytes = runCatching { png.fileSize() }.getOrDefault(0L) +
                        if (meta.exists()) runCatching { meta.fileSize() }.getOrDefault(0L) else 0L
                    val mtime = runCatching { png.getLastModifiedTime().toMillis() }.getOrDefault(0L)
                    Triple(key, bytes, mtime)
                }
                .toList()
        }
        var total = entries.sumOf { it.second }
        if (total <= maxBytes) return 0

        var evicted = 0
        for ((key, bytes, _) in entries.sortedBy { it.third }) {
            if (total <= maxBytes) break
            deleteEntry(key)
            total -= bytes
            evicted++
        }
        return evicted
    }

    /** Removes all cached entries from [cacheDir]. */
    @Synchronized
    fun clear() {
        if (!cacheDir.exists()) return
        Files.list(cacheDir).use { stream ->
            stream.filter { it.isRegularFile() }.forEach { runQuietly { Files.deleteIfExists(it) } }
        }
    }

    private fun deleteEntry(key: String) {
        runQuietly { Files.deleteIfExists(pngPath(key)) }
        runQuietly { Files.deleteIfExists(metaPath(key)) }
    }

    private fun writeAtomically(target: Path, bytes: ByteArray) {
        val tmp = Files.createTempFile(cacheDir, ".tmp-", ".part")
        try {
            Files.write(tmp, bytes)
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runQuietly { Files.deleteIfExists(tmp) }
        }
    }

    private fun pngPath(key: String): Path = cacheDir.resolve("$key.png")
    private fun metaPath(key: String): Path = cacheDir.resolve("$key.meta.json")

    private fun validateKey(key: String): String {
        require(key.matches(KEY_PATTERN)) { "Invalid cache key: $key" }
        return key
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 2L * 1024 * 1024 * 1024 // 2 GiB
        private val KEY_PATTERN = Regex("^[a-f0-9]{16,128}$")
    }
}
