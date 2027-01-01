/** Headless CLI entry point and argument dispatcher for `psd2live-headless` without UI dependencies. */
package io.github.psd2live

import io.github.psd2live.application.run
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.I18n
import io.github.psd2live.i18n.tr
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.system.exitProcess

/**
 * Pure headless entry point for `psd2live-headless` (CLI, export, animation, and headless MCP).
 * Imports no Compose, Skiko, LWJGL, or desktop UI classes.
 */
fun main(arguments: Array<String>) {
	WindowsProgramSearch.excludeWorkingDirectory()
	System.setProperty("java.awt.headless", "true")
	installUtf8StdStreams()
	configureLanguage(arguments)
	val command = commandArguments(arguments)
	if (command.isEmpty()) {
		printUsage()
		return
	}
	runHeadlessCli(command)
}

fun installUtf8StdStreams() {
	System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, Charsets.UTF_8))
	System.setErr(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.err), true, Charsets.UTF_8))
}

data class GlobalCliOptions(
	val command: List<String>,
	val outputFormat: String? = null,
) {
	val jsonOutput: Boolean get() = outputFormat == "json"
}

private val CLI_SUBCOMMANDS = setOf("mcp", "companion", "server", "call", "help", "export", "targets", "animation", "cubism", "ffmpeg", "migrate")

fun parseOutputFormatValue(raw: String): String = when (raw.trim().lowercase(java.util.Locale.ROOT)) {
	"json" -> "json"
	"text" -> "text"
	else -> throw CliUsageException("Invalid --output format: $raw (expected text or json)")
}

/**
 * Extracts global CLI output flags (`--output <text|json>`, `--output=<text|json>`, or legacy `--json`)
 * when they appear before a recognized subcommand, without interfering with legacy `--input ... --output <dir>`.
 */
fun extractGlobalCliOptions(arguments: List<String>): GlobalCliOptions {
	if (arguments.isEmpty()) return GlobalCliOptions(arguments)
	var probe = 0
	while (probe < arguments.size) {
		val token = arguments[probe]
		when {
			token == "--json" -> probe++
			token == "--output" -> probe += 2
			token.startsWith("--output=") -> probe++
			else -> break
		}
	}
	val subcommand = arguments.getOrNull(probe)
	if (subcommand == null || subcommand !in CLI_SUBCOMMANDS) {
		return GlobalCliOptions(arguments)
	}
	var outputFormat: String? = null
	var i = 0
	while (i < probe) {
		val token = arguments[i]
		when {
			token == "--json" -> {
				outputFormat = "json"
				i++
			}
			token == "--output" -> {
				val value = arguments.getOrNull(i + 1)
					?: throw CliUsageException("--output requires a value (text or json)")
				outputFormat = parseOutputFormatValue(value)
				i += 2
			}
			token.startsWith("--output=") -> {
				outputFormat = parseOutputFormatValue(token.substringAfter('='))
				i++
			}
			else -> i++
		}
	}
	return GlobalCliOptions(arguments.drop(probe), outputFormat)
}

fun runHeadlessCli(rawCommand: List<String>) {
	System.setProperty("java.awt.headless", "true")
	val global = try {
		extractGlobalCliOptions(rawCommand)
	} catch (usage: CliUsageException) {
		System.err.println(usage.message)
		exitProcess(CLI_EXIT_USAGE_ERROR)
	}
	val command = global.command
	if (command.isEmpty()) {
		printUsage()
		return
	}
	if (command.first() == "--aot-train") {
		runAotTraining()
		return
	}
	if (command.first() == "--clear-user-data") {
		if (UserData().clear()) return
		System.err.println(tr("app.alreadyRunning"))
		exitProcess(1)
	}
	if (command.first() == "companion") {
		System.err.println("`p2l companion` requires the desktop PSD2Live binary (not p2l-cli / psd2live-headless).")
		exitProcess(CLI_EXIT_USAGE_ERROR)
	}
	if (command.first() == "mcp") {
		if (command.getOrNull(1) == "stdio") {
			exitProcess(StdioMcpCli.run(command))
		}
		// A failure to start must end the process: the workspace's threads would keep it alive otherwise.
		exitProcess(runCatching { HeadlessMcp.run(command) }.getOrElse { failure ->
			System.err.println(failure.message ?: failure.javaClass.simpleName)
			1
		})
	}
	if (command.first() == "server") {
		exitProcess(ServerCli.run(command, defaultJson = global.jsonOutput))
	}
	if (command.first() == "call") {
		exitProcess(CallCli.run(command))
	}
	if (command.first() == "help") {
		exitProcess(HelpCli.run(command, defaultJson = global.jsonOutput))
	}
	if (command.first() == "export" || command.first() == "targets") {
		exitProcess(ExportCli.run(command))
	}
	if (command.first() == "animation") {
		exitProcess(AnimationCli.run(command))
	}
	if (command.first() == "cubism") {
		exitProcess(CubismCli.run(command))
	}
	if (command.first() == "ffmpeg") {
		exitProcess(FfmpegCli.run(command))
	}
	if (command.first() == "migrate") {
		exitProcess(MigrateCli.run(command, defaultJson = global.jsonOutput))
	}
	if (command.any { it == "--help" || it == "-h" }) {
		printUsage()
		return
	}
	val options = try {
		CliOptions.parse(command.toTypedArray())
	} catch (failure: IllegalArgumentException) {
		System.err.println(failure.message)
		System.err.println("Run `p2l --help` for usage.")
		exitProcess(2)
	}
	val config = try {
		PipelineConfig(
			atlasSize = options.int("--atlas", 4096),
			meshSpacing = options.int("--mesh-spacing", 64),
			meshUnits = if (options.flags.contains("--mesh-pixels")) io.github.psd2live.document.MeshUnits.PIXELS
				else io.github.psd2live.document.MeshUnits.DOCUMENT,
			meshWrap = options.float("--mesh-wrap", 0f).takeIf { it.isFinite() }?.coerceIn(io.github.psd2live.core.MeshWrap.range) ?: 0f,
			headTurnStrength = options.float("--head-strength", 1f),
			bodyStrength = options.float("--body-strength", 1f),
			meshOnly = options.flags.contains("--mesh-only"),
			generateDeformers = !options.flags.contains("--no-deformers"),
			seeThroughBrows = !options.flags.contains("--no-see-through"),
			seeThroughEyes = !options.flags.contains("--no-see-through") && !options.flags.contains("--no-see-through-eyes"),
			seeThroughOpacity = options.float("--see-through-opacity", io.github.psd2live.core.SeeThroughLayers.DEFAULT_OPACITY)
				.takeIf { it.isFinite() }?.coerceIn(io.github.psd2live.core.SeeThroughLayers.OPACITY_RANGE) ?: io.github.psd2live.core.SeeThroughLayers.DEFAULT_OPACITY,
			exportMotions = !options.flags.contains("--no-motions"),
			generatePhysics = !options.flags.contains("--no-physics"),
			exportCmo3 = !options.flags.contains("--no-cmo3"),
			exportMoc3 = !options.flags.contains("--no-moc3"),
			exportJson = !options.flags.contains("--no-json"),
		).also {
			require(it.exportCmo3 || it.exportMoc3 || it.exportJson) { tr("cli.exportFormatRequired") }
		}
	} catch (failure: RuntimeException) {
		if (failure is IllegalArgumentException || failure is IllegalStateException) {
			System.err.println(failure.message)
			System.err.println("Run `p2l --help` for usage.")
			exitProcess(2)
		}
		throw failure
	}
	val input = try {
		Path.of(options.required("--input"))
	} catch (failure: IllegalStateException) {
		System.err.println(failure.message)
		System.err.println("Run `p2l --help` for usage.")
		exitProcess(2)
	}
	val output = Path.of(options.value("--output") ?: input.toAbsolutePath().parent.resolve("psd2live-output").toString())
	println(tr("cli.start", input.toAbsolutePath(), output.toAbsolutePath()))
	val result = PSD2LivePipeline().run(input, output, config, ProgressListener { stage, fraction ->
		println("%3d%%  %s".format((fraction * 100).toInt(), stage))
	})
	println(tr("cli.complete", result.exportedFiles.size))
	result.exportedFiles.forEach { println("  ${it.path.absolutePathString()} (${it.bytes} bytes)") }
	result.warnings.forEach { System.err.println(tr("cli.warning", it)) }
	exitProcess(0)
}

/** Arguments with every `--lang <tag>` pair removed. [configureLanguage] already applied the tag. */
fun commandArguments(arguments: Array<String>): List<String> {
	val command = ArrayList<String>(arguments.size)
	var index = 0
	while (index < arguments.size) {
		if (arguments[index] == "--lang") index += 2 else command += arguments[index++]
	}
	return command
}

fun configureLanguage(arguments: Array<String>) {
	val index = arguments.indexOf("--lang")
	if (index < 0) return
	require(index + 1 < arguments.size) { tr("cli.missingValue", "--lang") }
	val raw = arguments[index + 1]
	val language = AppLanguage.fromTag(raw) ?: error(tr("cli.invalidLanguage", raw))
	I18n.setLanguage(language)
}

fun printUsage() {
	println(tr("cli.usage"))
	println()
	println(tr("cli.usage.subcommands"))
}

data class CliOptions(val values: Map<String, String>, val flags: Set<String>) {
	fun value(name: String): String? = values[name]
	fun required(name: String): String = value(name) ?: error(tr("cli.missingRequired", name))
	fun int(name: String, default: Int): Int = value(name)?.let { it.toIntOrNull() ?: error(tr("cli.invalidNumber", name, it)) } ?: default
	fun float(name: String, default: Float): Float = value(name)?.let { it.toFloatOrNull() ?: error(tr("cli.invalidNumber", name, it)) } ?: default

	companion object {
		val flagNames = setOf("--mesh-pixels", "--no-physics", "--no-cmo3", "--no-moc3", "--mesh-only", "--no-deformers", "--no-motions", "--no-json",
			"--no-see-through", "--no-see-through-eyes", "--see-through-eyes")
		val valueNames = setOf("--input", "--output", "--lang", "--atlas", "--mesh-spacing", "--mesh-wrap", "--head-strength", "--body-strength",
			"--see-through-opacity")
		fun parse(arguments: Array<String>): CliOptions {
			val values = linkedMapOf<String, String>()
			val flags = linkedSetOf<String>()
			var index = 0
			while (index < arguments.size) {
				val name = arguments[index]
				require(name in flagNames || name in valueNames) { tr("cli.unknownOption", name) }
				if (name in flagNames) {
					flags += name
					index++
				} else {
					// "--output --no-json" is a missing value, not an output directory named "--no-json".
					require(index + 1 < arguments.size && arguments[index + 1] !in flagNames && arguments[index + 1] !in valueNames) { tr("cli.missingValue", name) }
					values[name] = arguments[index + 1]
					index += 2
				}
			}
			return CliOptions(values, flags)
		}
	}
}

/**
 * Lightweight headless warm-up executed during packaging to record JDK 25 AOT class loading, linking,
 * and method profiling data without opening any window or writing user data.
 */
fun runAotTraining() {
	io.github.psd2live.util.AppPreferences.useInMemoryOnly()
	tr("cli.usage")
	val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
	val element = json.parseToJsonElement("""{"aot":true,"version":25}""")
	val _ = json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), element)
	PipelineConfig()
	io.github.psd2live.format.model.RigIR(
		canvas = io.github.psd2live.format.model.Canvas(1024f, 1024f),
		parameters = listOf(io.github.psd2live.format.model.Parameter("ParamAngleX", "Angle X", -30f, 30f, 0f)),
		meshes = emptyList(),
	)
	java.lang.foreign.Linker.nativeLinker()
	PSD2LivePipeline()
}
