/** Environment/system-property lookup helpers (p2l with psd2live fallback) and project extension checks. */
package io.github.psd2live.util

import java.nio.file.Path

/**
 * Shared short-phrase (`p2l` / `P2L_*`) helpers with seamless fallback to legacy `psd2live` / `PSD2LIVE_*`
 * names, plus project file extension checks supporting both `.psd2live` and `.p2l`.
 */
object P2lEnv {
	/** Returns the first non-blank value from [primary] (`P2L_*`) or [legacy] (`PSD2LIVE_*`). */
	fun env(
		primary: String,
		legacy: String,
		source: Map<String, String> = System.getenv(),
	): String? =
		source[primary]?.trim()?.takeIf { it.isNotEmpty() }
			?: source[legacy]?.trim()?.takeIf { it.isNotEmpty() }

	/** Returns the first non-blank JVM system property from [primary] (`p2l.*`) or [legacy] (`psd2live.*`). */
	fun sysProp(primary: String, legacy: String): String? =
		System.getProperty(primary)?.trim()?.takeIf { it.isNotEmpty() }
			?: System.getProperty(legacy)?.trim()?.takeIf { it.isNotEmpty() }

	/** Returns the first non-blank value across system properties and environment variables (p2l preferred, psd2live fallback). */
	fun setting(
		primaryProp: String,
		legacyProp: String,
		primaryEnv: String,
		legacyEnv: String,
		envSource: Map<String, String> = System.getenv(),
	): String? =
		sysProp(primaryProp, legacyProp) ?: env(primaryEnv, legacyEnv, envSource)

	/** Returns true when [fileName] ends with `.psd2live` or `.p2l` (case-insensitive). */
	fun isProjectFileName(fileName: String): Boolean =
		fileName.endsWith(".psd2live", ignoreCase = true) || fileName.endsWith(".p2l", ignoreCase = true)

	/** Returns true when [path]'s filename has a supported project extension (`.psd2live` or `.p2l`). */
	fun isProjectFile(path: Path): Boolean =
		path.fileName?.toString()?.let(::isProjectFileName) == true

	/** Returns true when a bare extension (without leading dot) is `psd2live` or `p2l` (case-insensitive). */
	fun isProjectExtension(extension: String): Boolean =
		extension.equals("psd2live", ignoreCase = true) || extension.equals("p2l", ignoreCase = true)
}
