/**
 * Integration test verifying MCP authoring, persistence, and P2LRT compilation of
 * ABI 1.6 dynamic surfaces, touch policies, logic graphs, and standalone colliders.
 */
package io.github.psd2live.application

import io.github.psd2live.agent.AgentToolCatalog
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.createAgentMcpServer
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.format.eval.P2lRuntime
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceAbi16ExtensionsMcpTest {
    private val client = java.lang.reflect.Proxy.newProxyInstance(
        ClientConnection::class.java.classLoader,
        arrayOf(ClientConnection::class.java),
    ) { _, method, _ ->
        if (method.name == "getSessionId") "test" else null
    } as ClientConnection

    @Test
    fun authorsSurfTochGrphAndStandaloneCollV2ThroughMcpPersistsAndCompilesToP2lrt() = runBlocking {
        val temp = Files.createTempDirectory("abi16-mcp-test-")
        try {
            val facePng = temp.resolve("face.png")
            val phonePng = temp.resolve("phone.png")
            BufferedImage(48, 48, BufferedImage.TYPE_INT_ARGB).apply {
                createGraphics().apply { color = Color(240, 200, 185, 255); fillRect(4, 4, 40, 40); dispose() }
                ImageIO.write(this, "png", facePng.toFile())
            }
            BufferedImage(24, 32, BufferedImage.TYPE_INT_ARGB).apply {
                createGraphics().apply { color = Color(30, 40, 60, 255); fillRect(2, 2, 20, 28); dispose() }
                ImageIO.write(this, "png", phonePng.toFile())
            }

            val archive = temp.resolve("abi16_model.psd2live")
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host).use { operations ->
                        val coreCatalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                        val fullCatalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.FULL)
                        val server = createAgentMcpServer(host, coreCatalog)

                        // 1) Verify CORE tool families and FULL individual tools are published.
                        assertTrue("surface" in coreCatalog.tools)
                        assertTrue("touch_policy" in coreCatalog.tools)
                        assertTrue("logic_graph" in coreCatalog.tools)
                        assertTrue("collider" in coreCatalog.tools)
                        for (toolName in listOf(
                            "surface_put", "surface_delete", "surface_list",
                            "touch_policy_put", "touch_policy_delete", "touch_policy_list",
                            "logic_graph_put", "logic_graph_machine_put", "logic_graph_machine_delete",
                            "logic_graph_clear", "logic_graph_get", "logic_graph_compile",
                            "collider_put", "collider_delete", "collider_mesh_put", "collider_mesh_delete", "collider_list",
                        )) {
                            assertTrue(toolName in fullCatalog.tools, "Missing FULL MCP tool: $toolName")
                        }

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
                            val content = assertNotNull(result.structuredContent)
                            assertEquals(true, content["ok"]?.jsonPrimitive?.boolean, "$op failed: $content")
                            var data = content.getValue("data").jsonObject
                            var polls = 0
                            while (op != "job_wait" && data["terminal"] == JsonPrimitive(false) && polls < 15) {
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

                        suspend fun callFamily(family: String, op: String, reqObj: JsonObject): JsonObject {
                            val result = server.tools.getValue(family).handler.invoke(
                                client,
                                CallToolRequest(
                                    CallToolRequestParams(
                                        family,
                                        buildJsonObject { put("op", op); put("request", reqObj) },
                                    ),
                                ),
                            )
                            val content = assertNotNull(result.structuredContent)
                            assertEquals(true, content["ok"]?.jsonPrimitive?.boolean, "$family($op) failed: $content")
                            return content.getValue("data").jsonObject
                        }

                        fun currentState(): String = host.snapshot().state

                        // Create project with two ArtMeshes ("face" and "phone_screen") and parameter "ParamAngleZ".
                        callCore("project_create", buildJsonObject {
                            put("state", currentState())
                            put("width", 80); put("height", 80); put("discard_unsaved", true)
                        })
                        callCore("material_import", buildJsonObject {
                            put("state", currentState())
                            putJsonArray("paths") { add(facePng.toString()); add(phonePng.toString()) }
                        })
                        val matItems = callCore("material_list", buildJsonObject {}).getValue("items").jsonArray
                        val faceMatId = matItems[0].jsonObject.getValue("id").jsonPrimitive.content
                        val phoneMatId = matItems[1].jsonObject.getValue("id").jsonPrimitive.content
                        callCore("layer_place", buildJsonObject {
                            put("state", currentState())
                            put("material_id", faceMatId); put("layer_id", "face")
                            putJsonObject("rect") { put("left", 10); put("top", 10); put("width", 48); put("height", 48) }
                        })
                        callCore("layer_place", buildJsonObject {
                            put("state", currentState())
                            put("material_id", phoneMatId); put("layer_id", "phone_screen")
                            putJsonObject("rect") { put("left", 12); put("top", 12); put("width", 24); put("height", 32) }
                        })
                        callCore("parameter_create", buildJsonObject {
                            put("state", currentState())
                            put("parameter_id", "ParamAngleZ"); put("name", "Angle Z")
                            put("min", -30.0); put("max", 30.0); put("default", 0.0)
                        })

                        val meshObjects = callCore("workspace_inspect", buildJsonObject { put("scope", "objects"); put("limit", 100) })
                            .getValue("items").jsonArray.map { it.jsonObject }
                        val faceTarget = meshObjects.first { it["layerId"]?.jsonPrimitive?.contentOrNull == "face" }
                            .getValue("target").jsonPrimitive.content
                        val phoneTarget = meshObjects.first { it["layerId"]?.jsonPrimitive?.contentOrNull == "phone_screen" }
                            .getValue("target").jsonPrimitive.content

                        callFamily("hit_area", "put", buildJsonObject {
                            put("state", currentState())
                            put("id", "HitAreaFace")
                            put("name", "Face")
                            putJsonArray("meshes") { add(faceTarget) }
                        })

                        // 2) SURF: configure 4-corner UV dynamic surface via `surface` family tool.
                        callFamily("surface", "put", buildJsonObject {
                            put("state", currentState())
                            put("id", "phone")
                            put("mesh", phoneTarget)
                            putJsonArray("tl") { add(0.02); add(0.04) }
                            putJsonArray("tr") { add(0.98); add(0.04) }
                            putJsonArray("br") { add(0.98); add(0.96) }
                            putJsonArray("bl") { add(0.02); add(0.96) }
                        })
                        val surfList = callFamily("surface", "list", buildJsonObject {})
                        assertEquals(1, surfList.getValue("surfaces").jsonArray.size)
                        assertEquals("phone", surfList.getValue("surfaces").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content)

                        // 3) TOCH: configure OCCLUDER on phone_screen and PASSTHROUGH on another / update via `touch_policy`.
                        callFamily("touch_policy", "put", buildJsonObject {
                            put("state", currentState())
                            putJsonObject("policies") {
                                put(phoneTarget, "occluder")
                            }
                        })
                        val touchList = callFamily("touch_policy", "list", buildJsonObject {})
                        assertEquals(1, touchList.getValue("policies").jsonArray.size)
                        assertEquals("occluder", touchList.getValue("policies").jsonArray.single().jsonObject.getValue("policy").jsonPrimitive.content)

                        // 4) GRPH: pre-validate with `logic_graph_compile`, then author state machine + script via `logic_graph`.
                        val previewCompile = callFamily("logic_graph", "compile", buildJsonObject {
                            put("script", "param.ParamAngleZ += smooth_damp(input.stroke_speed * 10.0, 0.15);")
                            putJsonArray("machines") {
                                addJsonObject {
                                    put("id", "main")
                                    put("initial_state", "idle")
                                    putJsonArray("states") {
                                        addJsonObject { put("id", "idle") }
                                        addJsonObject { put("id", "happy"); put("on_finish", "idle") }
                                    }
                                }
                            }
                        })
                        assertEquals(true, previewCompile.getValue("valid").jsonPrimitive.boolean)
                        assertEquals(listOf("stroke_speed"), previewCompile.getValue("inputs").jsonArray.map { it.jsonPrimitive.content })

                        callFamily("logic_graph", "put", buildJsonObject {
                            put("state", currentState())
                            put("script", "param.ParamAngleZ += smooth_damp(input.stroke_speed * 10.0, 0.15);")
                        })
                        callFamily("logic_graph", "machine_put", buildJsonObject {
                            put("state", currentState())
                            put("id", "main")
                            put("initial_state", "idle")
                            putJsonArray("states") {
                                addJsonObject { put("id", "idle") }
                                addJsonObject { put("id", "happy"); put("on_finish", "idle") }
                            }
                            putJsonArray("transitions") {
                                addJsonObject {
                                    put("from", "idle")
                                    put("to", "happy")
                                    put("condition", "input.stroke_speed > 0.5")
                                }
                            }
                        })
                        val graphGet = callFamily("logic_graph", "get", buildJsonObject {})
                        assertEquals(true, graphGet.getValue("compiled").jsonObject.getValue("valid").jsonPrimitive.boolean)
                        assertEquals(1, graphGet.getValue("compiled").jsonObject.getValue("transition_count").jsonPrimitive.int)

                        // 5) COLL v2 & MCOL: author standalone 2.5D capsules (mesh-bound AND canvas-space) + ArtMesh CCD collider.
                        callFamily("collider", "put", buildJsonObject {
                            put("state", currentState())
                            put("id", "collar_ring")
                            put("mesh", faceTarget)
                            put("vertex_a", 0)
                            put("vertex_b", 1)
                            put("capsule", true)
                            put("radius_a", 24.0)
                            put("radius_b", 28.0)
                            put("friction", 0.25)
                            put("mode", "contain")
                            put("stiffness", 0.85)
                            put("restitution", 0.15)
                            put("normal_angle", 95.0)
                            put("open_arc_start", 45.0)
                            put("open_arc_sweep", 90.0)
                            put("inside", true)
                        })
                        callFamily("collider", "put", buildJsonObject {
                            put("state", currentState())
                            put("id", "desk_cushion")
                            put("ax", 20.0); put("ay", 160.0)
                            put("bx", 180.0); put("by", 160.0)
                            put("radius_a", 18.0)
                            put("mode", "one_way")
                            put("stiffness", 0.6)
                        })
                        callFamily("collider", "mesh_put", buildJsonObject {
                            put("state", currentState())
                            put("mesh", faceTarget)
                            put("friction", 0.3)
                            put("margin", 1.5)
                            put("extend_top", 12.0)
                            put("stiffness", 0.8)
                        })

                        val collList = callFamily("collider", "list", buildJsonObject {})
                        assertEquals(2, collList.getValue("colliders").jsonArray.size)
                        assertEquals(1, collList.getValue("mesh_colliders").jsonArray.size)

                        // Verify workspace_inspect new ABI 1.6 scopes.
                        for (scope in listOf("surfaces", "touch_policies", "colliders", "logic_graph")) {
                            val inspected = callCore("workspace_inspect", buildJsonObject { put("scope", scope) })
                            assertEquals(scope, inspected.getValue("scope").jsonPrimitive.content)
                        }

                        // 6) Save as .psd2live, reopen in a fresh host, export to .p2lrt, and verify binary chunks + native p2lrt!
                        callCore("project_save_as", buildJsonObject { put("state", currentState()); put("path", archive.toString()) })
                    }
                }
            }

            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store-reopen")).use { host ->
                    presentation.attach(host)
                    host.openProjectAt(archive, discardUnsaved = true)

                    // Verify lossless persistence of all 5 ABI 1.6 fields across .psd2live save/reopen.
                    val reopened = host.runtimeExtensions()
                    assertEquals(1, reopened.dynamicSurfaces.size)
                    assertEquals(1, reopened.touchPolicies.size)
                    assertEquals(2, reopened.colliders.size)
                    assertEquals(1, reopened.meshColliders.size)
                    assertNotNull(reopened.logicGraph)

                    val exportDir = Files.createDirectories(temp.resolve("export-p2lrt"))
                    val exported = host.exportTarget(host.snapshot().state, "p2lrt", exportDir.toString(), emptyMap())
                    assertEquals(listOf("abi16_model.p2lrt"), exported.getValue("files").jsonArray.map { it.jsonPrimitive.content })

                    val p2lrtBytes = Files.readAllBytes(exportDir.resolve("abi16_model.p2lrt"))
                    val chunks = readChunkTagsAndVersions(p2lrtBytes)
                    assertTrue("SURF" in chunks, "Expected SURF chunk in $chunks")
                    assertTrue("TOCH" in chunks, "Expected TOCH chunk in $chunks")
                    assertTrue("GRPH" in chunks, "Expected GRPH chunk in $chunks")
                    assertTrue("MCOL" in chunks, "Expected MCOL chunk in $chunks")
                    assertEquals(2, chunks["COLL"], "Expected COLL v2 chunk in $chunks")

                    val runtime = P2lRuntime.load() ?: return@runBlocking
                    runtime.load(p2lrtBytes).use { rig ->
                        rig.evaluate()
                        assertEquals(1, rig.surfaceCount)
                        assertEquals(listOf("stroke_speed"), rig.graphInputNames)
                        assertTrue(rig.graphSetInput(0, 0.8f))
                        rig.updateStages(1f / 60f, P2lRuntime.STAGE_GRAPH or P2lRuntime.STAGE_ALL)
                        assertEquals("happy", rig.stateMachineStates()["main"])
                        val occluded = rig.hitTestEx(24f, 24f, P2lRuntime.HIT_OCCLUDERS)
                        assertTrue(occluded.occluded, "Expected phone_screen OCCLUDER at (24,24), got $occluded")
                        val hitFace = rig.hitTestEx(46f, 46f, P2lRuntime.HIT_OCCLUDERS)
                        assertTrue(hitFace.hit && !hitFace.occluded && hitFace.hitAreaId == "HitAreaFace", "Expected HitAreaFace at (46,46), got $hitFace")
                    }
                }
            }
        } finally {
            ModifierPluginStore.deleteTree(temp)
        }
    }

    private fun readChunkTagsAndVersions(bytes: ByteArray): Map<String, Int> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val chunkCount = buf.getInt(16)
        val chunks = LinkedHashMap<String, Int>()
        var offset = 32
        repeat(chunkCount) {
            val tag = String(bytes, offset, 4, Charsets.US_ASCII)
            val version = buf.getShort(offset + 4).toInt() and 0xFFFF
            chunks[tag] = version
            offset += 40
        }
        return chunks
    }
}
