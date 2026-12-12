package io.github.psd2live.application.assetbridge

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AssetRuntimeInstallerTest {
    private fun createZip(dest: Path, entries: Map<String, ByteArray>): String {
        ZipOutputStream(Files.newOutputStream(dest)).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return AssetRuntimeInstaller.computeSha256(dest)
    }

    @Test
    fun bundledManifestContainsOnlyPermissiveNcnnPackages() {
        val manifest = AssetRuntimeInstaller.loadBundledManifest()
        assertTrue("realesrgan-ncnn" in manifest.runtimes)
        assertTrue("realcugan-ncnn" in manifest.runtimes)
        for ((id, entry) in manifest.runtimes) {
            assertFalse("upscayl" in id.lowercase(), "AGPL upscayl must never be bundled")
            assertFalse("AGPL" in entry.license.uppercase(), "AGPL runtime must never be bundled")
            assertFalse("GPL" in entry.license.uppercase(), "GPL runtime must never be bundled")
        }
        assertFailsWith<AssetBridgeException> {
            AssetRuntimeInstaller.requirePermissiveLicense("upscayl-ncnn", "AGPL-3.0")
        }
    }

    @Test
    fun rejectsZipSlipPathTraversal() {
        val tmpDir = Files.createTempDirectory("p2l-zipslip-test-")
        try {
            val evilZip = tmpDir.resolve("evil.zip")
            val sha = createZip(evilZip, mapOf("../escaped.txt" to "pwn".encodeToByteArray()))
            val installer = AssetRuntimeInstaller(installRoot = tmpDir.resolve("install"))

            val ex = assertFailsWith<AssetBridgeException> {
                installer.importOfflineZip(
                    zipPath = evilZip,
                    expectedSha256 = sha,
                    targetSubdir = "test-runtime",
                )
            }
            assertTrue("Zip-Slip" in (ex.message ?: ""), "Expected Zip-Slip message, got: ${ex.message}")
            assertFalse(tmpDir.resolve("escaped.txt").exists())
        } finally {
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun rejectsSha256MismatchOnOfflineImport() {
        val tmpDir = Files.createTempDirectory("p2l-sha-test-")
        try {
            val zip = tmpDir.resolve("good.zip")
            createZip(zip, mapOf("realesrgan-ncnn-vulkan.exe" to "binary".encodeToByteArray()))
            val installer = AssetRuntimeInstaller(installRoot = tmpDir.resolve("install"))

            val ex = assertFailsWith<AssetBridgeException> {
                installer.importOfflineZip(
                    zipPath = zip,
                    expectedSha256 = "0".repeat(64),
                    targetSubdir = "realesrgan-test",
                )
            }
            assertTrue("SHA-256" in (ex.message ?: ""), "Expected SHA-256 failure, got: ${ex.message}")
        } finally {
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun offlineImportSucceedsWithValidSha256AndExecutable() {
        val tmpDir = Files.createTempDirectory("p2l-offline-ok-")
        try {
            val zip = tmpDir.resolve("runtime.zip")
            val sha = createZip(
                zip,
                mapOf(
                    "realesrgan-ncnn-vulkan.exe" to "fake-exe".encodeToByteArray(),
                    "models/realesrgan-x4plus-anime.param" to "param".encodeToByteArray(),
                ),
            )
            val installer = AssetRuntimeInstaller(installRoot = tmpDir.resolve("install"))
            val dest = installer.importOfflineZip(
                zipPath = zip,
                expectedSha256 = sha,
                targetSubdir = "realesrgan-ncnn-20220424",
                expectedBytes = Files.size(zip),
                executableName = "realesrgan-ncnn-vulkan.exe",
            )
            assertTrue(dest.resolve("realesrgan-ncnn-vulkan.exe").isRegularFile())
            assertTrue(installer.installedSizeBytes() > 0L)
        } finally {
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun fallsBackAcrossMirrorsAndVerifiesSha256() {
        val tmpDir = Files.createTempDirectory("p2l-mirror-test-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mirror1Hits = AtomicInteger(0)
        val mirror2Hits = AtomicInteger(0)
        try {
            val zipPath = tmpDir.resolve("pkg.zip")
            val sha = createZip(
                zipPath,
                mapOf(
                    "realesrgan-ncnn-vulkan.exe" to "fake-binary-bytes".encodeToByteArray(),
                    "models/realesrgan-x4plus-anime.bin" to "weights".encodeToByteArray(),
                ),
            )
            val zipBytes = Files.readAllBytes(zipPath)

            // Mirror 1 fails with 503
            server.createContext("/m1") { ex ->
                mirror1Hits.incrementAndGet()
                val msg = "mirror 1 down".encodeToByteArray()
                ex.sendResponseHeaders(503, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
            }
            // Mirror 2 returns valid ZIP
            server.createContext("/m2") { ex ->
                mirror2Hits.incrementAndGet()
                ex.responseHeaders.add("Content-Type", "application/zip")
                ex.sendResponseHeaders(200, zipBytes.size.toLong())
                ex.responseBody.use { it.write(zipBytes) }
            }
            server.start()
            val port = server.address.port

            val manifest = RuntimeManifest(
                manifestVersion = 1,
                mirrors = listOf("http://127.0.0.1:$port/m1", "http://127.0.0.1:$port/m2"),
                runtimes = mapOf(
                    "realesrgan-ncnn" to RuntimeEntry(
                        version = "20220424",
                        license = "MIT",
                        platforms = mapOf(
                            "windows-x86_64" to PlatformArtifact(
                                urls = listOf("/release/realesrgan.zip"),
                                sha256 = sha,
                                bytes = zipBytes.size.toLong(),
                                executable = "realesrgan-ncnn-vulkan.exe",
                                includesModelsDir = "models",
                            ),
                        ),
                    ),
                ),
                models = listOf(
                    ModelEntry(
                        id = "realesrgan-x4plus-anime",
                        displayNameKey = "enhance.model.realesrganAnime",
                        runtimeId = "realesrgan-ncnn",
                        license = "BSD-3-Clause",
                        bundledInRuntime = true,
                    ),
                ),
            )

            val installer = AssetRuntimeInstaller(installRoot = tmpDir.resolve("runtime"), manifest = manifest)
            val installedDir = installer.installRuntime("realesrgan-ncnn", platform = "windows-x86_64")

            assertEquals(1, mirror1Hits.get(), "Should attempt mirror 1 first")
            assertEquals(1, mirror2Hits.get(), "Should fall back to mirror 2")
            assertTrue(installedDir.resolve("realesrgan-ncnn-vulkan.exe").isRegularFile())
            assertTrue(installer.isRuntimeInstalled("realesrgan-ncnn", platform = "windows-x86_64"))
            assertNotNull(installer.modelDirectory("realesrgan-x4plus-anime", platform = "windows-x86_64"))
        } finally {
            server.stop(0)
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun unpinnedBundledManifestRefusesInstallUntilDigestPinnedOrOverridden() {
        val tmpDir = Files.createTempDirectory("p2l-unpinned-test-")
        try {
            val zip = tmpDir.resolve("runtime.zip")
            val sha = createZip(zip, mapOf("realesrgan-ncnn-vulkan.exe" to "exe".encodeToByteArray()))
            val installer = AssetRuntimeInstaller(installRoot = tmpDir.resolve("runtime"))

            // Bundled manifest does not ship fabricated SHA-256 placeholders
            val winArtifact = installer.manifest.runtimes.getValue("realesrgan-ncnn").platforms.getValue("windows-x86_64")
            assertEquals("", winArtifact.sha256)
            assertEquals(0L, winArtifact.bytes)
            assertTrue(winArtifact.estimatedBytes > 0L)

            val ex = assertFailsWith<AssetBridgeException> {
                installer.importOfflineRuntimeZip("realesrgan-ncnn", zip, platform = "windows-x86_64")
            }
            assertTrue("SHA-256" in (ex.message ?: ""), "Expected missing SHA-256 error, got: ${ex.message}")

            // Supplying caller-verified SHA-256 succeeds
            val installed = installer.importOfflineRuntimeZip(
                runtimeId = "realesrgan-ncnn",
                zipPath = zip,
                platform = "windows-x86_64",
                expectedSha256Override = sha,
            )
            assertTrue(installed.resolve("realesrgan-ncnn-vulkan.exe").isRegularFile())
        } finally {
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun propagatesCoroutineCancellationWithoutMirrorFallback() {
        val tmpDir = Files.createTempDirectory("p2l-cancel-mirror-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mirror2Hits = AtomicInteger(0)
        try {
            server.createContext("/m1") { ex ->
                val data = ByteArray(1024) { 1 }
                ex.sendResponseHeaders(200, data.size.toLong())
                ex.responseBody.use { it.write(data) }
            }
            server.createContext("/m2") { ex ->
                mirror2Hits.incrementAndGet()
                ex.sendResponseHeaders(200, 0)
                ex.responseBody.close()
            }
            server.start()
            val port = server.address.port

            val manifest = RuntimeManifest(
                manifestVersion = 1,
                mirrors = listOf("http://127.0.0.1:$port/m1", "http://127.0.0.1:$port/m2"),
                runtimes = mapOf(
                    "realesrgan-ncnn" to RuntimeEntry(
                        version = "20220424",
                        license = "MIT",
                        platforms = mapOf(
                            "windows-x86_64" to PlatformArtifact(
                                urls = listOf("/pkg.zip"),
                                sha256 = "a".repeat(64),
                                executable = "realesrgan-ncnn-vulkan.exe",
                            ),
                        ),
                    ),
                ),
            )
            val installer = AssetRuntimeInstaller(installRoot = tmpDir.resolve("runtime"), manifest = manifest)
            val checks = AtomicInteger(0)
            assertFailsWith<CancellationException> {
                installer.installRuntime(
                    runtimeId = "realesrgan-ncnn",
                    platform = "windows-x86_64",
                    checkpoint = {
                        if (checks.incrementAndGet() >= 2) throw CancellationException("user cancelled")
                    },
                )
            }
            assertEquals(0, mirror2Hits.get(), "Cancellation must abort immediately without trying fallback mirrors")
        } finally {
            server.stop(0)
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
