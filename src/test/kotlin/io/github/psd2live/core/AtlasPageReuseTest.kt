package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.document.TextureOverride
import io.github.psd2live.document.TexturePin
import io.github.psd2live.document.WorkspaceSourceLayer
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
        val layers = List(4) { layer("matching-$it", 8, 8, pixels.copyOf()) }
        val config = PipelineConfig(atlasSize = 256, textureOverrides = layers.mapIndexed { index, layer ->
            layer.source.id.raw to TextureOverride(pin = TexturePin(index, 13, 17))
        }.toMap())
        val atlas = AtlasLayout.pack(layers, config)
        val shared = atlas.pages.first()
        assertEquals(4, atlas.pages.size)
        layers.forEachIndexed { index, layer ->
            assertEquals(index, atlas.placementByLayerId.getValue(layer.source.id.raw).page)
            assertSame(shared, atlas.pages[index])
        }
        for (png in listOf(shared.png, shared.previewPng)) {
            val image = ImageIO.read(ByteArrayInputStream(png))
            assertEquals(0x00111213, image.getRGB(13, 17), "Preserve RGB even at alpha zero")
            assertEquals(shared.image.getRGB(14, 17), image.getRGB(14, 17))
        }
    }

    @Test fun theSameBytesWithDifferentSourceShapesDoNotShareAResampledPage() {
        val pixels = ByteArray(20 * 21 * 4) { index ->
            if (index % 4 == 3) 255.toByte() else (index / 4 * 11 + index % 4).toByte()
        }
        val beforeLayer = layer("reshape", 20, 21, pixels)
        val afterLayer = layer("reshape", 21, 20, pixels)
        val config = PipelineConfig(atlasSize = 256, textureOverrides = mapOf("reshape" to TextureOverride(density = 0.1f)))
        val before = AtlasLayout.pack(listOf(beforeLayer), config)
        val after = AtlasLayout.pack(listOf(afterLayer), config, previous = before)
        val beforeTile = before.placementByLayerId.getValue("reshape")
        val afterTile = after.placementByLayerId.getValue("reshape")
        assertEquals(2 to 2, beforeTile.width to beforeTile.height)
        assertEquals(2 to 2, afterTile.width to afterTile.height)
        assertNotSame(before.pages.single(), after.pages.single())
        val expected = RasterResample.resize(pixels, 21, 20, 2, 2)
        val image = after.pages.single().image
        val actual = ByteArray(2 * 2 * 4) { index ->
            val pixel = image.getRGB(afterTile.x + index / 4 % 2, afterTile.y + index / 8)
            (pixel ushr when (index % 4) { 0 -> 16; 1 -> 8; 2 -> 0; else -> 24 }).toByte()
        }
        assertContentEquals(expected, actual)
    }

    private fun layer(id: String, width: Int, height: Int, pixels: ByteArray): ClassifiedLayer {
        val source = WorkspaceSourceLayer(LayerId(id), id, "", SourceLayerKind.Raster, true, 0,
            LayerBounds(0, 0, width, height), 1f, false, LayerBlend.Normal, ChannelMask.ALL,
            LayerRaster(width, height, pixels), null, null, false)
        return ClassifiedLayer(source, LayerSemantic(SemanticTag.UNKNOWN, normalizedName = id, confidence = 1f),
            Bounds(0f, 0f, width.toFloat(), height.toFloat()), width / 2f, height / 2f, width * height)
    }
}
