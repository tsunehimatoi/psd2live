package io.github.psd2live.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * Fast, shared Kotlin source scanner for architecture and hygiene contract tests.
 *
 * Replaces multi-pass regex comment stripping with a single-pass O(N) `indexOf('/')` scanner and
 * caches read/stripped file contents across contract suites running in the same test worker JVM.
 */
internal object SourceScanCache {
	private val mainProductRoot: Path = Path.of("src/main/kotlin/io/github/psd2live")
	private val mainRoot: Path = Path.of("src/main/kotlin")
	private val testProductRoot: Path = Path.of("src/test/kotlin/io/github/psd2live")

	val mainKotlinFiles: List<Path> by lazy { walkKt(mainRoot) }
	val productKotlinFiles: List<Path> by lazy { walkKt(mainProductRoot) }
	val testProductKotlinFiles: List<Path> by lazy { walkKt(testProductRoot) }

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
