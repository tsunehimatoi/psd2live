package io.github.psd2live.application

import io.github.psd2live.agent.AgentMcpConfig
import io.github.psd2live.agent.AgentMcpCredentials
import io.github.psd2live.agent.AgentMcpService
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.canvasRect
import io.github.psd2live.project.MaterialKind
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceAssetBridgeOpsTest {
    @TempDir lateinit var temp: Path

    @Test
    fun materialReplaceImageUpdatesAllReferencingLayersWithoutForkingAndSupportsUndoRedo() = runBlocking {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-shared")).use { host ->
                presentation.attach(host)
                host.createLayoutProject(128, 128, discardUnsaved = true)

                val initialPng = writeSolidPng(temp.resolve("src.png"), 20, 20, 40, 120, 200, 255)
                val staging = WorkspaceMaterialStaging.stage(WorkspaceMaterialFiles.read(listOf(initialPng)))
                host.edit(WorkspaceDocumentOperation("material_add", buildJsonObject { put("staging", staging) }))
                val materialId = host.requireLayoutState().layout.materials.items.single().id

                // Place the SAME material onto two layers at different canvas rectangles.
                host.edit(
                    WorkspaceDocumentOperation("layer_place", buildJsonObject {
                        put("material_id", materialId)
                        put("layer_id", "left_gem")
                        putJsonObject("rect") { put("left", 10); put("top", 20); put("width", 20); put("height", 20) }
                    }),
                    WorkspaceDocumentOperation("layer_place", buildJsonObject {
                        put("material_id", materialId)
                        put("layer_id", "right_gem")
                        putJsonObject("rect") { put("left", 80); put("top", 20); put("width", 24); put("height", 24) }
                    }),
                )
                host.edit(WorkspaceDocumentOperation("rig_generate", buildJsonObject {}))

                // Author a parameter & keyform deform on left_gem to verify meshes & keyforms are preserved.
                val leftMeshBefore = host.puppet().meshOf("left_gem")
                val rightMeshBefore = host.puppet().meshOf("right_gem")
                val leftRectBefore = host.requireLayoutState().layers.single { it.id.raw == "left_gem" }.canvasRect()
                val rightRectBefore = host.requireLayoutState().layers.single { it.id.raw == "right_gem" }.canvasRect()
                val materialCountBefore = host.requireLayoutState().layout.materials.items.size

                host.edit(WorkspaceDocumentOperation("parameter_create", buildJsonObject {
                    put("parameter_id", "ParamGemShift")
                    put("name", "Gem Shift")
                    put("min", -1f); put("max", 1f); put("default", 0f)
                }))
                host.edit(WorkspaceDocumentOperation("rig_deform", buildJsonObject {
                    putJsonArray("changes") {
                        addJsonObject {
                            put("target", "mesh:${leftMeshBefore.id.raw}")
                            putJsonObject("key") { put("ParamGemShift", 1f) }
                            putJsonArray("operations") {
                                addJsonObject {
                                    put("type", "translate")
                                    putJsonArray("delta") { add(6f); add(-4f) }
                                }
                            }
                        }
                    }
                }))

                val geometryGridBefore = requireNotNull(host.puppet().meshOf("left_gem").geometryGrid)
                val beforeHistory = host.history()

                // 1) Replace via single-call `path` at 2x resolution (40x40).
                val upscaledPng = writeSolidPng(temp.resolve("upscaled_2x.png"), 40, 40, 210, 60, 140, 220)
                WorkspaceOperations(host).use { operations ->
                    assertTrue(operations.registry.definition("material_replace_image").batchable)
                    assertTrue(operations.registry.definition("material_replace_image").jobBacked)

                    val committed = operations.runJob(host, "material_replace_image", buildJsonObject {
                        put("id", materialId)
                        put("path", upscaledPng.toAbsolutePath().toString())
                    })
                    assertTrue(committed.getValue("applied").jsonPrimitive.boolean)
                }

                val afterHistory = host.history()
                assertEquals(beforeHistory.nodes.size + 1, afterHistory.nodes.size, "Expected exactly 1 history node")
                assertEquals(beforeHistory.headNodeId, afterHistory.nodes.single { it.isHead }.parentId)

                val stateAfter = host.requireLayoutState()
                // No forking: both layers still reference the original material, and no new material item was added.
                assertEquals(materialCountBefore, stateAfter.layout.materials.items.size)
                assertEquals(materialId, stateAfter.layout.layerMaterials["left_gem"])
                assertEquals(materialId, stateAfter.layout.layerMaterials["right_gem"])

                val updatedMat = requireNotNull(stateAfter.layout.materials.item(materialId))
                assertEquals(MaterialKind.BITMAP, updatedMat.kind)
                assertNull(updatedMat.svg)
                assertEquals(40, updatedMat.raster.width)
                assertEquals(40, updatedMat.raster.height)

                val leftAfter = stateAfter.layers.single { it.id.raw == "left_gem" }
                val rightAfter = stateAfter.layers.single { it.id.raw == "right_gem" }
                assertEquals(40, leftAfter.raster.width)
                assertEquals(40, leftAfter.raster.height)
                assertEquals(40, rightAfter.raster.width)
                assertEquals(40, rightAfter.raster.height)
                assertEquals(leftRectBefore, leftAfter.canvasRect())
                assertEquals(rightRectBefore, rightAfter.canvasRect())
                assertEquals(210, leftAfter.raster.rgba[0].toInt() and 0xFF)
                assertEquals(60, leftAfter.raster.rgba[1].toInt() and 0xFF)
                assertEquals(140, leftAfter.raster.rgba[2].toInt() and 0xFF)
                assertEquals(220, leftAfter.raster.rgba[3].toInt() and 0xFF)

                // Meshes & keyforms preserved.
                assertEquals(leftMeshBefore.mesh!!.vertexCount, host.puppet().meshOf("left_gem").mesh!!.vertexCount)
                assertEquals(rightMeshBefore.mesh!!.vertexCount, host.puppet().meshOf("right_gem").mesh!!.vertexCount)
                val geometryGridAfter = requireNotNull(host.puppet().meshOf("left_gem").geometryGrid)
                assertEquals(geometryGridBefore.axes.map { it.parameterId.raw to it.keys.toList() },
                    geometryGridAfter.axes.map { it.parameterId.raw to it.keys.toList() })
                assertEquals(geometryGridBefore.cells.map { it.form.positionDeltas.toList() },
                    geometryGridAfter.cells.map { it.form.positionDeltas.toList() })

                // 2) Undo restores 20x20 pixels on material and both layers; redo brings back 40x40.
                host.checkoutHistory(beforeHistory.headNodeId, MutationAuthor.USER)
                val undone = host.requireLayoutState()
                assertEquals(20, undone.layout.materials.item(materialId)!!.raster.width)
                assertEquals(20, undone.layers.single { it.id.raw == "left_gem" }.raster.width)
                assertEquals(20, undone.layers.single { it.id.raw == "right_gem" }.raster.width)

                host.checkoutHistory(afterHistory.headNodeId, MutationAuthor.USER)
                val redone = host.requireLayoutState()
                assertEquals(40, redone.layout.materials.item(materialId)!!.raster.width)
                assertEquals(40, redone.layers.single { it.id.raw == "left_gem" }.raster.width)
                assertEquals(40, redone.layers.single { it.id.raw == "right_gem" }.raster.width)
                assertEquals(materialId, redone.layout.layerMaterials["left_gem"])
                assertEquals(materialId, redone.layout.layerMaterials["right_gem"])

                // 3) Batch execution via `workspace_apply_edits` with `png_base64` + `fit=contain` updates without forking.
                val widePngBytes = encodeSolidPngBytes(60, 30, 15, 230, 90, 255)
                val wideB64 = Base64.getEncoder().encodeToString(widePngBytes)
                WorkspaceOperations(host).use { operations ->
                    val batchResult = operations.runJob(host, "workspace_apply_edits", buildJsonObject {
                        putJsonArray("edits") {
                            addJsonObject {
                                put("operation", "material_replace_image")
                                putJsonObject("request") {
                                    put("id", materialId)
                                    put("png_base64", wideB64)
                                    put("fit", "contain")
                                }
                            }
                            addJsonObject {
                                put("operation", "atlas_pack")
                                putJsonObject("request") { put("shape", "mesh") }
                            }
                        }
                    })
                    assertTrue(batchResult.getValue("applied").jsonPrimitive.boolean)
                }
                val afterBatch = host.requireLayoutState()
                // Contain into 1:1 material aspect ratio pads 60x30 to 60x60 cleanly, keeping shared link.
                assertEquals(60, afterBatch.layout.materials.item(materialId)!!.raster.width)
                assertEquals(60, afterBatch.layout.materials.item(materialId)!!.raster.height)
                assertEquals(materialCountBefore, afterBatch.layout.materials.items.size)
                assertEquals(materialId, afterBatch.layout.layerMaterials["left_gem"])
                assertEquals(materialId, afterBatch.layout.layerMaterials["right_gem"])
                assertEquals(60, afterBatch.layers.single { it.id.raw == "left_gem" }.raster.height)
                assertEquals(60, afterBatch.layers.single { it.id.raw == "right_gem" }.raster.height)
            }
        }
    }

    @Test
    fun materialReplaceImageRejectsOver16MegapixelsAndBatchFilePaths() = runBlocking {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-reject")).use { host ->
                presentation.attach(host)
                host.createLayoutProject(128, 128, discardUnsaved = true)

                val initialPng = writeSolidPng(temp.resolve("small.png"), 16, 16, 10, 20, 30, 255)
                val staging = WorkspaceMaterialStaging.stage(WorkspaceMaterialFiles.read(listOf(initialPng)))
                host.edit(WorkspaceDocumentOperation("material_add", buildJsonObject { put("staging", staging) }))
                val materialId = host.requireLayoutState().layout.materials.items.single().id
                val historyBefore = host.history()

                // Craft a minimal valid PNG signature + IHDR declaring 4097 x 4097 (16,785,409 > 16,777,216 pixels).
                val oversizedPng = buildMinimalPngHeader(4097, 4097)
                val oversizedB64 = Base64.getEncoder().encodeToString(oversizedPng)

                WorkspaceOperations(host).use { operations ->
                    val oversizedJob = operations.runJobRaw(host, "material_replace_image", buildJsonObject {
                        put("id", materialId)
                        put("png_base64", oversizedB64)
                    })
                    assertEquals("failed", oversizedJob.getValue("status").jsonPrimitive.content)
                    assertContains(oversizedJob.getValue("error").jsonObject.getValue("message").jsonPrimitive.content, "16 megapixels")

                    // Reject `path` inside `workspace_apply_edits` batch.
                    val batchPathJob = operations.runJobRaw(host, "workspace_apply_edits", buildJsonObject {
                        putJsonArray("edits") {
                            addJsonObject {
                                put("operation", "material_replace_image")
                                putJsonObject("request") {
                                    put("id", materialId)
                                    put("path", initialPng.toAbsolutePath().toString())
                                }
                            }
                        }
                    })
                    assertEquals("failed", batchPathJob.getValue("status").jsonPrimitive.content)
                    assertContains(batchPathJob.getValue("error").jsonObject.getValue("message").jsonPrimitive.content, "single material_replace_image")
                }

                // Workspace and history remain completely untouched.
                assertEquals(historyBefore, host.history())
                assertEquals(16, host.requireLayoutState().layout.materials.item(materialId)!!.raster.width)
            }
        }
    }

    @Test
    fun layerExportPngExportsStraightRgbaReadOnlyEvenOnLegacyProjectsWithoutMaterials() = runBlocking {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-export")).use { host ->
                presentation.attach(host)
                val psd = Characters.figurePsd(Files.createDirectories(temp.resolve("psd")))
                host.importPsd(psd.toAbsolutePath().toString(), discardUnsaved = true)

                val targetLayer = host.requireLayoutState().layers.first { it.raster.width > 0 && it.raster.height > 0 }
                val expectedRgba = targetLayer.raster.rgba.copyOf()
                val expectedW = targetLayer.raster.width
                val expectedH = targetLayer.raster.height
                val beforeHistory = host.history()
                val beforeState = requireNotNull(host.stateToken())
                val outPath = temp.resolve("exported").resolve("${targetLayer.id.raw}.png")

                WorkspaceOperations(host).use { operations ->
                    val def = operations.registry.definition("layer_export_png")
                    assertEquals(WorkspaceOperationKind.OUTPUT, def.kind)
                    assertTrue(def.jobBacked)

                    val result = operations.runJob(host, "layer_export_png", buildJsonObject {
                        put("layer_id", targetLayer.id.raw)
                        put("path", outPath.toAbsolutePath().toString())
                    })
                    assertEquals(beforeState, result.getValue("state").jsonPrimitive.content)
                    assertEquals(outPath.toAbsolutePath().toString(), result.getValue("path").jsonPrimitive.content)
                    assertEquals(expectedW, result.getValue("width").jsonPrimitive.int)
                    assertEquals(expectedH, result.getValue("height").jsonPrimitive.int)
                    assertTrue(result.getValue("bytes").jsonPrimitive.int > 0)
                    assertTrue(Files.isRegularFile(outPath))

                    // Decode exported PNG and verify Straight RGBA pixels match exactly.
                    val decoded = WorkspaceTextureEdits.decodeFile(outPath) {}
                    assertEquals(expectedW, decoded.width)
                    assertEquals(expectedH, decoded.height)
                    assertContentEquals(expectedRgba, decoded.rgba)

                    // Verify read-only: state and history are unchanged.
                    assertEquals(beforeState, host.stateToken())
                    assertEquals(beforeHistory, host.history())

                    // Reject relative path.
                    assertFailsWith<IllegalArgumentException> {
                        operations.registry.invoke("layer_export_png", buildJsonObject {
                            put("state", beforeState)
                            put("project_id", host.snapshot().projectId)
                            put("request_id", "export-rel-path")
                            put("layer_id", targetLayer.id.raw)
                            put("path", "relative.png")
                        }, WorkspaceOperationContext(MutationAuthor.AGENT))
                    }
                }
            }
        }
    }

    @Test
    fun layerExportPngPreservesSemiTransparentStraightRgbaWithoutAdoptedMaterials() = runBlocking {
        // Specifically construct a document with NO materials in the library (legacy project) and semi-transparent pixels.
        val rgba = ByteArray(4 * 4 * 4)
        // Pixel (1,1): Straight RGBA (200, 100, 50, 128)
        val idx = (1 * 4 + 1) * 4
        rgba[idx] = 200.toByte(); rgba[idx + 1] = 100.toByte(); rgba[idx + 2] = 50.toByte(); rgba[idx + 3] = 128.toByte()
        // Pixel (2,2): Opaque RGBA (10, 20, 30, 255)
        val idx2 = (2 * 4 + 2) * 4
        rgba[idx2] = 10.toByte(); rgba[idx2 + 1] = 20.toByte(); rgba[idx2 + 2] = 30.toByte(); rgba[idx2 + 3] = 255.toByte()

        val pngPath = writeRgbaPng(temp.resolve("semi.png"), LayerRaster(4, 4, rgba))
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-legacy")).use { host ->
                presentation.attach(host)
                host.createArtwork(buildJsonObject {
                    put("width", 16)
                    put("height", 16)
                    put("discard_unsaved", true)
                    putJsonArray("layers") {
                        addJsonObject {
                            put("name", "semi_layer")
                            put("path", pngPath.toAbsolutePath().toString())
                            put("x", 0)
                            put("y", 0)
                        }
                    }
                })
                val layoutState = host.requireLayoutState()
                assertTrue(layoutState.layout.layerMaterials.isEmpty(), "Legacy artwork project starts without adopted materials")
                val semiLayerId = layoutState.layers.single().id.raw

                val outPath = temp.resolve("semi_exported.png")
                val beforeHistory = host.history()
                WorkspaceOperations(host).use { operations ->
                    val result = operations.runJob(host, "layer_export_png", buildJsonObject {
                        put("layer_id", semiLayerId)
                        put("path", outPath.toAbsolutePath().toString())
                    })
                    assertEquals(4, result.getValue("width").jsonPrimitive.int)
                    assertEquals(4, result.getValue("height").jsonPrimitive.int)
                }
                val decoded = WorkspaceTextureEdits.decodeFile(outPath) {}
                assertContentEquals(rgba, decoded.rgba)
                assertEquals(beforeHistory, host.history())
                assertTrue(host.requireLayoutState().layout.layerMaterials.isEmpty())
            }
        }
    }

    @Test
    fun agentMcpServiceWritesAndCleansUpRuntimeDiscoveryFile() = runBlocking {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store-mcp")).use { host ->
                presentation.attach(host)
                val runtimeFile = temp.resolve("mcp-runtime.json")
                val token = AgentMcpCredentials.generateToken()
                WorkspaceOperations(host).use { operations ->
                    val service = AgentMcpService(
                        workspace = host,
                        config = AgentMcpConfig(port = 0, token = token, profile = AgentToolProfile.CORE, runtimeFile = runtimeFile),
                        operations = operations,
                    )
                    val info = service.start()
                    try {
                        assertTrue(Files.isRegularFile(runtimeFile), "mcp-runtime.json should be created on start()")
                        val parsed = Json.parseToJsonElement(Files.readString(runtimeFile)).jsonObject
                        assertEquals(ProcessHandle.current().pid(), parsed.getValue("pid").jsonPrimitive.long)
                        assertEquals(info.endpoint, parsed.getValue("endpoint").jsonPrimitive.content)
                        assertEquals("core", parsed.getValue("profile").jsonPrimitive.content)
                        assertFalse("token" in parsed, "Bearer token must not be written by default")
                    } finally {
                        service.close()
                    }
                    assertFalse(Files.exists(runtimeFile), "mcp-runtime.json should be removed on close()")
                }
            }
        }
    }

    private suspend fun WorkspaceOperations.runJob(host: WorkspaceHost<*>, id: String, fields: JsonObject): JsonObject {
        val result = runJobRaw(host, id, fields)
        assertEquals("completed", result.getValue("status").jsonPrimitive.content, result.toString())
        return result.getValue("result").jsonObject
    }

    private suspend fun WorkspaceOperations.runJobRaw(host: WorkspaceHost<*>, id: String, fields: JsonObject): JsonObject {
        val context = WorkspaceOperationContext(MutationAuthor.AGENT)
        val handle = registry.invoke(id, JsonObject(fields + mapOf(
            "state" to JsonPrimitive(requireNotNull(host.stateToken())),
            "project_id" to JsonPrimitive(host.snapshot().projectId),
            "request_id" to JsonPrimitive("asset-bridge-test-$id-${System.nanoTime()}"),
        )), context).data.getValue("id").jsonPrimitive.content
        return registry.invoke("job_wait", buildJsonObject {
            put("id", handle)
            put("timeout_ms", 30_000)
        }, context).data
    }

    private suspend fun WorkspaceHost<*>.edit(vararg edits: WorkspaceDocumentOperation) =
        applyDocumentEdits(requireNotNull(stateToken()), "Test " + edits.first().operation, edits.toList(), MutationAuthor.USER)

    private fun WorkspaceHost<*>.requireLayoutState() = requireNotNull(captureQueries().layoutState())

    private fun WorkspaceHost<*>.puppet() = requireNotNull(captureQueries().currentPuppet())

    private fun PuppetModel.meshOf(layerId: String) = drawables.single { drawable ->
        atlas.tiles.any { it.id == drawable.atlasTileId && it.source?.layerKey == layerId }
    }

    private fun encodeSolidPngBytes(width: Int, height: Int, r: Int, g: Int, b: Int, a: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val argb = (a shl 24) or (r shl 16) or (g shl 8) or b
        val pixels = IntArray(width * height) { argb }
        image.setRGB(0, 0, width, height, pixels, 0, width)
        return ByteArrayOutputStream().use { out -> ImageIO.write(image, "png", out); out.toByteArray() }
    }

    private fun writeSolidPng(path: Path, width: Int, height: Int, r: Int, g: Int, b: Int, a: Int): Path {
        path.parent?.let(Files::createDirectories)
        Files.write(path, encodeSolidPngBytes(width, height, r, g, b, a))
        return path
    }

    private fun writeRgbaPng(path: Path, raster: LayerRaster): Path {
        val image = WorkspaceMaterialPixels.image(raster)
        path.parent?.let(Files::createDirectories)
        ByteArrayOutputStream().use { out -> ImageIO.write(image, "png", out); Files.write(path, out.toByteArray()) }
        return path
    }

    private fun buildMinimalPngHeader(width: Int, height: Int): ByteArray {
        // 8-byte PNG signature + 4-byte length (13) + "IHDR" + 13-byte IHDR data + 4-byte CRC placeholder.
        val buf = ByteBuffer.allocate(33)
        buf.put(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        buf.putInt(13)
        buf.put("IHDR".toByteArray(Charsets.US_ASCII))
        buf.putInt(width)
        buf.putInt(height)
        buf.put(byteArrayOf(8, 6, 0, 0, 0))
        buf.putInt(0)
        return buf.array()
    }
}
