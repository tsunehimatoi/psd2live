/** CLI subcommand for inspecting and explicitly converting legacy project archives to single-source v3. */
package io.github.psd2live

import io.github.psd2live.migration.ProjectMigrationGateway
import io.github.psd2live.migration.ProjectMigrationPath
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path

/**
 * `p2l migrate <input.psd2live|input.p2l> [--path lossless_solidify|recompute_modern|import_pure_ir] [--no-backup] [--inspect] [--json]`
 *
 * Explicit offline one-shot legacy archive inspector & converter (v1, v2, and pre-refactor v3 -> single-source v3).
 * Exit status: 0 on success, 1 on conversion failure, 2 on a usage error.
 */
object MigrateCli {
	private const val USAGE = """Usage:
  p2l migrate <project.psd2live|project.p2l> [--path <mode>] [--no-backup] [--inspect] [--json]

Modes (--path):
  lossless_solidify   (default) Solidify current visual state into single-source v3
  recompute_modern    Rebuild from source layers onto the modern modifier stack
  import_pure_ir      Discard modifier stack/plugins and import static RigIR scene

Options:
  --inspect           Inspect whether the archive requires explicit conversion without modifying it
  --no-backup         Do not keep a sibling .bak.psd2live backup (backup is kept by default)
  --json              Emit machine-readable JSON output

Exit codes: 0 success, 1 failure, 2 usage error."""

	fun run(arguments: List<String>, defaultJson: Boolean = false): Int {
		val rest = arguments.drop(1)
		if (rest.isEmpty() || rest.any { it == "--help" || it == "-h" }) {
			println(USAGE)
			return if (rest.isEmpty()) CLI_EXIT_USAGE_ERROR else 0
		}
		var input: Path? = null
		var pathMode = ProjectMigrationPath.LOSSLESS_SOLIDIFY
		var keepBackup = true
		var inspectOnly = false
		var jsonOutput = defaultJson
		var index = 0
		fun value(flag: String): String = rest.getOrNull(++index) ?: throw IllegalArgumentException("$flag needs a value")
		try {
			while (index < rest.size) {
				when (val arg = rest[index]) {
					"--inspect" -> inspectOnly = true
					"--no-backup" -> keepBackup = false
					"--json" -> jsonOutput = true
					"--path" -> {
						val raw = value(arg).trim().lowercase()
						pathMode = when (raw) {
							ProjectMigrationPath.LOSSLESS_SOLIDIFY.wire -> ProjectMigrationPath.LOSSLESS_SOLIDIFY
							ProjectMigrationPath.RECOMPUTE_MODERN.wire -> ProjectMigrationPath.RECOMPUTE_MODERN
							ProjectMigrationPath.IMPORT_PURE_IR.wire -> ProjectMigrationPath.IMPORT_PURE_IR
							else -> throw IllegalArgumentException(
								"Unsupported --path '$raw' (expected lossless_solidify, recompute_modern, or import_pure_ir)",
							)
						}
					}
					else -> {
						require(!arg.startsWith("--") && input == null) { "Unexpected argument: $arg" }
						input = Path.of(arg)
					}
				}
				index++
			}
			requireNotNull(input) { "A project archive path is required" }
		} catch (usage: IllegalArgumentException) {
			System.err.println(usage.message)
			System.err.println(USAGE)
			return CLI_EXIT_USAGE_ERROR
		}

		val normalized = input.toAbsolutePath().normalize()
		if (!Files.isRegularFile(normalized)) {
			System.err.println("Project archive does not exist: $normalized")
			return 1
		}

		return try {
			System.setProperty("java.awt.headless", "true")
			if (inspectOnly) {
				val report = runBlocking { ProjectMigrationGateway.inspectLegacyArchive(normalized) }
				if (jsonOutput) {
					val payload = buildJsonObject {
						put("archive", normalized.toString())
						put("container_version", report.containerVersion)
						put("needs_conversion", report.needsConversion)
						put("reasons", JsonArray(report.reasons.map(::JsonPrimitive)))
					}
					println(kotlinx.serialization.json.Json.encodeToString(JsonElement.serializer(), payload))
				} else {
					println("Archive: $normalized (container v${report.containerVersion})")
					if (report.needsConversion) {
						println("Needs explicit conversion: yes (${report.reasons.joinToString(", ")})")
					} else {
						println("Needs explicit conversion: no (already clean single-source v3)")
					}
				}
				0
			} else {
				val result = runBlocking {
					ProjectMigrationGateway.convertLegacyArchive(
						source = normalized,
						keepBackup = keepBackup,
						path = pathMode,
					)
				}
				if (jsonOutput) {
					val payload = buildJsonObject {
						put("archive", result.targetFile.toString())
						put("converted", result.converted)
						put("source_container_version", result.sourceContainerVersion)
						put("path", pathMode.wire)
						put("backup", result.backupFile?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
						put("reasons", JsonArray(result.reasons.map(::JsonPrimitive)))
						put("skipped_edits", JsonArray(result.skippedEdits.map(::JsonPrimitive)))
					}
					println(kotlinx.serialization.json.Json.encodeToString(JsonElement.serializer(), payload))
				} else if (result.converted) {
					println("Converted $normalized (v${result.sourceContainerVersion} -> v3, path=${pathMode.wire})")
					result.backupFile?.let { println("Backup preserved at: $it") }
					result.skippedEdits.forEach { println("Left out: $it") }
				} else {
					println("No conversion needed: $normalized is already a clean single-source v3 archive.")
				}
				0
			}
		} catch (failure: Exception) {
			if (jsonOutput) {
				val payload = buildJsonObject {
					put("error", failure.message ?: failure.javaClass.simpleName)
				}
				System.err.println(kotlinx.serialization.json.Json.encodeToString(JsonElement.serializer(), payload))
			} else {
				System.err.println("Migration failed: ${failure.message ?: failure.javaClass.simpleName}")
			}
			1
		}
	}
}
