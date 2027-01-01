/**
 * Verifies FFmpeg download source pinning, mirror expansion, version/encoder parsing,
 * archive entry selection, discovery precedence, local install/HTTP verification, and CLI usage.
 */
package io.github.psd2live.core

import com.sun.net.httpserver.HttpServer
import io.github.psd2live.FfmpegCli
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FfmpegInstallerTest {

	@Test
	fun defaultDownloadSourcesCoverAllReleasePlatformsAndPinSha256AndBytes() {
		val shaRegex = Regex("^[0-9a-f]{64}$")
		for (tag in listOf("windows-x64", "windows-arm64", "linux-x64", "linux-arm64", "macos-arm64", "macos-x64")) {
			val sources = FfmpegInstaller.defaultDownloadSources(tag)
			assertTrue(sources.isNotEmpty(), "Expected download sources for $tag")
			assertTrue(FfmpegInstaller.supportsAutoDownload(tag), "Expected auto download support for $tag")
			for (source in sources) {
				assertTrue(source.url.startsWith("https://"), "HTTPS required for built-in FFmpeg source on $tag: ${source.url}")
				assertFalse("evermeet.cx" in source.url, "Retired evermeet.cx endpoint must not be used on $tag")
				assertFalse("/latest/" in source.url, "Mutable /latest/ URL must not be used for pinned FFmpeg source on $tag: ${source.url}")
				val sha = assertNotNull(source.sha256, "SHA-256 must be pinned for $tag (${source.url})")
				assertTrue(shaRegex.matches(sha), "Expected lowercase 64-char hex SHA-256 for $tag (${source.url}), got: $sha")
				assertTrue(source.bytes > 0L, "Exact byte size must be pinned for $tag (${source.url})")
				assertTrue(source.archiveExtension.isNotBlank(), "Archive extension must be set for $tag (${source.url})")
			}
		}
	}

	@Test
	fun expandCandidateSourcesAppliesGithubMirrorsOnlyWhenSha256IsPinned() {
		val pinnedGh = FfmpegInstaller.DownloadSource(
			url = "https://github.com/GyanD/codexffmpeg/releases/download/9.1/ffmpeg-9.1-essentials_build.zip",
			sha256 = "b9bbbb3acece000cbeec994f856649354e52c773807841e78908374b24d658fd",
			bytes = 119_467_219L,
			archiveExtension = ".zip",
		)
		val unpinnedGh = FfmpegInstaller.DownloadSource(
			url = "https://github.com/example/ffmpeg/releases/download/v1/ffmpeg.zip",
			sha256 = null,
			archiveExtension = ".zip",
		)
		val nonGh = FfmpegInstaller.DownloadSource(
			url = "https://ffmpeg.martin-riedl.de/download/macos/arm64/1795207104_9.1/ffmpeg.zip",
			sha256 = "1f66e9a690a7f1c9e60b012379f8869c11818d1797f45b21dbb2f2564ba61ae1",
			bytes = 28_623_086L,
			archiveExtension = ".zip",
		)
		val expanded = FfmpegInstaller.expandCandidateSources(
			listOf(pinnedGh, unpinnedGh, nonGh),
			customMirrorPrefix = "https://mirror.example/https://github.com",
		)
		assertEquals(
			"https://mirror.example/https://github.com/GyanD/codexffmpeg/releases/download/9.1/ffmpeg-9.1-essentials_build.zip",
			expanded.first().second,
		)
		assertTrue(expanded.any { it.second == pinnedGh.url && it.first.sha256 == pinnedGh.sha256 })
		assertTrue(expanded.any { it.second.startsWith("https://ghfast.top/https://github.com/") && it.first.sha256 == pinnedGh.sha256 })
		// Unpinned GitHub URL must NEVER expand to third-party mirrors
		assertEquals(listOf(unpinnedGh.url), expanded.filter { it.first == unpinnedGh }.map { it.second })
		assertEquals(1, expanded.count { it.second == nonGh.url })
	}

	@Test
	fun parsesVersionLinesAndMissingEncoders() {
		assertEquals(
			"9.1",
			FfmpegInstaller.parseVersionLine("ffmpeg version 9.1-essentials_build-www.gyan.dev Copyright (c) 2000-2026"),
		)
		assertEquals(
			"9.1",
			FfmpegInstaller.parseVersionLine("ffmpeg version n9.1-7-gb19b76de55-20261130 Copyright (c) 2000-2026 the FFmpeg developers"),
		)
		assertEquals(
			"7.1.1",
			FfmpegInstaller.parseVersionLine("ffmpeg version 7.1.1 Copyright (c) 2000-2025 the FFmpeg developers"),
		)
		assertEquals(
			"N-119000-g123456",
			FfmpegInstaller.parseVersionLine("ffmpeg version N-119000-g123456 Copyright (c) 2000-2026"),
		)
		assertNull(FfmpegInstaller.parseVersionLine("not ffmpeg at all"))

		val fullEncoders = """
			 V....D libx264              libx264 H.264 / AVC
			 V....D libvpx-vp9           libvpx VP9
			 V....D prores_ks            Apple ProRes
			 V....D apng                 APNG image
			 V....D libwebp_anim         libwebp WebP image
		""".trimIndent()
		assertEquals(emptyList(), FfmpegInstaller.parseMissingEncoders(fullEncoders))

		val partialEncoders = " V....D libx264\n V....D apng\n"
		assertEquals(listOf("libvpx-vp9", "prores_ks", "libwebp_anim"), FfmpegInstaller.parseMissingEncoders(partialEncoders))
	}

	@Test
	fun selectBestEntryPrefersBinAndRejectsTraversal() {
		val entries = listOf(
			"../ffmpeg.exe",
			"ffmpeg-9.0.2-essentials_build/README.txt",
			"ffmpeg-9.0.2-essentials_build/extras/arm64/ffmpeg.exe",
			"ffmpeg-9.0.2-essentials_build/bin/ffmpeg.exe",
		)
		assertEquals(
			"ffmpeg-9.0.2-essentials_build/bin/ffmpeg.exe",
			FfmpegInstaller.selectBestEntry(entries, "windows-x64", "ffmpeg.exe"),
		)
		assertNull(FfmpegInstaller.selectBestEntry(listOf("../ffmpeg.exe", "nested/../bin/ffmpeg.exe"), "windows-x64", "ffmpeg.exe"))
	}

	@Test
	fun discoverExecutableFindsPathAndRespectsPriorityOrder() {
		val temp = Files.createTempDirectory("psd2live-ffmpeg-discover-")
		try {
			val home = temp.resolve("home")
			val installRoot = FfmpegInstaller.userInstallRoot(home)
			val pathDir = temp.resolve("path dir with spaces")
			val envDir = temp.resolve("env-ffmpeg")
			Files.createDirectories(pathDir)
			Files.createDirectories(envDir.resolve("bin"))

			val pathExe = Files.write(pathDir.resolve("ffmpeg.exe"), "path-ffmpeg".encodeToByteArray())
			val envExe = Files.write(envDir.resolve("bin").resolve("ffmpeg.exe"), "env-ffmpeg".encodeToByteArray())

			// 1. Discovers PATH entry even when quoted (common on Windows)
			val quotedPath = "\"${pathDir.toAbsolutePath()}\";${temp.resolve("nonexistent")}"
			val fromPath = FfmpegInstaller.discoverExecutable(
				tag = "windows-x64",
				exeName = "ffmpeg.exe",
				installRoot = installRoot,
				envPath = quotedPath,
				propertyOverride = null,
				p2lEnvOverride = null,
				legacyEnvOverride = null,
				osName = "Windows 11",
				pathSeparator = ";",
			)
			assertEquals(pathExe.toAbsolutePath().normalize() to "path", fromPath)

			// 2. User-installed binary takes precedence over PATH
			val userDir = installRoot.resolve("windows-x64")
			Files.createDirectories(userDir)
			val userExe = Files.write(userDir.resolve("ffmpeg.exe"), "user-ffmpeg".encodeToByteArray())
			val fromUser = FfmpegInstaller.discoverExecutable(
				tag = "windows-x64",
				exeName = "ffmpeg.exe",
				installRoot = installRoot,
				envPath = quotedPath,
				propertyOverride = null,
				p2lEnvOverride = null,
				legacyEnvOverride = null,
				osName = "Windows 11",
				pathSeparator = ";",
			)
			assertEquals(userExe.toAbsolutePath().normalize() to "user", fromUser)

			// 3. Explicit P2L_FFMPEG directory takes precedence over user install
			val fromEnv = FfmpegInstaller.discoverExecutable(
				tag = "windows-x64",
				exeName = "ffmpeg.exe",
				installRoot = installRoot,
				envPath = quotedPath,
				propertyOverride = null,
				p2lEnvOverride = envDir.toString(),
				legacyEnvOverride = null,
				osName = "Windows 11",
				pathSeparator = ";",
			)
			assertEquals(envExe.toAbsolutePath().normalize() to "env", fromEnv)
		} finally {
			deleteTree(temp)
		}
	}

	@Test
	fun installFromZipDirectoryAndRemovePreservesLicenses() {
		val temp = Files.createTempDirectory("psd2live-ffmpeg-install-")
		try {
			val home = temp.resolve("home")
			val installRoot = FfmpegInstaller.userInstallRoot(home)
			val zipFile = temp.resolve("ffmpeg-9.1-essentials_build.zip")
			val zipBytes = buildMockFfmpegZip("ffmpeg.exe")
			val zipSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(zipBytes))
			Files.write(zipFile, zipBytes)

			assertFailsWith<IllegalStateException> {
				FfmpegInstaller.install(
					source = zipFile,
					installRoot = installRoot,
					tag = "windows-x64",
					exeName = "ffmpeg.exe",
					verifyBinary = false,
					expectedSha256 = "f".repeat(64),
				)
			}

			val installed = FfmpegInstaller.install(
				source = zipFile,
				installRoot = installRoot,
				tag = "windows-x64",
				exeName = "ffmpeg.exe",
				verifyBinary = false,
				expectedSha256 = zipSha,
			)
			assertTrue(installed.installed)
			assertTrue(installed.userInstalled)
			assertEquals("user", installed.sourceKind)
			val installedPath = assertNotNull(installed.executablePath)
			assertTrue(Files.isRegularFile(installedPath))
			assertTrue(Files.isRegularFile(installRoot.resolve("licenses").resolve("LICENSE")))
			assertTrue(Files.isRegularFile(installRoot.resolve("licenses").resolve("README.txt")))

			// Installing from an extracted directory also works
			val extracted = temp.resolve("extracted")
			Files.createDirectories(extracted.resolve("bin"))
			Files.write(extracted.resolve("bin").resolve("ffmpeg.exe"), "dir-ffmpeg".encodeToByteArray())
			val reinstalled = FfmpegInstaller.install(
				source = extracted,
				installRoot = installRoot,
				tag = "windows-x64",
				exeName = "ffmpeg.exe",
				verifyBinary = false,
			)
			assertEquals("dir-ffmpeg", Files.readString(assertNotNull(reinstalled.executablePath)))

			// Remove deletes user installation cleanly
			FfmpegInstaller.remove(installRoot)
			assertFalse(Files.exists(installRoot))
		} finally {
			deleteTree(temp)
		}
	}

	@Test
	fun downloadAndInstallOverLocalHttpServerVerifiesSha256() {
		val temp = Files.createTempDirectory("psd2live-ffmpeg-http-")
		val zipBytes = buildMockFfmpegZip("ffmpeg.exe")
		val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(zipBytes))
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/ffmpeg-test.zip") { exchange ->
			exchange.responseHeaders.add("Content-Type", "application/zip")
			exchange.sendResponseHeaders(200, zipBytes.size.toLong())
			exchange.responseBody.use { it.write(zipBytes) }
		}
		server.start()
		try {
			val url = "http://127.0.0.1:${server.address.port}/ffmpeg-test.zip"
			val installRoot = FfmpegInstaller.userInstallRoot(temp.resolve("home"))

			// Malformed SHA-256 must fail fast with IllegalArgumentException
			assertFailsWith<IllegalArgumentException> {
				FfmpegInstaller.downloadAndInstall(
					installRoot = installRoot,
					tag = "windows-x64",
					exeName = "ffmpeg.exe",
					customUrl = url,
					expectedSha256 = "not-a-sha256",
					verifyBinary = false,
					publishState = false,
				)
			}

			// expectedSha256 without customUrl must be rejected
			assertFailsWith<IllegalArgumentException> {
				FfmpegInstaller.downloadAndInstall(
					installRoot = installRoot,
					tag = "windows-x64",
					exeName = "ffmpeg.exe",
					customUrl = null,
					expectedSha256 = sha256,
					verifyBinary = false,
					publishState = false,
				)
			}

			// Wrong SHA-256 must fail and leave nothing installed
			assertFailsWith<IllegalStateException> {
				FfmpegInstaller.downloadAndInstall(
					installRoot = installRoot,
					tag = "windows-x64",
					exeName = "ffmpeg.exe",
					customUrl = url,
					expectedSha256 = "0".repeat(64),
					verifyBinary = false,
					publishState = false,
				)
			}
			assertFalse(Files.exists(installRoot.resolve("windows-x64").resolve("ffmpeg.exe")))

			// Wrong expected byte size must fail fast and leave nothing installed
			assertFailsWith<IllegalStateException> {
				FfmpegInstaller.downloadAndInstall(
					installRoot = installRoot,
					tag = "windows-x64",
					exeName = "ffmpeg.exe",
					customUrl = url,
					expectedSha256 = sha256,
					expectedBytes = zipBytes.size.toLong() + 1L,
					verifyBinary = false,
					publishState = false,
				)
			}
			assertFalse(Files.exists(installRoot.resolve("windows-x64").resolve("ffmpeg.exe")))

			// Matching SHA-256 and exact byte size succeeds and reports phases
			val phases = mutableListOf<FfmpegInstaller.DownloadPhase>()
			val status = FfmpegInstaller.downloadAndInstall(
				installRoot = installRoot,
				tag = "windows-x64",
				exeName = "ffmpeg.exe",
				customUrl = url,
				expectedSha256 = sha256,
				expectedBytes = zipBytes.size.toLong(),
				verifyBinary = false,
				publishState = false,
				onProgress = { phases += it.phase },
			)
			assertTrue(status.installed)
			assertTrue(status.userInstalled)
			assertTrue(Files.isRegularFile(assertNotNull(status.executablePath)))
			assertTrue(FfmpegInstaller.DownloadPhase.CONNECTING in phases)
			assertTrue(FfmpegInstaller.DownloadPhase.VERIFYING in phases)
			assertTrue(FfmpegInstaller.DownloadPhase.EXTRACTING in phases)
			assertEquals(FfmpegInstaller.DownloadPhase.DONE, phases.last())
		} finally {
			server.stop(0)
			deleteTree(temp)
		}
	}

	@Test
	fun ffmpegCliValidatesUsage() {
		assertEquals(0, FfmpegCli.run(listOf("ffmpeg", "--help")))
		assertEquals(2, FfmpegCli.run(listOf("ffmpeg", "unknown")))
		assertEquals(2, FfmpegCli.run(listOf("ffmpeg", "install")))
		assertEquals(2, FfmpegCli.run(listOf("ffmpeg", "install", "--sha256")))
		assertEquals(2, FfmpegCli.run(listOf("ffmpeg", "install", "--sha256", "a".repeat(64))))
		assertEquals(2, FfmpegCli.run(listOf("ffmpeg", "download", "--bogus")))
		assertEquals(2, FfmpegCli.run(listOf("ffmpeg", "download", "--sha256")))
		assertEquals(2, FfmpegCli.run(listOf("ffmpeg", "download", "--sha256", "a".repeat(64))))
	}

	private fun buildMockFfmpegZip(exeName: String): ByteArray {
		val out = ByteArrayOutputStream()
		ZipOutputStream(out).use { zos ->
			fun entry(name: String, text: String) {
				zos.putNextEntry(ZipEntry(name))
				zos.write(text.encodeToByteArray())
				zos.closeEntry()
			}
			entry("ffmpeg-9.0.2-essentials_build/LICENSE", "GNU GPL v3")
			entry("ffmpeg-9.0.2-essentials_build/README.txt", "FFmpeg test build")
			entry("ffmpeg-9.0.2-essentials_build/bin/$exeName", "mock-ffmpeg-binary")
		}
		return out.toByteArray()
	}

	private fun deleteTree(root: Path) {
		if (!Files.exists(root)) return
		Files.walk(root).use { stream ->
			stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
		}
	}
}
