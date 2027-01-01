/** Verifies CLI launcher detection, symlink conflict handling, and macOS GUI file filtering. */
package io.github.psd2live.ui.utils

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliLauncherInstallerTest {
	@TempDir lateinit var temp: Path

	@Test fun returnsNullWhenRunningFromSourceWithoutPackagedLauncher() {
		assertNull(CliLauncherInstaller.detect(osName = "Windows 11", jpackageAppPath = null, userHome = temp.toString(), envPath = ""))
		assertNull(CliLauncherInstaller.detect(osName = "Mac OS X", jpackageAppPath = "", userHome = temp.toString(), envPath = ""))
	}

	@Test fun detectsWindowsCliShimAndPathStatus() {
		val installDir = Files.createDirectories(temp.resolve("PSD2Live"))
		val exe = Files.writeString(installDir.resolve("PSD2Live.exe"), "exe")
		val binDir = Files.createDirectories(installDir.resolve("bin"))
		val shim = Files.writeString(binDir.resolve("p2l.exe"), "exe")

		val notOnPath = CliLauncherInstaller.detect(
			osName = "Windows 11",
			jpackageAppPath = exe.toString(),
			userHome = temp.toString(),
			envPath = "C:\\Windows\\System32",
		)
		assertNotNull(notOnPath)
		assertEquals(CliLauncherInstaller.StatusKind.NOT_INSTALLED, notOnPath.kind)
		assertEquals(shim.toRealPath(), notOnPath.displayPath)
		assertFalse(notOnPath.canManageSymlink)
		assertFalse(notOnPath.userBinOnPath)

		val onPath = CliLauncherInstaller.detect(
			osName = "Windows 11",
			jpackageAppPath = exe.toString(),
			userHome = temp.toString(),
			envPath = "C:\\Windows\\System32${File.pathSeparator}\"${binDir.toString().uppercase()}\\\"",
		)
		assertNotNull(onPath)
		assertEquals(CliLauncherInstaller.StatusKind.INSTALLED_SYSTEM, onPath.kind)
		assertTrue(onPath.userBinOnPath)

		// Legacy bin\psd2live.cmd fallback continues to be detected when p2l.exe is absent.
		Files.delete(shim)
		val legacyShim = Files.writeString(binDir.resolve("psd2live.cmd"), "@echo off\r\n")
		val legacyDetected = CliLauncherInstaller.detect(
			osName = "Windows 11",
			jpackageAppPath = exe.toString(),
			userHome = temp.toString(),
			envPath = binDir.toString(),
		)
		assertNotNull(legacyDetected)
		assertEquals(CliLauncherInstaller.StatusKind.INSTALLED_SYSTEM, legacyDetected.kind)
		assertEquals(legacyShim.toRealPath(), legacyDetected.displayPath)
	}

	@Test fun detectsWindowsCliShimThroughSymlinkedDirectoryWithTrailingBackslash() {
		val realRoot = Files.createDirectories(temp.resolve("real-root"))
		val installDir = Files.createDirectories(realRoot.resolve("PSD2Live"))
		val exe = Files.writeString(installDir.resolve("PSD2Live.exe"), "exe")
		val binDir = Files.createDirectories(installDir.resolve("bin"))
		Files.writeString(binDir.resolve("p2l.exe"), "exe")

		val linkRoot = temp.resolve("symlink-root")
		val created = runCatching { Files.createSymbolicLink(linkRoot, realRoot) }
		if (created.isFailure && System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)) {
			assumeTrue(false, "Symlink creation requires elevated privileges or Developer Mode on Windows: ${created.exceptionOrNull()?.message}")
		}
		assertTrue(created.isSuccess, "Failed to create fixture symlink: ${created.exceptionOrNull()}")

		// Mirrors macOS /var -> /private/var: jpackageAppPath canonicalizes to realRoot while PATH carries the symlinked dir + trailing backslash.
		val symlinkedBin = linkRoot.resolve("PSD2Live").resolve("bin")
		val detected = CliLauncherInstaller.detect(
			osName = "Windows 11",
			jpackageAppPath = exe.toString(),
			userHome = temp.toString(),
			envPath = "\"${symlinkedBin}\\\"",
		)
		assertNotNull(detected)
		assertEquals(CliLauncherInstaller.StatusKind.INSTALLED_SYSTEM, detected.kind)
		assertTrue(detected.userBinOnPath)
	}

	@Test fun detectsConflictWhenRegularFileOccupiesUserCliLink() {
		val home = Files.createDirectories(temp.resolve("home"))
		val app = Files.createDirectories(temp.resolve("PSD2Live.app/Contents/MacOS"))
		val launcher = Files.writeString(app.resolve("PSD2Live"), "bin")
		val userBin = Files.createDirectories(home.resolve(".local/bin"))
		Files.writeString(userBin.resolve("p2l"), "unrelated-tool")

		val detected = CliLauncherInstaller.detect(
			osName = "Mac OS X",
			jpackageAppPath = launcher.toString(),
			userHome = home.toString(),
			envPath = userBin.toString(),
		)
		assertNotNull(detected)
		assertEquals(CliLauncherInstaller.StatusKind.CONFLICT, detected.kind)
		assertFalse(detected.canManageSymlink)
	}

	@Test fun installsAndRemovesUserSymlinkWhenSupportedByPlatform() {
		val home = Files.createDirectories(temp.resolve("unix-home"))
		val app = Files.createDirectories(temp.resolve("PSD2Live.app/Contents/MacOS"))
		val launcher = Files.writeString(app.resolve("PSD2Live"), "bin")
		val userBin = home.resolve(".local/bin")

		val initial = CliLauncherInstaller.detect(
			osName = "Mac OS X",
			jpackageAppPath = launcher.toString(),
			userHome = home.toString(),
			envPath = "/usr/bin",
		)
		assertNotNull(initial)
		assertEquals(CliLauncherInstaller.StatusKind.NOT_INSTALLED, initial.kind)
		assertTrue(initial.canManageSymlink)
		assertFalse(initial.userBinOnPath)

		val installedResult = CliLauncherInstaller.installUserSymlink(initial)
		// Unprivileged Windows without Developer Mode may forbid creating symlinks; report as JUnit skip instead of silent pass.
		if (installedResult.isFailure && System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)) {
			assumeTrue(false, "Symlink creation requires elevated privileges or Developer Mode on Windows: ${installedResult.exceptionOrNull()?.message}")
		}
		assertTrue(installedResult.isSuccess, "Symlink install failed: ${installedResult.exceptionOrNull()}")
		val installed = CliLauncherInstaller.detect(
			osName = "Mac OS X",
			jpackageAppPath = launcher.toString(),
			userHome = home.toString(),
			envPath = userBin.toString(),
		)
		assertNotNull(installed)
		assertEquals(CliLauncherInstaller.StatusKind.INSTALLED_USER, installed.kind)
		assertTrue(installed.userBinOnPath)

		assertTrue(CliLauncherInstaller.removeUserSymlink(installed).getOrThrow())
		assertFalse(Files.exists(userBin.resolve("p2l")))
	}

	@Test fun detectsConflictWhenUnrelatedSymlinkOccupiesUserCliLink() {
		val home = Files.createDirectories(temp.resolve("symlink-conflict-home"))
		val app = Files.createDirectories(temp.resolve("ConflictTest/PSD2Live.app/Contents/MacOS"))
		val launcher = Files.writeString(app.resolve("PSD2Live"), "bin")
		val scripts = Files.createDirectories(home.resolve("scripts"))
		val unrelatedTool = Files.writeString(scripts.resolve("psd2live"), "#!/bin/sh\necho custom\n")
		val userBin = Files.createDirectories(home.resolve(".local/bin"))
		val userLink = userBin.resolve("p2l")
		val created = runCatching { Files.createSymbolicLink(userLink, unrelatedTool) }
		if (created.isFailure && System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)) {
			assumeTrue(false, "Symlink creation requires elevated privileges or Developer Mode on Windows: ${created.exceptionOrNull()?.message}")
		}
		assertTrue(created.isSuccess, "Failed to create fixture symlink: ${created.exceptionOrNull()}")

		val detected = CliLauncherInstaller.detect(
			osName = "Mac OS X",
			jpackageAppPath = launcher.toString(),
			userHome = home.toString(),
			envPath = userBin.toString(),
		)
		assertNotNull(detected)
		assertEquals(CliLauncherInstaller.StatusKind.CONFLICT, detected.kind)
		assertFalse(detected.canManageSymlink)
		// Even with a forged manageable state, install/remove must refuse to touch the unrelated symlink.
		assertTrue(CliLauncherInstaller.installUserSymlink(detected.copy(canManageSymlink = true)).isFailure)
		assertTrue(CliLauncherInstaller.removeUserSymlink(detected).isFailure)
		assertTrue(Files.isSymbolicLink(userLink))
	}

	@Test fun detectsUserInstallAndPreventsSelfLoopWhenLaunchedViaSymlink() {
		val home = Files.createDirectories(temp.resolve("symlink-launch-home"))
		val app = Files.createDirectories(temp.resolve("SymlinkLaunch/PSD2Live.app/Contents/MacOS"))
		val launcher = Files.writeString(app.resolve("PSD2Live"), "bin")
		val userBin = Files.createDirectories(home.resolve(".local/bin"))
		val userLink = userBin.resolve("p2l")
		val created = runCatching { Files.createSymbolicLink(userLink, launcher) }
		if (created.isFailure && System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)) {
			assumeTrue(false, "Symlink creation requires elevated privileges or Developer Mode on Windows: ${created.exceptionOrNull()?.message}")
		}
		assertTrue(created.isSuccess, "Failed to create fixture symlink: ${created.exceptionOrNull()}")

		// Simulate macOS launching via ~/.local/bin/psd2live without realpath resolution.
		val detected = CliLauncherInstaller.detect(
			osName = "Mac OS X",
			jpackageAppPath = userLink.toString(),
			userHome = home.toString(),
			envPath = "/usr/bin",
		)
		assertNotNull(detected)
		assertEquals(CliLauncherInstaller.StatusKind.INSTALLED_USER, detected.kind)
		assertEquals(launcher.toRealPath(), detected.executableTarget)
		assertTrue(detected.canManageSymlink)

		// Direct self-referential symlink install must always be rejected.
		val selfLoopState = CliLauncherInstaller.State(
			kind = CliLauncherInstaller.StatusKind.NOT_INSTALLED,
			displayPath = userLink,
			openDirectory = userBin,
			executableTarget = userLink,
			canManageSymlink = true,
			userBinOnPath = false,
		)
		// If executableTarget resolves to launcher, it points to launcher (not self); test a nonexistent self-path too.
		val brokenSelf = userBin.resolve("self-only")
		val directSelfState = selfLoopState.copy(displayPath = brokenSelf, executableTarget = brokenSelf)
		assertTrue(CliLauncherInstaller.installUserSymlink(directSelfState).isFailure)
	}

	@Test fun macShellGuiFilesAcceptsPsd2LiveAndP2lProjectFilesAndRejectsCliSubcommands() {
		val p2l = Files.writeString(temp.resolve("character.p2l"), "future")
		val psd2live = Files.writeString(temp.resolve("model.psd2live"), "current")
		val txt = Files.writeString(temp.resolve("readme.txt"), "text")

		val accepted = MacShell.guiFiles(listOf(p2l.toString(), psd2live.toString()))
		assertEquals(
			listOf(p2l.toAbsolutePath().normalize().toString(), psd2live.toAbsolutePath().normalize().toString()),
			accepted,
		)
		assertNull(MacShell.guiFiles(listOf(txt.toString())))
		for (sub in listOf("mcp", "companion", "server", "call", "help", "export", "targets", "animation", "cubism")) {
			assertNull(MacShell.guiFiles(listOf(sub)), "CLI subcommand '$sub' must not launch GUI")
		}
	}
}
