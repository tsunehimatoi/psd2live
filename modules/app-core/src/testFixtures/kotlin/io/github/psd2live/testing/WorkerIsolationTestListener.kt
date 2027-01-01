/**
 * JUnit Jupiter extension that isolates shared Gradle-injected test cache directories per worker JVM fork.
 */
package io.github.psd2live.testing

import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JUnit Jupiter auto-detected extension that isolates Gradle-injected shared mutable test directories
 * (`psd2live.devArtifacts.dir` and `psd2live.worker.aotCacheDir`) into a per-worker-JVM subdirectory
 * before the first test class runs in each fork, preventing cross-fork filesystem races when
 * `maxParallelForks > 1`.
 */
class WorkerIsolationTestListener : BeforeAllCallback {
	override fun beforeAll(context: ExtensionContext) {
		ensureIsolated()
	}

	companion object {
		private val initialized = AtomicBoolean(false)
		private val ISOLATED_DIR_PROPERTIES = listOf(
			"psd2live.devArtifacts.dir",
			"psd2live.worker.aotCacheDir",
		)

		fun ensureIsolated() {
			if (!initialized.compareAndSet(false, true)) return
			val workerTag = "worker-" + (System.getProperty("org.gradle.test.worker")?.takeIf(String::isNotBlank)
				?: ProcessHandle.current().pid().toString())
			val dirsToCleanup = ArrayList<Path>(2)
			for (prop in ISOLATED_DIR_PROPERTIES) {
				val raw = System.getProperty(prop)?.trim().orEmpty()
				if (raw.isEmpty()) continue
				val base = Path.of(raw).toAbsolutePath().normalize()
				if (base.fileName?.toString() == workerTag) continue
				val isolated = base.resolve(workerTag)
				runBestEffort("WorkerIsolationTestListener.createDir") { Files.createDirectories(isolated) }
				System.setProperty(prop, isolated.toString())
				dirsToCleanup.add(isolated)
			}
			if (dirsToCleanup.isNotEmpty()) {
				Runtime.getRuntime().addShutdownHook(Thread {
					for (dir in dirsToCleanup) {
						runQuietly {
							if (Files.exists(dir)) {
								Files.walk(dir).use { paths ->
									paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
								}
							}
						}
					}
				})
			}
		}
	}
}
