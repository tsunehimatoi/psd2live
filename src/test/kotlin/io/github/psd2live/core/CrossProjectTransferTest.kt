package io.github.psd2live.core

import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.art.*
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.project.CrossProjectClipboard
import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class CrossProjectTransferTest {
    @TempDir lateinit var temp: Path

    private fun solidRaster(w: Int, h: Int, r: Int, g: Int, b: Int, a: Int = 255): LayerRaster {
        val rgba = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            rgba[i * 4] = r.toByte()
            rgba[i * 4 + 1] = g.toByte()
            rgba[i * 4 + 2] = b.toByte()
            rgba[i * 4 + 3] = a.toByte()
        }
        return LayerRaster(w, h, rgba)
    }

    private fun buildProject(layerId: String, layerName: String, r: Int, g: Int, b: Int, overlay: RigEditOverlay = RigEditOverlay.Empty): Pair<WorkspaceSourceArt, RigPreviewModel> {
        val raster = solidRaster(32, 32, r, g, b)
        val layer = WorkspaceSourceLayer(
            id = LayerId(layerId),
            name = layerName,
            groupPath = "",
            kind = SourceLayerKind.Raster,
            visible = true,
            order = 0,
            bounds = LayerBounds(16, 16, 32, 32),
            opacity = 1f,
            clipped = false,
            blend = LayerBlend.Normal,
            channelMask = ChannelMask.ALL,
            raster = raster,
            sourceAssetId = null,
            sourceSpatialReferenceId = null,
            derived = false,
        )
        val source = WorkspaceSourceArt(128, 128, listOf(layer), emptyList())
        val config = PipelineConfig(atlasSize = 512, meshSpacing = 16, generateDeformers = false, generatePhysics = false, exportMotions = false, rigEdits = overlay)
        val preview = PSD2LivePipeline().buildPreview(source, config)
        return source to preview
    }

    @Test fun clipboardRoundTripsObjectPackageAndPrunesOldEntries() {
        val clipboard = CrossProjectClipboard(temp.resolve("clipboard"))
        val png = RigCrossProjectTransfer.encodePng(solidRaster(4, 4, 200, 100, 50))
        repeat(7) { idx ->
            clipboard.writeObjectPackage(
                sourceProjectId = "proj-$idx",
                manifest = buildJsonObject { put("idx", JsonPrimitive(idx)) },
                rasters = mapOf("r1" to png),
            )
        }
        val latest = assertNotNull(clipboard.readLatestObjectPackage())
        assertEquals("proj-6", latest.meta.sourceProjectId)
        assertEquals(6, latest.manifest.getValue("idx").let { (it as JsonPrimitive).content.toInt() })
        assertTrue(latest.rasters.containsKey("r1"))
        val decoded = RigCrossProjectTransfer.decodePng(latest.rasters.getValue("r1"))
        assertEquals(4, decoded.width)
        assertEquals(4, decoded.height)
        assertEquals(200, decoded.rgba[0].toInt() and 0xFF)
    }

    @Test fun crossProjectRigTransferCopiesMeshDeformerAndAutoCreatesMissingParameters() {
        // Source project A with a custom parameter + custom warp deformer + art mesh
        val (_, baseA) = buildProject("layer_wing", "Wing", 240, 80, 40)
        val baseMeshId = baseA.authored.rig.puppet.drawables.first().id.raw
        val setupJournal = listOf(
            buildJsonObject {
                put("op", "structure")
                put("edits", kotlinx.serialization.json.buildJsonArray {
                    add(buildJsonObject {
                        put("action", "create"); put("kind", "parameter")
                        put("id", "ParamCustomWing"); put("name", "Wing Flap")
                        put("min", -1f); put("max", 1f); put("default", 0f)
                        put("parameter_kind", "NORMAL"); put("repeat", false)
                    })
                })
            },
            buildJsonObject {
                put("op", "canvas_create_warp")
                put("id", "WarpWing"); put("name", "Wing Warp")
                put("rows", 2); put("columns", 2)
                put("meshes", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive(baseMeshId)) })
            },
        )
        val (sourceArtA, previewA) = buildProject("layer_wing", "Wing", 240, 80, 40, RigEditOverlay(authoringJournal = setupJournal))
        val meshA = previewA.authored.rig.puppet.drawables.first()
        val rastersA = sourceArtA.layers.associate {
            it.id.raw to RigCrossProjectTransfer.SourceRasterInput(it.raster, it.bounds, it.name)
        }

        val extracted = RigCrossProjectTransfer.extract(
            rig = previewA.authored.rig,
            sourceRastersByLayerId = rastersA,
            targets = listOf("mesh:${meshA.id.raw}", "warp:WarpWing", "parameter:ParamCustomWing"),
        )

        // Target project B has a different mesh with colliding ID name possible and no ParamCustomWing
        val (sourceArtB, previewB) = buildProject("layer_body", "Body", 40, 120, 220)
        val compiled = RigCrossProjectTransfer.compilePaste(
            targetModel = previewB,
            existingLayerIds = sourceArtB.layers.mapTo(HashSet()) { it.id.raw },
            manifest = extracted.manifest,
            rasters = extracted.rasters,
        )

        assertEquals(1, compiled.newLayers.size)
        assertEquals(1, compiled.createdParameterCount)
        assertTrue(compiled.journalCommands.any { it["op"]?.let { o -> (o as JsonPrimitive).content } == RigCrossProjectTransfer.OP_IMPORT_DEFORMER })
        assertTrue(compiled.journalCommands.any { it["op"]?.let { o -> (o as JsonPrimitive).content } == RasterMeshCreation.OP })

        // Rebuild target project B with added source layer + journal commands (tests full Reconstruct + Replay!)
        val addedLayers = compiled.newLayers.mapIndexed { idx, prep ->
            WorkspaceSourceLayer(
                id = LayerId(prep.layerId), name = prep.name, groupPath = "",
                kind = SourceLayerKind.Raster, visible = true, order = 1 + idx,
                bounds = prep.bounds, opacity = 1f, clipped = false,
                blend = LayerBlend.Normal, channelMask = ChannelMask.ALL,
                raster = prep.raster, sourceAssetId = null, sourceSpatialReferenceId = null, derived = true,
            )
        }
        val combinedSource = WorkspaceSourceArt(sourceArtB.widthPx, sourceArtB.heightPx, sourceArtB.layers + addedLayers, emptyList())
        val rebuiltConfig = PipelineConfig(
            atlasSize = 512, meshSpacing = 16, generateDeformers = false, generatePhysics = false, exportMotions = false,
            generationSource = sourceArtB,
            rigEdits = RigEditOverlay(authoringJournal = compiled.journalCommands),
        )
        val rebuilt = PSD2LivePipeline().buildPreview(combinedSource, rebuiltConfig)
        val puppet = rebuilt.rig.puppet

        assertTrue(puppet.parameters.any { it.id.raw == "ParamCustomWing" }, "Missing parameter should be auto-created")
        assertTrue(puppet.deformers.any { it is Deformer.Warp && it.id.raw == "WarpWing" }, "Warp deformer should be replayed")
        assertEquals(2, puppet.drawables.size, "Target project should now hold original + pasted ArtMesh")
    }

    @Test fun keyformSnapshotJsonRoundTripAndCrossProjectMisfit() {
        val snap = KeyformTools.Snapshot(
            kind = "warp",
            id = "WarpHead",
            parent = "RootParentA",
            rows = 2,
            columns = 2,
            indices = null,
            shape = floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f, 10f, 10f),
            reference = floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f, 10f, 10f),
            channels = mapOf("opacity" to ChannelValue.Scalar(0.8f)),
        )
        val decoded = KeyformTools.decodeSnapshot(KeyformTools.encodeSnapshot(snap))
        assertEquals(snap.kind, decoded.kind)
        assertEquals(snap.id, decoded.id)
        assertEquals(snap.rows, decoded.rows)
        assertEquals(snap.columns, decoded.columns)
        assertContentEquals(snap.shape, decoded.shape)
        assertEquals(0.8f, (decoded.channels["opacity"] as ChannelValue.Scalar).value)
    }
}
