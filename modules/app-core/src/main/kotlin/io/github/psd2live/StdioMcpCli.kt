/** Bridges line-delimited JSON-RPC over stdio to a local Streamable HTTP MCP endpoint. */
package io.github.psd2live

import io.github.psd2live.util.runBestEffort
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.util.Locale

/**
 * `psd2live mcp stdio [--instance ID | --project PATH | --endpoint URL]`
 *
 * Native JVM line-delimited JSON-RPC stdio-to-Streamable-HTTP bridge. Keeps `stdout` strictly reserved for
 * single-line JSON-RPC messages and writes all diagnostics to `stderr`.
 */
object StdioMcpCli {
	const val USAGE = """Usage:
  p2l mcp stdio [--instance ID | --project PATH | --endpoint URL] [--token T]
                [--instances-dir DIR] [--shape minimal|grouped|flat]
                [--scope cubism|p2lrt|all] [--strict-scope] [--timeout SEC]

Bridges a stdio MCP client (stdin/stdout line-delimited JSON-RPC) to a running local PSD2Live
Streamable HTTP MCP endpoint.

Exit codes: 0 clean EOF, 1 initialize/transport failure, 2 usage error, 3 server unreachable or auth failure."""

	private val TRANSIENT_HTTP_STATUSES = setOf(408, 425, 429, 502, 503, 504)
	private val SAFE_PROTOCOL_METHODS = setOf(
		"initialize",
		"ping",
		"tools/list",
		"resources/list",
		"resources/read",
		"resources/templates/list",
		"notifications/initialized",
		"notifications/cancelled",
	)
	private val DEFAULT_SAFE_TOOLS = setOf(
		"workspace_overview",
		"workspace_inspect",
		"workspace_list_operations",
		"workspace_get_operation",
		"workspace_capabilities",
		"history_list",
		"job_get",
		"job_list",
		"help_search",
		"help_get_page",
	)

	data class Options(
		val instance: String? = null,
		val project: String? = null,
		val endpoint: String? = null,
		val token: String? = null,
		val instancesDir: Path? = null,
		val shapeHeader: String? = null,
		val scopeHeader: String? = null,
		val strictScopeHeader: Boolean = false,
		val timeoutSeconds: Long = 60L,
	)

	/** Parses `mcp stdio [...]` arguments (expects `arguments` starting at `mcp`, `stdio` at index 1). */
	fun parseOptions(arguments: List<String>): Options? {
		val rest = if (arguments.size >= 2 && arguments[0] == "mcp" && arguments[1] == "stdio") {
			arguments.drop(2)
		} else {
			arguments.drop(1)
		}
		if (rest.any { it == "--help" || it == "-h" }) return null

		var instance: String? = null
		var project: String? = null
		var endpoint: String? = null
		var token: String? = null
		var instancesDir: Path? = null
		var shapeHeader: String? = null
		var scopeHeader: String? = null
		var strictScopeHeader = false
		var timeoutSeconds = 60L

		var i = 0
		fun nextVal(flag: String): String {
			if (i + 1 >= rest.size) throw CliUsageException("$flag requires a value")
			return rest[++i]
		}
		while (i < rest.size) {
			when (val arg = rest[i]) {
				"--instance" -> instance = nextVal(arg)
				"--project" -> project = nextVal(arg)
				"--endpoint" -> endpoint = nextVal(arg)
				"--token" -> token = nextVal(arg)
				"--instances-dir" -> instancesDir = Path.of(nextVal(arg)).toAbsolutePath()
				"--shape" -> shapeHeader = HeadlessMcp.normalizeShape(nextVal(arg)).first
				"--scope" -> scopeHeader = HeadlessMcp.normalizeScope(nextVal(arg))
				"--strict-scope" -> strictScopeHeader = true
				"--timeout" -> {
					val raw = nextVal(arg)
					timeoutSeconds = raw.toLongOrNull()?.takeIf { it > 0 }
						?: throw CliUsageException("Invalid --timeout: $raw")
				}
				else -> throw CliUsageException("Unknown option for `mcp stdio`: $arg")
			}
			i++
		}
		return Options(
			instance = instance,
			project = project,
			endpoint = endpoint,
			token = token,
			instancesDir = instancesDir,
			shapeHeader = shapeHeader,
			scopeHeader = scopeHeader,
			strictScopeHeader = strictScopeHeader,
			timeoutSeconds = timeoutSeconds,
		)
	}

	fun run(
		arguments: List<String>,
		stdin: InputStream = System.`in`,
		stdout: PrintStream = System.out,
		stderr: PrintStream = System.err,
	): Int {
		val options = try {
			parseOptions(arguments) ?: run {
				stdout.println(USAGE)
				return CLI_EXIT_OK
			}
		} catch (usage: CliUsageException) {
			stderr.println(usage.message)
			return CLI_EXIT_USAGE_ERROR
		} catch (e: IllegalArgumentException) {
			stderr.println(e.message)
			return CLI_EXIT_USAGE_ERROR
		}

		fun resolveTarget(): ResolvedMcpTarget = McpTargetResolver.resolve(
			endpoint = options.endpoint,
			instanceSelector = options.instance,
			projectSelector = options.project,
			token = options.token,
			instancesDir = options.instancesDir,
		)

		val initialTarget = try {
			resolveTarget()
		} catch (conn: CliConnectionException) {
			stderr.println(conn.message)
			return CLI_EXIT_CONNECTION_ERROR
		} catch (usage: CliUsageException) {
			stderr.println(usage.message)
			return CLI_EXIT_USAGE_ERROR
		}

		val extraHeaders = buildMap {
			options.shapeHeader?.let { put(io.github.psd2live.agent.MCP_SHAPE_HEADER, it) }
			options.scopeHeader?.let { put(io.github.psd2live.agent.MCP_SCOPE_HEADER, it) }
			if (options.strictScopeHeader) put(io.github.psd2live.agent.MCP_STRICT_SCOPE_HEADER, "true")
		}

		return bridge(
			endpoint = initialTarget.endpoint,
			initialToken = initialTarget.token,
			tokenRefresher = { runCatching { resolveTarget().token }.getOrNull() },
			timeout = Duration.ofSeconds(options.timeoutSeconds),
			extraHeaders = extraHeaders,
			stdin = stdin,
			stdout = stdout,
			stderr = stderr,
		)
	}

	fun bridge(
		endpoint: String,
		initialToken: String,
		tokenRefresher: () -> String? = { null },
		timeout: Duration = Duration.ofSeconds(60),
		extraHeaders: Map<String, String> = emptyMap(),
		stdin: InputStream,
		stdout: PrintStream,
		stderr: PrintStream,
	): Int {
		val http = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(5))
			.build()
		val safeTools = LinkedHashSet(DEFAULT_SAFE_TOOLS)
		var token = initialToken
		var sessionId: String? = null
		var protocolVersion: String? = null

		fun writeLine(line: String) {
			val trimmed = line.trim()
			if (trimmed.isNotEmpty()) {
				stdout.println(trimmed)
				stdout.flush()
			}
		}

		fun writeRpcError(requestId: JsonElement?, message: String) {
			if (requestId == null) return
			writeLine(buildJsonObject {
				put("jsonrpc", "2.0")
				put("id", requestId)
				putJsonObject("error") {
					put("code", -32000)
					put("message", message)
				}
			}.toString())
		}

		fun learnSafeTools(obj: JsonObject) {
			val tools = (obj["result"] as? JsonObject)?.get("tools")?.jsonArray ?: return
			for (item in tools) {
				val tool = item as? JsonObject ?: continue
				val name = tool["name"]?.jsonPrimitive?.contentOrNull ?: continue
				val annotations = tool["annotations"] as? JsonObject
				val isSafe = annotations?.get("readOnlyHint")?.jsonPrimitive?.booleanOrNull == true
				if (isSafe) safeTools += name else safeTools -= name
			}
		}

		fun emitJsonPayload(payload: String) {
			val trimmed = payload.trim()
			if (trimmed.isEmpty()) return
			val parsed = try {
				Json.parseToJsonElement(trimmed)
			} catch (e: Exception) {
				stderr.println("PSD2Live MCP returned invalid JSON: ${e.message}")
				return
			}
			if (parsed is JsonObject) learnSafeTools(parsed)
			writeLine(parsed.toString())
		}

		fun emitHttpBody(body: String, contentType: String) {
			if (!contentType.lowercase(Locale.ROOT).contains("text/event-stream")) {
				emitJsonPayload(body)
				return
			}
			val eventData = StringBuilder()
			fun flush() {
				if (eventData.isNotEmpty()) {
					emitJsonPayload(eventData.toString())
					eventData.setLength(0)
				}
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
		}

		fun isRetrySafe(message: JsonElement): Boolean {
			val obj = message as? JsonObject ?: return false
			val method = obj["method"]?.jsonPrimitive?.contentOrNull ?: return false
			if (method in SAFE_PROTOCOL_METHODS) return true
			if (method != "tools/call") return false
			val toolName = (obj["params"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
			return toolName != null && toolName in safeTools
		}

		try {
			val reader = BufferedReader(InputStreamReader(stdin, Charsets.UTF_8))
			while (true) {
				val rawLine = reader.readLine() ?: break
				val line = rawLine.trim()
				if (line.isEmpty()) continue

				val message = try {
					Json.parseToJsonElement(line)
				} catch (e: Exception) {
					stderr.println("Invalid JSON-RPC input: ${e.message}")
					continue
				}
				val obj = message as? JsonObject
				val requestId = obj?.get("id")
				val method = obj?.get("method")?.jsonPrimitive?.contentOrNull

				if (method == "initialize") {
					sessionId = null
					val pv = (obj["params"] as? JsonObject)?.get("protocolVersion")?.jsonPrimitive?.contentOrNull
					if (pv != null) protocolVersion = pv
				}

				val retrySafe = isRetrySafe(message)
				var transientRetried = false
				var authRefreshed = false

				while (true) {
					val reqBuilder = HttpRequest.newBuilder(URI(endpoint))
						.timeout(timeout)
						.header("Accept", "application/json, text/event-stream")
						.header("Authorization", "Bearer $token")
						.header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString(line, Charsets.UTF_8))
					sessionId?.let { reqBuilder.header("Mcp-Session-Id", it) }
					protocolVersion?.let { reqBuilder.header("MCP-Protocol-Version", it) }
					extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

					val response = try {
						http.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
					} catch (e: Exception) {
						if (retrySafe && !transientRetried) {
							transientRetried = true
							Thread.sleep(200L)
							continue
						}
						val summary = buildString {
							append("Cannot reach PSD2Live MCP at $endpoint: ${e.message ?: e.javaClass.simpleName}")
							if (!retrySafe) {
								append(". The write commit state is unknown; reconnect and check workspace_inspect/history_list before retrying")
							}
						}
						stderr.println(summary)
						writeRpcError(requestId, summary)
						if (method == "initialize") return CLI_EXIT_OPERATION_ERROR
						break
					}

					val code = response.statusCode()
					if (code in 200..299) {
						response.headers().firstValue("mcp-session-id").ifPresent { sessionId = it }
						val contentType = response.headers().firstValue("content-type").orElse("")
						emitHttpBody(response.body(), contentType)
						break
					}

					if (code in setOf(401, 403) && !authRefreshed) {
						authRefreshed = true
						val refreshed = tokenRefresher()
						if (!refreshed.isNullOrBlank() && refreshed != token) {
							token = refreshed
							continue
						}
					}

					if (code == 404 && sessionId != null && method != "initialize") {
						sessionId = null
						val summary = "PSD2Live MCP session expired. Initialize a new MCP session, then call workspace_inspect before resuming."
						stderr.println(summary)
						writeRpcError(requestId, summary)
						break
					}

					if (code in TRANSIENT_HTTP_STATUSES && retrySafe && !transientRetried) {
						transientRetried = true
						Thread.sleep(200L)
						continue
					}

					val detail = response.body().trim().take(300)
					val summary = buildString {
						append("PSD2Live MCP returned HTTP $code")
						if (detail.isNotEmpty()) append(": $detail")
						if (!retrySafe && code in TRANSIENT_HTTP_STATUSES) {
							append(". The write commit state may be unknown; reconnect and check workspace_inspect/history_list before retrying")
						}
					}
					stderr.println(summary)
					writeRpcError(requestId, summary)
					if (method == "initialize") return CLI_EXIT_OPERATION_ERROR
					break
				}
			}
		} finally {
			val sid = sessionId
			if (sid != null) {
				runBestEffort("StdioMcpCli.deleteSession") {
					val del = HttpRequest.newBuilder(URI(endpoint))
						.timeout(Duration.ofSeconds(2))
						.header("Authorization", "Bearer $token")
						.header("Mcp-Session-Id", sid)
						.apply { protocolVersion?.let { header("MCP-Protocol-Version", it) } }
						.DELETE()
						.build()
					http.send(del, HttpResponse.BodyHandlers.discarding())
				}
			}
		}
		return CLI_EXIT_OK
	}
}
