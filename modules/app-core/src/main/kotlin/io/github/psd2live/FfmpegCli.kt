/** CLI subcommand for checking, downloading, installing, and removing an optional FFmpeg binary. */
package io.github.psd2live

import io.github.psd2live.application.assetbridge.AssetBridgeConfigStore
import io.github.psd2live.core.FfmpegInstaller
import java.nio.file.Path

/**
 * `p2l ffmpeg [status]`
 * `p2l ffmpeg download [--url <url>] [--sha256 <hex>] [--proxy <url>] [--mirror <prefix>]`
 * `p2l ffmpeg install [--sha256 <hex>] <ffmpeg.zip | ffmpeg.tar.xz | extracted-dir | ffmpeg-binary>`
 * `p2l ffmpeg remove`
 *
 * Manages an optional user-installed FFmpeg binary in `~/.psd2live/ffmpeg` (or detects FFmpeg on `PATH` /
 * `P2L_FFMPEG` / `PSD2LIVE_FFMPEG`) without bundling FFmpeg in release packages.
 */
object FfmpegCli {
	private val USAGE = """Usage:
  p2l ffmpeg [status]
  p2l ffmpeg download [--url <url>] [--sha256 <hex>] [--proxy <url>] [--mirror <prefix>]
  p2l ffmpeg install [--sha256 <hex>] <ffmpeg.zip | ffmpeg.tar.xz | extracted-dir | ffmpeg-binary>
  p2l ffmpeg remove

Official download page:
  ${FfmpegInstaller.OFFICIAL_DOWNLOAD_URL}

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
				printStatus(FfmpegInstaller.refresh(probeBinary = true))
				0
			}
			"download" -> runDownload(rest.drop(1))
			"install" -> runInstall(rest.drop(1))
			"remove", "uninstall" -> {
				if (rest.size > 1) {
					System.err.println(USAGE)
					return 2
				}
				val after = FfmpegInstaller.remove()
				println("Removed user-installed FFmpeg files from ${FfmpegInstaller.userInstallRoot()}.")
				if (after.installed && after.executablePath != null) {
					println("Fallback FFmpeg still available (${after.sourceKind ?: "system"}): ${after.executablePath}")
				}
				0
			}
			else -> {
				System.err.println("Unknown ffmpeg subcommand: $action")
				System.err.println(USAGE)
				2
			}
		}
	}

	private fun runInstall(args: List<String>): Int {
		var expectedSha256: String? = null
		var source: String? = null
		var index = 0
		while (index < args.size) {
			when (val arg = args[index]) {
				"--sha256" -> {
					val value = args.getOrNull(++index)
					if (value.isNullOrBlank()) {
						System.err.println("--sha256 requires a 64-character hex digest")
						System.err.println(USAGE)
						return 2
					}
					expectedSha256 = value
				}
				else -> {
					if (arg.startsWith("--") || source != null) {
						System.err.println("`p2l ffmpeg install` expects `[--sha256 <hex>] <path>`.")
						System.err.println(USAGE)
						return 2
					}
					source = arg
				}
			}
			index++
		}
		if (source.isNullOrBlank()) {
			System.err.println("`p2l ffmpeg install` expects one path to an FFmpeg archive (.zip/.tar.xz), folder, or executable.")
			System.err.println(USAGE)
			return 2
		}
		return try {
			val status = FfmpegInstaller.install(Path.of(source), expectedSha256 = expectedSha256)
			println("Installed FFmpeg ${status.versionText ?: ""} for ${status.platformTag}:")
			println("  ${status.executablePath}")
			if (status.missingEncoders.isNotEmpty()) {
				System.err.println("Warning: missing encoders for some export targets: ${status.missingEncoders.joinToString(", ")}")
			}
			0
		} catch (failure: Exception) {
			System.err.println("FFmpeg install failed: ${failure.message ?: failure.javaClass.simpleName}")
			1
		}
	}

	private fun runDownload(args: List<String>): Int {
		var customUrl: String? = null
		var expectedSha256: String? = null
		var proxyUrl: String? = null
		var mirrorPrefix: String? = null
		var index = 0
		while (index < args.size) {
			when (val flag = args[index]) {
				"--url" -> {
					customUrl = args.getOrNull(++index) ?: run {
						System.err.println("--url requires a value")
						System.err.println(USAGE)
						return 2
					}
				}
				"--sha256" -> {
					expectedSha256 = args.getOrNull(++index) ?: run {
						System.err.println("--sha256 requires a 64-character hex digest")
						System.err.println(USAGE)
						return 2
					}
				}
				"--proxy" -> {
					proxyUrl = args.getOrNull(++index) ?: run {
						System.err.println("--proxy requires a value")
						System.err.println(USAGE)
						return 2
					}
				}
				"--mirror" -> {
					mirrorPrefix = args.getOrNull(++index) ?: run {
						System.err.println("--mirror requires a value")
						System.err.println(USAGE)
						return 2
					}
				}
				else -> {
					System.err.println("Unknown option for `p2l ffmpeg download`: $flag")
					System.err.println(USAGE)
					return 2
				}
			}
			index++
		}
		if (!expectedSha256.isNullOrBlank() && customUrl.isNullOrBlank()) {
			System.err.println("--sha256 requires --url (built-in download sources already pin SHA-256 digests)")
			System.err.println(USAGE)
			return 2
		}

		val savedNetwork = runCatching { AssetBridgeConfigStore().load() }.getOrNull()
		val effectiveProxy = proxyUrl ?: savedNetwork?.httpProxy
		val effectiveMirror = mirrorPrefix ?: savedNetwork?.customMirrorPrefix

		var lastPrintedPct = -1
		var lastPhase: FfmpegInstaller.DownloadPhase? = null
		return try {
			val status = FfmpegInstaller.downloadAndInstall(
				customUrl = customUrl,
				expectedSha256 = expectedSha256,
				proxyUrl = effectiveProxy,
				customMirrorPrefix = effectiveMirror,
				onProgress = { state ->
					when (state.phase) {
						FfmpegInstaller.DownloadPhase.CONNECTING -> {
							if (lastPhase != state.phase) {
								println("Connecting to ${state.sourceHost ?: "upstream"}...")
								lastPhase = state.phase
							}
						}
						FfmpegInstaller.DownloadPhase.DOWNLOADING -> {
							val pct = if (state.totalBytes > 0L) {
								((state.bytesDownloaded * 100L) / state.totalBytes).toInt().coerceIn(0, 100)
							} else {
								-1
							}
							if (pct >= 0 && (pct / 10 != lastPrintedPct / 10 || pct == 100)) {
								println(
									"Downloading: $pct% (${FfmpegInstaller.formatBytes(state.bytesDownloaded)} / " +
										"${FfmpegInstaller.formatBytes(state.totalBytes)}, ${FfmpegInstaller.formatSpeed(state.speedBytesPerSec)})",
								)
								lastPrintedPct = pct
							}
							lastPhase = state.phase
						}
						FfmpegInstaller.DownloadPhase.VERIFYING -> {
							if (lastPhase != state.phase) {
								println("Verifying SHA-256 digest...")
								lastPhase = state.phase
							}
						}
						FfmpegInstaller.DownloadPhase.EXTRACTING -> {
							if (lastPhase != state.phase) {
								println("Extracting and verifying FFmpeg executable...")
								lastPhase = state.phase
							}
						}
						else -> Unit
					}
				},
			)
			println("Installed FFmpeg ${status.versionText ?: ""} for ${status.platformTag}:")
			println("  ${status.executablePath}")
			if (status.missingEncoders.isNotEmpty()) {
				System.err.println("Warning: missing encoders for some export targets: ${status.missingEncoders.joinToString(", ")}")
			}
			0
		} catch (failure: Exception) {
			System.err.println("FFmpeg download failed: ${failure.message ?: failure.javaClass.simpleName}")
			1
		}
	}

	private fun printStatus(status: FfmpegInstaller.Status) {
		println("Platform:          ${status.platformTag}")
		if (status.installed) {
			val sourceLabel = when (status.sourceKind) {
				"user" -> "installed (user)"
				"path" -> "detected (PATH)"
				"env" -> "detected (env)"
				"property" -> "detected (property)"
				"system" -> "detected (system)"
				else -> "available"
			}
			val ver = status.versionText?.let { " — v$it" }.orEmpty()
			println("FFmpeg:            $sourceLabel$ver")
			status.executablePath?.let { println("Executable Path:   $it") }
			if (status.missingEncoders.isEmpty()) {
				println("Video Encoders:    all required encoders available (${FfmpegInstaller.REQUIRED_ENCODERS.joinToString(", ")})")
			} else {
				println("Missing Encoders:  ${status.missingEncoders.joinToString(", ")}")
			}
		} else {
			println("FFmpeg:            not installed (and not found on PATH)")
			println("Download Command:  p2l ffmpeg download")
			println("Install Command:   p2l ffmpeg install <path-to-ffmpeg-archive-or-binary>")
			println("Official Page:     ${FfmpegInstaller.OFFICIAL_DOWNLOAD_URL}")
		}
	}
}
