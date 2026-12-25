package io.github.psd2live

import io.github.psd2live.agent.AgentMcpCredentials
import io.github.psd2live.agent.defaultMcpRuntimeFile
import io.github.psd2live.application.AppInstanceRegistry
import io.github.psd2live.application.RunningInstanceInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.InputStream
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.Locale
import java.util.UUID
import io.github.psd2live.util.AppPreferences

internal const val CLI_EXIT_OK = 0
internal const val CLI_EXIT_OPERATION_ERROR = 1
internal const val CLI_EXIT_USAGE_ERROR = 2
internal const val CLI_EXIT_CONNECTION_ERROR = 3

internal class CliUsageException(message: String) : IllegalArgumentException(message)
internal class CliConnectionException(message: String, val httpStatus: Int? = null) : RuntimeException(message)

internal data class ResolvedMcpTarget(
	val endpoint: String,
	val token: String,
	val instance: RunningInstanceInfo? = null,
)

/**
 * Shared instance/token discovery and local-only URL validation for `server`, `call`, and `mcp stdio`.
 */
internal object McpTargetResolver {
	internal const val ENV_ENDPOINT = "P2L_MCP_ENDPOINT"
	internal const val LEGACY_ENV_ENDPOINT = "PSD2LIVE_MCP_ENDPOINT"
	internal const val ENV_TOKEN = "P2L_MCP_TOKEN"
	internal const val LEGACY_ENV_TOKEN = "PSD2LIVE_MCP_TOKEN"
	internal const val ENV_INSTANCE = "P2L_MCP_INSTANCE"
	internal const val LEGACY_ENV_INSTANCE = "PSD2LIVE_MCP_INSTANCE"
	internal const val ENV_PROJECT = "P2L_MCP_PROJECT"
	internal const val LEGACY_ENV_PROJECT = "PSD2LIVE_MCP_PROJECT"
	internal const val ENV_INSTANCES_DIR = "P2L_MCP_INSTANCES_DIR"
	internal const val LEGACY_ENV_INSTANCES_DIR = "PSD2LIVE_MCP_INSTANCES_DIR"
	internal const val ENV_RUNTIME_FILE = "P2L_MCP_RUNTIME_FILE"
	internal const val LEGACY_ENV_RUNTIME_FILE = "PSD2LIVE_MCP_RUNTIME_FILE"

	private val LOCAL_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")

	fun requireLocalEndpoint(endpoint: String): String {
		val uri = try {
			URI(endpoint)
		} catch (e: Exception) {
			throw CliUsageException("Invalid MCP endpoint URL: $endpoint")
		}
		val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
		if (uri.scheme?.lowercase(Locale.ROOT) != "http" || host !in LOCAL_HOSTS) {
			throw CliUsageException("MCP endpoint must be an http URL on 127.0.0.1, localhost, or ::1: $endpoint")
		}
		return endpoint
	}

	fun resolveInstancesDir(explicit: Path?, env: Map<String, String> = System.getenv()): Path =
		explicit ?: io.github.psd2live.util.P2lEnv.env(ENV_INSTANCES_DIR, LEGACY_ENV_INSTANCES_DIR, env)?.let { Path.of(it).toAbsolutePath() }
			?: AppInstanceRegistry.defaultDirectory()

	fun resolveRuntimeFile(env: Map<String, String> = System.getenv()): Path =
		io.github.psd2live.util.P2lEnv.env(ENV_RUNTIME_FILE, LEGACY_ENV_RUNTIME_FILE, env)?.let { Path.of(it).toAbsolutePath() }
			?: defaultMcpRuntimeFile()

	/**
	 * Resolves the target MCP endpoint and bearer token.
	 *
	 * Priority:
	 * 1. Explicit `--endpoint` (or `PSD2LIVE_MCP_ENDPOINT` when no `--instance`/`--project` selector is set)
	 * 2. `--instance` (or `PSD2LIVE_MCP_INSTANCE`) matching instance ID or PID
	 * 3. `--project` (or `PSD2LIVE_MCP_PROJECT`) matching open project path or name
	 * 4. Active GUI instance (`kind == "gui"`)
	 * 5. Sole headless instance (`kind == "headless"`)
	 * 6. Live `~/.psd2live/mcp-runtime.json` fallback
	 */
	fun resolve(
		endpoint: String? = null,
		instanceSelector: String? = null,
		projectSelector: String? = null,
		token: String? = null,
		instancesDir: Path? = null,
		env: Map<String, String> = System.getenv(),
		instancesProvider: (Path) -> List<RunningInstanceInfo> = { dir -> AppInstanceRegistry.listLiveInstances(dir) },
		tokenFileReader: (Path, String) -> String? = { dir, id -> AppInstanceRegistry.readTokenFile(dir, id) },
		runtimeReader: () -> Pair<String, String?>? = { readLiveRuntimeFile(resolveRuntimeFile(env)) },
		preferencesTokenReader: () -> String? = ::readSavedPreferencesToken,
	): ResolvedMcpTarget {
		val dir = resolveInstancesDir(instancesDir, env)
		val explicitEndpoint = endpoint?.trim()?.takeIf { it.isNotEmpty() }
		val explicitToken = token?.trim()?.takeIf { it.isNotEmpty() }
			?: io.github.psd2live.util.P2lEnv.env(ENV_TOKEN, LEGACY_ENV_TOKEN, env)
		val effInstance = instanceSelector?.trim()?.takeIf { it.isNotEmpty() }
			?: io.github.psd2live.util.P2lEnv.env(ENV_INSTANCE, LEGACY_ENV_INSTANCE, env)
		val effProject = projectSelector?.trim()?.takeIf { it.isNotEmpty() }
			?: io.github.psd2live.util.P2lEnv.env(ENV_PROJECT, LEGACY_ENV_PROJECT, env)

		val live = instancesProvider(dir)
		val withMcp = live.filter { !it.mcpEndpoint.isNullOrBlank() }

		if (explicitEndpoint != null) {
			val safeEndpoint = requireLocalEndpoint(explicitEndpoint)
			val matched = withMcp.firstOrNull { it.mcpEndpoint == safeEndpoint }
			val resolvedToken = resolveToken(explicitToken, matched, dir, safeEndpoint, tokenFileReader, runtimeReader, preferencesTokenReader)
				?: throw CliConnectionException("MCP bearer token not found for $safeEndpoint. Pass --token or set $ENV_TOKEN.")
			return ResolvedMcpTarget(safeEndpoint, resolvedToken, matched)
		}

		val envEndpoint = io.github.psd2live.util.P2lEnv.env(ENV_ENDPOINT, LEGACY_ENV_ENDPOINT, env)
		if (envEndpoint != null && effInstance == null && effProject == null) {
			val safeEndpoint = requireLocalEndpoint(envEndpoint)
			val matched = withMcp.firstOrNull { it.mcpEndpoint == safeEndpoint }
			val resolvedToken = resolveToken(explicitToken, matched, dir, safeEndpoint, tokenFileReader, runtimeReader, preferencesTokenReader)
				?: throw CliConnectionException("MCP bearer token not found for $safeEndpoint. Pass --token or set $ENV_TOKEN.")
			return ResolvedMcpTarget(safeEndpoint, resolvedToken, matched)
		}

		val chosen = selectInstance(withMcp, effInstance, effProject)
		if (chosen != null) {
			val safeEndpoint = requireLocalEndpoint(chosen.mcpEndpoint!!)
			val resolvedToken = resolveToken(explicitToken, chosen, dir, safeEndpoint, tokenFileReader, runtimeReader, preferencesTokenReader)
				?: throw CliConnectionException("MCP bearer token not found for instance ${chosen.instanceId}. Pass --token or set $ENV_TOKEN.")
			return ResolvedMcpTarget(safeEndpoint, resolvedToken, chosen)
		}

		if (effInstance != null || effProject != null) {
			val criteria = listOfNotNull(
				effInstance?.let { "instance=$it" },
				effProject?.let { "project=$it" },
			).joinToString(", ")
			throw CliConnectionException("No running PSD2Live instance with MCP matched ($criteria).")
		}

		val runtime = runtimeReader()
		if (runtime != null) {
			val safeEndpoint = requireLocalEndpoint(runtime.first)
			val resolvedToken = explicitToken ?: runtime.second ?: preferencesTokenReader()
				?: throw CliConnectionException("MCP bearer token not found for $safeEndpoint. Pass --token or set $ENV_TOKEN.")
			return ResolvedMcpTarget(safeEndpoint, resolvedToken, null)
		}

		throw CliConnectionException(
			"No running PSD2Live MCP instance found. Start one with `p2l server start --daemon` or pass `--auto-start` / `--endpoint`.",
		)
	}

	internal fun selectInstance(
		instances: List<RunningInstanceInfo>,
		instanceSelector: String? = null,
		projectSelector: String? = null,
	): RunningInstanceInfo? {
		val withMcp = instances.filter { !it.mcpEndpoint.isNullOrBlank() }
		if (withMcp.isEmpty()) return null

		if (instanceSelector != null) {
			val needle = instanceSelector.trim().lowercase(Locale.ROOT)
			return withMcp.firstOrNull {
				it.instanceId.lowercase(Locale.ROOT) == needle || it.pid.toString() == needle
			}
		}

		if (projectSelector != null) {
			val needle = projectSelector.trim()
			val normalizedNeedle = runCatching { AppInstanceRegistry.normalizePathKey(Path.of(needle)) }.getOrNull()
			val lowerNeedle = needle.lowercase(Locale.ROOT)
			return withMcp.firstOrNull { info ->
				val fileMatch = info.projectFile?.let { pf ->
					(normalizedNeedle != null && AppInstanceRegistry.normalizePathKey(Path.of(pf)) == normalizedNeedle) ||
						pf.lowercase(Locale.ROOT).contains(lowerNeedle)
				} == true
				val nameMatch = info.projectName?.lowercase(Locale.ROOT)?.contains(lowerNeedle) == true
				fileMatch || nameMatch
			}
		}

		// Priority: active GUI instance > active companion instance > sole headless instance.
		val guiInstances = withMcp.filter { it.kind == RunningInstanceInfo.KIND_GUI }
		if (guiInstances.isNotEmpty()) {
			return guiInstances.maxByOrNull { it.lastActiveAt }
		}

		val companionInstances = withMcp.filter { it.kind == RunningInstanceInfo.KIND_COMPANION }
		if (companionInstances.isNotEmpty()) {
			return companionInstances.maxByOrNull { it.lastActiveAt }
		}

		val headlessInstances = withMcp.filter { it.kind == RunningInstanceInfo.KIND_HEADLESS }
		if (headlessInstances.size == 1) {
			return headlessInstances.single()
		}
		if (headlessInstances.size > 1) {
			val ids = headlessInstances.joinToString(", ") { "${it.instanceId} (pid=${it.pid}, ${it.mcpEndpoint})" }
			throw CliConnectionException(
				"Multiple headless PSD2Live instances are running and no GUI instance is active. " +
					"Specify --instance <id|pid> or --project <path>. Running: $ids",
			)
		}
		return withMcp.maxByOrNull { it.lastActiveAt }
	}

	private fun resolveToken(
		explicitToken: String?,
		instance: RunningInstanceInfo?,
		instancesDir: Path,
		endpoint: String,
		tokenFileReader: (Path, String) -> String?,
		runtimeReader: () -> Pair<String, String?>?,
		preferencesTokenReader: () -> String?,
	): String? {
		if (!explicitToken.isNullOrBlank()) return explicitToken
		if (instance != null) {
			tokenFileReader(instancesDir, instance.instanceId)?.let { return it }
		}
		val runtime = runtimeReader()
		if (runtime != null && runtime.first == endpoint && !runtime.second.isNullOrBlank()) {
			return runtime.second
		}
		preferencesTokenReader()?.let { return it }
		return runtime?.second
	}

	internal fun readLiveRuntimeFile(path: Path): Pair<String, String?>? = runCatching {
		if (!Files.isRegularFile(path)) return null
		val obj = Json.parseToJsonElement(Files.readString(path, Charsets.UTF_8)).jsonObject
		val pid = obj["pid"]?.jsonPrimitive?.longOrNull ?: return null
		if (!AppInstanceRegistry.defaultIsProcessAlive(pid, "")) return null
		val endpoint = obj["endpoint"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
		val token = obj["token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
		endpoint to token
	}.getOrNull()

	internal fun readSavedPreferencesToken(): String? = runCatching {
		val root = AppPreferences.userRoot()
		val nodePath = AgentMcpCredentials::class.java.name
			.substringBeforeLast('.', "")
			.replace('.', '/')
			.ifEmpty { "<unnamed>" }
		if (!root.nodeExists(nodePath)) return null
		root.node(nodePath)
			.get("agent_mcp_bearer_token", null)
			?.trim()
			?.takeIf { it.isNotEmpty() }
	}.getOrNull()
}

/**
 * Lightweight Streamable HTTP JSON-RPC 2.0 client for talking to a local PSD2Live MCP server.
 */
internal class StreamableHttpMcpClient(
	private val endpoint: String,
	private val token: String,
	private val timeout: Duration = Duration.ofSeconds(60),
	private val extraHeaders: Map<String, String> = emptyMap(),
	private val clientName: String = "psd2live-cli",
) : AutoCloseable {
	private val http: HttpClient = HttpClient.newBuilder()
		.version(HttpClient.Version.HTTP_1_1)
		.connectTimeout(Duration.ofSeconds(5))
		.build()
	private var sessionId: String? = null
	private var protocolVersion: String = "2025-03-26"
	private var nextId: Long = 1L
	private var cachedTools: Map<String, JsonObject>? = null

	data class ToolCallOutcome(
		val structured: JsonObject,
		val isError: Boolean,
		val images: List<ImagePart>,
	)

	data class ImagePart(
		val mimeType: String,
		val base64Data: String,
	)

	fun initialize(): JsonObject {
		val params = buildJsonObject {
			put("protocolVersion", protocolVersion)
			putJsonObject("capabilities") {}
			putJsonObject("clientInfo") {
				put("name", clientName)
				put("version", AppVersion.value)
			}
		}
		val result = rpc("initialize", params, autoInit = false)
		result["protocolVersion"]?.jsonPrimitive?.contentOrNull?.let { protocolVersion = it }
		postJsonRpc(buildJsonObject {
			put("jsonrpc", "2.0")
			put("method", "notifications/initialized")
		})
		return result
	}

	fun listTools(): Map<String, JsonObject> {
		cachedTools?.let { return it }
		val result = rpc("tools/list", JsonObject(emptyMap()))
		val map = LinkedHashMap<String, JsonObject>()
		result["tools"]?.jsonArray?.forEach { item ->
			val tool = item.jsonObject
			val name = tool["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
			map[name] = tool
		}
		cachedTools = map
		return map
	}

	fun callTool(toolName: String, arguments: JsonObject): ToolCallOutcome {
		val result = rpc("tools/call", buildJsonObject {
			put("name", toolName)
			put("arguments", arguments)
		})
		val content = result["content"]?.jsonArray.orEmpty()
		val images = content.mapNotNull { part ->
			val obj = part as? JsonObject ?: return@mapNotNull null
			if (obj["type"]?.jsonPrimitive?.contentOrNull != "image") return@mapNotNull null
			val data = obj["data"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
			val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull ?: "image/png"
			ImagePart(mime, data)
		}
		val isError = result["isError"]?.jsonPrimitive?.booleanOrNull == true
		val structured = result["structuredContent"] as? JsonObject ?: run {
			val text = content.mapNotNull { (it as? JsonObject)?.takeIf { o -> o["type"]?.jsonPrimitive?.contentOrNull == "text" }?.get("text")?.jsonPrimitive?.contentOrNull }
				.joinToString("\n")
			runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse {
				buildJsonObject {
					put("ok", !isError)
					putJsonObject("data") { put("text", text) }
				}
			}
		}
		return ToolCallOutcome(structured = structured, isError = isError, images = images)
	}

	fun rpc(method: String, params: JsonObject, autoInit: Boolean = true): JsonObject {
		if (autoInit && sessionId == null && method != "initialize") {
			initialize()
		}
		val id = nextId++
		val payload = buildJsonObject {
			put("jsonrpc", "2.0")
			put("id", id)
			put("method", method)
			put("params", params)
		}
		val reply = postJsonRpc(payload)
			?: throw CliConnectionException("No JSON-RPC response received for $method from $endpoint")
		val error = reply["error"] as? JsonObject
		if (error != null) {
			val msg = error["message"]?.jsonPrimitive?.contentOrNull ?: error.toString()
			throw CliConnectionException("MCP $method failed: $msg")
		}
		return reply["result"] as? JsonObject
			?: throw CliConnectionException("MCP $method returned non-object result")
	}

	internal fun postRaw(body: String): HttpResponse<String> {
		val builder = HttpRequest.newBuilder(URI(endpoint))
			.timeout(timeout)
			.header("Accept", "application/json, text/event-stream")
			.header("Authorization", "Bearer $token")
			.header("Content-Type", "application/json")
			.header("MCP-Protocol-Version", protocolVersion)
			.POST(HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8))
		sessionId?.let { builder.header("Mcp-Session-Id", it) }
		extraHeaders.forEach { (k, v) -> builder.header(k, v) }
		val response = try {
			http.send(builder.build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
		} catch (e: Exception) {
			throw CliConnectionException("Cannot reach PSD2Live MCP at $endpoint: ${e.message ?: e.javaClass.simpleName}")
		}
		response.headers().firstValue("mcp-session-id").ifPresent { sessionId = it }
		if (response.statusCode() in setOf(401, 403)) {
			throw CliConnectionException(
				"Authentication failed (HTTP ${response.statusCode()}) for $endpoint. Check your bearer token.",
				httpStatus = response.statusCode(),
			)
		}
		if (response.statusCode() !in 200..299) {
			val detail = response.body().trim().take(300)
			throw CliConnectionException(
				"PSD2Live MCP returned HTTP ${response.statusCode()}" + if (detail.isNotEmpty()) ": $detail" else "",
				httpStatus = response.statusCode(),
			)
		}
		return response
	}

	private fun postJsonRpc(message: JsonObject): JsonObject? {
		val response = postRaw(message.toString())
		val body = response.body().trim()
		if (body.isEmpty()) return null
		val contentType = response.headers().firstValue("content-type").orElse("").lowercase(Locale.ROOT)
		return parseJsonRpcBody(body, contentType)
	}

	override fun close() {
		val sid = sessionId ?: return
		sessionId = null
		runCatching {
			val request = HttpRequest.newBuilder(URI(endpoint))
				.timeout(Duration.ofSeconds(2))
				.header("Authorization", "Bearer $token")
				.header("Mcp-Session-Id", sid)
				.header("MCP-Protocol-Version", protocolVersion)
				.DELETE()
				.build()
			http.send(request, HttpResponse.BodyHandlers.discarding())
		}
	}

	companion object {
		internal fun parseJsonRpcBody(body: String, contentType: String): JsonObject? {
			if (!contentType.contains("text/event-stream")) {
				return Json.parseToJsonElement(body).jsonObject
			}
			var lastReply: JsonObject? = null
			val eventData = StringBuilder()
			fun flush() {
				val payload = eventData.toString().trim()
				eventData.setLength(0)
				if (payload.isEmpty()) return
				val parsed = runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return
				if ("id" in parsed) lastReply = parsed
			}
			for (line in body.lineSequence()) {
				if (line.startsWith("data:")) {
					if (eventData.isNotEmpty()) eventData.append('\n')
					eventData.append(line.removePrefix("data:").trimStart())
				} else if (line.isBlank()) {
					flush()
				}
			}
			flush()
			return lastReply
		}
	}
}

/**
 * `psd2live call <operation>` (`mcp2cli` style): calls any PSD2Live MCP operation directly from the shell.
 *
 * Prints clean JSON to stdout, status/progress to stderr, and auto-saves any returned `ImageContent` PNGs to `--out-dir`
 * (never dumping raw Base64 to stdout unless `--inline-images` is explicitly requested).
 */
internal object CallCli {
	internal const val USAGE = """Usage:
  p2l call <operation> [options] [--key value ...]

Calls a PSD2Live operation over Streamable HTTP MCP and prints clean JSON to stdout.

Target Options:
  --endpoint URL         Target MCP endpoint (overrides instance discovery)
  --instance ID|PID      Target a specific running instance by ID or PID
  --project NAME|PATH    Target the instance with a matching open project
  --token TOKEN          Bearer token (default: instance .token file, env, or saved preferences)
  --instances-dir DIR    Instance registry directory (default: ~/.psd2live/instances)
  --auto-start           Start a temporary headless daemon if no instance is running
  --shape S              Session shape header override: minimal|grouped|flat
  --scope-override S     Session scope header override: cubism|p2lrt|all
  --strict-scope         Send X-P2L-Strict-Scope: true header
  --timeout SEC          HTTP request timeout in seconds (default: 60)

Payload Options:
  --body-json JSON|@FILE Request payload as JSON object string, @path/to/file.json, or @- for stdin
  --stdin                Read request payload JSON object from stdin
  --<key> <value>        Flat flag sugar merged into the request object (e.g. --scope layers --limit 20)

Output & Execution Options:
  --output json|text     CLI output format (call emits JSON to stdout)
  --out-dir DIR          Directory to save returned PNG images (default: current directory)
  --inline-images        Keep raw Base64 images in stdout JSON instead of saving files
  --no-wait              For background [job] operations, return the job handle immediately
  --wait-ms MS           Wait timeout in milliseconds for job-backed operations
  --events-ndjson        Emit machine-readable NDJSON status/progress events to stderr

Exit codes: 0 success, 1 operation error, 2 CLI/JSON usage error, 3 server unreachable or auth failure."""

	private val PRETTY_JSON = Json { prettyPrint = true }

	internal data class Options(
		val operation: String,
		val endpoint: String? = null,
		val instance: String? = null,
		val project: String? = null,
		val token: String? = null,
		val instancesDir: Path? = null,
		val autoStart: Boolean = false,
		val shapeHeader: String? = null,
		val scopeHeader: String? = null,
		val strictScopeHeader: Boolean = false,
		val timeoutSeconds: Long = 60L,
		val jsonArg: String? = null,
		val readStdin: Boolean = false,
		val flatFlags: Map<String, String?> = emptyMap(),
		val outDir: Path = Path.of(".").toAbsolutePath().normalize(),
		val inlineImages: Boolean = false,
		val noWait: Boolean = false,
		val waitMs: Long? = null,
		val eventsNdjson: Boolean = false,
	)

	internal fun parseOptions(arguments: List<String>): Options? {
		val rest = arguments.drop(1)
		if (rest.isEmpty()) throw CliUsageException("Missing operation ID.\n$USAGE")
		if (rest.first() == "--help" || rest.first() == "-h") return null

		var operation: String? = null
		var endpoint: String? = null
		var instance: String? = null
		var project: String? = null
		var token: String? = null
		var instancesDir: Path? = null
		var autoStart = false
		var shapeHeader: String? = null
		var scopeHeader: String? = null
		var strictScopeHeader = false
		var timeoutSeconds = 60L
		var jsonArg: String? = null
		var readStdin = false
		var outDir = Path.of(".").toAbsolutePath().normalize()
		var inlineImages = false
		var noWait = false
		var waitMs: Long? = null
		var eventsNdjson = false
		val flatFlags = LinkedHashMap<String, String?>()

		var index = 0
		fun nextValue(flag: String): String {
			if (index + 1 >= rest.size) throw CliUsageException("$flag requires a value")
			return rest[++index]
		}

		while (index < rest.size) {
			val raw = rest[index]
			if (raw == "--help" || raw == "-h") {
				return if (operation == null) null else throw CliHelpRedirect(operation)
			}
			if (!raw.startsWith("--")) {
				if (operation == null) {
					operation = raw
					index++
					continue
				}
				throw CliUsageException("Unexpected positional argument: $raw")
			}

			val eq = raw.indexOf('=')
			val flag = if (eq > 0) raw.substring(0, eq) else raw
			val inlineVal = if (eq > 0) raw.substring(eq + 1) else null
			fun takeVal(): String = inlineVal ?: nextValue(flag)

			when (flag) {
				"--endpoint" -> endpoint = takeVal()
				"--instance" -> instance = takeVal()
				"--project" -> project = takeVal()
				"--token" -> token = takeVal()
				"--instances-dir" -> instancesDir = Path.of(takeVal()).toAbsolutePath()
				"--auto-start" -> autoStart = true
				"--shape" -> {
					val rawShape = takeVal()
					shapeHeader = HeadlessMcp.normalizeShape(rawShape).first
				}
				"--scope-override" -> scopeHeader = HeadlessMcp.normalizeScope(takeVal())
				"--strict-scope" -> strictScopeHeader = true
				"--timeout" -> {
					val rawTimeout = takeVal()
					timeoutSeconds = rawTimeout.toLongOrNull()?.takeIf { it > 0 }
						?: throw CliUsageException("Invalid --timeout: $rawTimeout")
				}
				"--body-json" -> jsonArg = takeVal()
				"--json" -> {
					// Backward-compatible alias: treat `--json <payload>` / `--json=<payload>` as `--body-json`,
					// while bare `--json` (e.g. at the end or before another `--flag`) is accepted as `--output json`.
					if (inlineVal != null) {
						jsonArg = inlineVal
					} else if (index + 1 < rest.size && !looksLikeFlag(rest[index + 1])) {
						jsonArg = rest[++index]
					}
				}
				"--output" -> parseOutputFormatValue(takeVal())
				"--stdin" -> readStdin = true
				"--out-dir" -> outDir = Path.of(takeVal()).toAbsolutePath().normalize()
				"--inline-images" -> inlineImages = true
				"--no-wait" -> noWait = true
				"--wait-ms" -> {
					val rawWait = takeVal()
					waitMs = rawWait.toLongOrNull()?.takeIf { it >= 0 }
						?: throw CliUsageException("Invalid --wait-ms: $rawWait")
				}
				"--events-ndjson" -> eventsNdjson = true
				else -> {
					// Note: `--scope` is a common operation parameter (e.g. `workspace_inspect --scope layers`,
					// `view_render_model --scope canvas`). Treat unknown `--key` flags as operation request fields!
					val key = flag.removePrefix("--")
					if (key.isEmpty()) throw CliUsageException("Invalid empty flag: $raw")
					if (inlineVal != null) {
						flatFlags[key] = inlineVal
					} else if (index + 1 < rest.size && !looksLikeFlag(rest[index + 1])) {
						flatFlags[key] = rest[++index]
					} else {
						flatFlags[key] = null // boolean true flag
					}
				}
			}
			index++
		}

		val op = operation ?: throw CliUsageException("Missing operation ID.\n$USAGE")
		return Options(
			operation = op,
			endpoint = endpoint,
			instance = instance,
			project = project,
			token = token,
			instancesDir = instancesDir,
			autoStart = autoStart,
			shapeHeader = shapeHeader,
			scopeHeader = scopeHeader,
			strictScopeHeader = strictScopeHeader,
			timeoutSeconds = timeoutSeconds,
			jsonArg = jsonArg,
			readStdin = readStdin,
			flatFlags = flatFlags,
			outDir = outDir,
			inlineImages = inlineImages,
			noWait = noWait,
			waitMs = waitMs,
			eventsNdjson = eventsNdjson,
		)
	}

	private class CliHelpRedirect(val operation: String) : RuntimeException()

	private fun looksLikeFlag(token: String): Boolean {
		if (!token.startsWith("--") || token.length <= 2) return false
		// Negative numbers like `-30` only have one dash, so `--` is unambiguously a flag.
		return true
	}

	/**
	 * Builds the operation's `request` JsonObject from `--json`, `--stdin`, and flat `--key value` flags.
	 * When [propertySchemas] is provided, key lookup and type coercion follow the declared JSON Schema types.
	 */
	internal fun buildRequestPayload(
		jsonArg: String?,
		readStdin: Boolean,
		flatFlags: Map<String, String?>,
		propertySchemas: Map<String, JsonObject> = emptyMap(),
		stdin: InputStream = System.`in`,
	): JsonObject {
		val base = LinkedHashMap<String, JsonElement>()
		val rawJson = when {
			jsonArg != null -> readJsonArg(jsonArg, stdin)
			readStdin -> stdin.bufferedReader(Charsets.UTF_8).readText()
			else -> null
		}
		if (rawJson != null) {
			val trimmed = rawJson.trim()
			if (trimmed.isNotEmpty()) {
				val parsed = try {
					Json.parseToJsonElement(trimmed)
				} catch (e: Exception) {
					throw CliUsageException("Invalid JSON payload: ${e.message}")
				}
				val obj = parsed as? JsonObject
					?: throw CliUsageException("Request payload must be a JSON object")
				base.putAll(obj)
			}
		}

		for ((rawKey, rawValue) in flatFlags) {
			val key = resolveFieldName(rawKey, propertySchemas)
			val schema = propertySchemas[key]
			base[key] = coerceFlagValue(rawValue, schema)
		}
		return JsonObject(base)
	}

	private fun readJsonArg(arg: String, stdin: InputStream): String {
		if (arg == "@-") return stdin.bufferedReader(Charsets.UTF_8).readText()
		if (arg.startsWith("@")) {
			val path = Path.of(arg.removePrefix("@"))
			if (!Files.isRegularFile(path)) throw CliUsageException("JSON file not found: $path")
			return Files.readString(path, Charsets.UTF_8)
		}
		return arg
	}

	internal fun resolveFieldName(rawKey: String, propertySchemas: Map<String, JsonObject>): String {
		if (rawKey in propertySchemas) return rawKey
		val underscored = rawKey.replace('-', '_')
		if (underscored in propertySchemas) return underscored
		return underscored
	}

	internal fun coerceFlagValue(rawValue: String?, schema: JsonObject?): JsonElement {
		if (rawValue == null) return JsonPrimitive(true)
		val declaredType = schema?.get("type")?.let { typeElem ->
			when (typeElem) {
				is JsonPrimitive -> typeElem.contentOrNull
				is JsonArray -> typeElem.mapNotNull { it.jsonPrimitive.contentOrNull }.firstOrNull { it != "null" }
				else -> null
			}
		}
		return when (declaredType) {
			"string" -> JsonPrimitive(rawValue)
			"boolean" -> when (rawValue.lowercase(Locale.ROOT)) {
				"true", "1", "yes" -> JsonPrimitive(true)
				"false", "0", "no" -> JsonPrimitive(false)
				else -> throw CliUsageException("Expected boolean value, got: $rawValue")
			}
			"integer" -> rawValue.toLongOrNull()?.let(::JsonPrimitive)
				?: throw CliUsageException("Expected integer value, got: $rawValue")
			"number" -> rawValue.toDoubleOrNull()?.takeIf { it.isFinite() }?.let(::JsonPrimitive)
				?: throw CliUsageException("Expected numeric value, got: $rawValue")
			"object", "array" -> try {
				Json.parseToJsonElement(rawValue)
			} catch (e: Exception) {
				throw CliUsageException("Expected JSON $declaredType, got: $rawValue (${e.message})")
			}
			else -> coerceHeuristic(rawValue)
		}
	}

	internal fun coerceHeuristic(rawValue: String): JsonElement {
		if (rawValue == "null") return JsonNull
		if (rawValue == "true") return JsonPrimitive(true)
		if (rawValue == "false") return JsonPrimitive(false)
		rawValue.toLongOrNull()?.let { return JsonPrimitive(it) }
		if ('.' in rawValue || 'e' in rawValue || 'E' in rawValue) {
			rawValue.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return JsonPrimitive(it) }
		}
		val trimmed = rawValue.trim()
		if ((trimmed.startsWith("{") && trimmed.endsWith("}")) ||
			(trimmed.startsWith("[") && trimmed.endsWith("]"))
		) {
			runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()?.let { return it }
		}
		return JsonPrimitive(rawValue)
	}

	fun run(
		arguments: List<String>,
		stdout: PrintStream = System.out,
		stderr: PrintStream = System.err,
		stdin: InputStream = System.`in`,
	): Int {
		val options = try {
			parseOptions(arguments) ?: run {
				stdout.println(USAGE)
				return CLI_EXIT_OK
			}
		} catch (redirect: CliHelpRedirect) {
			return HelpCli.run(listOf("help", redirect.operation), stdout = stdout, stderr = stderr)
		} catch (usage: CliUsageException) {
			stderr.println(usage.message)
			return CLI_EXIT_USAGE_ERROR
		} catch (failure: IllegalArgumentException) {
			stderr.println(failure.message)
			return CLI_EXIT_USAGE_ERROR
		}

		fun emitEvent(event: String, detail: String, extra: JsonObject = JsonObject(emptyMap())) {
			if (options.eventsNdjson) {
				stderr.println(buildJsonObject {
					put("event", event)
					put("message", detail)
					extra.forEach { (k, v) -> put(k, v) }
				}.toString())
			} else {
				stderr.println(detail)
			}
		}

		val target = try {
			McpTargetResolver.resolve(
				endpoint = options.endpoint,
				instanceSelector = options.instance,
				projectSelector = options.project,
				token = options.token,
				instancesDir = options.instancesDir,
			)
		} catch (conn: CliConnectionException) {
			if (options.autoStart && options.endpoint == null && options.instance == null && options.project == null) {
				emitEvent("server_auto_start", "No running instance found; starting temporary headless daemon...")
				try {
					val started = ServerCli.startDaemon(
						ServerCli.StartOptions(
							daemon = true,
							port = 0,
							idleTimeoutSeconds = 300L,
							instancesDir = options.instancesDir,
						),
					)
					ResolvedMcpTarget(started.endpoint, started.token, null)
				} catch (startErr: Exception) {
					stderr.println("Failed to auto-start daemon: ${startErr.message ?: startErr.javaClass.simpleName}")
					return CLI_EXIT_CONNECTION_ERROR
				}
			} else {
				stderr.println(conn.message)
				return CLI_EXIT_CONNECTION_ERROR
			}
		} catch (usage: CliUsageException) {
			stderr.println(usage.message)
			return CLI_EXIT_USAGE_ERROR
		}

		val extraHeaders = buildMap {
			options.shapeHeader?.let { put(io.github.psd2live.agent.MCP_SHAPE_HEADER, it) }
			options.scopeHeader?.let { put(io.github.psd2live.agent.MCP_SCOPE_HEADER, it) }
			if (options.strictScopeHeader) put(io.github.psd2live.agent.MCP_STRICT_SCOPE_HEADER, "true")
		}

		return try {
			StreamableHttpMcpClient(
				endpoint = target.endpoint,
				token = target.token,
				timeout = Duration.ofSeconds(options.timeoutSeconds),
				extraHeaders = extraHeaders,
				clientName = "psd2live-call",
			).use { client ->
				client.initialize()
				val tools = client.listTools()
				val directTool = tools[options.operation]
				val hasWorkspaceCall = "workspace_call" in tools
				val operationSchema: JsonObject? = if (directTool != null) {
					directTool["inputSchema"]?.jsonObject
						?.get("properties")?.jsonObject
						?.get("request")?.jsonObject
				} else if (options.operation != "workspace_get_operation" && ("workspace_get_operation" in tools || hasWorkspaceCall)) {
					runCatching {
						val getReq = buildJsonObject { put("operation", options.operation) }
						val out = if ("workspace_get_operation" in tools) {
							client.callTool("workspace_get_operation", buildJsonObject { put("request", getReq) })
						} else {
							client.callTool("workspace_call", buildJsonObject {
								put("operation", "workspace_get_operation")
								put("request", getReq)
							})
						}
						out.takeUnless { it.isError }
							?.structured?.get("data")?.jsonObject
							?.get("request_schema")?.jsonObject
					}.getOrNull()
				} else {
					null
				}
				val opProps = operationSchema
					?.get("properties")?.jsonObject
					?.mapValues { (_, v) -> v.jsonObject }
					.orEmpty()
				val opRequired = operationSchema
					?.get("required")?.jsonArray
					?.mapNotNull { it.jsonPrimitive.contentOrNull }
					.orEmpty()
					.toSet()

				val requestObj = try {
					buildRequestPayload(
						jsonArg = options.jsonArg,
						readStdin = options.readStdin,
						flatFlags = options.flatFlags,
						propertySchemas = opProps,
						stdin = stdin,
					)
				} catch (usage: CliUsageException) {
					stderr.println(usage.message)
					return CLI_EXIT_USAGE_ERROR
				}

				val finalRequest = LinkedHashMap<String, JsonElement>(requestObj)
				val needRequestId = ("request_id" in opRequired || (directTool != null && !hasWorkspaceCall && "request_id" in opProps)) &&
					"request_id" !in finalRequest
				val needProjectId = ("project_id" in opRequired || (directTool != null && !hasWorkspaceCall && "project_id" in opProps)) &&
					"project_id" !in finalRequest
				val needState = ("state" in opRequired) && "state" !in finalRequest

				if (needRequestId) {
					finalRequest["request_id"] = JsonPrimitive("cli-${UUID.randomUUID().toString().replace("-", "")}")
				}
				if ((needProjectId || needState) && options.operation != "workspace_inspect" && ("workspace_inspect" in tools || hasWorkspaceCall)) {
					val inspectReq = buildJsonObject { put("scope", "project") }
					val inspectOut = if ("workspace_inspect" in tools) {
						client.callTool("workspace_inspect", buildJsonObject { put("request", inspectReq) })
					} else {
						client.callTool("workspace_call", buildJsonObject {
							put("operation", "workspace_inspect")
							put("request", inspectReq)
						})
					}
					val inspectData = inspectOut.takeUnless { it.isError }?.structured?.get("data") as? JsonObject
					if (needProjectId) {
						val pid = inspectData?.get("project_id")?.jsonPrimitive?.contentOrNull
						finalRequest["project_id"] = if (pid != null) JsonPrimitive(pid) else JsonNull
					}
					if (needState) {
						inspectData?.get("state")?.jsonPrimitive?.contentOrNull?.let { st ->
							finalRequest["state"] = JsonPrimitive(st)
						}
					}
				}

				val effectiveWaitMs = when {
					options.noWait -> 0L
					options.waitMs != null -> options.waitMs
					else -> null
				}

				var outcome = if (directTool != null) {
					val args = buildJsonObject {
						put("request", JsonObject(finalRequest))
						if (effectiveWaitMs != null && directTool["inputSchema"]?.jsonObject?.get("properties")?.jsonObject?.containsKey("wait_ms") == true) {
							put("wait_ms", effectiveWaitMs)
						}
					}
					client.callTool(options.operation, args)
				} else if (hasWorkspaceCall) {
					val args = buildJsonObject {
						put("operation", options.operation)
						put("request", JsonObject(finalRequest))
						effectiveWaitMs?.let { put("wait_ms", it) }
					}
					client.callTool("workspace_call", args)
				} else {
					stderr.println("Operation '${options.operation}' is not exposed by the target MCP server.")
					return CLI_EXIT_OPERATION_ERROR
				}

				val allImages = ArrayList<StreamableHttpMcpClient.ImagePart>(outcome.images)

				// Poll background job until terminal unless --no-wait was specified.
				if (!options.noWait && !outcome.isError) {
					val pollDeadlineNanos = options.waitMs?.let { System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(it) }
					val maxStepWaitMs = ((options.timeoutSeconds - 2L).coerceAtLeast(1L) * 1000L).coerceAtMost(30_000L)
					var payload = outcome.structured["data"] as? JsonObject
					while (payload != null &&
						payload["id"]?.jsonPrimitive?.contentOrNull?.startsWith("job-") == true &&
						payload["terminal"]?.jsonPrimitive?.booleanOrNull == false
					) {
						val remainingMs = pollDeadlineNanos?.let { java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()) }
						if (remainingMs != null && remainingMs <= 0L) break
						val stepTimeoutMs = if (remainingMs != null) minOf(maxStepWaitMs, remainingMs) else maxStepWaitMs
						val jobId = payload["id"]!!.jsonPrimitive.content
						val progress = payload["progress"]?.jsonPrimitive?.contentOrNull ?: ""
						emitEvent(
							"job_progress",
							"Waiting for job $jobId" + if (progress.isNotEmpty()) " ($progress)" else "...",
							buildJsonObject { put("job_id", jobId) },
						)
						val waitReq = buildJsonObject {
							put("id", jobId)
							put("timeout_ms", stepTimeoutMs)
						}
						outcome = if ("job_wait" in tools) {
							client.callTool("job_wait", buildJsonObject { put("request", waitReq) })
						} else {
							client.callTool("workspace_call", buildJsonObject {
								put("operation", "job_wait")
								put("request", waitReq)
							})
						}
						allImages += outcome.images
						if (outcome.isError) break
						payload = outcome.structured["data"] as? JsonObject
					}
				}

				val outputMap = LinkedHashMap<String, JsonElement>(outcome.structured)
				if (allImages.isNotEmpty()) {
					if (options.inlineImages) {
						outputMap["images"] = buildJsonArray {
							allImages.forEach { img ->
								add(buildJsonObject {
									put("mime_type", img.mimeType)
									put("data", img.base64Data)
								})
							}
						}
					} else {
						val savedPaths = saveImages(allImages, options.outDir, options.operation)
						outputMap["saved_images"] = buildJsonArray {
							savedPaths.forEach { add(JsonPrimitive(it.toAbsolutePath().toString())) }
						}
						savedPaths.forEach { path ->
							emitEvent(
								"image_saved",
								"Saved image: ${path.toAbsolutePath()}",
								buildJsonObject { put("path", path.toAbsolutePath().toString()) },
							)
						}
					}
				}

				val finalJson = JsonObject(outputMap)
				stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), finalJson))
				val ok = !outcome.isError && (finalJson["ok"]?.jsonPrimitive?.booleanOrNull != false)
				if (ok) CLI_EXIT_OK else CLI_EXIT_OPERATION_ERROR
			}
		} catch (conn: CliConnectionException) {
			stderr.println(conn.message)
			CLI_EXIT_CONNECTION_ERROR
		} catch (usage: CliUsageException) {
			stderr.println(usage.message)
			CLI_EXIT_USAGE_ERROR
		} catch (e: Exception) {
			stderr.println("Call failed: ${e.message ?: e.javaClass.simpleName}")
			CLI_EXIT_OPERATION_ERROR
		}
	}

	internal fun saveImages(
		images: List<StreamableHttpMcpClient.ImagePart>,
		outDir: Path,
		operation: String,
	): List<Path> {
		Files.createDirectories(outDir)
		val safeOp = operation.replace(Regex("[^a-zA-Z0-9._-]"), "_")
		val saved = ArrayList<Path>(images.size)
		images.forEachIndexed { index, part ->
			val ext = when {
				part.mimeType.contains("jpeg", ignoreCase = true) || part.mimeType.contains("jpg", ignoreCase = true) -> "jpg"
				part.mimeType.contains("webp", ignoreCase = true) -> "webp"
				else -> "png"
			}
			val suffix = if (images.size == 1) "" else "-${index + 1}"
			var candidate = outDir.resolve("$safeOp$suffix.$ext")
			var counter = 1
			while (Files.exists(candidate)) {
				candidate = outDir.resolve("$safeOp$suffix-${counter++}.$ext")
			}
			val bytes = Base64.getDecoder().decode(part.base64Data)
			Files.write(candidate, bytes)
			saved.add(candidate.toAbsolutePath().normalize())
		}
		return saved
	}
}
