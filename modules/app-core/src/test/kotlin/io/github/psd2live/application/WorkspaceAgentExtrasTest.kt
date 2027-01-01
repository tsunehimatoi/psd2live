/**
 * Integration tests for agent inspection scopes, batch queries, spatial queries,
 * workspace audit, and CPU motion capture rendering operations.
 */
package io.github.psd2live.application

import io.github.psd2live.project.MutationAuthor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceAgentExtrasTest {

    private fun createTestPng(path: Path, color: Color = Color(220, 90, 120, 255)) {
        val img = BufferedImage(48, 48, BufferedImage.TYPE_INT_ARGB).apply {
            createGraphics().apply {
                this.color = color
                fillOval(4, 4, 40, 40)
                dispose()
            }
        }
        ImageIO.write(img, "png", path.toFile())
    }

    private suspend fun WorkspaceOperations.invokeChecked(
        operation: String,
        request: JsonObject,
    ): JsonObject {
        val out = registry.invoke(operation, request, WorkspaceOperationContext(MutationAuthor.AGENT))
        var data = out.data
        var polls = 0
        while (operation != "job_wait" && data["terminal"] == JsonPrimitive(false) && polls < 20) {
            polls++
            val waited = registry.invoke(
                "job_wait",
                buildJsonObject {
                    put("id", data.getValue("id"))
                    put("timeout_ms", 30_000)
                },
                WorkspaceOperationContext(MutationAuthor.AGENT),
            ).data
            if (waited["status"]?.jsonPrimitive?.contentOrNull in setOf("failed", "cancelled")) {
                fail("$operation job failed: $waited")
            }
            data = waited["result"]?.jsonObject ?: waited
        }
        return data
    }

    @Test
    fun inspectEnhancementsAndQueryBatchAndSpatialAndAuditAndMotionCapture() = runBlocking {
        val temp = Files.createTempDirectory("agent-extras-test-")
        val sandboxDir = temp.resolve("captures")
        try {
            val bodyPng = temp.resolve("body.png")
            val hairPng = temp.resolve("hair.png")
            createTestPng(bodyPng, Color(200, 120, 90, 255))
            createTestPng(hairPng, Color(60, 90, 210, 255))

            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = sandboxDir).use { operations ->
                        val jobs = WorkspaceJobs()
                        registerAgentExtrasOperations(operations.registry, host, jobs, sandboxDir)

                        // Create a layout project, import two materials, place layers, classify one as hair, generate rig.
                        var state = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        operations.invokeChecked("project_create", buildJsonObject {
                            put("width", 256); put("height", 256); put("discard_unsaved", true)
                        })
                        state = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        operations.invokeChecked("material_import", buildJsonObject {
                            put("state", state)
                            putJsonArray("paths") { add(bodyPng.toString()); add(hairPng.toString()) }
                        })
                        val materialsInspect = operations.invokeChecked("workspace_inspect", buildJsonObject {
                            put("scope", "materials")
                        })
                        val materialItems = materialsInspect.getValue("items").jsonArray
                        assertEquals(2, materialItems.size, "Expected 2 materials in inspect scope=materials")
                        val bodyMatId = materialItems[0].jsonObject.getValue("id").jsonPrimitive.content
                        val hairMatId = materialItems[1].jsonObject.getValue("id").jsonPrimitive.content

                        state = materialsInspect.getValue("state").jsonPrimitive.content
                        operations.invokeChecked("layer_place", buildJsonObject {
                            put("state", state)
                            put("material_id", bodyMatId)
                            put("layer_id", "body")
                            putJsonArray("rect") { add(64); add(64); add(128); add(128) }
                        })
                        state = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        operations.invokeChecked("layer_place", buildJsonObject {
                            put("state", state)
                            put("material_id", hairMatId)
                            put("layer_id", "hair_front")
                            putJsonArray("rect") { add(72); add(48); add(112); add(112) }
                        })
                        state = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        operations.invokeChecked("layer_classify", buildJsonObject {
                            put("state", state)
                            put("layer_id", "hair_front")
                            put("role", "hair")
                        })
                        state = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        operations.invokeChecked("rig_generate", buildJsonObject {
                            put("state", state)
                        })

                        // 1. workspace_inspect: mesh_stats on target="mesh:..."
                        val objectsResp = operations.invokeChecked("workspace_inspect", buildJsonObject {
                            put("scope", "objects")
                            put("limit", 100)
                        })
                        val meshTarget = objectsResp.getValue("items").jsonArray
                            .map { it.jsonObject.getValue("target").jsonPrimitive.content }
                            .first { it.startsWith("mesh:") }
                        val meshDetail = operations.invokeChecked("workspace_inspect", buildJsonObject {
                            put("target", meshTarget)
                        })
                        val stats = assertNotNull(meshDetail["mesh_stats"]?.jsonObject, "mesh_stats missing on mesh inspect")
                        assertTrue(stats.getValue("vertices").jsonPrimitive.int > 0)
                        assertTrue(stats.getValue("triangles").jsonPrimitive.int > 0)
                        assertTrue(stats.getValue("outline_edges").jsonPrimitive.int > 0)
                        assertEquals(4, stats.getValue("bounds").jsonArray.size)
                        assertTrue((stats["texel_density"]?.jsonPrimitive?.float ?: 0f) > 0f)

                        // 2. workspace_inspect: new scopes modifiers, motions, expressions, materials
                        for (scope in listOf("modifiers", "motions", "expressions", "materials")) {
                            val resp = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", scope) })
                            assertEquals(scope, resp.getValue("scope").jsonPrimitive.content)
                            assertNotNull(resp["items"]?.jsonArray, "items missing for scope=$scope")
                            assertNotNull(resp["total"]?.jsonPrimitive?.int, "total missing for scope=$scope")
                        }

                        // 3. workspace_inspect: role & parent filters on layers/objects
                        val hairLayers = operations.invokeChecked("workspace_inspect", buildJsonObject {
                            put("scope", "layers")
                            put("role", "hair")
                        })
                        val hairIds = hairLayers.getValue("items").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
                        assertEquals(listOf("hair_front"), hairIds)

                        val hairObjects = operations.invokeChecked("workspace_inspect", buildJsonObject {
                            put("scope", "objects")
                            put("role", "hair")
                        })
                        assertTrue(hairObjects.getValue("items").jsonArray.isNotEmpty())

                        val rootObjects = operations.invokeChecked("workspace_inspect", buildJsonObject {
                            put("scope", "objects")
                            put("parent", "root")
                        })
                        assertTrue(
                            rootObjects.getValue("items").jsonArray.all {
                                it.jsonObject["parentId"] == null || it.jsonObject["parentId"] is JsonNull
                            },
                        )

                        // Create an unbound parameter and a motion clip for query_batch, audit, and motion capture.
                        state = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        operations.invokeChecked("parameter_create", buildJsonObject {
                            put("state", state)
                            put("id", "ParamCustomTest")
                            put("name", "Custom Test")
                            put("min", -1.0)
                            put("max", 1.0)
                            put("default", 0.0)
                        })
                        state = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        operations.invokeChecked("motion_create", buildJsonObject {
                            put("state", state)
                            put("id", "test_nod")
                            put("name", "Test Nod")
                            put("duration", 1.0)
                            put("fps", 30.0)
                        })
                        state = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        operations.invokeChecked("motion_set_key", buildJsonObject {
                            put("state", state)
                            put("id", "test_nod")
                            put("parameter", "ParamCustomTest")
                            put("time", 0.0)
                            put("value", -1.0)
                        })
                        state = operations.invokeChecked("workspace_inspect", buildJsonObject { put("scope", "project") })
                            .getValue("state").jsonPrimitive.content
                        operations.invokeChecked("motion_set_key", buildJsonObject {
                            put("state", state)
                            put("id", "test_nod")
                            put("parameter", "ParamCustomTest")
                            put("time", 1.0)
                            put("value", 1.0)
                        })

                        // 4. workspace_query_batch on one captured snapshot
                        val batchResp = operations.invokeChecked("workspace_query_batch", buildJsonObject {
                            putJsonArray("queries") {
                                addJsonObject {
                                    put("id", "proj")
                                    put("operation", "workspace_inspect")
                                    putJsonObject("request") { put("scope", "project") }
                                }
                                addJsonObject {
                                    put("id", "topo")
                                    put("operation", "mesh_get_topology")
                                    putJsonObject("request") { put("target", meshTarget); put("limit", 16) }
                                }
                                addJsonObject {
                                    put("id", "sample")
                                    put("operation", "motion_sample")
                                    putJsonObject("request") { put("id", "test_nod"); put("time", 0.5) }
                                }
                            }
                        })
                        val batchResults = batchResp.getValue("results").jsonArray
                        assertEquals(3, batchResults.size)
                        val batchState = batchResp.getValue("state").jsonPrimitive.content
                        batchResults.forEach { entry ->
                            val obj = entry.jsonObject
                            assertEquals(true, obj.getValue("ok").jsonPrimitive.boolean)
                            assertEquals(batchState, obj.getValue("data").jsonObject.getValue("state").jsonPrimitive.content)
                        }
                        val sampledVal = batchResults[2].jsonObject
                            .getValue("data").jsonObject
                            .getValue("values").jsonObject
                            .getValue("ParamCustomTest").jsonPrimitive.double
                        assertEquals(0.0, sampledVal, 0.05)

                        // 5. workspace_spatial_query (point & rect)
                        val pointHit = operations.invokeChecked("workspace_spatial_query", buildJsonObject {
                            putJsonArray("point") { add(128.0); add(100.0) }
                        })
                        assertEquals("point", pointHit.getValue("mode").jsonPrimitive.content)
                        assertTrue(pointHit.getValue("meshes").jsonArray.isNotEmpty(), "Expected mesh hit near canvas center")
                        assertTrue(pointHit.getValue("layers").jsonArray.isNotEmpty(), "Expected layer hit near canvas center")

                        val rectHit = operations.invokeChecked("workspace_spatial_query", buildJsonObject {
                            putJsonArray("rect") { add(50.0); add(40.0); add(200.0); add(200.0) }
                        })
                        assertEquals("rect", rectHit.getValue("mode").jsonPrimitive.content)
                        assertTrue(rectHit.getValue("layers").jsonArray.size >= 2)

                        val missHit = operations.invokeChecked("workspace_spatial_query", buildJsonObject {
                            putJsonArray("point") { add(2.0); add(2.0) }
                        })
                        assertTrue(missHit.getValue("meshes").jsonArray.isEmpty())

                        // 6. workspace_audit
                        val audit = operations.invokeChecked("workspace_audit", buildJsonObject {})
                        assertEquals(true, audit.getValue("ok").jsonPrimitive.boolean)
                        val unbound = audit.getValue("parameters").jsonObject.getValue("unbound").jsonArray
                            .map { it.jsonPrimitive.content }
                        assertTrue("ParamCustomTest" in unbound, "Expected ParamCustomTest in unbound parameters: $unbound")
                        assertNotNull(audit.getValue("quality").jsonObject["overrides"])
                        assertNotNull(audit.getValue("quality").jsonObject["regeneration"])
                        assertNotNull(audit.getValue("quality").jsonObject["skeleton"])

                        // 7. view_render_motion (pure CPU: contact_sheet, frames, gif, apng + clip_id)
                        val sweep = buildJsonArray {
                            addJsonObject {
                                put("time", 0.0)
                                putJsonObject("parameters") { put("ParamCustomTest", -1.0) }
                            }
                            addJsonObject {
                                put("time", 0.5)
                                putJsonObject("parameters") { put("ParamCustomTest", 1.0) }
                            }
                        }

                        // contact_sheet
                        val sheetResp = operations.invokeChecked("view_render_motion", buildJsonObject {
                            put("sweep", sweep)
                            put("fps", 4.0)
                            put("format", "contact_sheet")
                            put("target_long_edge", 128)
                            put("output_path", "motion_sheet.png")
                        })
                        assertEquals("contact_sheet", sheetResp.getValue("format").jsonPrimitive.content)
                        assertEquals(3, sheetResp.getValue("frame_count").jsonPrimitive.int)
                        val sheetPath = Path.of(sheetResp.getValue("file_path").jsonPrimitive.content)
                        assertTrue(Files.isRegularFile(sheetPath) && sheetPath.startsWith(sandboxDir))
                        assertNotNull(ImageIO.read(sheetPath.toFile()), "Contact sheet should be readable PNG")

                        // frames
                        val framesResp = operations.invokeChecked("view_render_motion", buildJsonObject {
                            put("clip_id", "test_nod")
                            put("start", 0.0)
                            put("end", 0.5)
                            put("fps", 4.0)
                            put("format", "frames")
                            put("target_long_edge", 96)
                            put("output_path", "frames/nod")
                        })
                        val framePaths = framesResp.getValue("file_paths").jsonArray.map { Path.of(it.jsonPrimitive.content) }
                        assertEquals(3, framePaths.size)
                        framePaths.forEach { p ->
                            assertTrue(Files.isRegularFile(p) && p.startsWith(sandboxDir))
                        }

                        // gif
                        val gifResp = operations.invokeChecked("view_render_motion", buildJsonObject {
                            put("sweep", sweep)
                            put("fps", 4.0)
                            put("format", "gif")
                            put("target_long_edge", 96)
                            put("output_path", "motion.gif")
                        })
                        val gifPath = Path.of(gifResp.getValue("file_path").jsonPrimitive.content)
                        val gifBytes = Files.readAllBytes(gifPath)
                        assertTrue(gifBytes.size > 16 && String(gifBytes, 0, 6, Charsets.US_ASCII) == "GIF89a")

                        // apng
                        val apngResp = operations.invokeChecked("view_render_motion", buildJsonObject {
                            put("sweep", sweep)
                            put("fps", 4.0)
                            put("format", "apng")
                            put("target_long_edge", 96)
                            put("output_path", "motion.apng")
                        })
                        val apngPath = Path.of(apngResp.getValue("file_path").jsonPrimitive.content)
                        val apngBytes = Files.readAllBytes(apngPath)
                        val apngAscii = String(apngBytes, Charsets.ISO_8859_1)
                        assertTrue(apngAscii.contains("acTL"), "APNG must contain acTL chunk")
                        assertTrue(apngAscii.contains("fcTL"), "APNG must contain fcTL chunk")
                        assertTrue(apngAscii.contains("fdAT"), "APNG must contain fdAT chunk")

                        // Path traversal rejection in view_render_motion
                        assertFailsWith<Exception> {
                            operations.invokeChecked("view_render_motion", buildJsonObject {
                                put("sweep", sweep)
                                put("fps", 4.0)
                                put("format", "contact_sheet")
                                put("target_long_edge", 96)
                                put("output_path", "../escape.png")
                            })
                        }
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
