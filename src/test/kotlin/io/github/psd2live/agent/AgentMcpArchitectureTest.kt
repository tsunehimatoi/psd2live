package io.github.psd2live.agent

import io.github.psd2live.application.*
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.prefs.Preferences
import javax.imageio.ImageIO
import kotlin.test.*

class AgentMcpArchitectureTest {

    private val client = java.lang.reflect.Proxy.newProxyInstance(
        ClientConnection::class.java.classLoader,
        arrayOf(ClientConnection::class.java),
    ) { _, method, _ ->
        if (method.name == "getSessionId") "test-session" else null
    } as ClientConnection

    @Test
    fun shapeAndProfileAliasesAreBackwardCompatible() {
        assertEquals(AgentToolShape.GROUPED, AgentToolShape.fromKey("core"))
        assertEquals(AgentToolShape.GROUPED, AgentToolShape.fromKey("grouped"))
        assertEquals(AgentToolShape.FLAT, AgentToolShape.fromKey("full"))
        assertEquals(AgentToolShape.FLAT, AgentToolShape.fromKey("flat"))
        assertEquals(AgentToolShape.MINIMAL, AgentToolShape.fromKey("minimal"))
        assertNull(AgentToolShape.fromKey("unknown"))

        assertEquals(AgentToolProfile.CORE, AgentToolProfile.fromKey("core"))
        assertEquals(AgentToolProfile.CORE, AgentToolProfile.fromKey("grouped"))
        assertEquals(AgentToolProfile.FULL, AgentToolProfile.fromKey("full"))
        assertEquals(AgentToolProfile.FULL, AgentToolProfile.fromKey("flat"))

        assertEquals(AgentCapabilityScope.CUBISM, AgentCapabilityScope.fromKey("cubism"))
        assertEquals(AgentCapabilityScope.P2LRT, AgentCapabilityScope.fromKey("p2lrt"))
        assertEquals(AgentCapabilityScope.ALL, AgentCapabilityScope.fromKey("all"))
        assertNull(AgentCapabilityScope.fromKey("other"))
    }

    @Test
    fun operationCapabilityTagsAndListFilterWork() = runBlocking {
        val temp = Files.createTempDirectory("mcp-cap-tags-")
        try {
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = temp.resolve("captures")).use { operations ->
                        val defs = operations.registry.definitions().associateBy { it.id }

                        assertEquals(OperationCapability.CORE, defs.getValue("workspace_capabilities").capability)
                        assertEquals(OperationCapability.CORE, defs.getValue("history_undo").capability)
                        assertEquals(OperationCapability.CORE, defs.getValue("history_redo").capability)
                        assertEquals(OperationCapability.CORE, defs.getValue("rig_generate").capability)
                        assertEquals(OperationCapability.CORE, defs.getValue("view_render_model").capability)

                        assertEquals(OperationCapability.CUBISM, defs.getValue("parameter_create").capability)
                        assertEquals(OperationCapability.CUBISM, defs.getValue("rig_deform").capability)
                        assertEquals(OperationCapability.CUBISM, defs.getValue("simulation_bake").capability)

                        assertEquals(OperationCapability.P2LRT, defs.getValue("surface_put").capability)
                        assertEquals("1.6", defs.getValue("surface_put").abiVersion)
                        assertEquals(OperationCapability.P2LRT, defs.getValue("touch_policy_put").capability)
                        assertEquals("1.6", defs.getValue("touch_policy_put").abiVersion)
                        assertEquals(OperationCapability.P2LRT, defs.getValue("logic_graph_put").capability)
                        assertEquals("1.6", defs.getValue("logic_graph_put").abiVersion)
                        assertEquals(OperationCapability.P2LRT, defs.getValue("collider_put").capability)
                        assertEquals("1.6", defs.getValue("collider_put").abiVersion)
                        assertEquals(OperationCapability.P2LRT, defs.getValue("simulation_put").capability)
                        assertNull(defs.getValue("simulation_put").abiVersion)

                        assertEquals(OperationCapability.DEV, defs.getValue("plugin_dev_contract").capability)
                        assertEquals(OperationCapability.DEV, defs.getValue("modifier_code_plan").capability)

                        val catalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                        val listResult = catalog.tools.getValue("workspace_list_operations").handler(
                            buildJsonObject {
                                putJsonObject("request") {
                                    put("capability", "p2lrt")
                                    put("limit", 100)
                                }
                            },
                        )
                        assertNotEquals(true, listResult.isError)
                        val items = listResult.structuredContent!!.getValue("data").jsonObject.getValue("items").jsonArray
                        assertTrue(items.isNotEmpty())
                        assertTrue(items.all { it.jsonObject.getValue("capability").jsonPrimitive.content == "p2lrt" })
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun shapesScopesAndStrictScopeEnforcement() = runBlocking {
        val temp = Files.createTempDirectory("mcp-shapes-")
        try {
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = temp.resolve("captures")).use { operations ->
                        val minimal = AgentToolCatalog(
                            operations.registry, host,
                            shape = AgentToolShape.MINIMAL,
                            scope = AgentCapabilityScope.ALL,
                        )
                        assertEquals(
                            setOf(
                                "workspace_overview", "workspace_inspect", "workspace_list_operations",
                                "workspace_get_operation", "workspace_capabilities",
                                "workspace_apply_edits", "workspace_preview_edits",
                                "view", "history", "workspace_call",
                            ),
                            minimal.tools.keys,
                        )

                        val groupedCubism = AgentToolCatalog(
                            operations.registry, host,
                            shape = AgentToolShape.GROUPED,
                            scope = AgentCapabilityScope.CUBISM,
                            strictScope = true,
                        )
                        assertTrue("parameter" in groupedCubism.tools)
                        assertTrue("history" in groupedCubism.tools)
                        assertFalse("surface" in groupedCubism.tools, "P2LRT family must be hidden in cubism scope")
                        assertFalse("plugin_dev" in groupedCubism.tools, "DEV family must be hidden in cubism scope")
                        assertFalse("modifier" in groupedCubism.tools, "DEV family must be hidden in cubism scope")

                        // Strict scope blocks out-of-scope workspace_call
                        val blockedCall = groupedCubism.tools.getValue("workspace_call").handler(
                            buildJsonObject {
                                put("operation", "surface_list")
                                putJsonObject("request") {}
                            },
                        )
                        assertEquals(true, blockedCall.isError)
                        val err = blockedCall.structuredContent!!.getValue("error").jsonObject
                        assertEquals("capability_disabled", err.getValue("code").jsonPrimitive.content)
                        assertEquals("p2lrt", err.getValue("capability").jsonPrimitive.content)
                        assertEquals("cubism", err.getValue("active_scope").jsonPrimitive.content)
                        assertTrue(err.getValue("recovery_hint").jsonPrimitive.content.isNotBlank())

                        // Non-strict cubism hides surface from tools/list but still allows workspace_call
                        val nonStrictCubism = AgentToolCatalog(
                            operations.registry, host,
                            shape = AgentToolShape.GROUPED,
                            scope = AgentCapabilityScope.CUBISM,
                            strictScope = false,
                        )
                        assertFalse("surface" in nonStrictCubism.tools)
                        val allowedCall = nonStrictCubism.tools.getValue("workspace_call").handler(
                            buildJsonObject {
                                put("operation", "plugin_dev_contract")
                                putJsonObject("request") {}
                            },
                        )
                        assertNotEquals(true, allowedCall.isError)

                        // Flat mode exposes wait_ms on job-backed operations
                        val flatAll = AgentToolCatalog(
                            operations.registry, host,
                            shape = AgentToolShape.FLAT,
                            scope = AgentCapabilityScope.ALL,
                        )
                        val projectCreateTool = flatAll.tools.getValue("project_create")
                        assertTrue("wait_ms" in projectCreateTool.inputSchema.getValue("properties").jsonObject)
                        assertFalse("wait_ms" in flatAll.tools.getValue("workspace_capabilities").inputSchema.getValue("properties").jsonObject)

                        // Execute project_create in flat mode with wait_ms > 0 and verify it waits to completion
                        val created = projectCreateTool.handler(
                            buildJsonObject {
                                putJsonObject("request") {
                                    put("request_id", "flat-wait-1")
                                    put("project_id", JsonNull)
                                    put("state", host.snapshot().state)
                                    put("width", 128)
                                    put("height", 128)
                                    put("discard_unsaved", true)
                                }
                                put("wait_ms", 15_000)
                            },
                        )
                        assertNotEquals(true, created.isError, "flat project_create failed: ${created.structuredContent}")
                        val jobData = created.structuredContent!!.getValue("data").jsonObject
                        assertEquals(true, jobData.getValue("terminal").jsonPrimitive.boolean)
                        assertEquals("completed", jobData.getValue("status").jsonPrimitive.content)
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun docBugsAreFixedAndHistorySummaryMentionsGitOps() = runBlocking {
        val temp = Files.createTempDirectory("mcp-docs-fix-")
        try {
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host).use { operations ->
                        val catalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                        val server = createAgentMcpServer(host, catalog)
                        val instructions = agentInstructions(AgentToolShape.GROUPED)
                        val historyFamily = AGENT_TOOL_FAMILIES.first { it.name == "history" }
                        assertTrue("log" in historyFamily.summary)
                        assertTrue("undo" in historyFamily.summary)
                        assertTrue("redo" in historyFamily.summary)
                        assertTrue("branch" in historyFamily.summary)
                        assertTrue("squash" in historyFamily.summary)

                        val workflowsHandler = server.resources.getValue("psd2live://docs/workflows").readHandler
                        val workflows = workflowsHandler.invoke(
                            client,
                            io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest(
                                io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams("psd2live://docs/workflows"),
                            ),
                        ).contents.first() as io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
                        assertTrue("view(op=render_model)" in workflows.text)
                        assertFalse("view(op=render)" in workflows.text)
                        assertTrue("view(op=render_model)" in instructions)
                        assertFalse("view(op=render)" in instructions)
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun capabilitiesUndoRedoFailureHintsAndViewFileSandbox() = runBlocking {
        val temp = Files.createTempDirectory("mcp-p0-e2e-")
        try {
            val captureDir = temp.resolve("captures")
            val pngPath = temp.resolve("layer.png")
            BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB).apply {
                createGraphics().apply { color = Color(200, 120, 90, 255); fillRect(8, 8, 48, 48); dispose() }
                ImageIO.write(this, "png", pngPath.toFile())
            }
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = captureDir).use { operations ->
                        val catalog = AgentToolCatalog(
                            operations.registry, host,
                            shape = AgentToolShape.GROUPED,
                            scope = AgentCapabilityScope.P2LRT,
                            strictScope = false,
                            captureDirectory = captureDir,
                        )

                        // 1. workspace_capabilities
                        val capResult = catalog.tools.getValue("workspace_capabilities").handler(
                            buildJsonObject { putJsonObject("request") {} },
                        )
                        assertNotEquals(true, capResult.isError)
                        val capData = capResult.structuredContent!!.getValue("data").jsonObject
                        assertEquals("2.0", capData.getValue("mcp_api_version").jsonPrimitive.content)
                        assertEquals("1.6", capData.getValue("p2lrt_abi_version").jsonPrimitive.content)
                        assertEquals("grouped", capData.getValue("shape").jsonPrimitive.content)
                        assertEquals("p2lrt", capData.getValue("scope").jsonPrimitive.content)
                        assertEquals(captureDir.toAbsolutePath().normalize().toString(), capData.getValue("capture_directory").jsonPrimitive.content)

                        // 2. invalid_request includes expected_schema for offending field
                        val invalidResult = catalog.tools.getValue("project").handler(
                            buildJsonObject {
                                put("op", "create")
                                putJsonObject("request") {
                                    put("state", host.snapshot().state)
                                    put("width", "not-an-int")
                                    put("height", 128)
                                }
                            },
                        )
                        assertEquals(true, invalidResult.isError)
                        val invalidErr = invalidResult.structuredContent!!.getValue("error").jsonObject
                        assertEquals("invalid_request", invalidErr.getValue("code").jsonPrimitive.content)
                        val expectedSchema = assertNotNull(invalidErr["expected_schema"]?.jsonObject, "Expected expected_schema in $invalidErr")
                        assertEquals("integer", expectedSchema.getValue("type").jsonPrimitive.content)

                        // 3. Create project + checkpoint + history_undo / history_redo
                        val createRes = catalog.tools.getValue("project").handler(
                            buildJsonObject {
                                put("op", "create")
                                putJsonObject("request") {
                                    put("state", host.snapshot().state)
                                    put("width", 128)
                                    put("height", 128)
                                    put("discard_unsaved", true)
                                }
                            },
                        )
                        assertNotEquals(true, createRes.isError)

                        // Import & place a layer so view_render_model has geometry
                        val matRes = catalog.tools.getValue("workspace_call").handler(
                            buildJsonObject {
                                put("operation", "material_import")
                                putJsonObject("request") {
                                    put("state", host.snapshot().state)
                                    putJsonArray("paths") { add(pngPath.toAbsolutePath().toString()) }
                                }
                            },
                        )
                        assertNotEquals(true, matRes.isError, "material_import failed: ${matRes.structuredContent}")
                        val matListRes = catalog.tools.getValue("workspace_call").handler(
                            buildJsonObject {
                                put("operation", "material_list")
                                putJsonObject("request") {}
                            },
                        )
                        assertNotEquals(true, matListRes.isError)
                        val matId = matListRes.structuredContent!!.getValue("data").jsonObject
                            .getValue("items").jsonArray.first().jsonObject.getValue("id").jsonPrimitive.content

                        val placeRes = catalog.tools.getValue("workspace_call").handler(
                            buildJsonObject {
                                put("operation", "layer_place")
                                putJsonObject("request") {
                                    put("state", host.snapshot().state)
                                    put("material_id", matId)
                                    put("layer_id", "face")
                                    putJsonObject("rect") { put("left", 16); put("top", 16); put("width", 80); put("height", 80) }
                                }
                            },
                        )
                        assertNotEquals(true, placeRes.isError, "layer_place failed: ${placeRes.structuredContent}")

                        val cpRes = catalog.tools.getValue("history").handler(
                            buildJsonObject {
                                put("op", "checkpoint")
                                putJsonObject("request") {
                                    put("state", host.snapshot().state)
                                    put("summary", "cp-1")
                                }
                            },
                        )
                        assertNotEquals(true, cpRes.isError)
                        val headBeforeUndo = cpRes.structuredContent!!.getValue("data").jsonObject.getValue("history_node_id").jsonPrimitive.content

                        // 4. Passing history_node_id as state triggers recovery_hint
                        val badStateRes = catalog.tools.getValue("history").handler(
                            buildJsonObject {
                                put("op", "checkpoint")
                                putJsonObject("request") {
                                    put("state", headBeforeUndo)
                                    put("summary", "should-fail")
                                }
                            },
                        )
                        assertEquals(true, badStateRes.isError)
                        val conflictErr = badStateRes.structuredContent!!.getValue("error").jsonObject
                        assertEquals("state_conflict", conflictErr.getValue("code").jsonPrimitive.content)
                        assertTrue("history_node_id" in conflictErr.getValue("recovery_hint").jsonPrimitive.content)

                        // 5. history_undo & history_redo
                        val undoRes = catalog.tools.getValue("history").handler(
                            buildJsonObject {
                                put("op", "undo")
                                putJsonObject("request") {
                                    put("state", host.snapshot().state)
                                    put("steps", 1)
                                }
                            },
                        )
                        assertNotEquals(true, undoRes.isError, "history_undo failed: ${undoRes.structuredContent}")
                        val undoData = undoRes.structuredContent!!.getValue("data").jsonObject
                        assertEquals(true, undoData.getValue("applied").jsonPrimitive.boolean)
                        assertEquals(1, undoData.getValue("steps_applied").jsonPrimitive.int)
                        assertEquals(headBeforeUndo, undoData.getValue("previous_node_id").jsonPrimitive.content)
                        assertNotEquals(headBeforeUndo, undoData.getValue("history_node_id").jsonPrimitive.content)

                        val redoRes = catalog.tools.getValue("history").handler(
                            buildJsonObject {
                                put("op", "redo")
                                putJsonObject("request") {
                                    put("state", host.snapshot().state)
                                    put("steps", 1)
                                }
                            },
                        )
                        assertNotEquals(true, redoRes.isError, "history_redo failed: ${redoRes.structuredContent}")
                        val redoData = redoRes.structuredContent!!.getValue("data").jsonObject
                        assertEquals(true, redoData.getValue("applied").jsonPrimitive.boolean)
                        assertEquals(headBeforeUndo, redoData.getValue("history_node_id").jsonPrimitive.content)

                        // Redo at tip returns applied=false
                        val redoAtTip = catalog.tools.getValue("history").handler(
                            buildJsonObject {
                                put("op", "redo")
                                putJsonObject("request") {
                                    put("state", host.snapshot().state)
                                }
                            },
                        )
                        assertNotEquals(true, redoAtTip.isError)
                        assertEquals(false, redoAtTip.structuredContent!!.getValue("data").jsonObject.getValue("applied").jsonPrimitive.boolean)

                        // 6. view_render_model with output_mode = file, both, inline, and traversal rejection
                        val viewport = buildJsonObject {
                            put("mode", "canvas_rect")
                            put("left", 0)
                            put("top", 0)
                            put("width", 128)
                            put("height", 128)
                        }
                        val renderFile = catalog.tools.getValue("view").handler(
                            buildJsonObject {
                                put("op", "render_model")
                                putJsonObject("request") {
                                    put("viewport", viewport)
                                    put("output_mode", "file")
                                    put("output_path", "sub/frame1.png")
                                }
                            },
                        )
                        assertNotEquals(true, renderFile.isError, "view file mode failed: ${renderFile.structuredContent}")
                        assertTrue(renderFile.content.filterIsInstance<ImageContent>().isEmpty(), "file mode must omit inline ImageContent")
                        val fileData = renderFile.structuredContent!!.getValue("data").jsonObject
                        assertEquals("file", fileData.getValue("output_mode").jsonPrimitive.content)
                        val writtenPath = java.nio.file.Path.of(fileData.getValue("file_path").jsonPrimitive.content)
                        assertTrue(Files.isRegularFile(writtenPath))
                        assertTrue(writtenPath.startsWith(captureDir.toAbsolutePath().normalize()))

                        val renderBoth = catalog.tools.getValue("view").handler(
                            buildJsonObject {
                                put("op", "render_model")
                                putJsonObject("request") {
                                    put("viewport", viewport)
                                    put("output_mode", "both")
                                }
                            },
                        )
                        assertNotEquals(true, renderBoth.isError)
                        assertEquals(1, renderBoth.content.filterIsInstance<ImageContent>().size)
                        val bothPath = java.nio.file.Path.of(
                            renderBoth.structuredContent!!.getValue("data").jsonObject.getValue("file_path").jsonPrimitive.content,
                        )
                        assertTrue(Files.isRegularFile(bothPath))

                        // Path traversal is rejected
                        val traversal = catalog.tools.getValue("view").handler(
                            buildJsonObject {
                                put("op", "render_model")
                                putJsonObject("request") {
                                    put("viewport", viewport)
                                    put("output_mode", "file")
                                    put("output_path", "../escape.png")
                                }
                            },
                        )
                        assertEquals(true, traversal.isError)

                        // output_path without file/both is rejected
                        val inlineWithPath = catalog.tools.getValue("view").handler(
                            buildJsonObject {
                                put("op", "render_model")
                                putJsonObject("request") {
                                    put("viewport", viewport)
                                    put("output_mode", "inline")
                                    put("output_path", "nope.png")
                                }
                            },
                        )
                        assertEquals(true, inlineWithPath.isError)
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun perSessionHeaderAndQueryOverridesWorkOnSameHttpService() = runBlocking {
        val temp = Files.createTempDirectory("mcp-http-override-")
        try {
            val token = AgentMcpCredentials.generateToken()
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = temp.resolve("captures")).use { operations ->
                        val config = AgentMcpConfig(
                            port = 0,
                            token = token,
                            shape = AgentToolShape.GROUPED,
                            scope = AgentCapabilityScope.ALL,
                            strictScope = false,
                            runtimeFile = temp.resolve("mcp-runtime.json"),
                            captureDirectory = temp.resolve("captures"),
                        )
                        AgentMcpService(host, config, operations).use { service ->
                            val info = service.start()
                            val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

                            fun postJson(url: String, body: String, headers: Map<String, String> = emptyMap()): HttpResponse<String> {
                                val builder = HttpRequest.newBuilder(URI.create(url))
                                    .header("Authorization", "Bearer $token")
                                    .header("Content-Type", "application/json")
                                    .header("Accept", "application/json, text/event-stream")
                                headers.forEach { (k, v) -> builder.header(k, v) }
                                return http.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
                            }

                            val initBody = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"test","version":"1.0"}}}"""

                            // Invalid override returns 400
                            val badResp = postJson(info.endpoint, initBody, mapOf(MCP_SHAPE_HEADER to "nonexistent"))
                            assertEquals(400, badResp.statusCode())

                            // Session A: minimal + cubism + strict_scope=true via headers
                            val initA = postJson(
                                info.endpoint,
                                initBody,
                                mapOf(
                                    MCP_SHAPE_HEADER to "minimal",
                                    MCP_SCOPE_HEADER to "cubism",
                                    MCP_STRICT_SCOPE_HEADER to "true",
                                ),
                            )
                            assertEquals(200, initA.statusCode(), "initA failed: ${initA.body()}")
                            val sessionA = assertNotNull(initA.headers().firstValue("mcp-session-id").orElse(null))

                            // Session B: flat + p2lrt via query params
                            val initB = postJson("${info.endpoint}?shape=flat&scope=p2lrt", initBody)
                            assertEquals(200, initB.statusCode(), "initB failed: ${initB.body()}")
                            val sessionB = assertNotNull(initB.headers().firstValue("mcp-session-id").orElse(null))

                            val listBody = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
                            val toolsA = Json.parseToJsonElement(
                                postJson(info.endpoint, listBody, mapOf("mcp-session-id" to sessionA)).body(),
                            ).jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
                                .map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()

                            val toolsB = Json.parseToJsonElement(
                                postJson(info.endpoint, listBody, mapOf("mcp-session-id" to sessionB)).body(),
                            ).jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
                                .map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()

                            assertEquals(10, toolsA.size)
                            assertTrue("workspace_call" in toolsA)
                            assertTrue("surface_put" in toolsB)
                            assertFalse("plugin_dev_contract" in toolsB, "p2lrt scope must hide DEV ops")

                            // Runtime file has new metadata fields alongside legacy profile
                            val runtimeJson = Json.parseToJsonElement(Files.readString(temp.resolve("mcp-runtime.json"))).jsonObject
                            assertEquals("core", runtimeJson.getValue("profile").jsonPrimitive.content)
                            assertEquals("grouped", runtimeJson.getValue("shape").jsonPrimitive.content)
                            assertEquals("all", runtimeJson.getValue("scope").jsonPrimitive.content)
                            assertEquals("2.0", runtimeJson.getValue("mcp_api_version").jsonPrimitive.content)
                        }
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun preferencesSettingsStoreReadsLegacyProfileAndPersistsNewDimensions() {
        val node = Preferences.userRoot().node("io/github/psd2live/test/mcp-settings-${System.nanoTime()}")
        try {
            val token = AgentMcpCredentials.generateToken()
            node.put("agent_mcp_bearer_token", token)
            node.put("agent_mcp_profile", "full")
            val store = PreferencesAgentMcpSettingsStore(node)
            val legacyLoaded = store.load()
            assertEquals(AgentToolProfile.FULL, legacyLoaded.profile)
            assertEquals(AgentToolShape.FLAT, legacyLoaded.shape)
            assertEquals(AgentCapabilityScope.ALL, legacyLoaded.scope)
            assertFalse(legacyLoaded.strictScope)

            store.save(
                legacyLoaded.copy(
                    shape = AgentToolShape.MINIMAL,
                    scope = AgentCapabilityScope.CUBISM,
                    strictScope = true,
                ),
            )
            val reloaded = store.load()
            assertEquals(AgentToolShape.MINIMAL, reloaded.shape)
            assertEquals(AgentToolProfile.CORE, reloaded.profile)
            assertEquals(AgentCapabilityScope.CUBISM, reloaded.scope)
            assertTrue(reloaded.strictScope)
        } finally {
            runCatching { node.removeNode() }
        }
    }
}
