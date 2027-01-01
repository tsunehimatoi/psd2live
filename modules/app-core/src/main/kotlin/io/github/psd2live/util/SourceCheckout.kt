/** Resolves the development source checkout root from system property psd2live.sourceRoot. */
package io.github.psd2live.util

import java.nio.file.Path

/**
 * The source checkout a development build runs from, named by Gradle's `run` and test tasks; null in a packaged app.
 *
 * What only a checkout has (a local Cubism SDK, a built renderer, the Gradle wrapper) is looked up here, never in the
 * working directory: opening a project by double-click makes its folder the working directory, so a library or script
 * that came with someone else's project would run.
 */
object SourceCheckout {
	const val PROPERTY: String = "psd2live.sourceRoot"

	val root: Path? get() = System.getProperty(PROPERTY)?.takeIf { it.isNotBlank() }?.let { Path.of(it) }?.takeIf { it.isAbsolute }
}
