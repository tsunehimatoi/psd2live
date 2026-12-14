package io.github.psd2live

import io.github.psd2live.agent.AgentMcpConfig
import io.github.psd2live.agent.AgentMcpCredentials
import io.github.psd2live.agent.AgentMcpService
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.DEFAULT_MCP_PORT
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.core.CubismSdkPreviewSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch

/**
 * `psd2live mcp`: the MCP endpoint without a window, for an agent working alone. It serves the same operations as the
 * editor from the same application workspace host ([WorkspaceHost]), shown through a presentation that keeps nothing
 * on screen ([HeadlessPresentation]); no view model, Compose state or window is created. It has its own workspace
 * store (`--store`, default a `psd2live-mcp` folder in the user's home), so it never shares the editor's history or
 * instance lock. Prints the endpoint, the token and what it can do, then serves until stopped.
 */
internal object HeadlessMcp {
	internal const val USAGE = """Usage:
  psd2live mcp [--port N] [--token T] [--store DIR] [--profile core|full] [--runtime-file FILE]

Starts a headless Streamable HTTP MCP server bound to 127.0.0.1 without opening a GUI window.

Options & Defaults:
  --port N            Port to bind (default: 23871; pass 0 for an ephemeral OS-assigned port)
  --token T           Bearer token, 32..256 URL-safe chars (default: auto-generated)
  --store DIR         Isolated workspace store directory (default: ~/psd2live-mcp)
  --profile core|full Toolset mode: `core` folds ops into families; `full` exposes all ops (default: core)
  --runtime-file FILE Write connection metadata JSON to FILE (omitted by default to avoid clobbering desktop)

Stdout Handshake (for agents/scripts):
  endpoint http://127.0.0.1:<port>/mcp
  token <bearer-token>
  profile <core|full>
  store <absolute-path>
  capabilities view_sample_motion=<yes|no>

Exit codes: 0 clean shutdown, 1 startup/runtime failure, 2 usage error."""
	private const val SHUTDOWN_WATCHDOG_MILLIS = 15_000L

	internal data class Options(
		val port: Int = DEFAULT_MCP_PORT,
		val token: String? = null,
		val store: Path? = null,
		val profile: AgentToolProfile = AgentToolProfile.CORE,
		val runtimeFile: Path? = null,
	)

	/** Parses `mcp` CLI arguments, or returns null when `--help`/`-h` was requested. */
	internal fun parseOptions(arguments: List<String>): Options? {
		val rest = arguments.drop(1)
		if (rest.any { it == "--help" || it == "-h" }) return null
		val values = rest.chunked(2).associate { pair ->
			require(pair.size == 2 && pair[0] in setOf("--port", "--token", "--store", "--profile", "--runtime-file")) { USAGE }
			pair[0] to pair[1]
		}
		val port = values["--port"]?.let { raw ->
			raw.toIntOrNull()?.takeIf { it in 0..65535 } ?: throw IllegalArgumentException("Invalid port: $raw")
		} ?: DEFAULT_MCP_PORT
		val profile = values["--profile"]?.let {
			requireNotNull(AgentToolProfile.fromKey(it)) { "Unknown profile: $it" }
		} ?: AgentToolProfile.CORE
		return Options(
			port = port,
			token = values["--token"],
			store = values["--store"]?.let { Path.of(it).toAbsolutePath() },
			profile = profile,
			runtimeFile = values["--runtime-file"]?.let { Path.of(it).toAbsolutePath() },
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
		val store = parsed.store ?: Path.of(System.getProperty("user.home"), "psd2live-mcp").toAbsolutePath()
		Files.createDirectories(store)
		val presentation = HeadlessPresentation()
		val host = WorkspaceHost(presentation, store)
		presentation.attach(host)
		val operations = WorkspaceOperations(host)
		// Do not write the default ~/.psd2live/mcp-runtime.json unless explicitly requested, so a headless session
		// never overwrites a running editor's discovery metadata or mismatches its stored preferences token.
		val service = AgentMcpService(host, AgentMcpConfig(
			port = parsed.port,
			token = parsed.token ?: AgentMcpCredentials.generateToken(),
			profile = parsed.profile,
			runtimeFile = parsed.runtimeFile,
		), operations)
		val connection = service.start()
		println("endpoint ${connection.endpoint}")
		println("token ${connection.token}")
		println("profile ${parsed.profile.key}")
		println("store $store")
		// Motion sampling runs the Cubism Core, which a build may leave out; every other operation needs nothing more.
		println("capabilities view_sample_motion=${if (CubismSdkPreviewSession.coreAvailable()) "yes" else "no"}")
		System.out.flush()
		val stopped = CountDownLatch(1)
		Runtime.getRuntime().addShutdownHook(Thread({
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
			runCatching { service.close() }; runCatching { operations.close() }; runCatching { host.close() }; runCatching { presentation.close() }
			watchdog.interrupt()
			stopped.countDown()
		}, "psd2live-mcp-shutdown"))
		stopped.await()
		return 0
	}
}
