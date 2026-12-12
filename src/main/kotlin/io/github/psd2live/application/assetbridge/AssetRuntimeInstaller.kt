package io.github.psd2live.application.assetbridge

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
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
    /** Pinned upstream SHA-256 hex digest; empty string means unpinned (must be pinned or supplied by caller). */
    val sha256: String = "",
    /** Exact verified archive byte size (0 when unpinned). */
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
    val scales: List<Int> = listOf(2, 4),
    val nativeScale: Int = 4,
    val supportsDenoise: Boolean = false,
    val license: String,
    val bundledInRuntime: Boolean = true,
    val bytes: Long = 0L,
    val sha256: String = "",
    val urls: List<String> = emptyList(),
)

/**
 * Multi-mirror downloader, SHA-256 verifier, Zip-Slip guard, and offline ZIP importer for
 * MIT / BSD-3 NCNN-Vulkan runtimes (`realesrgan-ncnn-vulkan` & `realcugan-ncnn-vulkan`).
 *
 * Enforces permissive license boundaries (strictly rejects AGPL/GPL packages) and keeps
 * downloaded artifacts isolated under `~/.psd2live/runtime/upscale-ncnn/`.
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

    fun modelDirectory(modelId: String, platform: String = detectCurrentPlatform()): Path? {
        val model = manifest.models.firstOrNull { it.id == modelId } ?: return null
        val dedicated = installRoot.resolve("models").resolve(model.id)
        if (dedicated.isDirectory() && hasFiles(dedicated)) return dedicated
        if (model.bundledInRuntime) {
            val runtimeDir = runtimeDirectory(model.runtimeId)
            val artifact = manifest.runtimes[model.runtimeId]?.platforms?.get(platform)
            val subName = artifact?.includesModelsDir ?: "models"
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

    /** Downloads, verifies (SHA-256 + Zip-Slip), and installs [runtimeId] with multi-mirror fallback. */
    fun installRuntime(
        runtimeId: String,
        platform: String = detectCurrentPlatform(),
        proxyUrl: String? = null,
        customMirrorPrefix: String? = null,
        expectedSha256Override: String? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> },
        checkpoint: () -> Unit = {},
    ): Path {
        val entry = manifest.runtimes[runtimeId]
            ?: throw AssetBridgeException("Unknown runtime id: $runtimeId")
        requirePermissiveLicense(runtimeId, entry.license)
        val artifact = entry.platforms[platform]
            ?: throw AssetBridgeException("Runtime '$runtimeId' does not support platform '$platform'")

        val effectiveSha256 = expectedSha256Override?.trim()?.takeIf { it.isNotEmpty() } ?: artifact.sha256.trim()
        if (effectiveSha256.isEmpty()) {
            throw AssetBridgeException(
                "No verified SHA-256 digest is pinned for runtime '$runtimeId' ($platform); supply expectedSha256Override or pin a verified upstream digest in runtime-manifest.json",
            )
        }

        val candidateUrls = buildCandidateUrls(artifact.urls, customMirrorPrefix)
        require(candidateUrls.isNotEmpty()) { "No download URLs configured for runtime '$runtimeId' ($platform)" }

        val targetDir = installRoot.resolve("$runtimeId-${entry.version}")
        return downloadAndInstallZip(
            candidateUrls = candidateUrls,
            expectedSha256 = effectiveSha256,
            expectedBytes = artifact.bytes.takeIf { it > 0L },
            targetDir = targetDir,
            executableName = artifact.executable,
            proxyUrl = proxyUrl,
            onProgress = onProgress,
            checkpoint = checkpoint,
        )
    }

    /** Installs a standalone model archive if not bundled in its runtime. */
    fun installModel(
        modelId: String,
        platform: String = detectCurrentPlatform(),
        proxyUrl: String? = null,
        customMirrorPrefix: String? = null,
        expectedSha256Override: String? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> },
        checkpoint: () -> Unit = {},
    ): Path {
        val model = manifest.models.firstOrNull { it.id == modelId }
            ?: throw AssetBridgeException("Unknown model id: $modelId")
        requirePermissiveLicense(modelId, model.license)
        if (model.bundledInRuntime && model.urls.isEmpty()) {
            if (!isRuntimeInstalled(model.runtimeId, platform)) {
                installRuntime(
                    runtimeId = model.runtimeId,
                    platform = platform,
                    proxyUrl = proxyUrl,
                    customMirrorPrefix = customMirrorPrefix,
                    expectedSha256Override = expectedSha256Override,
                    onProgress = onProgress,
                    checkpoint = checkpoint,
                )
            }
            return modelDirectory(modelId, platform)
                ?: throw AssetBridgeException("Bundled model '$modelId' directory not found after installing '${model.runtimeId}'")
        }
        val effectiveSha256 = expectedSha256Override?.trim()?.takeIf { it.isNotEmpty() } ?: model.sha256.trim()
        if (effectiveSha256.isEmpty()) {
            throw AssetBridgeException(
                "No verified SHA-256 digest is pinned for model '$modelId'; supply expectedSha256Override or pin a verified upstream digest",
            )
        }
        val candidateUrls = buildCandidateUrls(model.urls, customMirrorPrefix)
        val targetDir = installRoot.resolve("models").resolve(model.id)
        return downloadAndInstallZip(
            candidateUrls = candidateUrls,
            expectedSha256 = effectiveSha256,
            expectedBytes = model.bytes.takeIf { it > 0L },
            targetDir = targetDir,
            executableName = null,
            proxyUrl = proxyUrl,
            onProgress = onProgress,
            checkpoint = checkpoint,
        )
    }

    /**
     * Imports a user-supplied offline ZIP archive after strict byte-size, SHA-256,
     * and Zip-Slip path containment verification.
     */
    fun importOfflineZip(
        zipPath: Path,
        expectedSha256: String,
        targetSubdir: String,
        expectedBytes: Long? = null,
        executableName: String? = null,
        checkpoint: () -> Unit = {},
    ): Path {
        checkpoint()
        require(zipPath.isRegularFile()) { "Offline archive not found: $zipPath" }
        require(targetSubdir.isNotBlank() && ".." !in targetSubdir && !Path.of(targetSubdir).isAbsolute) {
            "Invalid target subdirectory: $targetSubdir"
        }
        val actualBytes = zipPath.fileSize()
        if (expectedBytes != null && expectedBytes > 0L && actualBytes != expectedBytes) {
            throw AssetBridgeException(
                "Offline archive size mismatch: expected $expectedBytes bytes, got $actualBytes bytes",
            )
        }
        verifySha256(zipPath, expectedSha256, checkpoint)

        val destDir = installRoot.resolve(targetSubdir).normalize()
        require(destDir.startsWith(installRoot.normalize())) { "Target directory escapes installRoot" }
        extractAndPromote(zipPath, destDir, executableName, checkpoint)
        return destDir
    }

    /** Imports an offline runtime ZIP using the manifest's pinned SHA-256 (or caller-verified override) and executable contract. */
    fun importOfflineRuntimeZip(
        runtimeId: String,
        zipPath: Path,
        platform: String = detectCurrentPlatform(),
        expectedSha256Override: String? = null,
        checkpoint: () -> Unit = {},
    ): Path {
        val entry = manifest.runtimes[runtimeId]
            ?: throw AssetBridgeException("Unknown runtime id: $runtimeId")
        requirePermissiveLicense(runtimeId, entry.license)
        val artifact = entry.platforms[platform]
            ?: throw AssetBridgeException("Runtime '$runtimeId' does not support platform '$platform'")
        val effectiveSha256 = expectedSha256Override?.trim()?.takeIf { it.isNotEmpty() } ?: artifact.sha256.trim()
        if (effectiveSha256.isEmpty()) {
            throw AssetBridgeException(
                "No verified SHA-256 digest is pinned for runtime '$runtimeId' ($platform); provide expectedSha256Override to verify offline ZIP",
            )
        }
        return importOfflineZip(
            zipPath = zipPath,
            expectedSha256 = effectiveSha256,
            targetSubdir = "$runtimeId-${entry.version}",
            expectedBytes = artifact.bytes.takeIf { it > 0L },
            executableName = artifact.executable,
            checkpoint = checkpoint,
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
        targetDir: Path,
        executableName: String?,
        proxyUrl: String?,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ): Path {
        Files.createDirectories(installRoot)
        val tmpZip = Files.createTempFile(installRoot, AssetBridgeConstants.TEMP_DIR_PREFIX, ".zip")
        val client = buildHttpClient(proxyUrl)
        val failures = mutableListOf<String>()

        try {
            var downloaded = false
            for ((index, url) in candidateUrls.withIndex()) {
                checkpoint()
                onProgress(0.02f, "Trying mirror ${index + 1}/${candidateUrls.size}: ${URI(url).host ?: url}")
                try {
                    downloadToFile(client, url, tmpZip, expectedBytes, onProgress, checkpoint)
                    verifySha256(tmpZip, expectedSha256, checkpoint)
                    downloaded = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    failures += "$url -> ${e.message ?: e::class.simpleName}"
                    runCatching { Files.deleteIfExists(tmpZip) }
                }
            }
            if (!downloaded) {
                throw AssetBridgeException(
                    "All ${candidateUrls.size} download mirror(s) failed: ${failures.joinToString("; ")}",
                    retryable = true,
                )
            }
            onProgress(0.88f, "Extracting runtime archive")
            extractAndPromote(tmpZip, targetDir, executableName, checkpoint)
            onProgress(1.0f, "Runtime installed")
            return targetDir
        } finally {
            runCatching { Files.deleteIfExists(tmpZip) }
        }
    }

    private fun downloadToFile(
        client: HttpClient,
        url: String,
        destFile: Path,
        expectedBytes: Long?,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ) {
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
        val contentLength = response.headers().firstValueAsLong("content-length").orElse(expectedBytes ?: -1L)
        response.body().use { input ->
            Files.newOutputStream(destFile).use { output ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    checkpoint()
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    total += n
                    if (contentLength > 0L) {
                        val frac = (0.05f + 0.78f * (total.toDouble() / contentLength.toDouble()).coerceIn(0.0, 1.0)).toFloat()
                        onProgress(frac, "Downloading (${total / 1024} / ${contentLength / 1024} KiB)")
                    }
                }
                if (expectedBytes != null && expectedBytes > 0L && total != expectedBytes) {
                    throw AssetBridgeException("Downloaded size mismatch: expected $expectedBytes bytes, got $total bytes")
                }
            }
        }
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
