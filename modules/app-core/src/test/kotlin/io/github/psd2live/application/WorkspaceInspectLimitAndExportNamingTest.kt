/**
 * Verifies unbounded query limits on MCP inspect/list operations and
 * deterministic export filenames before save-as, after save-as, and after reopen.
 */
package io.github.psd2live.application

import io.github.psd2live.agent.AgentToolCatalog
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.createAgentMcpServer
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceInspectLimitAndExportNamingTest {
    private val client = java.lang.reflect.Proxy.newProxyInstance(
        ClientConnection::class.java.classLoader,
        arrayOf(ClientConnection::class.java),
    ) { _, method, _ ->
        if (method.name == "getSessionId") "test" else null
    } as ClientConnection

    @Test
    fun unlockedQueryLimitsAndDeterministicExportFilenameAfterSaveAsAndReopen() = runBlocking {
        val temp = Files.createTempDirectory("mcp-limit-export-name-")
        try {
            val png = temp.resolve("disc.png")
            val img = BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB).apply {
                createGraphics().apply {
                    color = Color(220, 90, 120, 255)
                    fillOval(4, 4, 24, 24)
                    dispose()
                }
            }
            ImageIO.write(img, "png", png.toFile())

            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host).use { operations ->
                        val catalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                        val server = createAgentMcpServer(host, catalog)

                        // Verify workspace_inspect's published limit schema has no upper cap and documents unboundedness.
                        val inspectTool = catalog.tools.getValue("workspace_inspect")
                        val limitProp = inspectTool.inputSchema
                            .getValue("properties").jsonObject
                            .getValue("request").jsonObject
                            .getValue("properties").jsonObject
                            .getValue("limit").jsonObject
                        assertEquals(1, limitProp["minimum"]?.jsonPrimitive?.int)
                        assertNull(limitProp["maximum"], "workspace_inspect limit should have no upper cap")
                        assertTrue(limitProp["description"]?.jsonPrimitive?.content.orEmpty().contains("unbounded"))

                        suspend fun callCore(op: String, reqObj: JsonObject): JsonObject {
                            val result = server.tools.getValue("workspace_call").handler.invoke(
                                client,
                                CallToolRequest(
                                    CallToolRequestParams(
                                        "workspace_call",
                                        buildJsonObject { put("operation", op); put("request", reqObj) },
                                    ),
                                ),
                            )
                            val content = assertNotNull(result.structuredContent, "Missing structuredContent for $op")
                            assertEquals(true, content["ok"]?.jsonPrimitive?.boolean, "$op failed: $content")
                            var data = content.getValue("data").jsonObject
                            var polls = 0
                            while (op != "job_wait" && data["terminal"] == JsonPrimitive(false) && polls < 10) {
                                polls++
                                data = callCore("job_wait", buildJsonObject {
                                    put("id", data.getValue("id"))
                                    put("timeout_ms", 30_000)
                                })
                            }
                            if (data["status"]?.jsonPrimitive?.contentOrNull in setOf("failed", "cancelled")) {
                                fail("$op job failed: $data")
                            }
                            return data["result"]?.jsonObject ?: data
                        }

                        // Direct workspace_inspect tool call with limit=100 and limit=500 (previously rejected >64).
                        var state = callCore("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        callCore("project_create", buildJsonObject {
                            put("state", state)
                            put("width", 128); put("height", 128); put("discard_unsaved", true)
                        })
                        state = callCore("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        callCore("material_import", buildJsonObject {
                            put("state", state)
                            putJsonArray("paths") { add(png.toString()) }
                        })
                        val matList = callCore("material_list", buildJsonObject { put("limit", 500) })
                        val matId = matList.getValue("items").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content
                        state = callCore("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        callCore("layer_place", buildJsonObject {
                            put("state", state)
                            put("material_id", matId)
                            put("layer_id", "body")
                        })

                        val directInspect = server.tools.getValue("workspace_inspect").handler.invoke(
                            client,
                            CallToolRequest(
                                CallToolRequestParams(
                                    "workspace_inspect",
                                    buildJsonObject {
                                        putJsonObject("request") {
                                            put("scope", "objects")
                                            put("limit", 100)
                                        }
                                    },
                                ),
                            ),
                        )
                        val directPayload = assertNotNull(directInspect.structuredContent)
                        assertEquals(true, directPayload["ok"]?.jsonPrimitive?.boolean, "limit=100 failed: $directPayload")
                        assertTrue(directPayload.getValue("data").jsonObject.getValue("items").jsonArray.isNotEmpty())

                        // High limits across overview, list_operations, job_list, snapshot_list, object_find.
                        val listedOps = callCore("workspace_list_operations", buildJsonObject { put("limit", 500) })
                        assertTrue(listedOps.getValue("items").jsonArray.size > 100)
                        callCore("workspace_overview", buildJsonObject { put("limit", 1000) })
                        callCore("job_list", buildJsonObject { put("limit", 200) })
                        callCore("snapshot_list", buildJsonObject { put("limit", 200) })
                        callCore("object_find", buildJsonObject { put("find", "body"); put("limit", 500) })

                        // 1) Before project_save_as: export uses default "model.p2lrt".
                        state = callCore("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        val outBefore = Files.createDirectories(temp.resolve("export-before"))
                        val expBefore = callCore("project_export_target", buildJsonObject {
                            put("state", state)
                            put("target", "p2lrt")
                            put("output_directory", outBefore.toString())
                        })
                        assertEquals(listOf("model.p2lrt"), expBefore.getValue("files").jsonArray.map { it.jsonPrimitive.content })

                        // 2) Immediately after project_save_as("astria_hero.psd2live"): exports "astria_hero.p2lrt".
                        val archive = temp.resolve("astria_hero.psd2live")
                        callCore("project_save_as", buildJsonObject { put("state", state); put("path", archive.toString()) })
                        state = callCore("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        val outAfterSave = Files.createDirectories(temp.resolve("export-after-save"))
                        val expAfterSave = callCore("project_export_target", buildJsonObject {
                            put("state", state)
                            put("target", "p2lrt")
                            put("output_directory", outAfterSave.toString())
                        })
                        assertEquals(listOf("astria_hero.p2lrt"), expAfterSave.getValue("files").jsonArray.map { it.jsonPrimitive.content })
                        assertTrue(Files.isRegularFile(outAfterSave.resolve("astria_hero.p2lrt")))

                        // 3) After reopening from disk in a fresh headless host (where OwnedProjectSource extracts <sha256>.psd),
                        //    export STILL outputs "astria_hero.p2lrt" — never a 64-hex hash filename!
                    }
                }
            }

            val archive = temp.resolve("astria_hero.psd2live")
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store-reopen")).use { host ->
                    presentation.attach(host)
                    host.openProjectAt(archive, discardUnsaved = true)
                    val outReopen = Files.createDirectories(temp.resolve("export-after-reopen"))
                    val expReopen = host.exportTarget(host.snapshot().state, "p2lrt", outReopen.toString(), emptyMap())
                    val files = expReopen.getValue("files").jsonArray.map { it.jsonPrimitive.content }
                    assertEquals(listOf("astria_hero.p2lrt"), files)
                    assertTrue(Files.isRegularFile(outReopen.resolve("astria_hero.p2lrt")))
                }
            }
        } finally {
            ModifierPluginStore.deleteTree(temp)
        }
    }
}
