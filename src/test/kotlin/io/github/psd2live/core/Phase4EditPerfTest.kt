/**
 * Verifies direct geometry editing parity, reference-preserving see-through refreshes,
 * lazy deform stroke command compilation, and incremental transient evaluation.
 */
package io.github.psd2live.core

import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.applyCanvasGeometryCommandDirect
import io.github.psd2live.ui.canvasGeometryCommand
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Phase4EditPerfTest {

    companion object {
        private val templateModel: RigPreviewModel by lazy {
            val w = 16
            val h = 16
            val rgba = ByteArray(w * h * 4) { -1 }
            val layer = WorkspaceSourceLayer(
                LayerId("base"), "base", "", SourceLayerKind.Raster, true, 0,
                LayerBounds(0, 0, w, h), 1f, false, LayerBlend.Normal, ChannelMask.ALL,
                LayerRaster(w, h, rgba), null, null, false,
            )
            PSD2LivePipeline().buildPreview(
                WorkspaceSourceArt(w, h, listOf(layer), emptyList()),
                PipelineConfig(atlasSize = 64, meshSpacing = 16, generatePhysics = false, exportMoc3 = false),
            )
        }
    }

    private fun sampleMesh(xOffset: Float = 0f): DrawableMesh = DrawableMesh(
        positions = floatArrayOf(
            0f + xOffset, 0f,
            10f + xOffset, 0f,
            10f + xOffset, 10f,
            0f + xOffset, 10f,
        ),
        uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
        indices = intArrayOf(0, 1, 2, 0, 2, 3),
    )

    private fun multiMeshPuppet(count: Int = 12): PuppetModel {
        val drawables = (0 until count).map { idx ->
            Drawable(
                id = DrawableId("mesh_$idx"),
                name = "Mesh $idx",
                parentDeformerId = null,
                blendMode = BlendMode.Normal,
                maskedBy = emptyList(),
                mesh = sampleMesh(idx * 20f),
                geometryGrid = null,
                drawOrder = (idx * 10).toFloat(),
                opacity = 1f,
                texturePage = 0,
            )
        }
        val rootChildren = drawables.map { OrgChild.Drawable(it.id) }
        return templateModel.rig.puppet.copy(
            parameters = templateModel.rig.puppet.parameters,
            deformers = emptyList(),
            parts = emptyList(),
            rootChildren = rootChildren,
            drawables = drawables,
            glues = emptyList(),
        ).withDerivedRenderRoot()
    }

    private fun previewModelOf(
        puppet: PuppetModel,
        seeThrough: List<SeeThroughLayers.Candidate>? = null,
        seeThroughCopies: Map<String, String> = emptyMap(),
    ): RigPreviewModel = templateModel.copy(
        rig = templateModel.rig.copy(
            puppet = puppet,
            pageByDrawableId = puppet.drawables.associate { it.id.raw to 0 },
            seeThrough = seeThrough,
            seeThroughCopies = seeThroughCopies,
            seeThroughWindows = emptyMap(),
        ),
    )

    @Test
    fun `applyGeometryDirect matches JSON CanvasEdits apply bit-for-bit`() {
        val puppet = multiMeshPuppet(4)
        val movedPoints = floatArrayOf(2f, -3f, 12f, -3f, 12f, 7f, 2f, 7f)
        val jsonCmd = buildJsonObject {
            put("op", "canvas_geometry")
            put("kind", "mesh")
            put("id", "mesh_1")
            put("key", buildJsonObject {})
            put("pose", buildJsonObject {})
            put("preserve_image", true)
            put("points", JsonArray(movedPoints.map(::JsonPrimitive)))
        }
        val fromJson = CanvasEdits.apply(puppet, jsonCmd)
        val fromDirect = CanvasEdits.applyGeometryDirect(
            model = puppet,
            kind = "mesh",
            id = "mesh_1",
            key = emptyMap(),
            explicitPose = emptyMap(),
            points = movedPoints,
            preserveImage = true,
        )
        for (i in puppet.drawables.indices) {
            if (i != 1) {
                assertSame(puppet.drawables[i], fromDirect.drawables[i], "Untouched drawable $i must keep === identity")
            } else {
                assertArrayEquals(fromJson.drawables[i].mesh!!.positions, fromDirect.drawables[i].mesh!!.positions, 1e-5f)
                assertArrayEquals(fromJson.drawables[i].mesh!!.uvs, fromDirect.drawables[i].mesh!!.uvs, 1e-5f)
            }
        }
    }

    @Test
    fun `applyCanvasGeometryCommandDirect matches canvasGeometryCommand and RigAuthoringJournal apply`() {
        val puppet = multiMeshPuppet(3)
        val movedPoints = floatArrayOf(4f, -2f, 14f, -2f, 14f, 8f, 4f, 8f)
        for (mode in listOf(EditHierarchyMode.EDIT, EditHierarchyMode.DEFORM)) {
            val cmd = canvasGeometryCommand(
                mode = mode,
                kind = "mesh",
                id = "mesh_0",
                coordinate = emptyMap(),
                points = movedPoints,
                ctrl = false,
            )
            val expected = SceneCommandApplier.apply(puppet, cmd)
            val actual = applyCanvasGeometryCommandDirect(
                model = puppet,
                mode = mode,
                kind = "mesh",
                id = "mesh_0",
                coordinate = emptyMap(),
                points = movedPoints,
                ctrl = false,
            )
            assertArrayEquals(expected.drawables[0].mesh!!.positions, actual.drawables[0].mesh!!.positions, 1e-5f)
            assertArrayEquals(expected.drawables[0].mesh!!.uvs, actual.drawables[0].mesh!!.uvs, 1e-5f)
            assertSame(puppet.drawables[1], actual.drawables[1])
            assertSame(puppet.drawables[2], actual.drawables[2])
        }
    }

    @Test
    fun `SeeThroughLayers refresh skips RigIrMapper cloning when see-through originals are untouched`() {
        val base = multiMeshPuppet(6)
        val candidates = listOf(SeeThroughLayers.Candidate(original = "mesh_0", eyes = false, bangs = listOf("mesh_2")))
        val applied = SeeThroughLayers.apply(
            base,
            candidates,
            SeeThroughLayers.Settings(brows = true, eyes = true, opacity = 0.5f, drawOrderStep = 10),
        )
        assertTrue(applied.copies.isNotEmpty())
        val shown = previewModelOf(applied.model, seeThrough = candidates, seeThroughCopies = applied.copies)

        val editedUnrelated = CanvasEdits.applyGeometryDirect(
            model = applied.model,
            kind = "mesh",
            id = "mesh_4",
            key = emptyMap(),
            explicitPose = emptyMap(),
            points = floatArrayOf(82f, 1f, 92f, 1f, 92f, 11f, 82f, 11f),
            preserveImage = true,
        )
        val refreshedUnrelated = SeeThroughLayers.refresh(editedUnrelated, shown)
        assertSame(editedUnrelated, refreshedUnrelated, "Unrelated mesh drag must return exact same PuppetModel in O(K)")

        val editedOriginal = CanvasEdits.applyGeometryDirect(
            model = applied.model,
            kind = "mesh",
            id = "mesh_0",
            key = emptyMap(),
            explicitPose = emptyMap(),
            points = floatArrayOf(3f, 2f, 13f, 2f, 13f, 12f, 3f, 12f),
            preserveImage = true,
        )
        val refreshedOriginal = SeeThroughLayers.refresh(editedOriginal, shown)
        assertNotSame(editedOriginal, refreshedOriginal)
        val editedById = editedOriginal.drawables.associateBy { it.id.raw }
        val refreshedById = refreshedOriginal.drawables.associateBy { it.id.raw }
        assertSame(editedById["mesh_4"], refreshedById["mesh_4"], "Untouched drawable must preserve === identity even when copy refreshes")
        val copyId = applied.copies.keys.single()
        assertArrayEquals(
            refreshedById["mesh_0"]!!.mesh!!.positions,
            refreshedById[copyId]!!.mesh!!.positions,
            1e-5f,
        )
    }

    @Test
    fun `CanvasDeformStroke stepLive avoids eager JSON and materializes identical committed rig`() {
        val puppet = multiMeshPuppet(3)
        val req = CanvasDeformStroke.Request(
            action = CanvasDeformStroke.Action.BRUSH,
            mode = CanvasDeformStroke.Mode.EDIT,
            targets = listOf(CanvasDeformStroke.Target("mesh", "mesh_0")),
            pose = emptyMap(),
            tip = CanvasBrushTip(
                radius = 30f,
                hardness = 0.5f,
                shape = CanvasBrushShape.CIRCLE,
                angleDeg = 0f,
                aspect = 1f,
                falloff = CanvasBrushFalloff.SMOOTH,
            ),
            strength = 1f,
            connected = false,
        )
        val press = CanvasDeformStroke.Sample(CanvasBrushPoint(5f, -5f))
        val s1 = CanvasDeformStroke.Sample(CanvasBrushPoint(9f, -7f))
        val s2 = CanvasDeformStroke.Sample(CanvasBrushPoint(14f, -11f))

        val refSession = CanvasDeformStroke.begin(puppet, req, press)
        refSession.step(s1)
        val refFinal = refSession.step(s2)

        val liveSession = CanvasDeformStroke.begin(puppet, req, press)
        liveSession.stepLive(s1)
        val livePreview = liveSession.stepLive(s2)

        assertArrayEquals(
            refFinal.drawables[0].mesh!!.positions,
            livePreview.drawables[0].mesh!!.positions,
            1e-3f,
        )
        assertSame(puppet.drawables[1], livePreview.drawables[1])
        assertSame(puppet.drawables[2], livePreview.drawables[2])

        val compiledFromLazyCommands = SceneCommandApplier.compile(puppet, liveSession.commands).first
        assertEquals(refSession.commands.size, liveSession.commands.size)
        assertArrayEquals(
            refFinal.drawables[0].mesh!!.positions,
            compiledFromLazyCommands.drawables[0].mesh!!.positions,
            1e-5f,
        )
    }

    @Test
    fun `RigCanvasSupport incremental transient evaluation preserves untouched FloatArray references`() {
        val basePuppet = multiMeshPuppet(10)
        val baseModel = previewModelOf(basePuppet)
        val g0 = RigCanvasSupport.evaluate(baseModel, emptyMap(), transient = false)

        val editedPuppet = CanvasEdits.applyGeometryDirect(
            model = basePuppet,
            kind = "mesh",
            id = "mesh_3",
            key = emptyMap(),
            explicitPose = emptyMap(),
            points = floatArrayOf(65f, 4f, 75f, 4f, 75f, 14f, 65f, 14f),
            preserveImage = true,
        )
        val dragModel = baseModel.copy(rig = baseModel.rig.copy(puppet = editedPuppet))
        val g1 = RigCanvasSupport.evaluate(dragModel, emptyMap(), transient = true)

        for (i in 0 until 10) {
            val id = DrawableId("mesh_$i")
            if (i == 3) {
                assertNotSame(g0.worldPositions[id], g1.worldPositions[id], "Modified mesh must get a fresh FloatArray")
            } else {
                assertSame(g0.worldPositions[id], g1.worldPositions[id], "Untouched mesh $i must keep exact FloatArray reference for GL VBO skip")
            }
        }
        val exact = RigCanvasSupport.evaluateExact(dragModel, emptyMap())
        for (i in 0 until 10) {
            val id = DrawableId("mesh_$i")
            assertArrayEquals(exact.worldPositions[id], g1.worldPositions[id], 1e-5f)
        }
    }
}
