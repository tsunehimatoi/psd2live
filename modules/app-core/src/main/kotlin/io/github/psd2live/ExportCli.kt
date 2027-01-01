/** CLI subcommands (`export`, `targets`) for exporting projects or PSD files through registered targets. */
package io.github.psd2live

import io.github.psd2live.core.ExportService
import io.github.psd2live.core.scene.SceneBezierEdits
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.format.compile.TargetSetting
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/**
 * `psd2live export <input> --target <id> [--output <dir>] [--name <base>] [--set key=value]...`
 * `psd2live targets`
 *
 * Exports a `.psd2live` project (its current state) or a PSD through any export target, writing the files
 * and a loss report. Exit status: 0 on success, 1 on failure, 2 on a usage error.
 */
object ExportCli {
	private const val USAGE = """Usage:
  p2l export <input.psd2live|input.p2l|input.psd> --target <id> [--output <dir>] [--name <base>] [--set key=value]... [--allow-missing-plugins]
  p2l targets

Defaults:
  --output <dir>   <input-dir>/<base>-<target>
  --name <base>    Input file basename without extension

Outputs:
  Writes the target's files plus <base>.<target>.report.json listing any loss/degradation entries.

Examples:
  p2l targets
  p2l export character.psd2live --target p2lrt --output dist/
  p2l export character.psd2live --target p2lrt --set advanced=false --output dist/
  p2l export character.psd2live --target moc3 --set influence_compat=false --output dist/
  p2l export character.psd --target vtube-studio --set sdk_version=5.0

Exit codes: 0 success, 1 export failure, 2 usage error."""

	fun run(arguments: List<String>): Int {
		val registry = ExportService.registry(PipelineConfig())
		if (arguments.first() == "targets") {
			if (arguments.drop(1).any { it == "--help" || it == "-h" }) {
				println(USAGE)
				return 0
			}
			registry.targets.forEach { target ->
				val note = if (target.id in ExportService.experimental) " (experimental)" else ""
				println("%-14s %-7s %s%s".format(target.id, target.family.name.lowercase(), target.description, note))
				if (target.settings.isNotEmpty()) println(" ".repeat(23) + "--set " + target.settings.joinToString("  ", transform = ::usage))
			}
			return 0
		}
		val rest = arguments.drop(1)
		if (rest.isEmpty() || rest.any { it == "--help" || it == "-h" }) { println(USAGE); return if (rest.isEmpty()) 2 else 0 }
		var input: Path? = null
		var targetId: String? = null
		var output: Path? = null
		var name: String? = null
		var allowMissingPlugins = false
		val settings = LinkedHashMap<String, String>()
		var index = 0
		fun value(flag: String): String = rest.getOrNull(++index) ?: throw IllegalArgumentException("$flag needs a value")
		try {
			while (index < rest.size) {
				when (val argument = rest[index]) {
					"--target" -> targetId = value(argument)
					"--output" -> output = Path.of(value(argument))
					"--name" -> name = value(argument)
					"--allow-missing-plugins" -> allowMissingPlugins = true
					"--set" -> value(argument).let { pair ->
						val key = pair.substringBefore('=', "")
						require(key.isNotBlank() && '=' in pair) { "--set expects key=value: $pair" }
						settings[key] = pair.substringAfter('=')
					}
					else -> {
						require(!argument.startsWith("--") && input == null) { "Unexpected argument: $argument" }
						input = Path.of(argument)
					}
				}
				index++
			}
			requireNotNull(input) { "An input file is required" }
			requireNotNull(targetId) { "--target is required (see `p2l targets`)" }
		} catch (failure: IllegalArgumentException) {
			System.err.println(failure.message); System.err.println(USAGE); return 2
		}
		return try {
			System.setProperty("java.awt.headless", "true")
			val source = input.toAbsolutePath()
			val preview = runBlocking { io.github.psd2live.application.WorkspaceModelLoader.load(source) }
			try {
				val target = ExportService.registry(
					preview.config,
					SceneBezierEdits.divisionsMap(preview.rig.puppet),
				)[targetId]
				val baseName = name ?: source.fileName.toString().substringBeforeLast('.').ifBlank { "model" }
				val directory = output ?: source.parent.resolve("${baseName}-${target.id}")
				val report = ExportService.export(
					preview,
					target,
					ExportService.options(target, baseName, preview.config, settings),
					directory,
					allowMissingPlugins = allowMissingPlugins,
				)
				println("Exported ${report.files.size} files to ${directory.toAbsolutePath()} (compiler ${report.compiler})")
				report.files.forEach { println("  $it") }
				if (report.losses.isNotEmpty()) {
					println("${report.losses.size} losses (see ${baseName}.${target.id}.report.json):")
					report.losses.groupBy { it.feature to it.handling }.forEach { (key, entries) ->
						println("  ${key.first.name.lowercase()} ${key.second.name.lowercase()}: ${entries.size}  e.g. ${entries.first().note}")
					}
				}
				0
			} finally {
				runQuietly { preview.modifierBuildOwner?.close() }
			}
		} catch (failure: Exception) {
			System.err.println("Export failed: ${failure.message ?: failure.javaClass.simpleName}")
			1
		}
	}

	/** One setting as `key=<values> (default)`. */
	fun usage(setting: TargetSetting): String = when (setting) {
		is TargetSetting.ClipChoice -> "${setting.key}=<clip id or name>" + if (setting.rest) "" else " (first clip)"
		is TargetSetting.Choice -> "${setting.key}=${setting.values.joinToString("|")} (${setting.default})"
		is TargetSetting.Flag -> "${setting.key}=true|false (${setting.default})"
		is TargetSetting.Number -> "${setting.key}=${number(setting.min)}..${number(setting.max)} (${setting.default?.let(::number) ?: "auto"})"
		is TargetSetting.Text -> "${setting.key}=<${setting.hint}>"
	}

	private fun number(value: Double): String = if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
}
