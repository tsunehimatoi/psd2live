/**
 * Verifies atlas page reuse, ARGB resize destination clearing, and shape-sensitive page sharing.
 */
package io.github.psd2live.core

import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.document.*
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.format.compile.RasterResample
import io.github.psd2live.document.art.*
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.*

class AtlasPageReuseTest {
    @Test fun resizeIntoArgbClearsTransparentOutputsInAReusedDestination() {
        val source = byteArrayOf(
            200.toByte(), 100.toByte(), 50.toByte(), 0,
            255.toByte(), 10.toByte(), 20.toByte(), 255.toByte(),
        )
        val destination = IntArray(4 * 2) { 0x7F00FF00 }
        RasterResample.resizeIntoArgb(source, 2, 1, 4, 2, destination, 4, 0, 0)

        val expected = RasterResample.resize(source, 2, 1, 4, 2)
        for (i in destination.indices) {
            val o = i * 4
            val argb = ((expected[o + 3].toInt() and 0xff) shl 24) or
                ((expected[o].toInt() and 0xff) shl 16) or
                ((expected[o + 1].toInt() and 0xff) shl 8) or
                (expected[o + 2].toInt() and 0xff)
            assertEquals(argb, destination[i], "Pixel $i must match resize(), including clear transparent pixels")
        }
        assertEquals(0, destination[0], "A transparent output pixel must overwrite stale destination content")
    }

    @Test fun identicalColdPagesShareTheirImageAndEncodingsButKeepTheirBindings() {
        val pixels = ByteArray(8 * 8 * 4) { index ->
            if (index % 4 == 3) (if (index / 4 == 0) 0 else 255).toByte() else (index + 17).toByte()
        }
        val assetId = AssetId("matching-0")
        val pool = AssetPool(
            assets = listOf(
                ImageAsset(
                    id = assetId,
                    name = "matching-0",
                    folderId = null,
                    kind = AssetKind.BITMAP,
                    origin = AssetOrigin.PSD_LAYER,
                    pixels = DirectRasterPixelData(LayerRaster(8, 8, pixels.copyOf())),
                ),
            ),
        )
        val mesh = ArtMeshNode(
            id = "matching-0",
            name = "matching-0",
            assetId = assetId,
            layerId = "matching-0",
            restPositions = floatArrayOf(0f, 0f, 8f, 0f, 8f, 8f, 0f, 8f),
            assetUvs = floatArrayOf(0f, 0f, 8f, 0f, 8f, 8f, 0f, 8f),
            indices = intArrayOf(0, 1, 2, 0, 2, 3),
        )
        val config = AtlasPackConfig(pageSize = 256, maxPages = 4, safetyMarginPx = 2, bleedEdgeColors = false, compressUniformRegions = false)
        val first = AtlasEngine.solveAndBake(pool, listOf(mesh), config, AtlasMode.AUTO)
        val second = AtlasEngine.solveAndBake(pool, listOf(mesh), config, AtlasMode.AUTO, previousPages = first.pages)
        assertEquals(1, first.pages.size)
        assertSame(first.pages.single(), second.pages.single(), "Unchanged page recipe must reuse BakedAtlasPage in O(1)")
        val placement = first.plan.placementForMesh("matching-0")!!
        val image = ImageIO.read(ByteArrayInputStream(first.pages.single().pngBytes))
        assertEquals(0x00111213, image.getRGB(placement.x, placement.y), "Preserve RGB even at alpha zero")
    }

    @Test fun theSameBytesWithDifferentSourceShapesDoNotShareAResampledPage() {
        val pixels = ByteArray(19 * 20 * 4) { index ->
            if (index % 4 == 3) 255.toByte() else (index / 4 * 11 + index % 4).toByte()
        }
        fun buildInputs(w: Int, h: Int): Pair<AssetPool, List<ArtMeshNode>> {
            val aid = AssetId("reshape")
            val pool = AssetPool(
                assets = listOf(
                    ImageAsset(
                        id = aid,
                        name = "reshape",
                        folderId = null,
                        kind = AssetKind.BITMAP,
                        origin = AssetOrigin.PSD_LAYER,
                        pixels = DirectRasterPixelData(LayerRaster(w, h, pixels)),
                    ),
                ),
            )
            val wf = w.toFloat(); val hf = h.toFloat()
            val mesh = ArtMeshNode(
                id = "reshape",
                name = "reshape",
                assetId = aid,
                layerId = "reshape",
                restPositions = floatArrayOf(0f, 0f, wf, 0f, wf, hf, 0f, hf),
                assetUvs = floatArrayOf(0f, 0f, wf, 0f, wf, hf, 0f, hf),
                indices = intArrayOf(0, 1, 2, 0, 2, 3),
            )
            return pool to listOf(mesh)
        }
        val config = AtlasPackConfig(pageSize = 256, maxPages = 1, safetyMarginPx = 2, bleedEdgeColors = false, compressUniformRegions = false)
        val overrides = mapOf("reshape" to AtlasIslandOverride(density = 0.1f))
        val (poolBefore, meshesBefore) = buildInputs(19, 20)
        val (poolAfter, meshesAfter) = buildInputs(20, 19)
        val before = AtlasEngine.solveAndBake(poolBefore, meshesBefore, config, AtlasMode.AUTO, overrides)
        val after = AtlasEngine.solveAndBake(poolAfter, meshesAfter, config, AtlasMode.AUTO, overrides, previousPages = before.pages)
        val beforeTile = before.plan.placementForMesh("reshape")!!
        val afterTile = after.plan.placementForMesh("reshape")!!
        assertEquals(2 to 2, beforeTile.width to beforeTile.height)
        assertEquals(2 to 2, afterTile.width to afterTile.height)
        assertNotSame(before.pages.single(), after.pages.single())
        assertFalse(before.pages.single().rgba.contentEquals(after.pages.single().rgba))
    }

    private fun layer(id: String, width: Int, height: Int, pixels: ByteArray): ClassifiedLayer {
        val source = WorkspaceSourceLayer(LayerId(id), id, "", SourceLayerKind.Raster, true, 0,
            LayerBounds(0, 0, width, height), 1f, false, LayerBlend.Normal, ChannelMask.ALL,
            LayerRaster(width, height, pixels), null, null, false)
        return ClassifiedLayer(source, LayerSemantic(SemanticTag.UNKNOWN, normalizedName = id, confidence = 1f),
            Bounds(0f, 0f, width.toFloat(), height.toFloat()), width / 2f, height / 2f, width * height)
    }
}
