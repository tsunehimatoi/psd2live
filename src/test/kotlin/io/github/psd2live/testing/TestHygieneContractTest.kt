/**
 * Contract tests enforcing repository test hygiene, Gradle Configuration Cache safety,
 * EDT synchronization, LF line endings, and worker isolation.
 */
package io.github.psd2live.testing

import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Architectural & hygiene guardrails for tests and Gradle build scripts.
 *
 * Prevents regressions of systemic CI failure patterns:
 * - Gradle Configuration Cache script-object captures inside task action closures
 * - Off-EDT Compose `Snapshot.sendApplyNotifications()` races against `GlobalSnapshotManager`
 * - Unrestored global `AppSettings` mutations leaking across tests in the same fork
 * - Silent `if (...os.name...) return` skips masking real coverage gaps
 * - Unbounded growth of `Thread.sleep(...)` polling loops in tests
 * - Shared mutable worker directories across parallel Gradle test forks
 */
class TestHygieneContractTest {
	companion object {
		private val testFiles: List<Path> by lazy {
			SourceScanCache.testProductKotlinFiles.filter {
				!rel(it).startsWith("tools/") && rel(it) != "testing/TestHygieneContractTest.kt"
			}
		}

		private val strippedByFile: Map<Path, String>
			get() = SourceScanCache.strippedByTestProductFile

		private fun rel(path: Path): String = SourceScanCache.testProductRelativePath(path)
	}

	@Test fun buildGradleTaskClosuresDoNotCaptureScriptProperties() {
		val gradleFiles = listOf("build.gradle.kts", "modules/app-core/build.gradle.kts")
			.map { it to SourceScanCache.repoRoot.resolve(it) }
			.filter { Files.isRegularFile(it.second) }
		val offenders = ArrayList<String>()
		val forbiddenCapture = Regex("""\b(hostOs|hostArm|windowsLauncherExe)\b""")
		val closureStart = Regex("""\b(onlyIf|doFirst|doLast)\s*\{""")
		for ((label, gradleFile) in gradleFiles) {
			val lines = gradleFile.readText().lines()
			var inClosure = false
			var depth = 0
			for ((index, raw) in lines.withIndex()) {
				val line = raw.substringBefore("//")
				if (!inClosure && closureStart.containsMatchIn(line)) {
					inClosure = true
					depth = 0
				}
				if (inClosure) {
					if (forbiddenCapture.containsMatchIn(line)) {
						offenders += "$label:${index + 1}: ${raw.trim()}"
					}
					for (ch in line) {
						if (ch == '{') depth++
						else if (ch == '}') depth--
					}
					if (depth <= 0) inClosure = false
				}
			}
		}
		assertEquals(
			emptyList(),
			offenders,
			"Copy script-level properties (hostOs, hostArm, windowsLauncherExe) into local task vals before onlyIf/doFirst/doLast to preserve Gradle Configuration Cache",
		)
	}

	@Test fun composeSnapshotNotificationTestsSynchronizeWithEdt() {
		val edtMarkers = Regex("""\b(onEdt|Dispatchers\.Main|SwingUtilities\.invokeAndWait)\b""")
		val offenders = testFiles.filter { file ->
			val text = strippedByFile.getValue(file)
			text.contains("sendApplyNotifications") && !edtMarkers.containsMatchIn(text)
		}.map(::rel)
		assertEquals(
			emptyList(),
			offenders,
			"Tests calling Snapshot.sendApplyNotifications() must synchronize on AWT EDT (onEdt / Dispatchers.Main) to avoid racing with Compose GlobalSnapshotManager",
		)
	}

	@Test fun appSettingsMutationsAlwaysRestoreInFinally() {
		val mutation = Regex("""\bAppSettings\.(?:set[A-Z]\w*\s*\(|\w+\s*=(?!=))""")
		val offenders = testFiles.filter { file ->
			val text = strippedByFile.getValue(file)
			text.contains("AppSettings.") && mutation.containsMatchIn(text) && !Regex("""\bfinally\s*\{""").containsMatchIn(text)
		}.map(::rel)
		assertEquals(
			emptyList(),
			offenders,
			"Tests mutating global AppSettings must restore previous values in a finally block",
		)
	}

	@Test fun testsUseAssumptionsInsteadOfSilentOsReturns() {
		val silentOsSkip = Regex("""if\s*\([^\n]*os\.name[^\n]*\)\s*\{\s*return\b""")
		val offenders = testFiles.filter { file ->
			val text = strippedByFile.getValue(file)
			text.contains("os.name") && silentOsSkip.containsMatchIn(text)
		}.map(::rel)
		assertEquals(
			emptyList(),
			offenders,
			"Use org.junit.jupiter.api.Assumptions.assumeTrue/assumeFalse instead of silent early return on OS checks",
		)
	}

	@Test fun testsDoNotUseThreadSleep() {
		val sleepCall = Regex("""\bThread\.sleep\s*\(""")
		val offenders = testFiles.filter { file ->
			val text = strippedByFile.getValue(file)
			text.contains("Thread.sleep") && sleepCall.containsMatchIn(text)
		}.map(::rel)
		assertEquals(
			emptyList(),
			offenders,
			"Do not use Thread.sleep() in tests; use deterministic synchronization (Semaphore, ReferenceQueue, CountDownLatch) or awaitState()",
		)
	}

	@Test fun scenarioTestsCarryIntegrationTag() {
		val integrationTag = Regex("""@(?:org\.junit\.jupiter\.api\.)?Tag\s*\(\s*"integration"\s*\)""")
		val offenders = testFiles.filter { file ->
			val r = rel(file)
			val text = strippedByFile.getValue(file)
			r.startsWith("scenario/") && text.contains("@Test") && !integrationTag.containsMatchIn(text)
		}.map(::rel)
		assertEquals(
			emptyList(),
			offenders,
			"Every scenario test class must carry @org.junit.jupiter.api.Tag(\"integration\") so unitTest stays fast and cleanly partitioned",
		)
	}

	@Test fun workerIsolationListenerIsolatesSharedMutableDirectories() {
		for (prop in listOf("psd2live.devArtifacts.dir", "psd2live.worker.aotCacheDir")) {
			val value = System.getProperty(prop) ?: continue
			val leaf = Path.of(value).fileName?.toString().orEmpty()
			assertTrue(
				leaf.startsWith("worker-"),
				"Expected $prop to be isolated per test worker JVM (worker-*), got: $value",
			)
		}
	}

	@Test fun kotlinSourceFilesUseLfLineEndings() {
		val repoRoot = Path.of(".").toAbsolutePath().normalize()
		val skippedDirs = setOf(".git", ".gradle", "build", ".idea", "out", "node_modules", "target", "local", "log_md")
		val offenders = ArrayList<String>()
		Files.walkFileTree(
			repoRoot,
			object : SimpleFileVisitor<Path>() {
				override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
					val name = dir.fileName?.toString()
					if (dir != repoRoot && name in skippedDirs) {
						return FileVisitResult.SKIP_SUBTREE
					}
					return FileVisitResult.CONTINUE
				}

				override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
					if (file.extension == "kt") {
						val bytes = Files.readAllBytes(file)
						for (b in bytes) {
							if (b == '\r'.code.toByte()) {
								offenders += repoRoot.relativize(file).toString().replace('\\', '/')
								break
							}
						}
					}
					return FileVisitResult.CONTINUE
				}
			},
		)
		offenders.sort()
		assertEquals(
			emptyList(),
			offenders,
			"All repository Kotlin source files (root and subprojects) must use LF line endings (no CR / CRLF)",
		)
	}

	@Test fun testsDoNotUsePlatformSpecificGlBindingWithoutOsGuard() {
		val wglUse = Regex("""\bGlBinding\.Wgl\b""")
		val glxUse = Regex("""\bGlBinding\.Glx\b""")
		val osGuard = Regex("""\bassumeTrue\s*\([^\n]*os\.name""")
		val offenders = ArrayList<String>()
		for (file in testFiles) {
			val text = strippedByFile.getValue(file)
			if (!text.contains("GlBinding.")) continue
			if ((wglUse.containsMatchIn(text) || glxUse.containsMatchIn(text)) && !osGuard.containsMatchIn(text)) {
				offenders += rel(file)
			}
		}
		assertEquals(
			emptyList(),
			offenders,
			"Cross-platform tests must use GlBinding.Glfw (or guard GlBinding.Wgl/Glx with Assumptions.assumeTrue on os.name) to avoid UnsatisfiedLinkError on Linux/macOS CI",
		)
	}
}
