/**
 * Verifies Bezier cut splitting, overlap/feather handling, local mesh rebuilds, and open-cut region partitioning.
 */
package io.github.psd2live.core

import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.model.DrawableMesh
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ArtMeshSplitEngineTest {
    private fun solidSquareLayer(size: Int = 100): WorkspaceSourceLayer {
        val rgba = ByteArray(size * size * 4)
        for (i in 0 until size * size) {
            rgba[i * 4] = 200.toByte()
            rgba[i * 4 + 1] = 120.toByte()
            rgba[i * 4 + 2] = 80.toByte()
            rgba[i * 4 + 3] = 255.toByte()
        }
        return WorkspaceSourceLayer(
            id = LayerId("layer_test"),
            name = "Square",
            groupPath = "",
            kind = SourceLayerKind.Raster,
            visible = true,
            order = 1,
            bounds = LayerBounds(0, 0, size, size),
            opacity = 1f,
            clipped = false,
            blend = LayerBlend.Normal,
            channelMask = ChannelMask.ALL,
            raster = LayerRaster(size, size, rgba),
            sourceAssetId = null,
            sourceSpatialReferenceId = null,
            derived = false,
        )
    }

    private fun gridMesh(size: Float = 100f, cols: Int = 4, rows: Int = 4): DrawableMesh {
        val verts = ArrayList<Float>()
        val uvs = ArrayList<Float>()
        for (r in 0..rows) {
            for (c in 0..cols) {
                val x = c * size / cols
                val y = r * size / rows
                verts += x; verts += y
                uvs += x; uvs += y
            }
        }
        val stride = cols + 1
        val indices = ArrayList<Int>()
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val i0 = r * stride + c
                val i1 = i0 + 1
                val i2 = i0 + stride
                val i3 = i2 + 1
                indices += i0; indices += i1; indices += i3
                indices += i0; indices += i3; indices += i2
            }
        }
        return DrawableMesh(verts.toFloatArray(), uvs.toFloatArray(), indices.toIntArray())
    }

    @Test
    fun `single vertical Bezier cut splits layer into 2 regions and respects per-side overlap and feather`() {
        val layer = solidSquareLayer(100)
        // Cut straight down x=50 from top to bottom: visual Left is +X side (x > 50), visual Right is -X side (x < 50)
        val curve = SplitCutCurve(
            id = "c1",
            anchors = listOf(SplitBezierAnchor(50f, -5f), SplitBezierAnchor(50f, 105f)),
            closed = false,
            leftFeatherPx = 10f,
            rightFeatherPx = 0f,
            leftOverlapPx = 10f,
            rightOverlapPx = 0f,
        )
        val (analysis, pieces) = ArtMeshSplitEngine.materializePieceLayers(
            layer, listOf(curve), listOf("PartA", "PartB"), listOf("p1", "p2"),
        )
        assertEquals(2, analysis.regionCount)
        assertEquals(2, pieces.size)

        // Find which piece is on the Left (+X, x > 50) vs Right (-X, x < 50)
        val leftIdx = analysis.regions.indexOfFirst { it.centroidCanvasX > 50f }
        val rightIdx = 1 - leftIdx
        val leftRgba = pieces[leftIdx].raster.rgba
        val rightRgba = pieces[rightIdx].raster.rgba

        // Right piece has 0 overlap: pixel at x=55, y=50 must be transparent
        assertEquals(0, rightRgba[(50 * 100 + 55) * 4 + 3].toInt() and 0xFF)
        // Left piece has 10px overlap + 10px feather: pixel at x=45, y=50 (5px into overlap) must be semi-transparent
        val overlapAlpha = leftRgba[(50 * 100 + 45) * 4 + 3].toInt() and 0xFF
        assertTrue(overlapAlpha in 60..200, "Expected feathered overlap alpha, got $overlapAlpha")
        // Deep inside Left piece (x=80, y=50) must be full opaque
        assertEquals(255, leftRgba[(50 * 100 + 80) * 4 + 3].toInt() and 0xFF)
    }

    @Test
    fun `two crossing Bezier cuts partition layer into 4 regions`() {
        val layer = solidSquareLayer(100)
        val vertical = SplitCutCurve("v", listOf(SplitBezierAnchor(50f, -5f), SplitBezierAnchor(50f, 105f)))
        val horizontal = SplitCutCurve("h", listOf(SplitBezierAnchor(-5f, 50f), SplitBezierAnchor(105f, 50f)))
        val analysis = ArtMeshSplitEngine.analyze(layer, listOf(vertical, horizontal), maxSide = 0)
        assertEquals(4, analysis.regionCount)
    }

    @Test
    fun `local rebuild preserves unaffected interior vertices verbatim via FromOld`() {
        val layer = solidSquareLayer(100)
        val mesh = gridMesh(100f, cols = 6, rows = 6)
        val curve = SplitCutCurve("v", listOf(SplitBezierAnchor(50f, -5f), SplitBezierAnchor(50f, 105f)))
        val analysis = ArtMeshSplitEngine.analyze(layer, listOf(curve), maxSide = 0)
        val plan = ArtMeshSplitEngine.buildPartitionPlan(mesh, mesh.uvs, analysis, SplitMeshRebuildMode.LOCAL_REBUILD)
        assertEquals(2, plan.pieces.size)

        // Both pieces must preserve interior vertices far from x=50 via VertexSource.FromOld
        for (piece in plan.pieces) {
            val preservedOld = piece.sources.filterIsInstance<VertexSource.FromOld>()
            assertTrue(preservedOld.isNotEmpty(), "Expected unaffected interior vertices to be preserved via FromOld")
        }
    }

    @Test
    fun `short open cut across inner artwork splits cleanly without leaking through transparent margins`() {
        // 120x120 layer where opaque artwork sits only in [30..90, 30..90]
        val size = 120
        val rgba = ByteArray(size * size * 4)
        for (y in 30 until 90) {
            for (x in 30 until 90) {
                val p = (y * size + x) * 4
                rgba[p] = 180.toByte(); rgba[p + 1] = 180.toByte(); rgba[p + 2] = 220.toByte(); rgba[p + 3] = 255.toByte()
            }
        }
        val layer = solidSquareLayer(size).copy(
            bounds = LayerBounds(0, 0, size, size),
            raster = LayerRaster(size, size, rgba),
        )
        // Cut line only spans x=28..92 at y=60 — well inside the 0..120 raster bounds!
        val shortCut = SplitCutCurve("s", listOf(SplitBezierAnchor(28f, 60f), SplitBezierAnchor(92f, 60f)))
        val analysis = ArtMeshSplitEngine.analyze(layer, listOf(shortCut), maxSide = 0)
        assertEquals(2, analysis.regionCount, "Open cut must cleanly separate the inner artwork into 2 regions")
    }

    @Test
    fun `diagonal cut on left arm of U-shaped arch does not slice across right arm tip`() {
        // 120x120 inverted U-shaped arch (like front hair): top bar y=10..35, left leg x=10..35 y=10..110, right leg x=85..110 y=10..110
        val size = 120
        val rgba = ByteArray(size * size * 4)
        for (y in 10 until 110) {
            for (x in 10 until 110) {
                val inArch = y < 35 || x < 35 || x >= 85
                if (inArch) {
                    val p = (y * size + x) * 4
                    rgba[p] = 200.toByte(); rgba[p + 1] = 180.toByte(); rgba[p + 2] = 160.toByte(); rgba[p + 3] = 255.toByte()
                }
            }
        }
        val layer = solidSquareLayer(size).copy(
            bounds = LayerBounds(0, 0, size, size),
            raster = LayerRaster(size, size, rgba),
        )
        // Left diagonal cut aimed downward-right toward the right leg tip, stopping in the middle transparent gap
        val leftCut = SplitCutCurve("l", listOf(SplitBezierAnchor(5f, 20f), SplitBezierAnchor(45f, 60f)))
        val rightCut = SplitCutCurve("r", listOf(SplitBezierAnchor(115f, 20f), SplitBezierAnchor(75f, 60f)))
        val analysis = ArtMeshSplitEngine.analyze(layer, listOf(leftCut, rightCut), maxSide = 0)
        assertEquals(3, analysis.regionCount, "Arch with two arm cuts must produce exactly 3 regions")
        // Top of right leg (x=95, y=60) and bottom tip of right leg (x=95, y=105) must belong to the SAME region!
        val rightMidOwner = analysis.ownerGrid[60 * size + 95]
        val rightTipOwner = analysis.ownerGrid[105 * size + 95]
        assertEquals(rightMidOwner, rightTipOwner, "Left diagonal cut must NOT slice the bottom-right tip of the right arm")
    }
}
