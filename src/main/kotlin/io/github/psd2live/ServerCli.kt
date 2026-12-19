package io.github.psd2live

import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.DEFAULT_MCP_PORT
import io.github.psd2live.application.AppInstanceRegistry
import io.github.psd2live.application.RunningInstanceInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * `psd2live server <start|list|status|stop>`: manages headless and GUI PSD2Live MCP instances.
 */
internal object ServerCli {
	internal const val USAGE = """Usage:
  psd2live server start [--daemon] [--companion] [--port N] [--store DIR] [--profile core|full] [--shape minimal|grouped|flat]
                        [--scope cubism|p2lrt|all] [--strict-scope] [--idle-timeout SEC] [--capture-dir DIR]
                        [--open FILE] [--instances-dir DIR] [--token T] [--locale TAG] [--output text|json]
  psd2live server list [--instances-dir DIR] [--output text|json]
  psd2live server status [--instance ID | --project PATH | --endpoint URL] [--token T] [--instances-dir DIR] [--output text|json]
  psd2live server stop [--instance ID | --all] [--instances-dir DIR] [--force] [--output text|json]

Exit codes: 0 success, 1 runtime failure, 2 usage error, 3 server unreachable or auth failure."""

	private val PRETTY_JSON = Json { prettyPrint = true }
	private val LOG_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())
	private const val DAEMON_STARTUP_TIMEOUT_MS = 30_000L
	private const val STOP_GRACE_TIMEOUT_MS = 5_000L

	internal data class StartOptions(
		val daemon: Boolean = false,
		val companion: Boolean = false,
		val port: Int = DEFAULT_MCP_PORT,
		val store: Path? = null,
		val profile: AgentToolProfile = AgentToolProfile.CORE,
		val shape: String = "grouped",
		val scope: String = "all",
		val strictScope: Boolean = false,
		val idleTimeoutSeconds: Long? = null,
		val captureDir: Path? = null,
		val openFile: Path? = null,
		val instancesDir: Path? = null,
		val token: String? = null,
		val locale: String? = null,
		val json: Boolean = false,
	)

	internal data class ListOptions(
		val instancesDir: Path? = null,
		val json: Boolean = false,
	)

	internal data class StatusOptions(
		val instance: String? = null,
		val project: String? = null,
		val endpoint: String? = null,
		val token: String? = null,
		val instancesDir: Path? = null,
		val json: Boolean = false,
	)

	internal data class StopOptions(
		val instance: String? = null,
		val all: Boolean = false,
		val force: Boolean = false,
		val instancesDir: Path? = null,
		val json: Boolean = false,
	)

	internal data class StartedDaemonInfo(
		val instanceId: String,
		val kind: String = RunningInstanceInfo.KIND_HEADLESS,
		val pid: Long,
		val endpoint: String,
		val token: String,
		val profile: String,
		val shape: String,
		val scope: String,
		val store: String,
		val logFile: Path,
		val openedFile: String? = null,
		val detachedFromJob: Boolean = true,
		val warning: String? = null,
	)

	internal fun parseStartOptions(args: List<String>, defaultJson: Boolean = false): StartOptions? {
		if (args.any { it == "--help" || it == "-h" }) return null
		var daemon = false
		var companion = false
		var port = DEFAULT_MCP_PORT
		var store: Path? = null
		var rawShape: String? = null
		var rawProfile: String? = null
		var scope = "all"
		var strictScope = false
		var idleTimeoutSeconds: Long? = null
		var captureDir: Path? = null
		var openFile: Path? = null
		var instancesDir: Path? = null
		var token: String? = null
		var locale: String? = null
		var json = defaultJson

		var i = 0
		fun nextVal(flag: String): String {
			if (i + 1 >= args.size) throw CliUsageException("$flag requires a value")
			return args[++i]
		}
		while (i < args.size) {
			val arg = args[i]
			when {
				arg == "--daemon" -> daemon = true
				arg == "--companion" -> companion = true
				arg == "--port" -> {
					val raw = nextVal(arg)
					port = raw.toIntOrNull()?.takeIf { it in 0..65535 }
						?: throw CliUsageException("Invalid port: $raw")
				}
				arg == "--store" -> store = Path.of(nextVal(arg)).toAbsolutePath()
				arg == "--profile" -> rawProfile = nextVal(arg)
				arg == "--shape" -> rawShape = nextVal(arg)
				arg == "--scope" -> scope = HeadlessMcp.normalizeScope(nextVal(arg))
				arg == "--strict-scope" -> strictScope = true
				arg == "--idle-timeout" -> {
					val raw = nextVal(arg)
					idleTimeoutSeconds = raw.toLongOrNull()?.takeIf { it > 0 }
						?: throw CliUsageException("Invalid idle timeout: $raw")
				}
				arg == "--capture-dir" -> captureDir = Path.of(nextVal(arg)).toAbsolutePath()
				arg == "--open" -> openFile = Path.of(nextVal(arg)).toAbsolutePath()
				arg == "--instances-dir" -> instancesDir = Path.of(nextVal(arg)).toAbsolutePath()
				arg == "--token" -> token = nextVal(arg)
				arg == "--locale" -> locale = nextVal(arg)
				arg == "--json" -> json = true
				arg == "--output" -> json = parseOutputFormatValue(nextVal(arg)) == "json"
				arg.startsWith("--output=") -> json = parseOutputFormatValue(arg.substringAfter('=')) == "json"
				else -> throw CliUsageException("Unknown option for `server start`: $arg")
			}
			i++
		}
		val (shape, profile) = when {
			rawShape != null -> HeadlessMcp.normalizeShape(rawShape)
			rawProfile != null -> HeadlessMcp.normalizeShape(rawProfile)
			else -> "grouped" to AgentToolProfile.CORE
		}
		return StartOptions(
			daemon = daemon,
			companion = companion,
			port = port,
			store = store,
			profile = profile,
			shape = shape,
			scope = scope,
			strictScope = strictScope,
			idleTimeoutSeconds = idleTimeoutSeconds,
			captureDir = captureDir,
			openFile = openFile,
			instancesDir = instancesDir,
			token = token,
			locale = locale,
			json = json,
		)
	}

	internal fun parseListOptions(args: List<String>, defaultJson: Boolean = false): ListOptions? {
		if (args.any { it == "--help" || it == "-h" }) return null
		var instancesDir: Path? = null
		var json = defaultJson
		var i = 0
		while (i < args.size) {
			val arg = args[i]
			when {
				arg == "--instances-dir" -> {
					if (i + 1 >= args.size) throw CliUsageException("$arg requires a value")
					instancesDir = Path.of(args[++i]).toAbsolutePath()
				}
				arg == "--json" -> json = true
				arg == "--output" -> {
					if (i + 1 >= args.size) throw CliUsageException("$arg requires a value (text or json)")
					json = parseOutputFormatValue(args[++i]) == "json"
				}
				arg.startsWith("--output=") -> json = parseOutputFormatValue(arg.substringAfter('=')) == "json"
				else -> throw CliUsageException("Unknown option for `server list`: $arg")
			}
			i++
		}
		return ListOptions(instancesDir = instancesDir, json = json)
	}

	internal fun parseStatusOptions(args: List<String>, defaultJson: Boolean = false): StatusOptions? {
		if (args.any { it == "--help" || it == "-h" }) return null
		var instance: String? = null
		var project: String? = null
		var endpoint: String? = null
		var token: String? = null
		var instancesDir: Path? = null
		var json = defaultJson
		var i = 0
		fun nextVal(flag: String): String {
			if (i + 1 >= args.size) throw CliUsageException("$flag requires a value")
			return args[++i]
		}
		while (i < args.size) {
			val arg = args[i]
			when {
				arg == "--instance" -> instance = nextVal(arg)
				arg == "--project" -> project = nextVal(arg)
				arg == "--endpoint" -> endpoint = nextVal(arg)
				arg == "--token" -> token = nextVal(arg)
				arg == "--instances-dir" -> instancesDir = Path.of(nextVal(arg)).toAbsolutePath()
				arg == "--json" -> json = true
				arg == "--output" -> json = parseOutputFormatValue(nextVal(arg)) == "json"
				arg.startsWith("--output=") -> json = parseOutputFormatValue(arg.substringAfter('=')) == "json"
				else -> throw CliUsageException("Unknown option for `server status`: $arg")
			}
			i++
		}
		return StatusOptions(
			instance = instance,
			project = project,
			endpoint = endpoint,
			token = token,
			instancesDir = instancesDir,
			json = json,
		)
	}

	internal fun parseStopOptions(args: List<String>, defaultJson: Boolean = false): StopOptions? {
		if (args.any { it == "--help" || it == "-h" }) return null
		var instance: String? = null
		var all = false
		var force = false
		var instancesDir: Path? = null
		var json = defaultJson
		var i = 0
		while (i < args.size) {
			val arg = args[i]
			when {
				arg == "--instance" -> {
					if (i + 1 >= args.size) throw CliUsageException("$arg requires a value")
					instance = args[++i]
				}
				arg == "--all" -> all = true
				arg == "--force" -> force = true
				arg == "--instances-dir" -> {
					if (i + 1 >= args.size) throw CliUsageException("$arg requires a value")
					instancesDir = Path.of(args[++i]).toAbsolutePath()
				}
				arg == "--json" -> json = true
				arg == "--output" -> {
					if (i + 1 >= args.size) throw CliUsageException("$arg requires a value (text or json)")
					json = parseOutputFormatValue(args[++i]) == "json"
				}
				arg.startsWith("--output=") -> json = parseOutputFormatValue(arg.substringAfter('=')) == "json"
				else -> throw CliUsageException("Unknown option for `server stop`: $arg")
			}
			i++
		}
		return StopOptions(instance = instance, all = all, force = force, instancesDir = instancesDir, json = json)
	}

	internal fun buildMcpArgs(options: StartOptions, includeTokenArg: Boolean = true): List<String> = buildList {
		add(if (options.companion) "companion" else "mcp")
		add("--port"); add(options.port.toString())
		options.store?.let { add("--store"); add(it.toString()) }
		add("--shape"); add(options.shape)
		add("--scope"); add(options.scope)
		if (options.strictScope) add("--strict-scope")
		options.idleTimeoutSeconds?.let { add("--idle-timeout"); add(it.toString()) }
		options.captureDir?.let { add("--capture-dir"); add(it.toString()) }
		options.instancesDir?.let { add("--instances-dir"); add(it.toString()) }
		if (includeTokenArg) options.token?.let { add("--token"); add(it) }
		options.locale?.let { add("--locale"); add(it) }
	}

	fun run(
		arguments: List<String>,
		stdout: PrintStream = System.out,
		stderr: PrintStream = System.err,
		defaultJson: Boolean = false,
	): Int {
		val rest = arguments.drop(1)
		if (rest.isEmpty() || rest.first() == "--help" || rest.first() == "-h") {
			stdout.println(USAGE)
			return if (rest.isEmpty()) CLI_EXIT_USAGE_ERROR else CLI_EXIT_OK
		}
		val sub = rest.first()
		val subArgs = rest.drop(1)
		return try {
			when (sub) {
				"start" -> runStart(subArgs, stdout, stderr, defaultJson)
				"list" -> runList(subArgs, stdout, defaultJson)
				"status" -> runStatus(subArgs, stdout, stderr, defaultJson)
				"stop" -> runStop(subArgs, stdout, stderr, defaultJson)
				else -> {
					stderr.println("Unknown server subcommand: $sub\n$USAGE")
					CLI_EXIT_USAGE_ERROR
				}
			}
		} catch (usage: CliUsageException) {
			stderr.println(usage.message)
			CLI_EXIT_USAGE_ERROR
		} catch (conn: CliConnectionException) {
			stderr.println(conn.message)
			CLI_EXIT_CONNECTION_ERROR
		} catch (e: Exception) {
			stderr.println("Server command failed: ${e.message ?: e.javaClass.simpleName}")
			CLI_EXIT_OPERATION_ERROR
		}
	}

	private fun runStart(args: List<String>, stdout: PrintStream, stderr: PrintStream, defaultJson: Boolean): Int {
		val options = parseStartOptions(args, defaultJson = defaultJson) ?: run {
			stdout.println(USAGE)
			return CLI_EXIT_OK
		}
		if (!options.daemon) {
			if (options.companion) {
				throw CliUsageException("Foreground `--companion` requires the desktop PSD2Live binary (run `psd2live companion` or `psd2live server start --companion`).")
			}
			return HeadlessMcp.run(buildMcpArgs(options))
		}
		val started = startDaemon(options)
		if (options.json) {
			stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
				put("instance", started.instanceId)
				put("kind", started.kind)
				put("pid", started.pid)
				put("endpoint", started.endpoint)
				put("profile", started.profile)
				put("shape", started.shape)
				put("scope", started.scope)
				put("store", started.store)
				put("log_file", started.logFile.toAbsolutePath().toString())
				put("detached_from_job", started.detachedFromJob)
				started.openedFile?.let { put("opened", it) }
				started.warning?.let { put("warning", it) }
			}))
		} else {
			stdout.println("instance ${started.instanceId}")
			stdout.println("kind ${started.kind}")
			stdout.println("pid ${started.pid}")
			stdout.println("endpoint ${started.endpoint}")
			stdout.println("shape ${started.shape}")
			stdout.println("scope ${started.scope}")
			stdout.println("store ${started.store}")
			stdout.println("log ${started.logFile.toAbsolutePath()}")
			started.openedFile?.let { stdout.println("opened $it") }
			started.warning?.let { stderr.println("Warning: $it") }
		}
		return CLI_EXIT_OK
	}

	private data class SpawnedDaemon(
		val pid: Long,
		val isAlive: () -> Boolean,
		val exitCode: () -> Int?,
		val destroy: () -> Unit,
		val detachedFromJob: Boolean,
		val warning: String? = null,
	)

	internal fun startDaemon(options: StartOptions): StartedDaemonInfo {
		val logsDir = Path.of(System.getProperty("user.home"), ".psd2live", "logs")
		Files.createDirectories(logsDir)
		val logFile = logsDir.resolve("server-${LOG_TIMESTAMP.format(Instant.now())}-${ProcessHandle.current().pid()}.log")
		Files.createFile(logFile)
		AppInstanceRegistry.restrictPermissions(logFile)
		val command = buildDaemonCommand(buildMcpArgs(options, includeTokenArg = false), companion = options.companion)
		val extraEnv = buildMap {
			options.token?.let { put(HeadlessMcp.ENV_TOKEN, it) }
		}
		val spawned = spawnDaemonProcess(command, logFile, extraEnv)

		val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DAEMON_STARTUP_TIMEOUT_MS)
		var endpoint: String? = null
		var token: String? = null
		var profile: String? = null
		var store: String? = null
		var instanceId: String? = null

		try {
			while (System.nanoTime() < deadline) {
				if (Files.isRegularFile(logFile)) {
					val lines = runCatching { Files.readAllLines(logFile, Charsets.UTF_8) }.getOrDefault(emptyList())
					for (line in lines) {
						when {
							line.startsWith("endpoint ") -> endpoint = line.removePrefix("endpoint ").trim()
							line.startsWith("token ") -> token = line.removePrefix("token ").trim()
							line.startsWith("profile ") -> profile = line.removePrefix("profile ").trim()
							line.startsWith("store ") -> store = line.removePrefix("store ").trim()
							line.startsWith("instance ") -> instanceId = line.removePrefix("instance ").trim()
						}
					}
					if (endpoint != null && token != null && instanceId != null) {
						break
					}
				}
				if (!spawned.isAlive()) {
					val tail = runCatching { Files.readString(logFile, Charsets.UTF_8).trim().takeLast(500) }.getOrDefault("")
					val codeSuffix = spawned.exitCode()?.let { " (code=$it)" }.orEmpty()
					throw IllegalStateException("Headless server exited prematurely$codeSuffix. Log ($logFile):\n$tail")
				}
				Thread.sleep(100L)
			}

			val readyEndpoint = endpoint
				?: throw IllegalStateException("Timed out waiting for headless server startup. See log: $logFile")
			val readyToken = token
				?: throw IllegalStateException("Headless server did not report a bearer token. See log: $logFile")
			val readyInstanceId = instanceId
				?: throw IllegalStateException("Headless server did not report an instance ID. See log: $logFile")

			// Health check via MCP initialize (and optionally open a file).
			var openedFile: String? = null
			StreamableHttpMcpClient(readyEndpoint, readyToken, timeout = Duration.ofSeconds(15), clientName = "psd2live-server").use { client ->
				client.initialize()
				val fileToOpen = options.openFile
				if (fileToOpen != null) {
					val lower = fileToOpen.fileName.toString().lowercase(Locale.ROOT)
					val op = if (lower.endsWith(".psd")) "project_import_psd" else "project_open"
					val tools = client.listTools()
					val inspectOut = if ("workspace_inspect" in tools) {
						client.callTool("workspace_inspect", buildJsonObject { putJsonObject("request") { put("scope", "project") } })
					} else {
						client.callTool("workspace_call", buildJsonObject {
							put("operation", "workspace_inspect")
							putJsonObject("request") { put("scope", "project") }
						})
					}
					val inspectData = inspectOut.structured["data"] as? JsonObject
					val state = inspectData?.get("state")?.jsonPrimitive?.contentOrNull
					val projectId = inspectData?.get("project_id")?.jsonPrimitive?.contentOrNull
					val req = buildJsonObject {
						put("path", fileToOpen.toAbsolutePath().toString())
						put("discard_unsaved", true)
						put("request_id", "server-open-${java.util.UUID.randomUUID().toString().replace("-", "")}")
						if (projectId != null) put("project_id", projectId) else put("project_id", kotlinx.serialization.json.JsonNull)
						if (state != null) put("state", state)
					}
					val outcome = if (op in tools) {
						client.callTool(op, buildJsonObject { put("request", req) })
					} else {
						client.callTool("workspace_call", buildJsonObject {
							put("operation", op)
							put("request", req)
						})
					}
					if (outcome.isError) {
						throw IllegalStateException("Server started, but failed to open $fileToOpen: ${outcome.structured}")
					}
					openedFile = fileToOpen.toAbsolutePath().toString()
				}
			}

			return StartedDaemonInfo(
				instanceId = readyInstanceId,
				kind = if (options.companion) RunningInstanceInfo.KIND_COMPANION else RunningInstanceInfo.KIND_HEADLESS,
				pid = spawned.pid,
				endpoint = readyEndpoint,
				token = readyToken,
				profile = profile ?: options.profile.key,
				shape = options.shape,
				scope = options.scope,
				store = store ?: (options.store?.toString() ?: Path.of(System.getProperty("user.home"), "psd2live-mcp").toAbsolutePath().toString()),
				logFile = logFile,
				openedFile = openedFile,
				detachedFromJob = spawned.detachedFromJob,
				warning = spawned.warning,
			)
		} catch (t: Throwable) {
			runCatching { if (spawned.isAlive()) spawned.destroy() }
			throw t
		}
	}

	private fun spawnDaemonProcess(
		command: List<String>,
		logFile: Path,
		extraEnv: Map<String, String>,
	): SpawnedDaemon {
		if (isWindows()) {
			val launched = WindowsDetachedProcess.launch(command, logFile, extraEnv)
			if (launched != null) {
				val handle = ProcessHandle.of(launched.pid).orElse(null)
				val warning = if (launched.breakawayDenied) {
					"Windows Job Object disallowed CREATE_BREAKAWAY_FROM_JOB; if your terminal reaps child processes on exit, run foreground `psd2live mcp` instead."
				} else {
					null
				}
				return SpawnedDaemon(
					pid = launched.pid,
					isAlive = { handle?.isAlive ?: ProcessHandle.of(launched.pid).map { it.isAlive }.orElse(false) },
					exitCode = { null },
					destroy = {
						(handle ?: ProcessHandle.of(launched.pid).orElse(null))?.destroy()
					},
					detachedFromJob = launched.detachedFromJob,
					warning = warning,
				)
			}
		}
		val pb = ProcessBuilder(command)
			.redirectInput(ProcessBuilder.Redirect.PIPE)
			.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()))
			.redirectErrorStream(true)
		extraEnv.forEach { (k, v) -> pb.environment()[k] = v }
		val process = pb.start()
		runCatching { process.outputStream.close() }
		return SpawnedDaemon(
			pid = process.pid(),
			isAlive = { process.isAlive },
			exitCode = { runCatching { process.exitValue() }.getOrNull() },
			destroy = { process.destroy() },
			detachedFromJob = !isWindows(),
		)
	}

	internal fun buildDaemonCommand(mcpArgs: List<String>, companion: Boolean = false): List<String> {
		val javaBin = ProcessHandle.current().info().command().orElse(
			Path.of(System.getProperty("java.home"), "bin", if (isWindows()) "java.exe" else "java").toString(),
		)
		val classpath = System.getProperty("java.class.path").orEmpty()
		val runtimeDir = System.getProperty("psd2live.runtime.dir")?.takeIf { it.isNotBlank() }
		return buildList {
			add(javaBin)
			if (!companion) {
				add("-Djava.awt.headless=true")
			} else {
				add("-Dsun.java2d.uiScale.enabled=true")
			}
			add("-Dfile.encoding=UTF-8")
			runtimeDir?.let { add("-Dpsd2live.runtime.dir=$it") }
			add("--enable-native-access=ALL-UNNAMED")
			add("--sun-misc-unsafe-memory-access=allow")
			if (classpath.isNotBlank()) {
				add("-cp")
				add(classpath)
			}
			add(if (companion) "io.github.psd2live.MainKt" else "io.github.psd2live.HeadlessMainKt")
			addAll(mcpArgs)
		}
	}

	private fun runList(args: List<String>, stdout: PrintStream, defaultJson: Boolean): Int {
		val options = parseListOptions(args, defaultJson = defaultJson) ?: run {
			stdout.println(USAGE)
			return CLI_EXIT_OK
		}
		val dir = McpTargetResolver.resolveInstancesDir(options.instancesDir)
		val instances = AppInstanceRegistry.listLiveInstances(dir)
		if (options.json) {
			stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
				put("instances", buildJsonArray {
					instances.forEach { info ->
						add(buildJsonObject {
							put("instance_id", info.instanceId)
							put("kind", info.kind)
							put("pid", info.pid)
							info.mcpEndpoint?.let { put("mcp_endpoint", it) }
							info.mcpProfile?.let { put("mcp_profile", it) }
							info.projectId?.let { put("project_id", it) }
							info.projectName?.let { put("project_name", it) }
							info.projectFile?.let { put("project_file", it) }
							put("dirty", info.dirty)
							put("started_at", info.startedAt)
							put("last_active_at", info.lastActiveAt)
						})
					}
				})
			}))
			return CLI_EXIT_OK
		}

		if (instances.isEmpty()) {
			stdout.println("No running PSD2Live instances found.")
			return CLI_EXIT_OK
		}
		stdout.println("%-30s %-8s %-8s %-6s %-24s %s".format("INSTANCE", "KIND", "PID", "DIRTY", "PROJECT", "MCP ENDPOINT"))
		instances.forEach { info ->
			val proj = info.projectName ?: info.projectFile?.let { Path.of(it).fileName?.toString() } ?: "-"
			stdout.println(
				"%-30s %-8s %-8d %-6s %-24s %s".format(
					info.instanceId.take(30),
					info.kind,
					info.pid,
					if (info.dirty) "yes" else "no",
					proj.take(24),
					info.mcpEndpoint ?: "-",
				),
			)
		}
		return CLI_EXIT_OK
	}

	private fun runStatus(args: List<String>, stdout: PrintStream, stderr: PrintStream, defaultJson: Boolean): Int {
		val options = parseStatusOptions(args, defaultJson = defaultJson) ?: run {
			stdout.println(USAGE)
			return CLI_EXIT_OK
		}
		val target = McpTargetResolver.resolve(
			endpoint = options.endpoint,
			instanceSelector = options.instance,
			projectSelector = options.project,
			token = options.token,
			instancesDir = options.instancesDir,
		)
		return StreamableHttpMcpClient(target.endpoint, target.token, timeout = Duration.ofSeconds(10), clientName = "psd2live-status").use { client ->
			val init = client.initialize()
			val tools = client.listTools()
			val projectData = runCatching {
				val out = if ("workspace_inspect" in tools) {
					client.callTool("workspace_inspect", buildJsonObject { putJsonObject("request") { put("scope", "project") } })
				} else {
					client.callTool("workspace_call", buildJsonObject {
						put("operation", "workspace_inspect")
						putJsonObject("request") { put("scope", "project") }
					})
				}
				out.structured["data"] as? JsonObject
			}.getOrNull()

			val jobsData = runCatching {
				val out = if ("job_list" in tools) {
					client.callTool("job_list", buildJsonObject { putJsonObject("request") {} })
				} else {
					client.callTool("workspace_call", buildJsonObject {
						put("operation", "job_list")
						putJsonObject("request") {}
					})
				}
				out.structured["data"] as? JsonObject
			}.getOrNull()

			val capabilitiesData = runCatching {
				val out = if ("workspace_capabilities" in tools) {
					client.callTool("workspace_capabilities", buildJsonObject { putJsonObject("request") {} })
				} else if ("workspace_call" in tools) {
					client.callTool("workspace_call", buildJsonObject {
						put("operation", "workspace_capabilities")
						putJsonObject("request") {}
					})
				} else null
				out?.takeUnless { it.isError }?.structured?.get("data") as? JsonObject
			}.getOrNull()

			val statusJson = buildJsonObject {
				put("reachable", true)
				put("endpoint", target.endpoint)
				target.instance?.let { info ->
					put("instance_id", info.instanceId)
					put("kind", info.kind)
					put("pid", info.pid)
					info.mcpProfile?.let { put("profile", it) }
				}
				init["serverInfo"]?.let { put("server_info", it) }
				put("tool_count", tools.size)
				projectData?.let { put("project", it) }
				jobsData?.let { put("jobs", it) }
				capabilitiesData?.let { put("capabilities", it) }
			}

			if (options.json) {
				stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), statusJson))
			} else {
				stdout.println("status: reachable")
				stdout.println("endpoint: ${target.endpoint}")
				target.instance?.let { stdout.println("instance: ${it.instanceId} (${it.kind}, pid=${it.pid})") }
				stdout.println("tools: ${tools.size}")
				if (projectData != null) {
					val loaded = projectData["loaded"]?.jsonPrimitive?.booleanOrNull == true
					val name = projectData["name"]?.jsonPrimitive?.contentOrNull
						?: projectData["project_id"]?.jsonPrimitive?.contentOrNull
						?: "(none)"
					val state = projectData["state"]?.jsonPrimitive?.contentOrNull ?: "-"
					stdout.println("project: ${if (loaded) name else "(none)"} (state=$state)")
				}
			val runningJobs = (jobsData?.get("items") ?: jobsData?.get("jobs"))?.jsonArray?.count {
				it.jsonObject["terminal"]?.jsonPrimitive?.booleanOrNull == false
			} ?: 0
				stdout.println("running_jobs: $runningJobs")
			}
			CLI_EXIT_OK
		}
	}

	private fun runStop(args: List<String>, stdout: PrintStream, stderr: PrintStream, defaultJson: Boolean): Int {
		val options = parseStopOptions(args, defaultJson = defaultJson) ?: run {
			stdout.println(USAGE)
			return CLI_EXIT_OK
		}
		val dir = McpTargetResolver.resolveInstancesDir(options.instancesDir)
		val live = AppInstanceRegistry.listLiveInstances(dir)
		val targets: List<RunningInstanceInfo> = when {
			options.instance != null -> {
				val needle = options.instance.trim().lowercase(Locale.ROOT)
				val found = live.filter {
					it.instanceId.lowercase(Locale.ROOT) == needle || it.pid.toString() == needle
				}
				if (found.isEmpty()) {
					throw CliConnectionException("No running instance matched --instance ${options.instance}")
				}
				found
			}
			options.all -> {
				if (options.force) live else live.filter { it.kind == RunningInstanceInfo.KIND_HEADLESS }
			}
			else -> {
				val headless = live.filter { it.kind == RunningInstanceInfo.KIND_HEADLESS }
				when {
					headless.isEmpty() -> throw CliConnectionException("No running headless PSD2Live server found.")
					headless.size == 1 -> headless
					else -> throw CliUsageException(
						"Multiple headless instances are running (${headless.joinToString { it.instanceId }}). Pass --instance <id|pid> or --all.",
					)
				}
			}
		}

		val results = targets.map { info ->
			val stopped = stopProcess(info.pid, options.force)
			if (stopped) {
				runCatching { Files.deleteIfExists(dir.resolve("${info.instanceId}.json")) }
				runCatching { Files.deleteIfExists(dir.resolve("${info.instanceId}.lock")) }
				AppInstanceRegistry.deleteTokenFile(dir, info.instanceId)
			}
			info to stopped
		}

		val allStopped = results.all { it.second }
		if (options.json) {
			stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
				put("stopped", buildJsonArray {
					results.forEach { (info, ok) ->
						add(buildJsonObject {
							put("instance_id", info.instanceId)
							put("pid", info.pid)
							put("stopped", ok)
						})
					}
				})
			}))
		} else if (results.isEmpty()) {
			stdout.println("No matching instances to stop.")
		} else {
			results.forEach { (info, ok) ->
				val status = if (ok) "stopped" else "failed to stop"
				stdout.println("${info.instanceId} (pid=${info.pid}): $status")
			}
		}
		return if (allStopped) CLI_EXIT_OK else CLI_EXIT_OPERATION_ERROR
	}

	private fun stopProcess(pid: Long, force: Boolean): Boolean {
		val handle = ProcessHandle.of(pid).orElse(null) ?: return true
		if (!handle.isAlive) return true
		if (force) {
			handle.destroyForcibly()
		} else {
			handle.destroy()
		}
		val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_GRACE_TIMEOUT_MS)
		while (handle.isAlive && System.nanoTime() < deadline) {
			Thread.sleep(100L)
		}
		if (handle.isAlive) {
			handle.destroyForcibly()
			val forceDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_000L)
			while (handle.isAlive && System.nanoTime() < forceDeadline) {
				Thread.sleep(100L)
			}
		}
		return !handle.isAlive
	}

	private fun isWindows(): Boolean =
		System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).contains("win")
}
