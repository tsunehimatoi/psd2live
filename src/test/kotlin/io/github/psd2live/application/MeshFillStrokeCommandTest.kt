/**
 * Verifies mesh fill/stroke workspace commands, texture updates with preserved
 * mesh topology, paint session contour undo, and option validation.
 */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.project.*
import io.github.psd2live.scenario.Studio
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.document.art.*
import io.github.psd2live.codec.psd.PsdReader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

@org.junit.jupiter.api.Tag("integration")
class MeshFillStrokeCommandTest {
    @TempDir lateinit var temp: Path

    companion object {
        private const val SIZE = 64
        private val sharedBase: Pair<WorkspaceDocument, RigPreviewModel> by lazy {
            val rgba = ByteArray(SIZE * SIZE * 4)
            for (y in 0 until SIZE) {
                for (x in 0 until SIZE) {
                    if (hypot(x + 0.5 - 32.0, y + 0.5 - 32.0) > 20.0) continue
                    val o = (y * SIZE + x) * 4
                    rgba[o] = 245.toByte(); rgba[o + 1] = 210.toByte(); rgba[o + 2] = 190.toByte(); rgba[o + 3] = -1
                }
            }
            val layer = WorkspaceSourceLayer(
                id = LayerId("face"), name = "face", groupPath = "", kind = SourceLayerKind.Raster,
                visible = true, order = 0, bounds = LayerBounds(0, 0, SIZE, SIZE), opacity = 1f,
                clipped = false, blend = LayerBlend.Normal, channelMask = ChannelMask.ALL,
                raster = LayerRaster(SIZE, SIZE, rgba), sourceAssetId = null, sourceSpatialReferenceId = null, derived = false,
            )
            val rawDoc = WorkspaceDocument(
                source = WorkspaceSourceArt(SIZE, SIZE, listOf(layer), emptyList()),
                layerVisibility = emptyMap(),
                layerOverrides = mapOf("face" to LayerClassificationOverride(type = LayerType.PRESET, tag = SemanticTag.FACE, side = Side.NONE)),
                parentOverrides = emptyMap(),
                rigEdits = RigEditOverlay.Empty,
                settings = WorkspaceSettingsCodec.encode(PipelineConfig(atlasSize = 128, generatePhysics = false, exportMoc3 = false)),
            )
            val backedDoc = rawDoc.withIngestedAssets(io.github.psd2live.document.asset.AssetOrigin.USER_IMPORT)
            val model = runBlocking { WorkspacePreviewBuilder().build(backedDoc) }
            val scene = io.github.psd2live.core.scene.SceneStateMapper.fromRig(model.rig, backedDoc.source, backedDoc.assets, model.atlas)
            val doc = backedDoc.copy(scene = scene)
            doc to model
        }
    }

    @Test
    fun publicJobReportsTheLayerOwningTheTargetMesh() = runBlocking {
        val (doc, _) = sharedBase
        val archive = Studio(temp).use { it.open(doc).save() }
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                presentation.attach(host)
                host.openProjectAt(archive, discardUnsaved = true)
                val captured = host.captureQueries()
                val model = requireNotNull(captured.hitAreaModel())
                val meshId = model.rig.ownLayerIdByDrawableId.entries.single { it.value == "face" }.key
                assertNotEquals("face", meshId)
                val historySize = captured.history().nodes.size
                val committedHead = WorkspaceOperations(host).use { operations ->
                    val context = WorkspaceOperationContext(MutationAuthor.AGENT)
                    val handle = operations.registry.invoke(WorkspaceMeshFillStrokeEdits.OP, buildJsonObject {
                        put("project_id", captured.snapshot().projectId)
                        put("state", captured.stateToken())
                        put("request_id", "fill-stroke-test")
                        put("target", "mesh:$meshId")
                        put("fill_color", "#FFE0D0")
                        put("stroke_enabled", false)
                    }, context).data.getValue("id").jsonPrimitive.content
                    val job = operations.registry.invoke("job_wait", buildJsonObject {
                        put("id", handle)
                        put("timeout_ms", 30_000)
                    }, context).data
                    assertEquals("completed", job.getValue("status").jsonPrimitive.content, job.toString())
                    val result = job.getValue("result").jsonObject
                    assertEquals(meshId, result.getValue("target").jsonPrimitive.content)
                    assertEquals("face", result.getValue("layer_id").jsonPrimitive.content)
                    assertEquals(host.stateToken(), result.getValue("state").jsonPrimitive.content)
                    assertEquals(historySize + 1, host.history().nodes.size)
                    result.getValue("history_node_id").jsonPrimitive.content
                }
                val saved = temp.resolve("filled.psd2live")
                host.saveProjectAt(saved)
                host.openProjectAt(saved, discardUnsaved = true)
                assertEquals(committedHead, host.history().headNodeId)
                val expected = listOf(255, 224, 208, 255)
                assertEquals(expected, host.sampleSourceColor("face", 32, 32))

                val psd = temp.resolve("filled.psd")
                host.exportPsd(requireNotNull(host.stateToken()), psd.toString(), scale = 1, includeGeneratedLayers = false)
                val exported = PsdReader.read(Files.readAllBytes(psd)).layers.single { it.name == "face" }
                val x = 32 - exported.bounds.left
                val y = 32 - exported.bounds.top
                val offset = (y * exported.raster.width + x) * 4
                assertEquals(expected, exported.raster.rgba.slice(offset until offset + 4).map { it.toInt() and 0xFF })
            }
        }
    }

    @Test
    fun applyUpdatesTextureAndPreservesMeshTopology() = runBlocking {
        val (doc, model) = sharedBase
        val builder = WorkspacePreviewBuilder()
        val drawable = model.rig.puppet.drawables.first { model.rig.ownLayerIdByDrawableId[it.id.raw] == "face" && it.mesh != null }
        val beforeMesh = requireNotNull(drawable.mesh)

        val request = buildJsonObject {
            put("target", "mesh:${drawable.id.raw}")
            put("fill_enabled", true)
            put("fill_color", "#FFE0D0")
            put("fill_opacity", 1f)
            put("stroke_enabled", true)
            put("stroke_color", "#3A2018")
            put("stroke_width", 3f)
            put("stroke_opacity", 1f)
            put("stroke_placement", "inside")
            put("smoothness", 0.6f)
        }
        val after = WorkspaceDocumentEdits.apply(WorkspaceDocumentOperation(WorkspaceMeshFillStrokeEdits.OP, request), doc, model)
        assertEquals(doc.source.layers.size, after.source.layers.size)
        val rebuilt = builder.build(after)
        val afterDrawable = rebuilt.rig.puppet.drawables.first { it.id == drawable.id }
        val afterMesh = requireNotNull(afterDrawable.mesh)
        assertEquals(beforeMesh.vertexCount, afterMesh.vertexCount)
        assertContentEquals(beforeMesh.positions, afterMesh.positions)
        assertContentEquals(beforeMesh.indices, afterMesh.indices)

        val afterLayer = after.source.layers.single()
        assertFalse(afterLayer.raster.rgba.contentEquals(doc.source.layers.single().raster.rgba))
    }

    @Test
    fun paintSessionContourGestureAndUndoWork() = runBlocking {
        val (doc, _) = sharedBase
        val layer = doc.source.layers.single()
        val space = PaintSpace.of(layer, SIZE, SIZE)
        val session = io.github.psd2live.ui.PaintSession(
            projectId = "p1",
            workspaceState = "w1",
            layerId = layer.id.raw,
            layerName = layer.name,
            image = space.image(layer),
            space = space,
            canvasWidth = SIZE,
            canvasHeight = SIZE,
        )
        val beforePixel = session.sample(32, 32)
        session.contourFillStroke(
            io.github.psd2live.core.MeshFillStrokeOptions(
                fillEnabled = true,
                fillColor = (255 shl 24) or (100 shl 16) or (150 shl 8) or 200,
                fillOpacity = 1f,
                strokeEnabled = true,
                strokeColor = (255 shl 24) or (20 shl 16) or (30 shl 8) or 40,
                strokeWidth = 2f,
                strokeOpacity = 1f,
                strokePlacement = io.github.psd2live.core.MeshStrokePlacement.INSIDE,
                smoothness = 0.5f,
            ),
            name = "Contour fill & stroke",
            lockAlpha = false,
        )
        val filledPixel = session.sample(32, 32)
        assertEquals(100, (filledPixel ushr 16) and 0xFF)
        assertEquals(150, (filledPixel ushr 8) and 0xFF)
        assertEquals(200, filledPixel and 0xFF)
        assertTrue(session.canUndo())
        session.undo()
        assertEquals(beforePixel, session.sample(32, 32))
    }

    @Test
    fun invalidOptionsAreRejected(): Unit = runBlocking {
        val (doc, model) = sharedBase
        val drawable = model.rig.puppet.drawables.first { model.rig.ownLayerIdByDrawableId[it.id.raw] == "face" && it.mesh != null }

        assertFailsWith<IllegalArgumentException> {
            WorkspaceDocumentEdits.apply(
                WorkspaceDocumentOperation(
                    WorkspaceMeshFillStrokeEdits.OP,
                    buildJsonObject {
                        put("target", drawable.id.raw)
                        put("fill_enabled", false)
                        put("stroke_enabled", false)
                    },
                ),
                doc, model,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceDocumentEdits.apply(
                WorkspaceDocumentOperation(
                    WorkspaceMeshFillStrokeEdits.OP,
                    buildJsonObject {
                        put("target", drawable.id.raw)
                        put("stroke_width", 0f)
                    },
                ),
                doc, model,
            )
        }
    }
}
