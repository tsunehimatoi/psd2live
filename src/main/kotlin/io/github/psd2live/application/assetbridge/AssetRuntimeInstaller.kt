package io.github.psd2live.application.assetbridge

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

@Serializable
data class RuntimeManifest(
    val manifestVersion: Int = 1,
    val mirrors: List<String> = emptyList(),
    val runtimes: Map<String, RuntimeEntry> = emptyMap(),
    val models: List<ModelEntry> = emptyList(),
)

@Serializable
data class RuntimeEntry(
    val version: String,
    val license: String,
    val upstreamUrl: String = "",
    val platforms: Map<String, PlatformArtifact> = emptyMap(),
)

@Serializable
data class PlatformArtifact(
    val urls: List<String>,
    /** Optional pinned upstream SHA-256 hex digest; enforced strictly whenever non-empty. */
    val sha256: String = "",
    /** Exact verified archive byte size; enforced strictly whenever > 0. */
    val bytes: Long = 0L,
    /** Approximate download size in bytes for UI display only (never enforced as an exact equality check). */
    val estimatedBytes: Long = 0L,
    val executable: String,
    val includesModelsDir: String? = null,
)

@Serializable
data class ModelEntry(
    val id: String,
    val displayNameKey: String,
    val runtimeId: String,
    val modelName: String = id,
    val modelSubdir: String? = null,
    val scales: List<Int> = listOf(2, 4),
    val nativeScale: Int = 4,
    val supportsDenoise: Boolean = false,
    val supportedDenoiseLevels: List<Int> = emptyList(),
    val license: String,
    val bundledInRuntime: Boolean = true,
    val bytes: Long = 0L,
    val sha256: String = "",
    val urls: List<String> = emptyList(),
)

/** High-level installation lifecycle phase emitted to live UI progress indicators. */
enum class RuntimeInstallPhase {
    DETECTING_HARDWARE,
    PROBING_MIRROR,
    DOWNLOADING,
    VERIFYING,
    EXTRACTING,
    DONE,
    FAILED,
}

/** Structured progress snapshot for runtime/model download, verification, and extraction. */
data class RuntimeInstallProgress(
    val phase: RuntimeInstallPhase,
    val progress: Float,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long? = null,
    val currentMirror: String? = null,
    val message: String = "",
)

/**
 * Multi-mirror downloader, integrity verifier, Zip-Slip guard, and offline ZIP importer for
 * MIT / BSD-3 NCNN-Vulkan runtimes (`realesrgan-ncnn-vulkan`, `realcugan-ncnn-vulkan`, `waifu2x-ncnn-vulkan`).
 *
 * Security & beginner-friendly verification rules:
 * - Always enforces permissive license boundaries (strictly rejects AGPL/GPL packages).
 * - Always enforces Zip-Slip, symlink rejection, zip-bomb limits, and presence of the expected executable.
 * - Strictly enforces exact SHA-256 whenever `sha256` is pinned in the manifest or supplied as an override.
 * - Strictly enforces exact byte-size match whenever `bytes > 0`.
 * - Never blocks 1-click install or offline ZIP import merely because an upstream release has no pinned SHA-256.
 */
class AssetRuntimeInstaller(
    val installRoot: Path = AssetBridgeConstants.defaultRuntimeDir(),
    val manifest: RuntimeManifest = loadBundledManifest(),
    private val connectTimeoutMs: Long = 5_000L,
    private val readTimeoutMs: Long = 120_000L,
) {
    /** Returns the normalized platform key matching `runtime-manifest.json`. */
    fun detectCurrentPlatform(): String {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val isArm = arch.startsWith("aarch64") || arch.startsWith("arm")
        return when {
            "mac" in os || "darwin" in os -> if (isArm) "macos-arm64" else "macos-x86_64"
            "win" in os -> "windows-x86_64"
            else -> "linux-x86_64"
        }
    }

    /** Resolves the runtime ID owning [modelId] from [manifest], or null if unknown. */
    fun runtimeIdForModel(modelId: String): String? =
        manifest.models.firstOrNull { it.id == modelId }?.runtimeId

    fun runtimeDirectory(runtimeId: String): Path {
        val entry = manifest.runtimes[runtimeId]
            ?: throw AssetBridgeException("Unknown runtime id: $runtimeId")
        return installRoot.resolve("$runtimeId-${entry.version}")
    }

    fun executablePath(runtimeId: String, platform: String = detectCurrentPlatform()): Path? {
        val entry = manifest.runtimes[runtimeId] ?: return null
        val artifact = entry.platforms[platform] ?: return null
        val dir = installRoot.resolve("$runtimeId-${entry.version}")
        if (!dir.exists()) return null
        val direct = dir.resolve(artifact.executable)
        if (direct.isRegularFile()) return direct
        return Files.walk(dir, 3).use { stream ->
            stream.filter { it.isRegularFile() && it.fileName.toString().equals(artifact.executable, ignoreCase = platform.startsWith("windows")) }
                .findFirst().orElse(null)
        }
    }

    fun isRuntimeInstalled(runtimeId: String, platform: String = detectCurrentPlatform()): Boolean =
        executablePath(runtimeId, platform) != null

    /**
     * Resolves the directory containing weights for [modelId], honoring `model.modelSubdir`
     * (e.g., `models`, `models-se`, `models-pro`, `models-nose`, `models-cunet`, `models-upconv_7_anime_style_art_rgb`).
     */
    fun modelDirectory(modelId: String, platform: String = detectCurrentPlatform()): Path? {
        val model = manifest.models.firstOrNull { it.id == modelId } ?: return null
        val dedicated = installRoot.resolve("models").resolve(model.id)
        if (dedicated.isDirectory() && hasFiles(dedicated)) return dedicated
        if (model.bundledInRuntime) {
            val runtimeDir = runtimeDirectory(model.runtimeId)
            val artifact = manifest.runtimes[model.runtimeId]?.platforms?.get(platform)
            val subName = model.modelSubdir?.takeIf { it.isNotBlank() }
                ?: artifact?.includesModelsDir?.takeIf { it.isNotBlank() }
                ?: "models"
            val direct = runtimeDir.resolve(subName)
            if (direct.isDirectory() && hasFiles(direct)) return direct
            if (runtimeDir.isDirectory()) {
                val found = Files.walk(runtimeDir, 3).use { stream ->
                    stream.filter { it.isDirectory() && it.fileName.toString() == subName }.findFirst().orElse(null)
                }
                if (found != null && hasFiles(found)) return found
            }
        }
        return null
    }

    fun isModelInstalled(modelId: String, platform: String = detectCurrentPlatform()): Boolean =
        modelDirectory(modelId, platform) != null

    /** Total disk usage in bytes under [installRoot]. */
    fun installedSizeBytes(): Long {
        if (!installRoot.exists()) return 0L
        return Files.walk(installRoot).use { stream ->
            stream.filter { it.isRegularFile() }.mapToLong { runCatching { it.fileSize() }.getOrDefault(0L) }.sum()
        }
    }

    /**
     * 1-click beginner helper: resolves the runtime owning [modelId] and downloads/verifies/installs
     * it automatically if not already present.
     */
    fun installForModel(
        modelId: String,
        platform: String = detectCurrentPlatform(),
        proxyUrl: String? = null,
        customMirrorPrefix: String? = null,
        expectedSha256Override: String? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> },
        checkpoint: () -> Unit = {},
        onInstallProgress: (RuntimeInstallProgress) -> Unit = {},
        onLog: (BridgeLogEntry) -> Unit = {},
    ): Path {
        val model = manifest.models.firstOrNull { it.id == modelId }
            ?: throw AssetBridgeException("Unknown model id: $modelId")
        requirePermissiveLicense(modelId, model.license)
        onLog(BridgeLogEntry.info("Preparing 1-click install for model '$modelId' (runtime '${model.runtimeId}', platform '$platform')"))
        return installModel(
            modelId = modelId,
            platform = platform,
            proxyUrl = proxyUrl,
            customMirrorPrefix = customMirrorPrefix,
            expectedSha256Override = expectedSha256Override,
            onProgress = onProgress,
            checkpoint = checkpoint,
            onInstallProgress = onInstallProgress,
            onLog = onLog,
        )
    }

    /** Downloads, verifies (exact byte size + optional/pinned SHA-256 + Zip-Slip + executable), and installs [runtimeId] with multi-mirror fallback. */
    fun installRuntime(
        runtimeId: String,
        platform: String = detectCurrentPlatform(),
        proxyUrl: String? = null,
        customMirrorPrefix: String? = null,
        expectedSha256Override: String? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> },
        checkpoint: () -> Unit = {},
        onInstallProgress: (RuntimeInstallProgress) -> Unit = {},
        onLog: (BridgeLogEntry) -> Unit = {},
    ): Path {
        val entry = manifest.runtimes[runtimeId]
            ?: throw AssetBridgeException("Unknown runtime id: $runtimeId")
        requirePermissiveLicense(runtimeId, entry.license)
        val artifact = entry.platforms[platform]
            ?: throw AssetBridgeException("Runtime '$runtimeId' does not support platform '$platform'")

        val effectiveSha256 = expectedSha256Override?.trim()?.takeIf { it.isNotEmpty() } ?: artifact.sha256.trim()
        val expectedBytes = artifact.bytes.takeIf { it > 0L }
        val displayBytes = expectedBytes ?: artifact.estimatedBytes.takeIf { it > 0L } ?: 0L

        val candidateUrls = buildCandidateUrls(artifact.urls, customMirrorPrefix)
        require(candidateUrls.isNotEmpty()) { "No download URLs configured for runtime '$runtimeId' ($platform)" }

        onLog(
            BridgeLogEntry.info(
                "Installing runtime '$runtimeId' v${entry.version} ($platform, ${formatBytes(displayBytes)}, ${candidateUrls.size} mirror(s))",
            ),
        )

        val targetDir = installRoot.resolve("$runtimeId-${entry.version}")
        return downloadAndInstallZip(
            candidateUrls = candidateUrls,
            expectedSha256 = effectiveSha256,
            expectedBytes = expectedBytes,
            estimatedBytes = displayBytes,
            targetDir = targetDir,
            executableName = artifact.executable,
            proxyUrl = proxyUrl,
            onProgress = onProgress,
            onInstallProgress = onInstallProgress,
            onLog = onLog,
            checkpoint = checkpoint,
        )
    }

    /** Installs a model (resolving its bundled runtime automatically or downloading a standalone archive). */
    fun installModel(
        modelId: String,
        platform: String = detectCurrentPlatform(),
        proxyUrl: String? = null,
        customMirrorPrefix: String? = null,
        expectedSha256Override: String? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> },
        checkpoint: () -> Unit = {},
        onInstallProgress: (RuntimeInstallProgress) -> Unit = {},
        onLog: (BridgeLogEntry) -> Unit = {},
    ): Path {
        val model = manifest.models.firstOrNull { it.id == modelId }
            ?: throw AssetBridgeException("Unknown model id: $modelId")
        requirePermissiveLicense(modelId, model.license)
        if (model.bundledInRuntime && model.urls.isEmpty()) {
            if (!isRuntimeInstalled(model.runtimeId, platform) || !isModelInstalled(modelId, platform)) {
                installRuntime(
                    runtimeId = model.runtimeId,
                    platform = platform,
                    proxyUrl = proxyUrl,
                    customMirrorPrefix = customMirrorPrefix,
                    expectedSha256Override = expectedSha256Override,
                    onProgress = onProgress,
                    checkpoint = checkpoint,
                    onInstallProgress = onInstallProgress,
                    onLog = onLog,
                )
            } else {
                onLog(BridgeLogEntry.success("Model '$modelId' is already installed via runtime '${model.runtimeId}'"))
                onInstallProgress(
                    RuntimeInstallProgress(
                        phase = RuntimeInstallPhase.DONE,
                        progress = 1f,
                        message = "Model '$modelId' ready",
                    ),
                )
                onProgress(1f, "Model '$modelId' ready")
            }
            return modelDirectory(modelId, platform)
                ?: throw AssetBridgeException("Bundled model '$modelId' directory not found after installing '${model.runtimeId}'")
        }
        val effectiveSha256 = expectedSha256Override?.trim()?.takeIf { it.isNotEmpty() } ?: model.sha256.trim()
        val candidateUrls = buildCandidateUrls(model.urls, customMirrorPrefix)
        val targetDir = installRoot.resolve("models").resolve(model.id)
        return downloadAndInstallZip(
            candidateUrls = candidateUrls,
            expectedSha256 = effectiveSha256,
            expectedBytes = model.bytes.takeIf { it > 0L },
            estimatedBytes = model.bytes.coerceAtLeast(0L),
            targetDir = targetDir,
            executableName = null,
            proxyUrl = proxyUrl,
            onProgress = onProgress,
            onInstallProgress = onInstallProgress,
            onLog = onLog,
            checkpoint = checkpoint,
        )
    }

    /**
     * Imports a user-supplied offline ZIP archive after byte-size (when > 0), optional SHA-256 (when non-empty),
     * Zip-Slip path containment, symlink, and executable verification.
     */
    fun importOfflineZip(
        zipPath: Path,
        expectedSha256: String = "",
        targetSubdir: String,
        expectedBytes: Long? = null,
        executableName: String? = null,
        checkpoint: () -> Unit = {},
        onInstallProgress: (RuntimeInstallProgress) -> Unit = {},
        onLog: (BridgeLogEntry) -> Unit = {},
    ): Path {
        try {
            checkpoint()
            require(zipPath.isRegularFile()) { "Offline archive not found: $zipPath" }
            require(targetSubdir.isNotBlank() && ".." !in targetSubdir && !Path.of(targetSubdir).isAbsolute) {
                "Invalid target subdirectory: $targetSubdir"
            }
            val actualBytes = zipPath.fileSize()
            onLog(BridgeLogEntry.info("Verifying offline archive ${zipPath.fileName} (${formatBytes(actualBytes)})"))
            onInstallProgress(
                RuntimeInstallProgress(
                    phase = RuntimeInstallPhase.VERIFYING,
                    progress = 0.25f,
                    bytesDownloaded = actualBytes,
                    totalBytes = expectedBytes ?: actualBytes,
                    message = "Verifying offline archive...",
                ),
            )
            if (expectedBytes != null && expectedBytes > 0L && actualBytes != expectedBytes) {
                throw AssetBridgeException(
                    "Offline archive size mismatch: expected $expectedBytes bytes, got $actualBytes bytes",
                )
            }
            val trimmedSha = expectedSha256.trim()
            if (trimmedSha.isNotEmpty()) {
                verifySha256(zipPath, trimmedSha, checkpoint)
                onLog(BridgeLogEntry.success("Verified SHA-256 digest (${trimmedSha.take(12)}...)"))
            } else if (expectedBytes != null && expectedBytes > 0L) {
                onLog(BridgeLogEntry.info("Verified exact archive size ($actualBytes bytes)"))
            }

            val destDir = installRoot.resolve(targetSubdir).normalize()
            require(destDir.startsWith(installRoot.normalize())) { "Target directory escapes installRoot" }
            onInstallProgress(
                RuntimeInstallProgress(
                    phase = RuntimeInstallPhase.EXTRACTING,
                    progress = 0.70f,
                    bytesDownloaded = actualBytes,
                    totalBytes = expectedBytes ?: actualBytes,
                    message = "Extracting archive safely...",
                ),
            )
            extractAndPromote(zipPath, destDir, executableName, checkpoint)
            onInstallProgress(
                RuntimeInstallProgress(
                    phase = RuntimeInstallPhase.DONE,
                    progress = 1.0f,
                    bytesDownloaded = actualBytes,
                    totalBytes = expectedBytes ?: actualBytes,
                    message = "Offline archive imported",
                ),
            )
            onLog(BridgeLogEntry.success("Imported offline runtime into ${destDir.fileName}"))
            return destDir
        } catch (t: Throwable) {
            if (t !is CancellationException && t !is InterruptedException) {
                val msg = AssetBridgeSecrets.redact(t.message ?: t::class.simpleName.orEmpty())
                onInstallProgress(RuntimeInstallProgress(phase = RuntimeInstallPhase.FAILED, progress = 0f, message = msg))
                onLog(BridgeLogEntry.error("Offline import failed: $msg"))
            }
            throw t
        }
    }

    /**
     * Imports an offline runtime ZIP using the manifest's exact byte size, optional pinned SHA-256
     * (or caller-verified override), permissive license check, Zip-Slip guard, and executable contract.
     */
    fun importOfflineRuntimeZip(
        runtimeId: String,
        zipPath: Path,
        platform: String = detectCurrentPlatform(),
        expectedSha256Override: String? = null,
        checkpoint: () -> Unit = {},
        onInstallProgress: (RuntimeInstallProgress) -> Unit = {},
        onLog: (BridgeLogEntry) -> Unit = {},
    ): Path {
        val entry = manifest.runtimes[runtimeId]
            ?: throw AssetBridgeException("Unknown runtime id: $runtimeId")
        requirePermissiveLicense(runtimeId, entry.license)
        val artifact = entry.platforms[platform]
            ?: throw AssetBridgeException("Runtime '$runtimeId' does not support platform '$platform'")
        val effectiveSha256 = expectedSha256Override?.trim()?.takeIf { it.isNotEmpty() } ?: artifact.sha256.trim()
        return importOfflineZip(
            zipPath = zipPath,
            expectedSha256 = effectiveSha256,
            targetSubdir = "$runtimeId-${entry.version}",
            expectedBytes = artifact.bytes.takeIf { it > 0L },
            executableName = artifact.executable,
            checkpoint = checkpoint,
            onInstallProgress = onInstallProgress,
            onLog = onLog,
        )
    }

    fun uninstallRuntime(runtimeId: String) {
        val entry = manifest.runtimes[runtimeId] ?: return
        deleteRecursively(installRoot.resolve("$runtimeId-${entry.version}"))
    }

    fun clearAll() {
        deleteRecursively(installRoot)
    }

    internal fun buildCandidateUrls(relativeOrAbsoluteUrls: List<String>, customMirrorPrefix: String?): List<String> {
        val out = LinkedHashSet<String>()
        val mirrors = buildList {
            customMirrorPrefix?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let(::add)
            manifest.mirrors.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.forEach(::add)
        }.distinct()

        for (raw in relativeOrAbsoluteUrls) {
            val trimmed = raw.trim()
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                out += trimmed
            } else {
                val rel = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
                for (mirror in mirrors) {
                    out += mirror + rel
                }
            }
        }
        return out.toList()
    }

    private fun downloadAndInstallZip(
        candidateUrls: List<String>,
        expectedSha256: String,
        expectedBytes: Long?,
        estimatedBytes: Long,
        targetDir: Path,
        executableName: String?,
        proxyUrl: String?,
        onProgress: (Float, String) -> Unit,
        onInstallProgress: (RuntimeInstallProgress) -> Unit,
        onLog: (BridgeLogEntry) -> Unit,
        checkpoint: () -> Unit,
    ): Path {
        Files.createDirectories(installRoot)
        val tmpZip = Files.createTempFile(installRoot, AssetBridgeConstants.TEMP_DIR_PREFIX, ".zip")
        val client = buildHttpClient(proxyUrl)
        val failures = mutableListOf<String>()

        try {
            var downloaded = false
            var downloadedBytes = 0L
            var successfulMirror: String? = null
            for ((index, url) in candidateUrls.withIndex()) {
                checkpoint()
                val mirrorHost = runCatching { URI(url).host }.getOrNull() ?: url
                val probeMsg = "Trying mirror ${index + 1}/${candidateUrls.size}: $mirrorHost"
                onProgress(0.02f, probeMsg)
                onInstallProgress(
                    RuntimeInstallProgress(
                        phase = RuntimeInstallPhase.PROBING_MIRROR,
                        progress = 0.02f,
                        totalBytes = expectedBytes ?: estimatedBytes,
                        currentMirror = mirrorHost,
                        message = probeMsg,
                    ),
                )
                onLog(BridgeLogEntry.info(probeMsg))

                try {
                    downloadedBytes = downloadToFile(
                        client = client,
                        url = url,
                        mirrorHost = mirrorHost,
                        destFile = tmpZip,
                        expectedBytes = expectedBytes,
                        estimatedBytes = estimatedBytes,
                        onProgress = onProgress,
                        onInstallProgress = onInstallProgress,
                        onLog = onLog,
                        checkpoint = checkpoint,
                    )
                    val verifyMsg = if (expectedSha256.isNotBlank()) "Verifying SHA-256 digest..." else "Verifying archive integrity..."
                    onProgress(0.84f, verifyMsg)
                    onInstallProgress(
                        RuntimeInstallProgress(
                            phase = RuntimeInstallPhase.VERIFYING,
                            progress = 0.84f,
                            bytesDownloaded = downloadedBytes,
                            totalBytes = expectedBytes ?: downloadedBytes,
                            currentMirror = mirrorHost,
                            message = verifyMsg,
                        ),
                    )
                    if (expectedSha256.isNotBlank()) {
                        verifySha256(tmpZip, expectedSha256, checkpoint)
                        onLog(BridgeLogEntry.success("Verified SHA-256 digest from $mirrorHost"))
                    } else if (expectedBytes != null && expectedBytes > 0L) {
                        onLog(BridgeLogEntry.success("Verified exact byte size ($downloadedBytes bytes) from $mirrorHost"))
                    }
                    downloaded = true
                    successfulMirror = mirrorHost
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    val reason = AssetBridgeSecrets.redact(e.message ?: e::class.simpleName.orEmpty())
                    failures += "$mirrorHost -> $reason"
                    onLog(BridgeLogEntry.warn("Mirror $mirrorHost failed: $reason"))
                    runCatching { Files.deleteIfExists(tmpZip) }
                }
            }
            if (!downloaded) {
                val errMsg = "All ${candidateUrls.size} download mirror(s) failed: ${failures.joinToString("; ")}"
                onInstallProgress(RuntimeInstallProgress(phase = RuntimeInstallPhase.FAILED, progress = 0f, message = errMsg))
                onLog(BridgeLogEntry.error(errMsg))
                throw AssetBridgeException(errMsg, retryable = true)
            }
            onProgress(0.88f, "Extracting runtime archive")
            onInstallProgress(
                RuntimeInstallProgress(
                    phase = RuntimeInstallPhase.EXTRACTING,
                    progress = 0.88f,
                    bytesDownloaded = downloadedBytes,
                    totalBytes = expectedBytes ?: downloadedBytes,
                    currentMirror = successfulMirror,
                    message = "Extracting runtime archive...",
                ),
            )
            onLog(BridgeLogEntry.info("Extracting runtime archive safely..."))
            extractAndPromote(tmpZip, targetDir, executableName, checkpoint)
            onProgress(1.0f, "Runtime installed")
            onInstallProgress(
                RuntimeInstallProgress(
                    phase = RuntimeInstallPhase.DONE,
                    progress = 1.0f,
                    bytesDownloaded = downloadedBytes,
                    totalBytes = expectedBytes ?: downloadedBytes,
                    currentMirror = successfulMirror,
                    message = "Runtime installed",
                ),
            )
            onLog(BridgeLogEntry.success("Runtime installed to ${targetDir.fileName}"))
            return targetDir
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            throw e
        } catch (e: AssetBridgeException) {
            // Already logged if from mirror failure; ensure extraction failures emit FAILED too
            if (!failures.isNotEmpty() || e.message?.startsWith("All ") == false) {
                val msg = AssetBridgeSecrets.redact(e.message ?: "Install failed")
                onInstallProgress(RuntimeInstallProgress(phase = RuntimeInstallPhase.FAILED, progress = 0f, message = msg))
                onLog(BridgeLogEntry.error(msg))
            }
            throw e
        } finally {
            runCatching { Files.deleteIfExists(tmpZip) }
        }
    }

    private fun downloadToFile(
        client: HttpClient,
        url: String,
        mirrorHost: String,
        destFile: Path,
        expectedBytes: Long?,
        estimatedBytes: Long,
        onProgress: (Float, String) -> Unit,
        onInstallProgress: (RuntimeInstallProgress) -> Unit,
        onLog: (BridgeLogEntry) -> Unit,
        checkpoint: () -> Unit,
    ): Long {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMillis(readTimeoutMs))
            .header("User-Agent", "PSD2Live-AssetBridge/1.0")
            .GET()
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        val status = response.statusCode()
        if (status !in 200..299) {
            response.body().use { /* drain */ }
            throw AssetBridgeException("HTTP $status from $url", retryable = status >= 500 || status == 429, httpStatus = status)
        }
        val headerLength = response.headers().firstValueAsLong("content-length").orElse(-1L)
        val effectiveTotal = when {
            headerLength > 0L -> headerLength
            expectedBytes != null && expectedBytes > 0L -> expectedBytes
            estimatedBytes > 0L -> estimatedBytes
            else -> 0L
        }
        onLog(BridgeLogEntry.info("Connected to $mirrorHost (${if (effectiveTotal > 0L) formatBytes(effectiveTotal) else "unknown size"})"))

        val samples = ArrayDeque<Pair<Long, Long>>() // (nanoTime, totalBytes)
        val startNs = System.nanoTime()
        samples.addLast(startNs to 0L)
        var lastEmitNs = 0L
        var nextLogPercent = 25

        var total = 0L
        response.body().use { input ->
            Files.newOutputStream(destFile).use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    checkpoint()
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    total += n

                    val nowNs = System.nanoTime()
                    if (lastEmitNs == 0L || nowNs - lastEmitNs >= SPEED_SAMPLE_INTERVAL_NS) {
                        samples.addLast(nowNs to total)
                        while (samples.size > 2 && nowNs - samples.peekFirst().first > SPEED_WINDOW_NS) {
                            samples.removeFirst()
                        }
                        val oldest = samples.peekFirst()
                        val dtNs = (nowNs - oldest.first).coerceAtLeast(1L)
                        val deltaBytes = (total - oldest.second).coerceAtLeast(0L)
                        val speedBps = (deltaBytes.toDouble() * 1_000_000_000.0 / dtNs.toDouble()).toLong().coerceAtLeast(0L)
                        val etaSec = if (effectiveTotal > total && speedBps > 0L) {
                            ((effectiveTotal - total) / speedBps).coerceAtLeast(0L)
                        } else {
                            null
                        }
                        val frac = if (effectiveTotal > 0L) {
                            (0.05f + 0.77f * (total.toDouble() / effectiveTotal.toDouble()).coerceIn(0.0, 1.0)).toFloat()
                        } else {
                            0.40f
                        }
                        val msg = formatDownloadMessage(total, effectiveTotal, speedBps)
                        onProgress(frac, msg)
                        onInstallProgress(
                            RuntimeInstallProgress(
                                phase = RuntimeInstallPhase.DOWNLOADING,
                                progress = frac,
                                bytesDownloaded = total,
                                totalBytes = effectiveTotal,
                                speedBytesPerSec = speedBps,
                                etaSeconds = etaSec,
                                currentMirror = mirrorHost,
                                message = msg,
                            ),
                        )
                        lastEmitNs = nowNs

                        if (effectiveTotal > 0L) {
                            val pct = ((total * 100L) / effectiveTotal).toInt()
                            if (pct >= nextLogPercent && nextLogPercent <= 75) {
                                onLog(BridgeLogEntry.info("Downloading from $mirrorHost: $pct% (${formatSpeed(speedBps)})"))
                                nextLogPercent += 25
                            }
                        }
                    }
                }
            }
        }

        // Emit final download progress sample
        val totalElapsedNs = (System.nanoTime() - startNs).coerceAtLeast(1L)
        val avgSpeed = (total.toDouble() * 1_000_000_000.0 / totalElapsedNs.toDouble()).toLong().coerceAtLeast(0L)
        val finalMsg = formatDownloadMessage(total, effectiveTotal.coerceAtLeast(total), avgSpeed)
        onProgress(0.82f, finalMsg)
        onInstallProgress(
            RuntimeInstallProgress(
                phase = RuntimeInstallPhase.DOWNLOADING,
                progress = 0.82f,
                bytesDownloaded = total,
                totalBytes = effectiveTotal.coerceAtLeast(total),
                speedBytesPerSec = avgSpeed,
                etaSeconds = 0L,
                currentMirror = mirrorHost,
                message = finalMsg,
            ),
        )

        if (expectedBytes != null && expectedBytes > 0L && total != expectedBytes) {
            throw AssetBridgeException("Downloaded size mismatch: expected $expectedBytes bytes, got $total bytes")
        }
        return total
    }

    private fun extractAndPromote(
        zipPath: Path,
        targetDir: Path,
        executableName: String?,
        checkpoint: () -> Unit,
    ) {
        Files.createDirectories(targetDir.parent)
        val stageDir = Files.createTempDirectory(targetDir.parent, AssetBridgeConstants.TEMP_DIR_PREFIX + "stage-")
        try {
            extractZipSafely(zipPath, stageDir, checkpoint)
            if (executableName != null) {
                val exe = Files.walk(stageDir, 3).use { stream ->
                    stream.filter { it.isRegularFile() && it.fileName.toString().equals(executableName, ignoreCase = true) }
                        .findFirst().orElse(null)
                } ?: throw AssetBridgeException("Archive does not contain required executable '$executableName'")
                makeExecutableBestEffort(exe)
            }
            deleteRecursively(targetDir)
            try {
                Files.move(stageDir, targetDir, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(stageDir, targetDir, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (stageDir.exists()) deleteRecursively(stageDir)
        }
    }

    private fun buildHttpClient(proxyUrl: String?): HttpClient {
        val builder = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(connectTimeoutMs))
            .followRedirects(HttpClient.Redirect.NORMAL)
        proxyUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val uri = URI.create(if ("://" in raw) raw else "http://$raw")
            val host = uri.host ?: throw AssetBridgeException("Invalid HTTP proxy URL: $raw")
            val port = if (uri.port > 0) uri.port else 8080
            builder.proxy(ProxySelector.of(InetSocketAddress(host, port)))
        }
        return builder.build()
    }

    private fun hasFiles(dir: Path): Boolean = Files.list(dir).use { it.findAny().isPresent }

    private fun makeExecutableBestEffort(path: Path) {
        runCatching {
            val perms = Files.getPosixFilePermissions(path).toMutableSet()
            perms += PosixFilePermission.OWNER_EXECUTE
            perms += PosixFilePermission.GROUP_EXECUTE
            Files.setPosixFilePermissions(path, perms)
        }
        runCatching { path.toFile().setExecutable(true, true) }
    }

    private fun deleteRecursively(dir: Path) {
        if (!dir.exists()) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val SHA256_REGEX = Regex("^[a-fA-F0-9]{64}$")
        private const val SPEED_SAMPLE_INTERVAL_NS = 200_000_000L // ~200 ms
        private const val SPEED_WINDOW_NS = 2_000_000_000L // 2 s rolling average

        fun formatBytes(bytes: Long): String = when {
            bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format("%.0f KB", bytes.toDouble() / 1024.0)
            else -> "$bytes B"
        }

        fun formatSpeed(bytesPerSec: Long): String = when {
            bytesPerSec >= 1024L * 1024L -> String.format("%.1f MB/s", bytesPerSec.toDouble() / (1024.0 * 1024.0))
            bytesPerSec >= 1024L -> String.format("%.0f KB/s", bytesPerSec.toDouble() / 1024.0)
            else -> "$bytesPerSec B/s"
        }

        private fun formatDownloadMessage(downloaded: Long, total: Long, speedBps: Long): String {
            val progressPart = if (total > 0L) "${formatBytes(downloaded)} / ${formatBytes(total)}" else formatBytes(downloaded)
            val speedPart = if (speedBps > 0L) " (${formatSpeed(speedBps)})" else ""
            return "Downloading $progressPart$speedPart"
        }

        fun loadBundledManifest(): RuntimeManifest {
            val stream = AssetRuntimeInstaller::class.java.getResourceAsStream("/assetbridge/runtime-manifest.json")
                ?: throw AssetBridgeException("Bundled runtime-manifest.json not found on classpath")
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val manifest = json.decodeFromString<RuntimeManifest>(text)
            manifest.runtimes.forEach { (id, entry) -> requirePermissiveLicense(id, entry.license) }
            manifest.models.forEach { model -> requirePermissiveLicense(model.id, model.license) }
            return manifest
        }

        /** Rejects copyleft AGPL/GPL packages from being installed as built-in runtimes. */
        fun requirePermissiveLicense(id: String, license: String) {
            val upper = license.uppercase()
            if ("AGPL" in upper || "GPL" in upper || "upscayl" in id.lowercase()) {
                throw AssetBridgeException(
                    "Refused non-permissive built-in package '$id' (license '$license'); only MIT/BSD-3 NCNN packages are allowed",
                )
            }
        }

        fun computeSha256(path: Path, checkpoint: () -> Unit = {}): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    checkpoint()
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }

        fun verifySha256(path: Path, expectedSha256: String, checkpoint: () -> Unit = {}) {
            val expected = expectedSha256.trim().lowercase()
            if (!SHA256_REGEX.matches(expected)) {
                throw AssetBridgeException("Expected SHA-256 digest is missing or malformed")
            }
            val actual = computeSha256(path, checkpoint)
            if (actual != expected) {
                throw AssetBridgeException("SHA-256 verification failed: expected $expected, got $actual")
            }
        }

        /**
         * Safely extracts [zipPath] into [destDir], defending against Zip-Slip path traversal,
         * absolute paths, drive-letter prefixes, symlinks, and zip bombs.
         */
        fun extractZipSafely(
            zipPath: Path,
            destDir: Path,
            checkpoint: () -> Unit = {},
            maxEntries: Int = 2048,
            maxTotalUncompressedBytes: Long = 512L * 1024 * 1024,
        ) {
            Files.createDirectories(destDir)
            val canonicalDest = destDir.toAbsolutePath().normalize()
            var entryCount = 0
            var totalBytes = 0L

            ZipFile(zipPath.toFile()).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    checkpoint()
                    val entry = entries.nextElement()
                    entryCount++
                    if (entryCount > maxEntries) {
                        throw AssetBridgeException("ZIP archive exceeds maximum allowed entry count ($maxEntries)")
                    }
                    val rawName = entry.name
                    validateZipEntryName(rawName)

                    val resolved = canonicalDest.resolve(rawName).normalize()
                    if (!resolved.startsWith(canonicalDest)) {
                        throw AssetBridgeException("Zip-Slip path traversal blocked: '$rawName'")
                    }
                    if (Files.isSymbolicLink(resolved)) {
                        throw AssetBridgeException("Symlink target blocked during extraction: '$rawName'")
                    }
                    if (entry.isDirectory) {
                        Files.createDirectories(resolved)
                    } else {
                        Files.createDirectories(resolved.parent)
                        // Re-verify parent chain does not contain symlinks
                        var cur: Path? = resolved.parent
                        while (cur != null && cur != canonicalDest) {
                            if (Files.isSymbolicLink(cur)) {
                                throw AssetBridgeException("Symlink directory blocked during extraction: '$rawName'")
                            }
                            cur = cur.parent
                        }
                        zip.getInputStream(entry).use { input ->
                            Files.newOutputStream(resolved).use { output ->
                                val buf = ByteArray(32 * 1024)
                                while (true) {
                                    checkpoint()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    totalBytes += n
                                    if (totalBytes > maxTotalUncompressedBytes) {
                                        throw AssetBridgeException("ZIP archive exceeds maximum uncompressed size limit")
                                    }
                                    output.write(buf, 0, n)
                                }
                            }
                        }
                    }
                }
            }
        }

        private fun validateZipEntryName(name: String) {
            if (name.isBlank() || '\u0000' in name) {
                throw AssetBridgeException("Invalid ZIP entry name")
            }
            val normalized = name.replace('\\', '/')
            if (normalized.startsWith("/") || (normalized.length >= 2 && normalized[1] == ':')) {
                throw AssetBridgeException("Zip-Slip absolute path blocked: '$name'")
            }
            if (normalized.split('/').any { it == ".." }) {
                throw AssetBridgeException("Zip-Slip parent directory traversal blocked: '$name'")
            }
        }
    }
}
