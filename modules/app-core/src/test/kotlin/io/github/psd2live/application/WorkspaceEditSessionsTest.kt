/**
 * Tests that `source_split_curves` is supported and splits an ArtMesh
 * into two drawables with deterministic pipeline replay.
 */
package io.github.psd2live.application

import io.github.psd2live.core.*
import io.github.psd2live.document.*
import io.github.psd2live.document.art.*
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertTrue
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

@org.junit.jupiter.api.Tag("integration")
class WorkspaceEditSessionsTest {
    private fun simpleDocAndModel(): Pair<WorkspaceDocument, RigPreviewModel> {
        val w = 64; val h = 64
        val rgba = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            rgba[i * 4] = 200.toByte(); rgba[i * 4 + 1] = 160.toByte(); rgba[i * 4 + 2] = 140.toByte(); rgba[i * 4 + 3] = 255.toByte()
        }
        val layer = WorkspaceSourceLayer(
            LayerId("part_a"), "PartA", "", SourceLayerKind.Raster, true, 0,
            LayerBounds(8, 8, w, h), 1f, false, LayerBlend.Normal, ChannelMask.ALL,
            LayerRaster(w, h, rgba), null, null, false,
        )
        val art = WorkspaceSourceArt(80, 80, listOf(layer), emptyList())
        val config = PipelineConfig(atlasSize = 128, meshSpacing = 8, generatePhysics = false)
        val doc = WorkspaceDocument(
            source = art,
            layerVisibility = emptyMap(),
            layerOverrides = mapOf("part_a" to LayerClassificationOverride(LayerType.PRESET, SemanticTag.FACE, Side.NONE)),
            parentOverrides = emptyMap(),
            meshOverrides = emptyMap(),
            settings = WorkspaceSettingsCodec.encode(config),
            rigEdits = config.rigEdits,
        )
        val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
        val model = pipeline.buildPreview(doc.source, doc.config())
        return doc to model
    }

    @Test
    fun `source_split_curves is in supported set and splits ArtMesh into 2 drawables with replay`() {
        assertTrue("source_split_curves" in WorkspaceDocumentEdits.supported)
        val (doc, model) = simpleDocAndModel()
        val curve = SplitCutCurve(
            id = "c1",
            anchors = listOf(SplitBezierAnchor(40f, 4f), SplitBezierAnchor(40f, 76f)),
            leftFeatherPx = 4f,
            rightFeatherPx = 2f,
            leftOverlapPx = 4f,
            rightOverlapPx = 2f,
        )
        val req = buildJsonObject {
            put("layer_id", JsonPrimitive("part_a"))
            put("curves", JsonArray(listOf(curve.toJson())))
            put("names", JsonArray(listOf(JsonPrimitive("PartA_L"), JsonPrimitive("PartA_R"))))
            put("rebuild_mode", JsonPrimitive(SplitMeshRebuildMode.LOCAL_REBUILD.jsonName))
        }
        val op = WorkspaceDocumentOperation("source_split_curves", req)
        val updatedDoc = WorkspaceDocumentEdits.apply(op, doc, model)
        val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
        val replayed = pipeline.buildPreview(updatedDoc.source, updatedDoc.config())
        val names = replayed.rig.puppet.drawables.map { it.name }.toSet()
        assertTrue("PartA_L" in names && "PartA_R" in names, "Expected both split drawables, got $names")
    }
}
