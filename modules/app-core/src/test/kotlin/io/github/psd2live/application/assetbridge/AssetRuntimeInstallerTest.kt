/**
 * Integration tests for asset runtime manifest verification, Zip-Slip and SHA-256
 * enforcement, mirror fallback, progress logging, and cancellation propagation.
 */
package io.github.psd2live.application.assetbridge

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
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
    fun bundledManifestContainsThreePermissiveRuntimesAndEightCuratedModels() {
        val manifest = AssetRuntimeInstaller.loadBundledManifest()
        assertEquals(setOf("realesrgan-ncnn", "realcugan-ncnn", "waifu2x-ncnn"), manifest.runtimes.keys)

        for ((id, entry) in manifest.runtimes) {
            assertFalse("upscayl" in id.lowercase(), "AGPL upscayl must never be bundled")
            assertFalse("AGPL" in entry.license.uppercase(), "AGPL runtime must never be bundled")
            assertFalse("GPL" in entry.license.uppercase(), "GPL runtime must never be bundled")
            for ((plat, art) in entry.platforms) {
                assertTrue(art.bytes > 0L, "Exact byte size must be pinned for $id/$plat")
                assertTrue(art.sha256.matches(Regex("[0-9a-f]{64}")), "SHA-256 must be pinned for $id/$plat: mirrors are third parties")
                assertTrue(art.executable.isNotBlank(), "Executable must be declared for $id/$plat")
            }
        }

        // Verify exact official GitHub asset sizes and SHA-256 digests
        val esrgan = manifest.runtimes.getValue("realesrgan-ncnn")
        assertEquals(45474481L, esrgan.platforms.getValue("windows-x86_64").bytes)
        assertEquals(
            "abc02804e17982a3be33675e4d471e91ea374e65b70167abc09e31acb412802d",
            esrgan.platforms.getValue("windows-x86_64").sha256,
        )
        assertEquals(51817124L, esrgan.platforms.getValue("macos-arm64").bytes)
        assertEquals(
            "e0ad05580abfeb25f8d8fb55aaf7bedf552c375b5b4d9bd3c8d59764d2cc333a",
            esrgan.platforms.getValue("macos-arm64").sha256,
        )
        assertEquals(46931474L, esrgan.platforms.getValue("linux-x86_64").bytes)
        assertEquals(
            "e5aa6eb131234b87c0c51f82b89390f5e3e642b7b70f2b9bbe95b6a285a40c96",
            esrgan.platforms.getValue("linux-x86_64").sha256,
        )

        val cugan = manifest.runtimes.getValue("realcugan-ncnn")
        assertEquals(45977449L, cugan.platforms.getValue("windows-x86_64").bytes)
        assertEquals(
            "c6e08d46c11704b1e3a1ada9ddd591cb5005f52f132136c8633ba25def400e01",
            cugan.platforms.getValue("windows-x86_64").sha256,
        )
        assertEquals(51934717L, cugan.platforms.getValue("macos-arm64").bytes)
        assertEquals(
            "0df908cbb98b480f85897221b96d37b0bdb70f82d81b2c7037fe950dd5c0fa33",
            cugan.platforms.getValue("macos-arm64").sha256,
        )
        assertEquals(46704187L, cugan.platforms.getValue("linux-x86_64").bytes)
        assertEquals(
            "d745174bd04c0232c89d935b74799311008fda06bea4195f61be5f0f3cc087cb",
            cugan.platforms.getValue("linux-x86_64").sha256,
        )

        val waifu2x = manifest.runtimes.getValue("waifu2x-ncnn")
        assertEquals(35497352L, waifu2x.platforms.getValue("windows-x86_64").bytes)
        assertEquals(
            "7425be94b94e4c8f37a1e433ac0e0100c43790e2c37418f4b65d8235adfbdc87",
            waifu2x.platforms.getValue("windows-x86_64").sha256,
        )
        assertEquals(41706129L, waifu2x.platforms.getValue("macos-arm64").bytes)
        assertEquals(
            "a5b58b239eb3aa030db5464f6759637fe412d8c07891a4346ea57f708b514d42",
            waifu2x.platforms.getValue("macos-arm64").sha256,
        )
        assertEquals(36658685L, waifu2x.platforms.getValue("linux-x86_64").bytes)
        assertEquals(
            "848e0fba55657d34da90b775b8139e9806dc754798b029f95e106ba8850a731f",
            waifu2x.platforms.getValue("linux-x86_64").sha256,
        )

        // Verify all 8 curated local upscaling models
        val modelIds = manifest.models.map { it.id }
        assertEquals(
            listOf(
                "realesrgan-x4plus-anime",
                "realesrgan-x4plus",
                "realesr-animevideov3",
                "realcugan-se",
                "realcugan-pro",
                "realcugan-nose",
                "waifu2x-cunet",
                "waifu2x-upconv7-anime",
            ),
            modelIds,
        )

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
    fun fallsBackAcrossMirrorsAndEmitsStructuredProgressAndLogs() {
        val tmpDir = Files.createTempDirectory("p2l-mirror-test-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mirror1Hits = AtomicInteger(0)
        val mirror2Hits = AtomicInteger(0)
        try {
            val zipPath = tmpDir.resolve("pkg.zip")
            val sha = createZip(
                zipPath,
                mapOf(
                    "waifu2x-ncnn-vulkan.exe" to "fake-binary-bytes".encodeToByteArray(),
                    "models-cunet/scale2.0x_model.param" to "weights".encodeToByteArray(),
                    "models-upconv_7_anime_style_art_rgb/scale2.0x_model.param" to "weights2".encodeToByteArray(),
                ),
            )
            val zipBytes = Files.readAllBytes(zipPath)

            server.createContext("/m1") { ex ->
                mirror1Hits.incrementAndGet()
                val msg = "mirror 1 down".encodeToByteArray()
                ex.sendResponseHeaders(503, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
            }
            server.createContext("/m2") { ex ->
                mirror2Hits.incrementAndGet()
                ex.responseHeaders.add("Content-Type", "application/zip")
                ex.sendResponseHeaders(200, zipBytes.size.toLong())
                ex.responseBody.use { it.write(zipBytes) }
            }
            server.start()
            val port = server.address.port

            val manifest = RuntimeManifest(
                manifestVersion = 2,
                mirrors = listOf("http://127.0.0.1:$port/m1", "http://127.0.0.1:$port/m2"),
                runtimes = mapOf(
                    "waifu2x-ncnn" to RuntimeEntry(
                        version = "20250915",
                        license = "MIT",
                        platforms = mapOf(
                            "windows-x86_64" to PlatformArtifact(
                                urls = listOf("/release/waifu2x.zip"),
                                sha256 = sha,
                                bytes = zipBytes.size.toLong(),
                                executable = "waifu2x-ncnn-vulkan.exe",
                                includesModelsDir = "models-cunet",
                            ),
                        ),
                    ),
                ),
                models = listOf(
                    ModelEntry(
                        id = "waifu2x-cunet",
                        displayNameKey = "enhance.model.waifu2xCunet",
                        runtimeId = "waifu2x-ncnn",
                        modelName = "models-cunet",
                        modelSubdir = "models-cunet",
                        license = "MIT",
                        bundledInRuntime = true,
                    ),
                    ModelEntry(
                        id = "waifu2x-upconv7-anime",
                        displayNameKey = "enhance.model.waifu2xUpconv7",
                        runtimeId = "waifu2x-ncnn",
                        modelName = "models-upconv_7_anime_style_art_rgb",
                        modelSubdir = "models-upconv_7_anime_style_art_rgb",
                        license = "MIT",
                        bundledInRuntime = true,
                    ),
                ),
            )

            val installer = AssetRuntimeInstaller(installRoot = tmpDir.resolve("runtime"), manifest = manifest)
            val phases = CopyOnWriteArrayList<RuntimeInstallPhase>()
            val logs = CopyOnWriteArrayList<BridgeLogEntry>()

            val modelDir = installer.installForModel(
                modelId = "waifu2x-upconv7-anime",
                platform = "windows-x86_64",
                onInstallProgress = { phases += it.phase },
                onLog = { logs += it },
            )

            assertEquals(1, mirror1Hits.get(), "Should attempt mirror 1 first")
            assertEquals(1, mirror2Hits.get(), "Should fall back to mirror 2")
            assertEquals("models-upconv_7_anime_style_art_rgb", modelDir.fileName.toString())
            assertTrue(installer.isRuntimeInstalled("waifu2x-ncnn", platform = "windows-x86_64"))
            assertEquals("models-cunet", installer.modelDirectory("waifu2x-cunet", platform = "windows-x86_64")?.fileName?.toString())
            assertTrue(RuntimeInstallPhase.PROBING_MIRROR in phases)
            assertTrue(RuntimeInstallPhase.DOWNLOADING in phases)
            assertTrue(RuntimeInstallPhase.VERIFYING in phases)
            assertTrue(RuntimeInstallPhase.EXTRACTING in phases)
            assertTrue(RuntimeInstallPhase.DONE in phases)
            assertTrue(logs.any { it.level == BridgeLogLevel.WARN }, "Should log mirror 1 fallback warning")
            assertTrue(logs.any { it.level == BridgeLogLevel.SUCCESS }, "Should log install success")
        } finally {
            server.stop(0)
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun zeroFrictionInstallAndOfflineImportWorkWithoutSha256WhenByteSizeMatchesAndRejectWrongSize() {
        val tmpDir = Files.createTempDirectory("p2l-zero-friction-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val zip = tmpDir.resolve("realcugan.zip")
            createZip(
                zip,
                mapOf(
                    "realcugan-ncnn-vulkan.exe" to "fake-cugan".encodeToByteArray(),
                    "models-se/up2x-conservative.param" to "se".encodeToByteArray(),
                    "models-pro/up2x-conservative.param" to "pro".encodeToByteArray(),
                    "models-nose/up2x-no-denoise.param" to "nose".encodeToByteArray(),
                ),
            )
            val zipBytes = Files.readAllBytes(zip)

            val wrongZip = tmpDir.resolve("wrong-size.zip")
            createZip(
                wrongZip,
                mapOf(
                    "realcugan-ncnn-vulkan.exe" to "fake-cugan-tampered-extra-bytes".encodeToByteArray(),
                    "models-se/up2x-conservative.param" to "se".encodeToByteArray(),
                ),
            )

            server.createContext("/cugan.zip") { ex ->
                ex.responseHeaders.add("Content-Type", "application/zip")
                ex.sendResponseHeaders(200, zipBytes.size.toLong())
                ex.responseBody.use { it.write(zipBytes) }
            }
            server.start()

            val manifest = RuntimeManifest(
                manifestVersion = 2,
                mirrors = listOf("http://127.0.0.1:${server.address.port}"),
                runtimes = mapOf(
                    "realcugan-ncnn" to RuntimeEntry(
                        version = "20220728",
                        license = "MIT",
                        platforms = mapOf(
                            "windows-x86_64" to PlatformArtifact(
                                urls = listOf("/cugan.zip"),
                                sha256 = "", // Intentionally unpinned; exact bytes must still work & be enforced!
                                bytes = zipBytes.size.toLong(),
                                executable = "realcugan-ncnn-vulkan.exe",
                                includesModelsDir = "models-se",
                            ),
                        ),
                    ),
                ),
                models = listOf(
                    ModelEntry(
                        id = "realcugan-se",
                        displayNameKey = "enhance.model.realcuganSe",
                        runtimeId = "realcugan-ncnn",
                        modelName = "models-se",
                        modelSubdir = "models-se",
                        license = "MIT",
                        bundledInRuntime = true,
                    ),
                    ModelEntry(
                        id = "realcugan-pro",
                        displayNameKey = "enhance.model.realcuganPro",
                        runtimeId = "realcugan-ncnn",
                        modelName = "models-pro",
                        modelSubdir = "models-pro",
                        license = "MIT",
                        bundledInRuntime = true,
                    ),
                    ModelEntry(
                        id = "realcugan-nose",
                        displayNameKey = "enhance.model.realcuganNose",
                        runtimeId = "realcugan-ncnn",
                        modelName = "models-nose",
                        modelSubdir = "models-nose",
                        license = "MIT",
                        bundledInRuntime = true,
                    ),
                ),
            )

            val installer = AssetRuntimeInstaller(installRoot = tmpDir.resolve("runtime1"), manifest = manifest)
            // 1. 1-click download succeeds with empty sha256 when exact byte size matches
            val proDir = installer.installForModel("realcugan-pro", platform = "windows-x86_64")
            assertEquals("models-pro", proDir.fileName.toString())
            assertEquals("models-se", installer.modelDirectory("realcugan-se", platform = "windows-x86_64")?.fileName?.toString())
            assertEquals("models-nose", installer.modelDirectory("realcugan-nose", platform = "windows-x86_64")?.fileName?.toString())

            // 2. Offline ZIP import succeeds without manual SHA-256 when byte size matches
            val installer2 = AssetRuntimeInstaller(installRoot = tmpDir.resolve("runtime2"), manifest = manifest)
            val imported = installer2.importOfflineRuntimeZip("realcugan-ncnn", zip, platform = "windows-x86_64")
            assertTrue(imported.resolve("realcugan-ncnn-vulkan.exe").isRegularFile())

            // 3. Offline ZIP import strictly rejects wrong byte size even when sha256 is empty
            val sizeEx = assertFailsWith<AssetBridgeException> {
                installer2.importOfflineRuntimeZip("realcugan-ncnn", wrongZip, platform = "windows-x86_64")
            }
            assertTrue("size mismatch" in (sizeEx.message ?: ""), "Expected size mismatch error, got: ${sizeEx.message}")
        } finally {
            server.stop(0)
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
                manifestVersion = 2,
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
