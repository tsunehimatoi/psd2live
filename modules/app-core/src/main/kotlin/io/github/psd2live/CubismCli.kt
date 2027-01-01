/** CLI subcommand for inspecting, installing, and removing a user-provided Live2D Cubism Core library. */
package io.github.psd2live

import io.github.psd2live.core.CubismSdkInstaller
import java.nio.file.Path

/**
 * `psd2live cubism [status]`
 * `psd2live cubism install <CubismSdkForNative.zip | sdk-dir | Live2DCubismCore>`
 * `psd2live cubism remove`
 *
 * Manages a user-downloaded Live2D Cubism SDK for Native (`Live2DCubismCore`) without redistributing any
 * proprietary SDK files or requiring CMake / C++ compilers.
 */
object CubismCli {
	private val USAGE = """Usage:
  p2l cubism [status]
  p2l cubism install <CubismSdkForNative.zip | extracted-SDK-dir | Live2DCubismCore-lib>
  p2l cubism remove

Official download:
  ${CubismSdkInstaller.OFFICIAL_DOWNLOAD_URL}

Exit codes: 0 success, 1 operation failed, 2 usage error."""

	fun run(arguments: List<String>): Int {
		val rest = arguments.drop(1)
		if (rest.any { it == "--help" || it == "-h" }) {
			println(USAGE)
			return 0
		}
		val action = rest.firstOrNull() ?: "status"
		return when (action) {
			"status" -> {
				if (rest.size > 1) {
					System.err.println(USAGE)
					return 2
				}
				printStatus(CubismSdkInstaller.refresh())
				0
			}
			"install" -> {
				val source = rest.getOrNull(1)
				if (source.isNullOrBlank() || rest.size > 2) {
					System.err.println("`p2l cubism install` expects one path to a downloaded CubismSdkForNative .zip, folder, or Core library.")
					System.err.println(USAGE)
					return 2
				}
				try {
					val status = CubismSdkInstaller.install(Path.of(source))
					println("Installed Live2DCubismCore ${status.versionText ?: ""} for ${status.platformTag}:")
					println("  ${status.libraryPath}")
					0
				} catch (failure: Exception) {
					System.err.println("Cubism SDK install failed: ${failure.message ?: failure.javaClass.simpleName}")
					1
				}
			}
			"remove", "uninstall" -> {
				if (rest.size > 1) {
					System.err.println(USAGE)
					return 2
				}
				CubismSdkInstaller.remove()
				println("Removed user-installed Cubism SDK files from ${CubismSdkInstaller.userInstallRoot()}.")
				0
			}
			else -> {
				System.err.println("Unknown cubism subcommand: $action")
				System.err.println(USAGE)
				2
			}
		}
	}

	private fun printStatus(status: CubismSdkInstaller.Status) {
		println("Platform:          ${status.platformTag}")
		println("p2lrt Host Layer:  ${if (status.hostCompiled) "enabled" else "disabled (-Ppsd2live.cubismHost=false)"}")
		if (status.installed) {
			val moc = if (status.latestMocVersion > 0) " (up to moc3 v${status.latestMocVersion})" else ""
			println("Cubism Core:       installed — v${status.versionText ?: "unknown"}$moc")
			status.libraryPath?.let { println("Library Path:      $it") }
		} else {
			println("Cubism Core:       not installed")
			println("Download Official: ${CubismSdkInstaller.OFFICIAL_DOWNLOAD_URL}")
			println("Install Command:   p2l cubism install <path-to-CubismSdkForNative.zip>")
		}
	}
}
