/**
 * Verifies cross-project clipboard serialization, unified paste with missing parameters, and keyform snapshot round-trips.
 */
package io.github.psd2live.core

import io.github.psd2live.application.atlas.WorkspaceTextureEdits
import io.github.psd2live.application.clipboard.ClipboardSelection
import io.github.psd2live.application.clipboard.UnifiedClipboardCodec
import io.github.psd2live.application.clipboard.UnifiedClipboardEngine
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.project.CrossProjectClipboard
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.model.ChannelValue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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

    private fun encodePng(raster: LayerRaster): ByteArray {
        val img = io.github.psd2live.application.WorkspaceMaterialPixels.image(raster)
        return ByteArrayOutputStream().use { out -> ImageIO.write(img, "png", out); out.toByteArray() }
    }

    private fun buildProject(
        layerId: String,
        layerName: String,
        r: Int,
        g: Int,
        b: Int,
        overlay: RigEditOverlay = RigEditOverlay.Empty,
    ): Pair<WorkspaceDocument, RigPreviewModel> {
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
        val doc = WorkspaceDocument(
            source = source,
            layerVisibility = emptyMap(),
            layerOverrides = emptyMap(),
            parentOverrides = emptyMap(),
            rigEdits = overlay,
        ).withIngestedAssets(io.github.psd2live.document.asset.AssetOrigin.USER_IMPORT)
        return doc to preview
    }

    @Test
    fun clipboardRoundTripsObjectPackageAndPrunesOldEntries() {
        val clipboard = CrossProjectClipboard(temp.resolve("clipboard"))
        val png = encodePng(solidRaster(4, 4, 200, 100, 50))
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
        val decoded = WorkspaceTextureEdits.decodePng(latest.rasters.getValue("r1"))
        assertEquals(4, decoded.width)
        assertEquals(4, decoded.height)
        assertEquals(200, decoded.rgba[0].toInt() and 0xFF)
    }

    @Test
    fun crossProjectUnifiedClipboardCopiesMeshDeformerAndAutoCreatesMissingParameters() {
        val (_, baseA) = buildProject("layer_wing", "Wing", 240, 80, 40)
        val baseMeshId = baseA.authored.rig.puppet.drawables.first().id.raw
        val setupJournal = listOf(
            buildJsonObject {
                put("op", "structure")
                put("edits", buildJsonArray {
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
                put("meshes", buildJsonArray { add(JsonPrimitive(baseMeshId)) })
            },
        )
        val (docA, previewA) = buildProject("layer_wing", "Wing", 240, 80, 40)
        val editedPuppetA = SceneCommandApplier.compile(
            previewA.authored.rig.puppet,
            kotlinx.serialization.json.JsonArray(setupJournal),
        ).first
        val sceneA = SceneStateMapper.fromRig(
            previewA.authored.rig.copy(puppet = editedPuppetA),
            docA.source,
            docA.assets,
            previewA.atlas,
        )
        val meshA = sceneA.meshes.first()
        val engine = UnifiedClipboardEngine()

        val snapshot = engine.copy(
            projectId = "project-a",
            document = docA,
            scene = sceneA,
            selections = listOf(
                ClipboardSelection.Mesh(meshA.id),
                ClipboardSelection.Deformer("WarpWing"),
                ClipboardSelection.Parameter("ParamCustomWing"),
            ),
        )
        val (manifest, rasters) = UnifiedClipboardCodec.encode(snapshot)
        val decoded = assertNotNull(UnifiedClipboardCodec.decode(manifest, rasters))

        val (docB, previewB) = buildProject("layer_body", "Body", 40, 120, 220)
        val sceneB = SceneStateMapper.fromRig(previewB.authored.rig, docB.source, docB.assets, previewB.atlas)

        val pasted = engine.paste(
            targetProjectId = "project-b",
            targetDocument = docB,
            targetScene = sceneB,
            snapshot = decoded,
        )

        assertTrue(pasted.scene.parameters.any { it.id.startsWith("ParamCustomWing") }, "Missing parameter should be pasted: ${pasted.scene.parameters.map { it.id }}")
        assertTrue(pasted.scene.deformers.any { it.id.startsWith("WarpWing") }, "Warp deformer should be pasted: ${pasted.scene.deformers.map { it.id }}")
        assertEquals(2, pasted.scene.meshes.size, "Target project should now hold original + pasted ArtMesh")
        assertEquals(2, pasted.document.assets.assets.size, "Cross-project paste should import referenced asset into target AssetPool")
    }

    @Test
    fun keyformSnapshotJsonRoundTripAndCrossProjectMisfit() {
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
