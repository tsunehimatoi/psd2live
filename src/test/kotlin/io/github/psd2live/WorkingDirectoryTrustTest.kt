/** Integration tests ensuring untrusted libraries, programs, and scripts in the working directory are never loaded or run. */
package io.github.psd2live

import io.github.psd2live.core.CubismSdkInstaller
import io.github.psd2live.core.CubismSdkPreviewSession
import io.github.psd2live.core.modifier.PluginDevContracts
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.util.SourceCheckout
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Opening a project by double-click makes its folder the working directory, so a library, program or script that came
 * with someone else's project must not be picked up from there.
 */
@Tag("integration")
class WorkingDirectoryTrustTest {
	@TempDir lateinit var temp: Path

	@Test fun nothingInTheWorkingDirectoryIsLoadedOrRun() {
		for (entryPoint in listOf("io.github.psd2live.HeadlessMainKt", "io.github.psd2live.MainKt")) {
			assertEquals(emptyList(), probe(entryPoint), entryPoint)
		}
	}

	@Test fun theCheckoutNamedByTheBuildIsSearched() {
		assertEquals(listOf("Cubism SDK", "Cubism renderer", "Gradle wrapper"),
			probe("io.github.psd2live.HeadlessMainKt", "-D${SourceCheckout.PROPERTY}=${plantedFolder()}"))
	}

	/** What [WorkingDirectoryProbe] finds when [entryPoint] has started in the planted folder. */
	private fun probe(entryPoint: String, vararg jvmArguments: String): List<String> {
		val home = Files.createDirectories(temp.resolve("home"))
		val arguments = listOf(
			"-XX:TieredStopAtLevel=1",
			"-XX:+UseCompactObjectHeaders",
			"-Xms32m",
			"-Xmx256m",
			"--enable-native-access=ALL-UNNAMED",
			"-Duser.home=$home",
			"-Djava.library.path=.",
			"-Djava.util.prefs.PreferencesFactory=io.github.psd2live.testing.MemoryPreferencesFactory",
			*jvmArguments,
			"-cp",
			System.getProperty("java.class.path"),
			WorkingDirectoryProbe::class.java.name,
			entryPoint,
		)
		val argumentFile = Files.write(temp.resolve("probe.args"), arguments.map { "\"" + it.replace("\\", "\\\\") + "\"" })
		val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
		val process = ProcessBuilder(java, "@$argumentFile").directory(plantedFolder().toFile()).redirectErrorStream(true).apply {
			environment().keys.removeIf { name ->
				listOf("PSD2LIVE_", "CUBISM_", "LIVE2D_", "GRADLE_", "NoDefaultCurrentDirectoryInExePath").any { name.startsWith(it, ignoreCase = true) }
			}
			environment()["PATH"] = home.toString()
		}.start()
		val output = process.inputStream.bufferedReader().readLines()
		check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output.joinToString("\n") }
		return output.filter { it.startsWith(WorkingDirectoryProbe.FOUND) }.map { it.removePrefix(WorkingDirectoryProbe.FOUND) }
	}

	private fun plantedFolder(): Path {
		val folder = temp.resolve("project")
		if (Files.exists(folder)) return folder
		for (path in listOf(System.mapLibraryName("p2l_runtime"), ".cubism-sdk/${CubismSdkInstaller.expectedLibraryFileName()}",
			"cubism/${WorkingDirectoryProbe.RENDERER}", "src/main/resources/cubism/${WorkingDirectoryProbe.RENDERER}", "gradlew", "gradlew.bat")) {
			val file = folder.resolve(path)
			Files.createDirectories(file.parent)
			Files.write(file, byteArrayOf(0))
		}
		if (System.getProperty("os.name").startsWith("Windows")) {
			val system32 = Path.of(System.getenv("SystemRoot"), "System32")
			Files.copy(system32.resolve("whoami.exe"), folder.resolve("${WorkingDirectoryProbe.PROGRAM}.exe"))
			Files.copy(system32.resolve("version.dll"), folder.resolve("${WorkingDirectoryProbe.LIBRARY}.dll"))
		}
		return folder
	}
}

/** Runs in the planted folder: starts the app through its real entry point, then looks for everything planted there. */
internal object WorkingDirectoryProbe {
	const val FOUND = "found: "
	const val RENDERER_PLATFORM = "windows-x86_64"
	const val RENDERER_FILE = "live2d_renderer.dll"
	const val RENDERER = "$RENDERER_PLATFORM/$RENDERER_FILE"
	const val PROGRAM = "psd2live-planted-program"
	const val LIBRARY = "psd2live-planted-library"

	@JvmStatic fun main(arguments: Array<String>) {
		Class.forName(arguments.single()).getMethod("main", Array<String>::class.java).invoke(null, arrayOf("--help"))
		fun report(what: String, found: Any?) { if (found != null) println(FOUND + what) }
		report("PSD2Live runtime", P2lRuntime.locate())
		report("Cubism SDK", CubismSdkInstaller.discoverInstalledLibrary(CubismSdkInstaller.platformTag(), CubismSdkInstaller.expectedLibraryFileName()))
		report("Cubism renderer", CubismSdkPreviewSession.deployedRendererFile(RENDERER_PLATFORM, RENDERER_FILE))
		report("Gradle wrapper", PluginDevContracts.resolveGradleCommand().first.firstOrNull())
		report("program", runCatching { ProcessBuilder(PROGRAM).start() }.getOrNull())
		if (System.getProperty("os.name").startsWith("Windows")) {
			val plantedDll = runCatching { Arena.ofConfined().use { arena -> SymbolLookup.libraryLookup(LIBRARY, arena) } }.getOrNull()
			report("DLL", plantedDll)
			if (System.getenv("NoDefaultCurrentDirectoryInExePath") == null) {
				println(FOUND + "missing NoDefaultCurrentDirectoryInExePath in JVM env")
			}
			// Ensure AWT / JDK sibling DLL resolution still works after DLL search hardening.
			if (arguments.single() == "io.github.psd2live.MainKt") {
				val awtError = runCatching { java.awt.Toolkit.getDefaultToolkit() }.exceptionOrNull()
				if (awtError != null) {
					println(FOUND + "awt init failed: ${awtError.javaClass.simpleName}: ${awtError.message}")
				}
			}
		}
	}
}
