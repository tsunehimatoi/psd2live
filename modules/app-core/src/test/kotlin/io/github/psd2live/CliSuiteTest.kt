/** Tests CLI subcommands for server, call, stdio MCP, help, target resolution, and Windows detached process quoting. */
package io.github.psd2live

import com.sun.net.httpserver.HttpServer
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.application.RunningInstanceInfo
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliSuiteTest {
	@Test
	fun `server cli parses start list status and stop options`() {
		val start = requireNotNull(
			ServerCli.parseStartOptions(
				listOf(
					"--daemon", "--port", "24001", "--store", "my-store",
					"--shape", "flat", "--scope", "p2lrt", "--strict-scope",
					"--idle-timeout", "180", "--capture-dir", "caps", "--open", "hero.psd2live", "--json",
				),
			),
		)
		assertTrue(start.daemon)
		assertEquals(24001, start.port)
		assertEquals(AgentToolProfile.FULL, start.profile)
		assertEquals("flat", start.shape)
		assertEquals("p2lrt", start.scope)
		assertTrue(start.strictScope)
		assertEquals(180L, start.idleTimeoutSeconds)
		assertEquals(Path.of("caps").toAbsolutePath(), start.captureDir)
		assertEquals(Path.of("hero.psd2live").toAbsolutePath(), start.openFile)
		assertTrue(start.json)

		val mcpArgs = ServerCli.buildMcpArgs(start)
		assertEquals("mcp", mcpArgs.first())
		assertTrue("--shape" in mcpArgs && "flat" in mcpArgs)
		assertTrue("--scope" in mcpArgs && "p2lrt" in mcpArgs)
		assertTrue("--strict-scope" in mcpArgs)
		assertTrue("--capture-dir" in mcpArgs)

		assertNull(ServerCli.parseStartOptions(listOf("--help")))
		assertTrue(requireNotNull(ServerCli.parseListOptions(listOf("--json"))).json)
		val status = requireNotNull(ServerCli.parseStatusOptions(listOf("--instance", "gui-1", "--json")))
		assertEquals("gui-1", status.instance)
		assertTrue(status.json)
		val stop = requireNotNull(ServerCli.parseStopOptions(listOf("--all", "--force")))
		assertTrue(stop.all && stop.force)
	}

	@Test
	fun `server list outputs clean JSON for empty registry`() {
		val dir = Files.createTempDirectory("psd2live-server-list-")
		try {
			val out = ByteArrayOutputStream()
			val err = ByteArrayOutputStream()
			val code = ServerCli.run(
				listOf("server", "list", "--instances-dir", dir.toString(), "--json"),
				stdout = PrintStream(out, true, Charsets.UTF_8),
				stderr = PrintStream(err, true, Charsets.UTF_8),
			)
			assertEquals(CLI_EXIT_OK, code)
			val parsed = Json.parseToJsonElement(out.toString(Charsets.UTF_8)).jsonObject
			assertEquals(0, parsed["instances"]!!.jsonArray.size)
		} finally {
			Files.deleteIfExists(dir)
		}
	}

	@Test
	fun `target resolver enforces priority order and localhost-only guard`() {
		val gui = RunningInstanceInfo(
			instanceId = "gui-100",
			pid = 100,
			startInstant = "2026-01-01T00:00:00Z",
			kind = RunningInstanceInfo.KIND_GUI,
			mcpEndpoint = "http://127.0.0.1:23871/mcp",
			projectName = "Hero",
			projectFile = "C:/projects/hero.psd2live",
			lastActiveAt = 200L,
		)
		val headless1 = RunningInstanceInfo(
			instanceId = "headless-200",
			pid = 200,
			startInstant = "2026-01-01T00:00:00Z",
			kind = RunningInstanceInfo.KIND_HEADLESS,
			mcpEndpoint = "http://127.0.0.1:23872/mcp",
			projectName = "Villain",
			projectFile = "C:/projects/villain.psd2live",
			lastActiveAt = 300L,
		)
		val headless2 = headless1.copy(instanceId = "headless-201", pid = 201, mcpEndpoint = "http://127.0.0.1:23873/mcp")

		// Active GUI beats headless when no selector given
		val autoGui = McpTargetResolver.resolve(
			env = emptyMap(),
			instancesProvider = { listOf(headless1, gui) },
			tokenFileReader = { _, id -> "tok-$id" },
			runtimeReader = { null },
			preferencesTokenReader = { null },
		)
		assertEquals("http://127.0.0.1:23871/mcp", autoGui.endpoint)
		assertEquals("tok-gui-100", autoGui.token)

		// Sole headless selected when no GUI is running
		val soleHeadless = McpTargetResolver.resolve(
			env = emptyMap(),
			instancesProvider = { listOf(headless1) },
			tokenFileReader = { _, id -> "tok-$id" },
			runtimeReader = { null },
			preferencesTokenReader = { null },
		)
		assertEquals("http://127.0.0.1:23872/mcp", soleHeadless.endpoint)

		// Multiple headless without GUI fails with connection error
		assertFailsWith<CliConnectionException> {
			McpTargetResolver.resolve(
				env = emptyMap(),
				instancesProvider = { listOf(headless1, headless2) },
				tokenFileReader = { _, id -> "tok-$id" },
				runtimeReader = { null },
				preferencesTokenReader = { null },
			)
		}

		// --project selects matching instance
		val byProject = McpTargetResolver.resolve(
			projectSelector = "villain.psd2live",
			env = emptyMap(),
			instancesProvider = { listOf(gui, headless1) },
			tokenFileReader = { _, id -> "tok-$id" },
			runtimeReader = { null },
			preferencesTokenReader = { null },
		)
		assertEquals("headless-200", byProject.instance?.instanceId)

		// --instance overrides --project
		val byInstance = McpTargetResolver.resolve(
			instanceSelector = "201",
			projectSelector = "hero",
			env = emptyMap(),
			instancesProvider = { listOf(gui, headless1, headless2) },
			tokenFileReader = { _, id -> "tok-$id" },
			runtimeReader = { null },
			preferencesTokenReader = { null },
		)
		assertEquals("headless-201", byInstance.instance?.instanceId)

		// --endpoint rejects remote hosts
		assertFailsWith<CliUsageException> {
			McpTargetResolver.requireLocalEndpoint("http://example.com:23871/mcp")
		}
		assertFailsWith<CliUsageException> {
			McpTargetResolver.requireLocalEndpoint("https://127.0.0.1:23871/mcp")
		}
	}

	@Test
	fun `call cli parses flat flags json file and stdin with type coercion`() {
		val opts = requireNotNull(
			CallCli.parseOptions(
				listOf(
					"call", "workspace_inspect",
					"--scope", "layers",
					"--limit", "20",
					"--include-hidden",
					"--query=hair",
					"--out-dir", "caps",
					"--no-wait",
				),
			),
		)
		assertEquals("workspace_inspect", opts.operation)
		assertTrue(opts.noWait)
		assertEquals(Path.of("caps").toAbsolutePath().normalize(), opts.outDir)

		val payload = CallCli.buildRequestPayload(
			jsonArg = """{"offset": 5}""",
			readStdin = false,
			flatFlags = opts.flatFlags,
		)
		assertEquals(JsonPrimitive(5), payload["offset"])
		assertEquals(JsonPrimitive("layers"), payload["scope"])
		assertEquals(JsonPrimitive(20), payload["limit"])
		assertEquals(JsonPrimitive(true), payload["include_hidden"])
		assertEquals(JsonPrimitive("hair"), payload["query"])

		// @file JSON input
		val tmp = Files.createTempFile("psd2live-call-", ".json")
		try {
			Files.writeString(tmp, """{"name":"ParamAngleX","value":15.5}""")
			val fromFile = CallCli.buildRequestPayload("@$tmp", false, emptyMap())
			assertEquals(JsonPrimitive("ParamAngleX"), fromFile["name"])
			assertEquals(JsonPrimitive(15.5), fromFile["value"])
		} finally {
			Files.deleteIfExists(tmp)
		}

		// --stdin JSON input
		val fromStdin = CallCli.buildRequestPayload(
			jsonArg = null,
			readStdin = true,
			flatFlags = mapOf("dry-run" to "true"),
			stdin = ByteArrayInputStream("""{"edits":[]}""".toByteArray(Charsets.UTF_8)),
		)
		assertTrue(fromStdin["edits"] is JsonArray)
		assertEquals(JsonPrimitive(true), fromStdin["dry_run"])

		// Schema-aware coercion keeps numeric string as string when schema says string
		val schema = mapOf("id" to buildJsonObject { put("type", "string") })
		val schemaPayload = CallCli.buildRequestPayload(null, false, mapOf("id" to "12345"), propertySchemas = schema)
		assertEquals(JsonPrimitive("12345"), schemaPayload["id"])
		assertTrue(schemaPayload["id"]!!.jsonPrimitive.isString)
	}

	@Test
	fun `call cli executes over Streamable HTTP and auto-saves returned images without dumping Base64`() {
		val token = "test-bearer-token-1234567890abcdef"
		val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
		val pngBase64 = Base64.getEncoder().encodeToString(pngBytes)
		val deleteCalled = AtomicBoolean(false)

		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/mcp") { exchange ->
			if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $token") {
				exchange.sendResponseHeaders(401, -1)
				exchange.close()
				return@createContext
			}
			if (exchange.requestMethod == "DELETE") {
				deleteCalled.set(true)
				exchange.sendResponseHeaders(204, -1)
				exchange.close()
				return@createContext
			}
			val body = exchange.requestBody.readBytes().decodeToString()
			val msg = Json.parseToJsonElement(body).jsonObject
			val method = msg["method"]?.jsonPrimitive?.content
			val id = msg["id"]
			val reply: String = when (method) {
				"initialize" -> """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26","serverInfo":{"name":"test","version":"1"}}}"""
				"notifications/initialized" -> ""
				"tools/list" -> """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"workspace_call","inputSchema":{"type":"object","properties":{"operation":{"type":"string"},"request":{"type":"object"}}}}]}}"""
				"tools/call" -> {
					val args = msg["params"]!!.jsonObject["arguments"]!!.jsonObject
					val op = args["operation"]!!.jsonPrimitive.content
					if (op == "fail_op") {
						"""{"jsonrpc":"2.0","id":$id,"result":{"isError":true,"structuredContent":{"ok":false,"error":{"code":"invalid_request","message":"bad field"}},"content":[]}}"""
					} else {
						"""{"jsonrpc":"2.0","id":$id,"result":{"isError":false,"structuredContent":{"ok":true,"operation":"view_render_model","data":{"width":64,"height":64}},"content":[{"type":"image","mimeType":"image/png","data":"$pngBase64"}]}}"""
					}
				}
				else -> """{"jsonrpc":"2.0","id":$id,"result":{}}"""
			}
			exchange.responseHeaders.add("Mcp-Session-Id", "sess-test-1")
			if (reply.isEmpty()) {
				exchange.sendResponseHeaders(202, -1)
			} else {
				val bytes = reply.toByteArray(Charsets.UTF_8)
				exchange.responseHeaders.add("Content-Type", "application/json")
				exchange.sendResponseHeaders(200, bytes.size.toLong())
				exchange.responseBody.write(bytes)
			}
			exchange.close()
		}
		server.start()
		val outDir = Files.createTempDirectory("psd2live-call-img-")
		try {
			val endpoint = "http://127.0.0.1:${server.address.port}/mcp"
			val out = ByteArrayOutputStream()
			val err = ByteArrayOutputStream()
			val exit = CallCli.run(
				listOf("call", "view_render_model", "--endpoint", endpoint, "--token", token, "--out-dir", outDir.toString(), "--scope", "canvas"),
				stdout = PrintStream(out, true, Charsets.UTF_8),
				stderr = PrintStream(err, true, Charsets.UTF_8),
			)
			assertEquals(CLI_EXIT_OK, exit, "stderr=${err.toString(Charsets.UTF_8)}")
			val stdoutText = out.toString(Charsets.UTF_8)
			assertTrue(pngBase64 !in stdoutText, "Raw Base64 must not be dumped to stdout by default")
			val json = Json.parseToJsonElement(stdoutText).jsonObject
			val saved = json["saved_images"]!!.jsonArray
			assertEquals(1, saved.size)
			val savedPath = Path.of(saved[0].jsonPrimitive.content)
			assertTrue(Files.isRegularFile(savedPath))
			assertEquals(pngBytes.toList(), Files.readAllBytes(savedPath).toList())
			assertTrue(deleteCalled.get(), "MCP session DELETE cleanup should be sent on close")

			// Business error returns exit code 1
			val failOut = ByteArrayOutputStream()
			val failExit = CallCli.run(
				listOf("call", "fail_op", "--endpoint", endpoint, "--token", token),
				stdout = PrintStream(failOut, true, Charsets.UTF_8),
				stderr = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
			)
			assertEquals(CLI_EXIT_OPERATION_ERROR, failExit)

			// Auth failure returns exit code 3
			val authExit = CallCli.run(
				listOf("call", "view_render_model", "--endpoint", endpoint, "--token", "wrong-token"),
				stdout = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
				stderr = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
			)
			assertEquals(CLI_EXIT_CONNECTION_ERROR, authExit)
		} finally {
			server.stop(0)
			Files.walk(outDir).use { stream ->
				stream.sorted(Comparator.reverseOrder()).forEach { runQuietly { Files.deleteIfExists(it) } }
			}
		}
	}

	@Test
	fun `stdio mcp cli bridges line-delimited JSON-RPC including SSE responses`() {
		val token = "stdio-bearer-token-1234567890"
		val capturedSession = AtomicReference<String?>(null)
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/mcp") { exchange ->
			if (exchange.requestMethod == "DELETE") {
				capturedSession.set(exchange.requestHeaders.getFirst("Mcp-Session-Id"))
				exchange.sendResponseHeaders(204, -1)
				exchange.close()
				return@createContext
			}
			val body = exchange.requestBody.readBytes().decodeToString()
			val msg = Json.parseToJsonElement(body).jsonObject
			val method = msg["method"]?.jsonPrimitive?.content
			val id = msg["id"]
			exchange.responseHeaders.add("Mcp-Session-Id", "stdio-sess-42")
			if (method == "initialize") {
				val sse = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"protocolVersion\":\"2025-03-26\"}}\n\n"
				val bytes = sse.toByteArray(Charsets.UTF_8)
				exchange.responseHeaders.add("Content-Type", "text/event-stream")
				exchange.sendResponseHeaders(200, bytes.size.toLong())
				exchange.responseBody.write(bytes)
			} else {
				val json = """{"jsonrpc":"2.0","id":$id,"result":{"pong":true}}"""
				val bytes = json.toByteArray(Charsets.UTF_8)
				exchange.responseHeaders.add("Content-Type", "application/json")
				exchange.sendResponseHeaders(200, bytes.size.toLong())
				exchange.responseBody.write(bytes)
			}
			exchange.close()
		}
		server.start()
		try {
			val endpoint = "http://127.0.0.1:${server.address.port}/mcp"
			val input = listOf(
				"""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""",
				"""{"jsonrpc":"2.0","id":2,"method":"ping","params":{}}""",
			).joinToString("\n") + "\n"
			val out = ByteArrayOutputStream()
			val err = ByteArrayOutputStream()
			val exit = StdioMcpCli.run(
				listOf("mcp", "stdio", "--endpoint", endpoint, "--token", token),
				stdin = ByteArrayInputStream(input.toByteArray(Charsets.UTF_8)),
				stdout = PrintStream(out, true, Charsets.UTF_8),
				stderr = PrintStream(err, true, Charsets.UTF_8),
			)
			assertEquals(CLI_EXIT_OK, exit, "stderr=${err.toString(Charsets.UTF_8)}")
			val lines = out.toString(Charsets.UTF_8).trim().lines()
			assertEquals(2, lines.size)
			assertEquals("2025-03-26", Json.parseToJsonElement(lines[0]).jsonObject["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
			assertEquals("true", Json.parseToJsonElement(lines[1]).jsonObject["result"]!!.jsonObject["pong"]!!.jsonPrimitive.content)
			assertEquals("stdio-sess-42", capturedSession.get())
		} finally {
			server.stop(0)
		}
	}

	@Test
	fun `help cli works offline for overview domains operation search and guide`() {
		fun runHelp(vararg args: String): Pair<Int, String> {
			val out = ByteArrayOutputStream()
			val err = ByteArrayOutputStream()
			val code = HelpCli.run(
				listOf("help") + args.toList(),
				stdout = PrintStream(out, true, Charsets.UTF_8),
				stderr = PrintStream(err, true, Charsets.UTF_8),
			)
			return code to out.toString(Charsets.UTF_8)
		}

		val (overviewCode, overviewText) = runHelp()
		assertEquals(CLI_EXIT_OK, overviewCode)
		assertTrue("p2l server" in overviewText)
		assertTrue("p2l call" in overviewText)

		val (domainsCode, domainsJsonText) = runHelp("domains", "--scope", "cubism", "--json")
		assertEquals(CLI_EXIT_OK, domainsCode)
		val domainsJson = Json.parseToJsonElement(domainsJsonText).jsonObject
		val domainNames = domainsJson["domains"]!!.jsonArray.map { it.jsonObject["domain"]!!.jsonPrimitive.content }
		assertTrue("view" in domainNames)
		assertTrue("motion" in domainNames)
		assertTrue("surface" !in domainNames, "cubism scope should exclude p2lrt-only surface domain")

		val (opCode, opJsonText) = runHelp("workspace_inspect", "--json")
		assertEquals(CLI_EXIT_OK, opCode)
		val opJson = Json.parseToJsonElement(opJsonText).jsonObject
		assertEquals("workspace_inspect", opJson["id"]!!.jsonPrimitive.content)
		assertTrue(opJson["examples"]!!.jsonObject["cli"]!!.jsonPrimitive.content.startsWith("p2l call workspace_inspect"))

		val (searchCode, searchJsonText) = runHelp("search", "physics", "--json")
		assertEquals(CLI_EXIT_OK, searchCode)
		val searchResults = Json.parseToJsonElement(searchJsonText).jsonObject["results"]!!.jsonArray
		assertTrue(searchResults.isNotEmpty())

		val (guideCode, guideJsonText) = runHelp("guide", "workflow", "--json")
		assertEquals(CLI_EXIT_OK, guideCode)
		val guideJson = Json.parseToJsonElement(guideJsonText).jsonObject
		assertEquals("workflow", guideJson["id"]!!.jsonPrimitive.content)
		assertTrue(guideJson["markdown"]!!.jsonPrimitive.content.isNotBlank())
	}

	@Test
	fun `global output flag and call body-json avoid --json position conflicts`() {
		// Global --output json before subcommand
		val g1 = extractGlobalCliOptions(listOf("--output", "json", "call", "workspace_overview"))
		assertEquals(listOf("call", "workspace_overview"), g1.command)
		assertTrue(g1.jsonOutput)

		val g2 = extractGlobalCliOptions(listOf("--output=json", "server", "list"))
		assertEquals(listOf("server", "list"), g2.command)
		assertTrue(g2.jsonOutput)

		// Legacy --json before subcommand also accepted as global JSON output
		val g3 = extractGlobalCliOptions(listOf("--json", "help", "domains"))
		assertEquals(listOf("help", "domains"), g3.command)
		assertTrue(g3.jsonOutput)

		// Legacy one-shot PSD mode preserves --output <dir>
		val legacy = extractGlobalCliOptions(listOf("--input", "char.psd", "--output", "dist/out"))
		assertEquals(listOf("--input", "char.psd", "--output", "dist/out"), legacy.command)
		assertNull(legacy.outputFormat)

		// Invalid --output before subcommand fails with usage error
		assertFailsWith<CliUsageException> {
			extractGlobalCliOptions(listOf("--output", "yaml", "help", "domains"))
		}

		// CallCli supports --body-json, --output json, and bare --json without "requires a value"
		val bodyOpts = requireNotNull(
			CallCli.parseOptions(listOf("call", "workspace_inspect", "--body-json", """{"scope":"layers"}""", "--output", "json")),
		)
		assertEquals("""{"scope":"layers"}""", bodyOpts.jsonArg)

		val bareJsonOpts = requireNotNull(
			CallCli.parseOptions(listOf("call", "project_open", "--path", "C:/a.psd2live", "--json")),
		)
		assertNull(bareJsonOpts.jsonArg)
		assertEquals("C:/a.psd2live", bareJsonOpts.flatFlags["path"])

		// ServerCli and HelpCli accept --output json
		assertTrue(requireNotNull(ServerCli.parseListOptions(listOf("--output", "json"))).json)
		assertTrue(requireNotNull(ServerCli.parseStartOptions(listOf("--output=json"))).json)
		assertTrue(HelpCli.parseOptions(listOf("help", "domains", "--output", "json")).json)
	}

	@Test
	fun `call cli auto-fills required state project_id and request_id via workspace_get_operation and workspace_inspect`() {
		val token = "autofill-bearer-token-1234567890"
		val capturedOpenRequest = AtomicReference<JsonObject?>(null)
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/mcp") { exchange ->
			if (exchange.requestMethod == "DELETE") {
				exchange.sendResponseHeaders(204, -1)
				exchange.close()
				return@createContext
			}
			val body = exchange.requestBody.readBytes().decodeToString()
			val msg = Json.parseToJsonElement(body).jsonObject
			val method = msg["method"]?.jsonPrimitive?.content
			val id = msg["id"]
			val reply: String = when (method) {
				"initialize" -> """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26","serverInfo":{"name":"test","version":"1"}}}"""
				"notifications/initialized" -> ""
				"tools/list" -> """{"jsonrpc":"2.0","id":$id,"result":{"tools":[
					{"name":"workspace_call","inputSchema":{"type":"object","properties":{"operation":{"type":"string"},"request":{"type":"object"}}}},
					{"name":"workspace_get_operation","inputSchema":{"type":"object","properties":{"request":{"type":"object"}}}},
					{"name":"workspace_inspect","inputSchema":{"type":"object","properties":{"request":{"type":"object"}}}}
				]}}"""
				"tools/call" -> {
					val params = msg["params"]!!.jsonObject
					val toolName = params["name"]!!.jsonPrimitive.content
					val args = params["arguments"]!!.jsonObject
					when (toolName) {
						"workspace_get_operation" -> """{"jsonrpc":"2.0","id":$id,"result":{"isError":false,"structuredContent":{"ok":true,"data":{"id":"project_open","request_schema":{"type":"object","properties":{"path":{"type":"string"},"discard_unsaved":{"type":"boolean"},"request_id":{"type":"string"},"project_id":{"type":["string","null"]},"state":{"type":"string"}},"required":["path","request_id","project_id","state"]}}},"content":[]}}"""
						"workspace_inspect" -> """{"jsonrpc":"2.0","id":$id,"result":{"isError":false,"structuredContent":{"ok":true,"data":{"scope":"project","project_id":"proj-1","state":"st-42"}},"content":[]}}"""
						"workspace_call" -> {
							val req = args["request"]!!.jsonObject
							capturedOpenRequest.set(req)
							"""{"jsonrpc":"2.0","id":$id,"result":{"isError":false,"structuredContent":{"ok":true,"operation":"project_open","data":{"state":"st-43","project_id":"proj-2"}},"content":[]}}"""
						}
						else -> """{"jsonrpc":"2.0","id":$id,"result":{"isError":false,"structuredContent":{"ok":true,"data":{}},"content":[]}}"""
					}
				}
				else -> """{"jsonrpc":"2.0","id":$id,"result":{}}"""
			}
			exchange.responseHeaders.add("Mcp-Session-Id", "sess-autofill-1")
			if (reply.isEmpty()) {
				exchange.sendResponseHeaders(202, -1)
			} else {
				val bytes = reply.toByteArray(Charsets.UTF_8)
				exchange.responseHeaders.add("Content-Type", "application/json")
				exchange.sendResponseHeaders(200, bytes.size.toLong())
				exchange.responseBody.write(bytes)
			}
			exchange.close()
		}
		server.start()
		try {
			val endpoint = "http://127.0.0.1:${server.address.port}/mcp"
			val out = ByteArrayOutputStream()
			val err = ByteArrayOutputStream()
			val exit = CallCli.run(
				listOf("call", "project_open", "--endpoint", endpoint, "--token", token, "--path", "C:/models/hero.psd2live"),
				stdout = PrintStream(out, true, Charsets.UTF_8),
				stderr = PrintStream(err, true, Charsets.UTF_8),
			)
			assertEquals(CLI_EXIT_OK, exit, "stderr=${err.toString(Charsets.UTF_8)}")
			val sent = requireNotNull(capturedOpenRequest.get())
			assertEquals("C:/models/hero.psd2live", sent["path"]!!.jsonPrimitive.content)
			assertEquals("st-42", sent["state"]!!.jsonPrimitive.content)
			assertEquals("proj-1", sent["project_id"]!!.jsonPrimitive.content)
			assertTrue(sent["request_id"]!!.jsonPrimitive.content.startsWith("cli-"))
		} finally {
			server.stop(0)
		}
	}

	@Test
	fun `windows detached process quoting and environment block formatting`() {
		assertEquals("simple", WindowsDetachedProcess.quoteArgument("simple"))
		assertEquals("\"has space\"", WindowsDetachedProcess.quoteArgument("has space"))
		assertEquals("\"a\\\"b\"", WindowsDetachedProcess.quoteArgument("a\"b"))
		assertEquals("\"C:\\Program Files\\Java\\\\\"", WindowsDetachedProcess.quoteArgument("C:\\Program Files\\Java\\"))

		val envBytes = WindowsDetachedProcess.buildUnicodeEnvironmentBlock(
			mapOf("B_KEY" to "2", "a_key" to "1"),
			mapOf("PSD2LIVE_MCP_TOKEN" to "secret"),
		)
		val decoded = String(envBytes, Charsets.UTF_16LE)
		assertTrue(decoded.endsWith("\u0000\u0000"))
		val entries = decoded.dropLast(2).split('\u0000')
		assertEquals(listOf("a_key=1", "B_KEY=2", "PSD2LIVE_MCP_TOKEN=secret"), entries)
	}
}
