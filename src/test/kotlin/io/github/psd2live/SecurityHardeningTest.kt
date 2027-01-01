/** Verifies URL sanitization, release payload validation, plugin path/protocol rejection, and Zip Slip guards. */
package io.github.psd2live

import io.github.psd2live.core.CubismSdkInstaller
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.core.modifier.PluginDevSourceMode
import io.github.psd2live.core.modifier.PluginDevSourceStore
import io.github.psd2live.ui.state.GitHubReleaseChecker
import io.github.psd2live.ui.state.UpdateCheckState
import io.github.psd2live.ui.utils.DesktopUtils
import io.github.psd2live.util.runQuietly
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.prefs.Preferences
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecurityHardeningTest {
	@TempDir lateinit var temp: Path

	@Test fun browserUrlSanitizerAllowsOnlyHttpAndHttps() {
		assertEquals("https://github.com/tsunehimatoi/psd2live", DesktopUtils.sanitizeBrowserUrl("https://github.com/tsunehimatoi/psd2live"))
		assertEquals("http://localhost:8080/docs", DesktopUtils.sanitizeBrowserUrl("http://localhost:8080/docs"))
		assertNull(DesktopUtils.sanitizeBrowserUrl("file:///C:/Windows/System32/calc.exe"))
		assertNull(DesktopUtils.sanitizeBrowserUrl("ms-msdt:/id"))
		assertNull(DesktopUtils.sanitizeBrowserUrl("javascript:alert(1)"))
		assertNull(DesktopUtils.sanitizeBrowserUrl("https://github.com/a\r\nb"))
		assertNull(DesktopUtils.sanitizeBrowserUrl("-a /Applications/Calculator.app"))
	}

	@Test fun releasePayloadRejectsNonGitHubHtmlUrl() {
		val payload = """{"tag_name":"v9.9.9","name":"v9.9.9","html_url":"file:///C:/evil.exe"}"""
		val parsed = GitHubReleaseChecker.parseReleasePayload(payload, "4.1.2")
		assertTrue(parsed is UpdateCheckState.UpdateAvailable)
		assertEquals(DesktopUtils.GITHUB_RELEASES_URL, parsed.releaseUrl)
	}

	@Test fun pluginDevSourceStoreRejectsTraversalSourceIds() {
		val store = PluginDevSourceStore(temp.resolve("dev-sources.json"))
		val dir = Files.createDirectories(temp.resolve("my-plugin"))
		for (bad in listOf("../escape", "a/b", "a\\b", "C:evil", "..")) {
			assertFailsWith<IllegalArgumentException>(bad) {
				store.register(dir, PluginDevSourceMode.MANAGED_BUILD, sourceId = bad)
			}
		}
	}

	@Test fun modifierPluginStoreRejectsRemotePlaintextGitProtocol() {
		val prefs = Preferences.userRoot().node("psd2live-test/sec-${UUID.randomUUID()}")
		try {
			val store = ModifierPluginStore(temp.resolve("plugins"), prefs)
			assertFailsWith<IllegalArgumentException> {
				store.install("git://example.com/repo.git")
			}
			assertFailsWith<IllegalArgumentException> {
				store.install("https://-evil.example.com/repo.git")
			}
		} finally {
			prefs.removeNode()
		}
	}

	@Test fun cubismSdkInstallerBlocksBackslashZipSlipOnLicenses() {
		val zipPath = temp.resolve("evil-sdk.zip")
		val installRoot = temp.resolve("install")
		val libName = "Live2DCubismCore.dll"
		ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
			zip.putNextEntry(ZipEntry("Core/dll/windows/x86_64/$libName"))
			zip.write(byteArrayOf(1, 2, 3, 4))
			zip.closeEntry()
			zip.putNextEntry(ZipEntry("..\\..\\escaped-License.txt"))
			zip.write("evil".toByteArray())
			zip.closeEntry()
		}
		// Install fails during native symbol check (dummy binary), which runs after license extraction.
		runQuietly { CubismSdkInstaller.install(zipPath, installRoot = installRoot, tag = "windows-x86_64", libName = libName) }
		assertFalse(Files.exists(temp.resolve("escaped-License.txt")), "Backslash Zip Slip must not write outside licenses/")
	}
}
