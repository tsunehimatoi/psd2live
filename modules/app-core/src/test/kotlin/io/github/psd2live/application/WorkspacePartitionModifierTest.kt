/**
 * Integration tests verifying source layer component and polygon splits operate on
 * authored topology even when active modifiers rewrite the evaluated mesh.
 */
package io.github.psd2live.application

import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.*
import io.github.psd2live.document.art.*
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

@org.junit.jupiter.api.Tag("integration")
class WorkspacePartitionModifierTest {
    companion object {
        private val sharedRewritten: Pair<WorkspaceDocument, RigPreviewModel> by lazy {
            runBlocking {
                data class Shape(val id: String, val tag: SemanticTag, val side: Side, val x: Int, val y: Int, val w: Int, val h: Int)
                val shapes = listOf(
                    Shape("iris-left", SemanticTag.IRIDES, Side.LEFT, 42, 23, 6, 8),
                    Shape("iris-right", SemanticTag.IRIDES, Side.RIGHT, 16, 23, 6, 8),
                    Shape("white-left", SemanticTag.EYEWHITE, Side.LEFT, 38, 22, 14, 10),
                    Shape("white-right", SemanticTag.EYEWHITE, Side.RIGHT, 12, 22, 14, 10),
                    Shape("lash-left", SemanticTag.EYELASH, Side.LEFT, 38, 19, 14, 3),
                    // Two disconnected lash islands (upper + lower) on the right eye.
                    Shape("lash-right", SemanticTag.EYELASH, Side.RIGHT, 10, 18, 18, 18),
                    Shape("brow-left", SemanticTag.EYEBROW, Side.LEFT, 38, 13, 14, 2),
                    Shape("brow-right", SemanticTag.EYEBROW, Side.RIGHT, 12, 13, 14, 2),
                    Shape("face", SemanticTag.FACE, Side.NONE, 8, 8, 48, 52),
                )
                val art = WorkspaceSourceArt(64, 80, shapes.mapIndexed { index, shape ->
                    val rgba = ByteArray(shape.w * shape.h * 4)
                    for (y in 0 until shape.h) for (x in 0 until shape.w) {
                        val filled = if (shape.id != "lash-right") true
                        else (y in 0..2 && x in 1..16) || (y in 15..17 && x in 3..14)
                        if (filled) for (c in 0..3) rgba[(y * shape.w + x) * 4 + c] = -1
                    }
                    WorkspaceSourceLayer(
                        LayerId(shape.id), shape.id, "", SourceLayerKind.Raster, true, index,
                        LayerBounds(shape.x, shape.y, shape.w, shape.h), 1f, false, LayerBlend.Normal, ChannelMask.ALL,
                        LayerRaster(shape.w, shape.h, rgba), null, null, false,
                    )
                }, emptyList())
                val config = PipelineConfig(
                    atlasSize = 128, meshSpacing = 3, generatePhysics = false,
                    rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()),
                )
                val imported = WorkspaceDocument(
                    art, emptyMap(),
                    shapes.associate { shape -> shape.id to LayerClassificationOverride(LayerType.PRESET, shape.tag, shape.side) },
                    emptyMap(), config.rigEdits, WorkspaceSettingsCodec.encode(config),
                )
                val builder = WorkspacePreviewBuilder()
                val initial = builder.build(imported)
                val initialized = WorkspaceModifierEdits.apply(
                    WorkspaceDocumentOperation("modifier_initialize", buildJsonObject { put("modifiers", "recommended") }),
                    imported, initial,
                )
                val evaluated = builder.build(initialized, initial)
                val authoredMesh = requireNotNull(evaluated.authored.rig.puppet.drawables.single {
                    evaluated.authored.rig.ownLayerIdByDrawableId[it.id.raw] == "lash-right"
                }.mesh)
                val evaluatedMesh = requireNotNull(evaluated.rig.puppet.drawables.single {
                    evaluated.rig.ownLayerIdByDrawableId[it.id.raw] == "lash-right"
                }.mesh)
                assertNotEquals(
                    authoredMesh.vertexCount, evaluatedMesh.vertexCount,
                    "Test setup requires an active modifier that rewrites lash-right topology",
                )
                initialized to evaluated
            }
        }
    }

    private fun characterWithModifierRewrittenEyelash(): Pair<WorkspaceDocument, RigPreviewModel> = sharedRewritten

    @Test fun sourceSplitComponentsUsesAuthoredTopologyWhenModifierRewritesMesh(): Unit = runBlocking {
        val (document, model) = characterWithModifierRewrittenEyelash()
        val authoredMesh = requireNotNull(model.authored.rig.puppet.drawables.single {
            model.authored.rig.ownLayerIdByDrawableId[it.id.raw] == "lash-right"
        }.mesh)
        val plan = assertNotNull(WorkspacePartitionEdits.componentPlan(model, "lash-right"))
        assertEquals(2, plan.components.size)
        assertEquals(authoredMesh.vertexCount, plan.ownerByVertex.size)

        val split = WorkspacePartitionEdits.apply(
            WorkspaceDocumentOperation("source_split_components", buildJsonObject {
                put("layer_id", "lash-right")
                put("piece_ids", JsonArray(listOf(JsonPrimitive("lash-right-upper"), JsonPrimitive("lash-right-lower"))))
                put("names", JsonArray(listOf(JsonPrimitive("Lash Right Upper"), JsonPrimitive("Lash Right Lower"))))
                put("sides", JsonArray(listOf(JsonPrimitive("right"), JsonPrimitive("right"))))
            }),
            document, model,
        )
        assertTrue(split.source.layers.any { it.id.raw == "lash-right-upper" } && split.source.layers.any { it.id.raw == "lash-right-lower" })
        assertTrue(split.source.layers.none { it.id.raw == "lash-right" })

        val rebuilt = WorkspacePreviewBuilder().build(split, model)
        assertFalse(rebuilt.analysis.layers.any { it.source.id.raw == "lash-right" && it.opaquePixels > 0 })
        assertTrue(rebuilt.analysis.layers.any { it.source.id.raw == "lash-right-upper" && it.opaquePixels > 0 })
        assertTrue(rebuilt.analysis.layers.any { it.source.id.raw == "lash-right-lower" && it.opaquePixels > 0 })

        // Rebuilding from scratch verifies replay/reopen without cached preview state.
        val reopened = WorkspacePreviewBuilder().build(split)
        assertTrue(reopened.rig.puppet.drawables.any { reopened.rig.ownLayerIdByDrawableId[it.id.raw] == "lash-right-upper" })
        assertTrue(reopened.rig.puppet.drawables.any { reopened.rig.ownLayerIdByDrawableId[it.id.raw] == "lash-right-lower" })
    }

    @Test fun sourceSplitPolygonUsesAuthoredTopologyWhenModifierRewritesMesh(): Unit = runBlocking {
        val (document, model) = characterWithModifierRewrittenEyelash()
        val split = WorkspacePartitionEdits.apply(
            WorkspaceDocumentOperation("source_split_polygon", buildJsonObject {
                put("layer_id", "lash-right")
                put("piece_ids", JsonArray(listOf(JsonPrimitive("lash-right-top"), JsonPrimitive("lash-right-bottom"))))
                put("names", JsonArray(listOf(JsonPrimitive("Lash Right Top"), JsonPrimitive("Lash Right Bottom"))))
                put("sides", JsonArray(listOf(JsonPrimitive("right"), JsonPrimitive("right"))))
                put("polygon", buildJsonArray {
                    add(buildJsonArray { add(JsonPrimitive(0.0)); add(JsonPrimitive(0.0)) })
                    add(buildJsonArray { add(JsonPrimitive(64.0)); add(JsonPrimitive(0.0)) })
                    add(buildJsonArray { add(JsonPrimitive(64.0)); add(JsonPrimitive(27.0)) })
                    add(buildJsonArray { add(JsonPrimitive(0.0)); add(JsonPrimitive(27.0)) })
                })
            }),
            document, model,
        )
        assertTrue(split.source.layers.any { it.id.raw == "lash-right-top" } && split.source.layers.any { it.id.raw == "lash-right-bottom" })
        assertTrue(split.source.layers.none { it.id.raw == "lash-right" })

        val reopened = WorkspacePreviewBuilder().build(split)
        assertTrue(reopened.rig.puppet.drawables.any { reopened.rig.ownLayerIdByDrawableId[it.id.raw] == "lash-right-top" })
        assertTrue(reopened.rig.puppet.drawables.any { reopened.rig.ownLayerIdByDrawableId[it.id.raw] == "lash-right-bottom" })
    }
}
