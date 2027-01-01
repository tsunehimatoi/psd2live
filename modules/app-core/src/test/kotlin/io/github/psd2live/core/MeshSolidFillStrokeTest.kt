/** Verifies solid fill, edge stroke placement, dominant color sampling, and dense-layer alignment on meshes. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import kotlinx.coroutines.runBlocking
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import java.awt.image.BufferedImage
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MeshSolidFillStrokeTest {
    private val size = 128

    companion object {
        private const val SHARED_SIZE = 128

        private fun createFaceDocument(
            denseScale: Int = 1,
            rectOverride: LayerCanvasRect? = null,
        ): WorkspaceDocument {
            val w = SHARED_SIZE * denseScale
            val h = SHARED_SIZE * denseScale
            val rgba = ByteArray(w * h * 4)
            val cx = w / 2.0
            val cy = h / 2.0
            val r = 40.0 * denseScale
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val dist = hypot(x + 0.5 - cx, y + 0.5 - cy)
                    if (dist > r) continue
                    val o = (y * w + x) * 4
                    if (dist < 8.0 * denseScale) {
                        rgba[o] = 60.toByte(); rgba[o + 1] = 40.toByte(); rgba[o + 2] = 30.toByte(); rgba[o + 3] = -1
                    } else {
                        rgba[o] = 250.toByte(); rgba[o + 1] = 215.toByte(); rgba[o + 2] = 195.toByte(); rgba[o + 3] = -1
                    }
                }
            }
            val layer = WorkspaceSourceLayer(
                id = LayerId("face"),
                name = "face",
                groupPath = "",
                kind = SourceLayerKind.Raster,
                visible = true,
                order = 0,
                bounds = LayerBounds(0, 0, SHARED_SIZE, SHARED_SIZE),
                opacity = 1f,
                clipped = false,
                blend = LayerBlend.Normal,
                channelMask = ChannelMask.ALL,
                raster = LayerRaster(w, h, rgba),
                sourceAssetId = null,
                sourceSpatialReferenceId = null,
                derived = false,
                rect = rectOverride,
            )
            return WorkspaceDocument(
                source = WorkspaceSourceArt(SHARED_SIZE, SHARED_SIZE, listOf(layer), emptyList()),
                layerVisibility = emptyMap(),
                layerOverrides = mapOf("face" to LayerClassificationOverride(type = LayerType.PRESET, tag = SemanticTag.FACE, side = Side.NONE)),
                parentOverrides = emptyMap(),
                rigEdits = RigEditOverlay.Empty,
                settings = WorkspaceSettingsCodec.encode(PipelineConfig(atlasSize = 256, generatePhysics = false, exportMoc3 = false)),
            )
        }

        private val sharedFaceDoc: WorkspaceDocument by lazy { createFaceDocument() }
        private val sharedFaceModel: RigPreviewModel by lazy { runBlocking { WorkspacePreviewBuilder().build(sharedFaceDoc) } }
    }

    private fun buildFaceDocument(
        denseScale: Int = 1,
        rectOverride: LayerCanvasRect? = null,
    ): WorkspaceDocument = createFaceDocument(denseScale, rectOverride)

    private fun pixelAt(painted: PaintedLayer, canvasX: Int, canvasY: Int): Int {
        val space = LayerSpace.of(
            WorkspaceSourceLayer(
                id = LayerId("p"), name = "p", groupPath = "", kind = SourceLayerKind.Raster,
                visible = true, order = 0, bounds = painted.bounds, opacity = 1f, clipped = false,
                blend = LayerBlend.Normal, channelMask = ChannelMask.ALL, raster = painted.raster,
                sourceAssetId = null, sourceSpatialReferenceId = null, derived = false, rect = painted.rect,
            )
        )
        val rx = space.canvasToRasterX(canvasX + 0.5f).toInt()
        val ry = space.canvasToRasterY(canvasY + 0.5f).toInt()
        if (rx !in 0 until painted.raster.width || ry !in 0 until painted.raster.height) return 0
        val o = (ry * painted.raster.width + rx) * 4
        val rgba = painted.raster.rgba
        return ((rgba[o + 3].toInt() and 0xFF) shl 24) or
            ((rgba[o].toInt() and 0xFF) shl 16) or
            ((rgba[o + 1].toInt() and 0xFF) shl 8) or
            (rgba[o + 2].toInt() and 0xFF)
    }

    @Test
    fun solidFillDoesNotExpandBeyondArtworkAndHasSmoothEdges() {
        val doc = sharedFaceDoc
        val model = sharedFaceModel
        val drawable = model.rig.puppet.drawables.first { model.rig.ownLayerIdByDrawableId[it.id.raw] == "face" && it.mesh != null }
        val layer = doc.source.layers.single()
        val fill = 0xFFCCDDEE.toInt()
        val painted = MeshSolidFillStroke.render(
            model, layer, drawable,
            MeshFillStrokeOptions(fillEnabled = true, fillColor = fill, fillOpacity = 1f, strokeEnabled = false),
            size, size,
        )
        // Center artifact (64, 64) and surrounding skin (50, 64) are replaced with exact fill color.
        assertEquals(fill, pixelAt(painted, 64, 64))
        assertEquals(fill, pixelAt(painted, 50, 64))

        // Pixels well outside radius 40 (e.g. radius >= 42) must stay completely transparent (zero mesh-margin expansion).
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (hypot(x + 0.5 - 64.0, y + 0.5 - 64.0) >= 42.0) {
                    assertEquals(0, (pixelAt(painted, x, y) ushr 24) and 0xFF, "Unexpected expansion at ($x, $y)")
                }
            }
        }

        // Smooth Bezier anti-aliasing produces intermediate alpha values along the boundary.
        var aaPixels = 0
        for (i in 0 until painted.raster.width * painted.raster.height) {
            val a = painted.raster.rgba[i * 4 + 3].toInt() and 0xFF
            if (a in 1..254) aaPixels++
        }
        assertTrue(aaPixels > 10, "Expected anti-aliased boundary pixels, got $aaPixels")
    }

    @Test
    fun edgeStrokeOnlyPreservesFarInterior() {
        val doc = sharedFaceDoc
        val model = sharedFaceModel
        val drawable = model.rig.puppet.drawables.first { model.rig.ownLayerIdByDrawableId[it.id.raw] == "face" && it.mesh != null }
        val layer = doc.source.layers.single()
        val stroke = 0xFF112233.toInt()
        val painted = MeshSolidFillStroke.render(
            model, layer, drawable,
            MeshFillStrokeOptions(fillEnabled = false, strokeEnabled = true, strokeColor = stroke, strokeWidth = 4f),
            size, size,
        )
        val center = pixelAt(painted, 64, 64)
        assertEquals(60, (center ushr 16) and 0xFF)
        assertEquals(40, (center ushr 8) and 0xFF)
        assertEquals(30, center and 0xFF)
        var strokedPixels = 0
        for (i in 0 until painted.raster.width * painted.raster.height) {
            val o = i * 4
            val r = painted.raster.rgba[o].toInt() and 0xFF
            val g = painted.raster.rgba[o + 1].toInt() and 0xFF
            val b = painted.raster.rgba[o + 2].toInt() and 0xFF
            val a = painted.raster.rgba[o + 3].toInt() and 0xFF
            if (a > 200 && r == 0x11 && g == 0x22 && b == 0x33) strokedPixels++
        }
        assertTrue(strokedPixels > 20, "Expected stroked boundary pixels, got $strokedPixels")
    }

    @Test
    fun combinedFillAndInsideVsCenterPlacement() {
        val doc = sharedFaceDoc
        val model = sharedFaceModel
        val drawable = model.rig.puppet.drawables.first { model.rig.ownLayerIdByDrawableId[it.id.raw] == "face" && it.mesh != null }
        val layer = doc.source.layers.single()
        val fill = 0xFFFFE0D0.toInt()
        val stroke = 0xFF221100.toInt()

        val inside = MeshSolidFillStroke.render(
            model, layer, drawable,
            MeshFillStrokeOptions(true, fill, 1f, true, stroke, 4f, 1f, MeshStrokePlacement.INSIDE),
            size, size,
        )
        val center = MeshSolidFillStroke.render(
            model, layer, drawable,
            MeshFillStrokeOptions(true, fill, 1f, true, stroke, 4f, 1f, MeshStrokePlacement.CENTER),
            size, size,
        )
        assertEquals(fill, pixelAt(inside, 64, 64))
        // INSIDE stroke must not expand beyond radius 42; CENTER stroke of width 4 reaches slightly further out.
        assertEquals(0, (pixelAt(inside, 64, 21) ushr 24) and 0xFF)
        assertTrue(((pixelAt(center, 64, 23) ushr 24) and 0xFF) > 0)
    }

    @Test
    fun sampleDominantColorFindsSkinTone() {
        val doc = sharedFaceDoc
        val model = sharedFaceModel
        val drawable = model.rig.puppet.drawables.first { model.rig.ownLayerIdByDrawableId[it.id.raw] == "face" && it.mesh != null }
        val layer = doc.source.layers.single()
        val sampled = MeshSolidFillStroke.sampleDominantColor(model, layer, drawable)
        assertNotNull(sampled)
        assertEquals(250, (sampled ushr 16) and 0xFF)
        assertEquals(215, (sampled ushr 8) and 0xFF)
        assertEquals(195, sampled and 0xFF)
    }

    @Test
    fun denseLayerRendersAlignedFillAndStroke() = runBlocking {
        val doc = buildFaceDocument(denseScale = 2, rectOverride = LayerCanvasRect(0f, 0f, size.toFloat(), size.toFloat()))
        val model = WorkspacePreviewBuilder().build(doc)
        val drawable = model.rig.puppet.drawables.first { model.rig.ownLayerIdByDrawableId[it.id.raw] == "face" && it.mesh != null }
        val layer = doc.source.layers.single()
        val fill = 0xFFAABBCC.toInt()
        val painted = MeshSolidFillStroke.render(
            model, layer, drawable,
            MeshFillStrokeOptions(fillEnabled = true, fillColor = fill, strokeEnabled = true, strokeWidth = 2f),
            size, size,
        )
        assertEquals(fill, pixelAt(painted, 64, 64))
        assertTrue(painted.raster.width > size, "Dense layer should preserve >1x raster resolution")
    }

    @Test
    fun selectionContourFillAndStrokeWorksOnEmptyLayer() {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val space = PaintSpace.canvas(size, size)
        val sel = PaintSelection.ellipse(size, size, 32f, 32f, 96f, 96f, antialias = true)
        val fill = 0xFF336699.toInt()
        MeshSolidFillStroke.renderOnImage(
            image = img,
            space = space,
            options = MeshFillStrokeOptions(fillEnabled = true, fillColor = fill, strokeEnabled = true, strokeColor = 0xFF112233.toInt(), strokeWidth = 3f),
            selection = sel,
        )
        assertEquals(fill, img.getRGB(64, 64))
        assertEquals(0, (img.getRGB(10, 10) ushr 24) and 0xFF)
    }
}
