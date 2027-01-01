/**
 * Shared Kotlin source file cache and single-pass comment stripper used by architecture and hygiene contract tests.
 */
package io.github.psd2live.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * Fast, shared Kotlin source scanner for architecture and hygiene contract tests.
 *
 * Scans both `:app-core` (pure-JVM headless module) and root `:` (Compose Desktop UI/render module)
 * seamlessly, replacing multi-pass regex comment stripping with a single-pass O(N) scanner and
 * caching read/stripped file contents across contract suites running in the same test worker JVM.
 */
object SourceScanCache {
	val repoRoot: Path by lazy {
		val configured = System.getProperty("psd2live.sourceRoot")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
		var candidate = (configured ?: Path.of("")).toAbsolutePath().normalize()
		while (candidate.parent != null && !Files.isRegularFile(candidate.resolve("settings.gradle.kts"))) {
			candidate = candidate.parent
		}
		candidate
	}

	val mainRoots: List<Path> by lazy {
		listOf(repoRoot.resolve("modules/app-core/src/main/kotlin"), repoRoot.resolve("src/main/kotlin"))
			.filter { Files.isDirectory(it) }
	}

	val productRoots: List<Path> by lazy {
		listOf(
			repoRoot.resolve("modules/app-core/src/main/kotlin/io/github/psd2live"),
			repoRoot.resolve("src/main/kotlin/io/github/psd2live"),
		).filter { Files.isDirectory(it) }
	}

	val testRoots: List<Path> by lazy {
		listOf(
			repoRoot.resolve("modules/app-core/src/test/kotlin"),
			repoRoot.resolve("modules/app-core/src/testFixtures/kotlin"),
			repoRoot.resolve("src/test/kotlin"),
		).filter { Files.isDirectory(it) }
	}

	val testProductRoots: List<Path> by lazy {
		listOf(
			repoRoot.resolve("modules/app-core/src/test/kotlin/io/github/psd2live"),
			repoRoot.resolve("modules/app-core/src/testFixtures/kotlin/io/github/psd2live"),
			repoRoot.resolve("src/test/kotlin/io/github/psd2live"),
		).filter { Files.isDirectory(it) }
	}

	val mainKotlinFiles: List<Path> by lazy { mainRoots.flatMap(::walkKt) }
	val productKotlinFiles: List<Path> by lazy { productRoots.flatMap(::walkKt) }
	val testProductKotlinFiles: List<Path> by lazy { testProductRoots.flatMap(::walkKt) }

	val textByMainFile: Map<Path, String> by lazy {
		mainKotlinFiles.associateWith { it.readText() }
	}

	val strippedByProductFile: Map<Path, String> by lazy {
		productKotlinFiles.associateWith { path ->
			stripKotlinComments(textByMainFile[path] ?: path.readText())
		}
	}

	val textByTestProductFile: Map<Path, String> by lazy {
		testProductKotlinFiles.associateWith { it.readText() }
	}

	val strippedByTestProductFile: Map<Path, String> by lazy {
		testProductKotlinFiles.associateWith { path ->
			stripKotlinComments(textByTestProductFile.getValue(path))
		}
	}

	fun productRelativePath(file: Path): String {
		val norm = file.toAbsolutePath().normalize()
		for (root in productRoots) {
			if (norm.startsWith(root)) return root.relativize(norm).toString().replace('\\', '/')
		}
		return repoRoot.relativize(norm).toString().replace('\\', '/')
	}

	fun mainRelativePath(file: Path): String {
		val norm = file.toAbsolutePath().normalize()
		for (root in mainRoots) {
			if (norm.startsWith(root)) return root.relativize(norm).toString().replace('\\', '/')
		}
		return repoRoot.relativize(norm).toString().replace('\\', '/')
	}

	fun testProductRelativePath(file: Path): String {
		val norm = file.toAbsolutePath().normalize()
		for (root in testProductRoots) {
			if (norm.startsWith(root)) return root.relativize(norm).toString().replace('\\', '/')
		}
		return repoRoot.relativize(norm).toString().replace('\\', '/')
	}

	/** Finds [relativePath] under any product root (`modules/app-core/src/main/kotlin/io/github/psd2live` or `src/main/kotlin/io/github/psd2live`). */
	fun resolveProductPath(relativePath: String): Path? =
		productRoots.map { it.resolve(relativePath) }.firstOrNull { Files.exists(it) }

	private fun walkKt(root: Path): List<Path> {
		if (!Files.isDirectory(root)) return emptyList()
		return Files.walk(root).use { stream ->
			stream.filter { Files.isRegularFile(it) && it.extension == "kt" }
				.sorted()
				.toList()
		}
	}

	/**
	 * Strips block comments and line comments in a single linear pass using `indexOf('/')` chunk jumps,
	 * matching the two-pass regex replacement without regex NFA overhead.
	 */
	fun stripKotlinComments(text: String): String {
		var slash = text.indexOf('/')
		if (slash < 0) return text
		val n = text.length
		var sb: StringBuilder? = null
		var copyFrom = 0
		while (slash >= 0 && slash + 1 < n) {
			val next = text[slash + 1]
			if (next == '*') {
				val close = text.indexOf("*/", slash + 2)
				if (close >= 0) {
					val out = sb ?: StringBuilder(n).also { sb = it }
					out.append(text, copyFrom, slash)
					copyFrom = close + 2
					slash = text.indexOf('/', copyFrom)
					continue
				}
			} else if (next == '/') {
				val out = sb ?: StringBuilder(n).also { sb = it }
				out.append(text, copyFrom, slash)
				var end = slash + 2
				while (end < n && text[end] != '\n' && text[end] != '\r') end++
				copyFrom = end
				slash = text.indexOf('/', copyFrom)
				continue
			}
			slash = text.indexOf('/', slash + 1)
		}
		val out = sb ?: return text
		if (copyFrom < n) out.append(text, copyFrom, n)
		return out.toString()
	}

	/** Fast check for any `'\r'` byte in [path] without UTF-8 decoding. */
	fun hasCarriageReturn(path: Path): Boolean {
		val bytes = Files.readAllBytes(path)
		for (b in bytes) {
			if (b == '\r'.code.toByte()) return true
		}
		return false
	}
}
