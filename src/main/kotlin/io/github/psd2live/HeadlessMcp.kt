package io.github.psd2live

import io.github.psd2live.agent.AgentCapabilityScope
import io.github.psd2live.agent.AgentMcpConfig
import io.github.psd2live.agent.AgentMcpCredentials
import io.github.psd2live.agent.AgentMcpService
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.AgentToolShape
import io.github.psd2live.agent.DEFAULT_MCP_PORT
import io.github.psd2live.application.AppInstanceRegistry
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.RunningInstanceInfo
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.application.WorkspaceViewCaptureSandbox
import io.github.psd2live.core.CubismSdkPreviewSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `psd2live mcp`: the MCP endpoint without a window, for an agent working alone. It serves the same operations as the
 * editor from the same application workspace host ([WorkspaceHost]), shown through a presentation that keeps nothing
 * on screen ([HeadlessPresentation]); no view model, Compose state or window is created. It has its own workspace
 * store (`--store`, default a `psd2live-mcp` folder in the user's home), so it never shares the editor's history or
 * instance lock. Prints the endpoint, the token and what it can do, then serves until stopped.
 */
internal object HeadlessMcp {
	internal const val ENV_PORT = "P2L_MCP_PORT"
	internal const val LEGACY_ENV_PORT = "PSD2LIVE_MCP_PORT"
	internal const val ENV_TOKEN = "P2L_MCP_TOKEN"
	internal const val LEGACY_ENV_TOKEN = "PSD2LIVE_MCP_TOKEN"
	internal const val ENV_STORE = "P2L_MCP_STORE"
	internal const val LEGACY_ENV_STORE = "PSD2LIVE_MCP_STORE"
	internal const val ENV_PROFILE = "P2L_MCP_PROFILE"
	internal const val LEGACY_ENV_PROFILE = "PSD2LIVE_MCP_PROFILE"
	internal const val ENV_SHAPE = "P2L_MCP_SHAPE"
	internal const val LEGACY_ENV_SHAPE = "PSD2LIVE_MCP_SHAPE"
	internal const val ENV_SCOPE = "P2L_MCP_SCOPE"
	internal const val LEGACY_ENV_SCOPE = "PSD2LIVE_MCP_SCOPE"
	internal const val ENV_STRICT_SCOPE = "P2L_MCP_STRICT_SCOPE"
	internal const val LEGACY_ENV_STRICT_SCOPE = "PSD2LIVE_MCP_STRICT_SCOPE"
	internal const val ENV_CAPTURE_DIR = "P2L_MCP_CAPTURE_DIR"
	internal const val LEGACY_ENV_CAPTURE_DIR = "PSD2LIVE_MCP_CAPTURE_DIR"
	internal const val ENV_RUNTIME_FILE = "P2L_MCP_RUNTIME_FILE"
	internal const val LEGACY_ENV_RUNTIME_FILE = "PSD2LIVE_MCP_RUNTIME_FILE"
	internal const val ENV_PID_FILE = "P2L_MCP_PID_FILE"
	internal const val LEGACY_ENV_PID_FILE = "PSD2LIVE_MCP_PID_FILE"
	internal const val ENV_LOCALE = "P2L_LOCALE"
	internal const val LEGACY_ENV_LOCALE = "PSD2LIVE_LOCALE"
	internal const val ENV_PARENT_PID = "P2L_MCP_PARENT_PID"
	internal const val LEGACY_ENV_PARENT_PID = "PSD2LIVE_MCP_PARENT_PID"
	internal const val ENV_IDLE_TIMEOUT = "P2L_MCP_IDLE_TIMEOUT"
	internal const val LEGACY_ENV_IDLE_TIMEOUT = "PSD2LIVE_MCP_IDLE_TIMEOUT"
	internal const val ENV_INSTANCES_DIR = "P2L_MCP_INSTANCES_DIR"
	internal const val LEGACY_ENV_INSTANCES_DIR = "PSD2LIVE_MCP_INSTANCES_DIR"

	internal const val USAGE = """Usage:
  p2l mcp [--port N] [--token T] [--store DIR] [--profile core|full] [--shape minimal|grouped|flat]
          [--scope cubism|p2lrt|all] [--strict-scope] [--capture-dir DIR]
          [--runtime-file FILE] [--pid-file FILE] [--instances-dir DIR] [--no-register-instance]
          [--locale TAG] [--parent-pid PID] [--idle-timeout SEC]
  p2l mcp stdio [--instance ID | --project PATH | --endpoint URL] [--token T]

Starts a headless Streamable HTTP MCP server bound to 127.0.0.1 without opening a GUI window.
All options can also be provided via environment variables (CLI flags take precedence; legacy PSD2LIVE_* names also work).

Options & Defaults:
  --port N               Port to bind (env: P2L_MCP_PORT; default: 23871; 0 for ephemeral)
  --token T              Bearer token, 32..256 URL-safe chars (env: P2L_MCP_TOKEN; default: auto-generated)
  --store DIR            Isolated workspace store directory (env: P2L_MCP_STORE; default: ~/psd2live-mcp)
  --profile core|full    Legacy alias for toolset shape: `core`->grouped, `full`->flat (env: P2L_MCP_PROFILE; default: core)
  --shape S              Toolset shape: minimal|grouped|flat (env: P2L_MCP_SHAPE; default: grouped)
  --scope S              Capability scope: cubism|p2lrt|all (env: P2L_MCP_SCOPE; default: all)
  --strict-scope         Reject out-of-scope operations even via workspace_call (env: P2L_MCP_STRICT_SCOPE)
  --capture-dir DIR      Sandbox directory for file-mode view captures (env: P2L_MCP_CAPTURE_DIR)
  --runtime-file FILE    Write connection metadata JSON to FILE (env: P2L_MCP_RUNTIME_FILE; omitted by default)
  --pid-file FILE        Write current PID to FILE and remove on exit (env: P2L_MCP_PID_FILE)
  --instances-dir DIR    Multi-instance registry directory (env: P2L_MCP_INSTANCES_DIR; default: ~/.psd2live/instances)
  --no-register-instance Do not publish this headless process to the shared multi-instance registry
  --locale TAG           Locale tag such as en, zh-CN, ja, ko (env: P2L_LOCALE; default: JVM locale)
  --parent-pid PID       Exit cleanly when parent process PID terminates (env: P2L_MCP_PARENT_PID)
  --idle-timeout SEC     Exit cleanly after SEC seconds with no MCP requests or running jobs (env: P2L_MCP_IDLE_TIMEOUT)

Stdout Handshake (for agents/scripts):
  endpoint http://127.0.0.1:<port>/mcp
  token <bearer-token>
  profile <core|full>
  store <absolute-path>
  capabilities view_sample_motion=<yes|no>
  instance <instance-id>

Exit codes: 0 clean shutdown, 1 startup/runtime failure, 2 usage error."""
	private const val SHUTDOWN_WATCHDOG_MILLIS = 15_000L
	private const val MONITOR_POLL_MILLIS = 1_000L

	private val SUPPORTED_VALUE_FLAGS = setOf(
		"--port", "--token", "--store", "--profile", "--shape", "--scope", "--capture-dir",
		"--runtime-file", "--pid-file", "--instances-dir", "--locale", "--parent-pid", "--idle-timeout",
	)
	private val SUPPORTED_BOOL_FLAGS = setOf("--no-register-instance", "--strict-scope")
	internal val VALID_SHAPES = setOf("minimal", "grouped", "flat")
	internal val VALID_SCOPES = setOf("cubism", "p2lrt", "all")

	internal data class Options(
		val port: Int = DEFAULT_MCP_PORT,
		val token: String? = null,
		val store: Path? = null,
		val profile: AgentToolProfile = AgentToolProfile.CORE,
		val shape: String = "grouped",
		val scope: String = "all",
		val strictScope: Boolean = false,
		val captureDir: Path? = null,
		val runtimeFile: Path? = null,
		val pidFile: Path? = null,
		val instancesDir: Path? = null,
		val registerInstance: Boolean = true,
		val locale: Locale? = null,
		val parentPid: Long? = null,
		val idleTimeoutSeconds: Long? = null,
	)

	internal fun normalizeShape(raw: String): Pair<String, AgentToolProfile> = when (raw.trim().lowercase(Locale.ROOT)) {
		"minimal" -> "minimal" to AgentToolProfile.CORE
		"grouped", "core" -> "grouped" to AgentToolProfile.CORE
		"flat", "full" -> "flat" to AgentToolProfile.FULL
		else -> throw IllegalArgumentException("Unknown shape/profile: $raw (expected minimal, grouped, flat, core, or full)")
	}

	internal fun normalizeScope(raw: String): String {
		val normalized = raw.trim().lowercase(Locale.ROOT)
		require(normalized in VALID_SCOPES) { "Unknown scope: $raw (expected cubism, p2lrt, or all)" }
		return normalized
	}

	private fun parseEnvBoolean(raw: String?): Boolean =
		raw?.trim()?.lowercase(Locale.ROOT) in setOf("1", "true", "yes", "on")

	/** Parses `mcp` CLI arguments with environment fallbacks, or returns null when `--help`/`-h` was requested. */
	internal fun parseOptions(arguments: List<String>, env: Map<String, String> = System.getenv()): Options? {
		val rest = arguments.drop(1)
		if (rest.any { it == "--help" || it == "-h" }) return null
		val values = LinkedHashMap<String, String>()
		val flags = LinkedHashSet<String>()
		var index = 0
		while (index < rest.size) {
			val arg = rest[index]
			if (arg in SUPPORTED_BOOL_FLAGS) {
				flags += arg
				index++
			} else if (arg in SUPPORTED_VALUE_FLAGS) {
				require(index + 1 < rest.size) { USAGE }
				values[arg] = rest[index + 1]
				index += 2
			} else {
				throw IllegalArgumentException(USAGE)
			}
		}
		val resolveOption: (String, String, String) -> String? = { flag, primaryEnv, legacyEnv ->
			values[flag] ?: io.github.psd2live.util.P2lEnv.env(primaryEnv, legacyEnv, env)
		}

		val port = resolveOption("--port", ENV_PORT, LEGACY_ENV_PORT)?.let { raw ->
			raw.toIntOrNull()?.takeIf { it in 0..65535 } ?: throw IllegalArgumentException("Invalid port: $raw")
		} ?: DEFAULT_MCP_PORT
		val rawShapeOrProfile = values["--shape"]
			?: values["--profile"]
			?: io.github.psd2live.util.P2lEnv.env(ENV_SHAPE, LEGACY_ENV_SHAPE, env)
			?: io.github.psd2live.util.P2lEnv.env(ENV_PROFILE, LEGACY_ENV_PROFILE, env)
		val (shape, profile) = if (rawShapeOrProfile != null) {
			normalizeShape(rawShapeOrProfile)
		} else {
			"grouped" to AgentToolProfile.CORE
		}
		val scope = resolveOption("--scope", ENV_SCOPE, LEGACY_ENV_SCOPE)?.let(::normalizeScope) ?: "all"
		val strictScope = "--strict-scope" in flags ||
			parseEnvBoolean(io.github.psd2live.util.P2lEnv.env(ENV_STRICT_SCOPE, LEGACY_ENV_STRICT_SCOPE, env))
		val captureDir = resolveOption("--capture-dir", ENV_CAPTURE_DIR, LEGACY_ENV_CAPTURE_DIR)?.let { Path.of(it).toAbsolutePath() }
		val locale = resolveOption("--locale", ENV_LOCALE, LEGACY_ENV_LOCALE)?.let { raw ->
			val parsed = Locale.forLanguageTag(raw.replace('_', '-'))
			require(parsed.language.isNotEmpty()) { "Invalid locale: $raw" }
			parsed
		}
		val parentPid = resolveOption("--parent-pid", ENV_PARENT_PID, LEGACY_ENV_PARENT_PID)?.let { raw ->
			raw.toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("Invalid parent PID: $raw")
		}
		val idleTimeoutSeconds = resolveOption("--idle-timeout", ENV_IDLE_TIMEOUT, LEGACY_ENV_IDLE_TIMEOUT)?.let { raw ->
			raw.toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("Invalid idle timeout: $raw")
		}
		return Options(
			port = port,
			token = resolveOption("--token", ENV_TOKEN, LEGACY_ENV_TOKEN),
			store = resolveOption("--store", ENV_STORE, LEGACY_ENV_STORE)?.let { Path.of(it).toAbsolutePath() },
			profile = profile,
			shape = shape,
			scope = scope,
			strictScope = strictScope,
			captureDir = captureDir,
			runtimeFile = resolveOption("--runtime-file", ENV_RUNTIME_FILE, LEGACY_ENV_RUNTIME_FILE)?.let { Path.of(it).toAbsolutePath() },
			pidFile = resolveOption("--pid-file", ENV_PID_FILE, LEGACY_ENV_PID_FILE)?.let { Path.of(it).toAbsolutePath() },
			instancesDir = resolveOption("--instances-dir", ENV_INSTANCES_DIR, LEGACY_ENV_INSTANCES_DIR)?.let { Path.of(it).toAbsolutePath() },
			registerInstance = "--no-register-instance" !in flags,
			locale = locale,
			parentPid = parentPid,
			idleTimeoutSeconds = idleTimeoutSeconds,
		)
	}

	fun run(arguments: List<String>): Int {
		// Views render with AWT images on the CPU; nothing needs a display.
		System.setProperty("java.awt.headless", "true")
		val parsed = try {
			parseOptions(arguments) ?: run {
				println(USAGE)
				return 0
			}
		} catch (failure: IllegalArgumentException) {
			System.err.println(failure.message)
			if (failure.message != USAGE) System.err.println(USAGE)
			return 2
		}
		parsed.locale?.let { Locale.setDefault(it) }
		val store = parsed.store ?: Path.of(System.getProperty("user.home"), "psd2live-mcp").toAbsolutePath()
		Files.createDirectories(store)
		val instanceId = AppInstanceRegistry.newInstanceId(RunningInstanceInfo.KIND_HEADLESS)
		val instanceRegistry = if (parsed.registerInstance) {
			AppInstanceRegistry(
				directory = parsed.instancesDir ?: AppInstanceRegistry.defaultDirectory(),
				currentInstanceId = instanceId,
				kind = RunningInstanceInfo.KIND_HEADLESS,
			)
		} else {
			null
		}
		val presentation = HeadlessPresentation()
		val host = WorkspaceHost(presentation, store, instanceId = instanceId, instanceRegistry = instanceRegistry)
		presentation.attach(host, instanceRegistry)
		val operations = WorkspaceOperations(
			workspace = host,
			instanceRegistry = instanceRegistry,
			captureDirectory = parsed.captureDir ?: WorkspaceViewCaptureSandbox.defaultCaptureDirectory(),
		)
		val shape = AgentToolShape.fromKey(parsed.shape) ?: AgentToolShape.fromProfile(parsed.profile)
		val scope = AgentCapabilityScope.fromKey(parsed.scope) ?: AgentCapabilityScope.ALL
		// Do not write the default ~/.psd2live/mcp-runtime.json unless explicitly requested, so a headless session
		// never overwrites a running editor's discovery metadata or mismatches its stored preferences token.
		val service = AgentMcpService(host, AgentMcpConfig(
			port = parsed.port,
			token = parsed.token ?: AgentMcpCredentials.generateToken(),
			profile = parsed.profile,
			runtimeFile = parsed.runtimeFile,
			shape = shape,
			scope = scope,
			strictScope = parsed.strictScope,
			captureDirectory = parsed.captureDir,
		), operations)
		val connection = service.start()
		// Write owner-only token file before publishing endpoint so CLI clients discovering the instance can authenticate immediately.
		instanceRegistry?.writeToken(connection.token)
		instanceRegistry?.updateMcp(connection.endpoint, parsed.profile.key)
		parsed.pidFile?.let { file ->
			file.parent?.let { Files.createDirectories(it) }
			Files.writeString(file, ProcessHandle.current().pid().toString())
		}
		println("endpoint ${connection.endpoint}")
		println("token ${connection.token}")
		println("profile ${parsed.profile.key}")
		println("store $store")
		// Motion sampling runs the Cubism Core, which a build may leave out; every other operation needs nothing more.
		println("capabilities view_sample_motion=${if (CubismSdkPreviewSession.coreAvailable()) "yes" else "no"}")
		println("instance $instanceId")
		System.out.flush()

		val stopped = CountDownLatch(1)
		val shuttingDown = AtomicBoolean(false)
		val performShutdown = Runnable {
			if (!shuttingDown.compareAndSet(false, true)) return@Runnable
			val watchdog = Thread({
				try {
					Thread.sleep(SHUTDOWN_WATCHDOG_MILLIS)
				} catch (_: InterruptedException) {
					return@Thread
				}
				System.err.println("Headless MCP did not exit within ${SHUTDOWN_WATCHDOG_MILLIS / 1000} s; halting.")
				Runtime.getRuntime().halt(1)
			}, "psd2live-mcp-exit-watchdog").apply { isDaemon = true }
			watchdog.start()
			runCatching { service.close() }
			runCatching { operations.close() }
			runCatching { host.close() }
			runCatching { presentation.close() }
			runCatching { instanceRegistry?.deleteToken() }
			runCatching { instanceRegistry?.close() }
			parsed.pidFile?.let { runCatching { Files.deleteIfExists(it) } }
			watchdog.interrupt()
			stopped.countDown()
		}

		val shutdownHook = Thread(performShutdown, "psd2live-mcp-shutdown")
		Runtime.getRuntime().addShutdownHook(shutdownHook)

		if (parsed.parentPid != null || parsed.idleTimeoutSeconds != null) {
			val idleNanos = parsed.idleTimeoutSeconds?.let { it * 1_000_000_000L }
			Thread({
				while (stopped.count > 0) {
					try {
						Thread.sleep(MONITOR_POLL_MILLIS)
					} catch (_: InterruptedException) {
						return@Thread
					}
					if (parsed.parentPid != null) {
						val alive = ProcessHandle.of(parsed.parentPid).map { it.isAlive }.orElse(false)
						if (!alive) {
							System.err.println("Parent process ${parsed.parentPid} exited; shutting down headless MCP.")
							performShutdown.run()
							return@Thread
						}
					}
					if (idleNanos != null && !service.hasInFlightRequests() && !host.snapshot().busy) {
						val idleFor = System.nanoTime() - service.lastActivityNanos
						if (idleFor >= idleNanos) {
							System.err.println("Headless MCP idle for ${parsed.idleTimeoutSeconds}s; shutting down.")
							performShutdown.run()
							return@Thread
						}
					}
				}
			}, "psd2live-mcp-lifecycle-monitor").apply { isDaemon = true }.start()
		}

		stopped.await()
		runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
		return 0
	}
}
