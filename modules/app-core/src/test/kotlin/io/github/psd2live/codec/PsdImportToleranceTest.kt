/**
 * Verifies PSD import tolerance for compression modes, corruption isolation, cancellation, and streaming reads.
 */
package io.github.psd2live.codec

import io.github.psd2live.codec.psd.PsdLayerRecords
import io.github.psd2live.codec.psd.PsdReader
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.SourceLayer
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.concurrent.CancellationException
import java.util.zip.DeflaterOutputStream
import kotlin.test.*

class PsdImportToleranceTest {
    private fun bytes(block: DataOutputStream.() -> Unit) = ByteArrayOutputStream().also {
        DataOutputStream(it).use(block)
    }.toByteArray()

    private fun flattened(compression: Int, depth: Int = 8, emptyInfo: Boolean = false): ByteArray = bytes {
        writeBytes("8BPS"); writeShort(1); write(ByteArray(6)); writeShort(3)
        writeInt(1); writeInt(2); writeShort(depth); writeShort(3)
        writeInt(0); writeInt(0)
        if (emptyInfo) { writeInt(4); writeInt(0) } else writeInt(0)
        writeShort(compression)
        val samples = if (depth == 16) byteArrayOf(10, 0, 20, 0, 30, 0, 40, 0, 50, 0, 60, 0)
            else if (compression == 3) byteArrayOf(10, 10, 30, 10, 50, 10) else byteArrayOf(10, 20, 30, 40, 50, 60)
        when (compression) {
            0 -> write(samples)
            1 -> {
                repeat(3) { writeShort(3) }
                repeat(3) { writeByte(1); write(samples, it * 2, 2) }
            }
            else -> write(ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(samples) } }.toByteArray())
        }
    }

    @Test fun flattenedRawRleZipAndPredictionPreservePixels() {
        for (compression in 0..3) for (emptyInfo in listOf(false, true)) {
            val art = PsdReader.read(flattened(compression, emptyInfo = emptyInfo))
            assertEquals(2, art.widthPx)
            assertContentEquals(byteArrayOf(10, 30, 50, -1, 20, 40, 60, -1), art.layers.single().raster.rgba)
            assertTrue(art.warnings.any { "merged image" in it })
        }
    }

    @Test fun flattenedSixteenBitKeepsHighBytes() {
        for (compression in listOf(0, 2)) {
            val art = PsdReader.read(flattened(compression, 16))
            assertContentEquals(byteArrayOf(10, 30, 50, -1, 20, 40, 60, -1), art.layers.single().raster.rgba)
        }
    }

    @Test fun cancellationIsNotConvertedIntoAnEmptyImport() {
        try {
            Thread.currentThread().interrupt()
            assertFailsWith<CancellationException> { PsdReader.read(flattened(0)) }
        } finally { Thread.interrupted() }
    }

    @Test fun invalidCanvasFailsBeforeAllocatingPixels() {
        val data = flattened(0)
        for (i in 18..21) data[i] = -1
        assertFailsWith<IllegalArgumentException> { PsdReader.read(data) }
    }

    @Test fun oneBrokenLayerDoesNotDiscardHealthyLayers() {
        val layer = PsdReader.read(flattened(0)).layers.single()
        val second = object : SourceLayer by layer {
            override val id = LayerId("second")
            override val name = "second"
        }
        val data = PsdWriter.write(2, 1, listOf(layer, second))
        val record = PsdLayerRecords.parse(data).records.first { it.name == "second" }
        data[record.channelDataOffset] = 0
        data[record.channelDataOffset + 1] = 99
        val art = PsdReader.read(data)
        assertEquals(2, art.layers.size)
        assertContentEquals(layer.raster.rgba, art.layers.first { it.name == layer.name }.raster.rgba)
        assertEquals(0, art.layers.first { it.name == "second" }.raster.rgba.size)
        assertTrue(art.warnings.any { "second" in it && "could not be decoded" in it })
    }

    @Test fun repeatedSiblingFoldersKeepSeparateIdentities() {
        val layer = PsdReader.read(flattened(0)).layers.single()
        val layers = listOf("A", "B", "A").mapIndexed { index, path -> object : SourceLayer by layer {
            override val id = LayerId("layer$index")
            override val groupPath = path
        } }
        val art = PsdReader.read(PsdWriter.write(2, 1, layers))
        assertEquals(3, art.groups.size)
        assertEquals(3, art.groups.map { it.path }.distinct().size)
        assertNotEquals(art.layers.first().groupPath, art.layers.last().groupPath)
        assertTrue(art.layers.all { layer -> art.groups.any { it.path == layer.groupPath } })
    }

    @Test fun readFromPathMatchesByteArrayForLayeredAndFlattenedPsds() {
        val flattenedBytes = flattened(1)
        val baseLayer = PsdReader.read(flattenedBytes).layers.single()
        val manyLayers = (0 until 12).map { index -> object : SourceLayer by baseLayer {
            override val id = LayerId("layer-$index")
            override val name = "layer-$index"
        } }
        val layeredBytes = PsdWriter.write(2, 1, manyLayers)

        val dir = java.nio.file.Files.createTempDirectory("psd-read-path-test-")
        try {
            val flattenedPath = dir.resolve("flat.psd")
            val layeredPath = dir.resolve("layered.psd")
            java.nio.file.Files.write(flattenedPath, flattenedBytes)
            java.nio.file.Files.write(layeredPath, layeredBytes)

            val flatFromBytes = PsdReader.read(flattenedBytes)
            val flatFromPath = PsdReader.read(flattenedPath)
            assertEquals(flatFromBytes.layers.size, flatFromPath.layers.size)
            assertContentEquals(flatFromBytes.layers.single().raster.rgba, flatFromPath.layers.single().raster.rgba)

            val layeredFromBytes = PsdReader.read(layeredBytes)
            val layeredFromPath = PsdReader.read(layeredPath)
            assertEquals(layeredFromBytes.layers.size, layeredFromPath.layers.size)
            for (i in layeredFromBytes.layers.indices) {
                assertEquals(layeredFromBytes.layers[i].name, layeredFromPath.layers[i].name)
                assertContentEquals(layeredFromBytes.layers[i].raster.rgba, layeredFromPath.layers[i].raster.rgba)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun streamingPrefixSkipsLargeTrailingCompositeAndHandlesCancellation() {
        val baseLayer = PsdReader.read(flattened(1)).layers.single()
        val layers = (0 until 4).map { index ->
            val rgba = byteArrayOf(
                (10 + index * 30).toByte(), (20 + index * 20).toByte(), (30 + index * 10).toByte(), -1,
                (40 + index * 15).toByte(), (50 + index * 15).toByte(), (60 + index * 15).toByte(), 127,
            )
            object : SourceLayer by baseLayer {
                override val id = LayerId("stream-layer-$index")
                override val name = "stream-layer-$index"
                override val raster = io.github.psd2live.document.art.LayerRaster(2, 1, rgba)
            }
        }
        val basePsd = PsdWriter.write(2, 1, layers)
        val extraComposite = ByteArray(1024 * 1024 + 4096) { (it and 0xFF).toByte() }
        val largeCompositePsd = ByteArray(basePsd.size + extraComposite.size)
        basePsd.copyInto(largeCompositePsd, 0)
        extraComposite.copyInto(largeCompositePsd, basePsd.size)

        val dir = java.nio.file.Files.createTempDirectory("psd-stream-prefix-test-")
        try {
            val psdPath = dir.resolve("large-composite.psd")
            java.nio.file.Files.write(psdPath, largeCompositePsd)

            val prefix = PsdReader.readLayerSectionPrefix(psdPath)
            assertNotNull(prefix, "Expected streaming prefix path to be taken when trailing composite exceeds 1 MiB")
            assertTrue(prefix.size <= largeCompositePsd.size - 1024 * 1024)

            val fromBytes = PsdReader.read(largeCompositePsd)
            val fromPath = PsdReader.read(psdPath)
            assertEquals(fromBytes.widthPx, fromPath.widthPx)
            assertEquals(fromBytes.heightPx, fromPath.heightPx)
            assertEquals(fromBytes.layers.size, fromPath.layers.size)
            for (i in fromBytes.layers.indices) {
                assertEquals(fromBytes.layers[i].name, fromPath.layers[i].name)
                assertContentEquals(fromBytes.layers[i].raster.rgba, fromPath.layers[i].raster.rgba)
            }

            try {
                Thread.currentThread().interrupt()
                assertFailsWith<CancellationException> { PsdReader.readLayerSectionPrefix(psdPath) }
                assertTrue(Thread.currentThread().isInterrupted, "Interrupt status must be preserved")
            } finally {
                Thread.interrupted()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun parallelDecodeHandlesTwelveDistinctLayersCorruptionAndCancellation() {
        val baseLayer = PsdReader.read(flattened(1)).layers.single()
        val layers = (0 until 12).map { index ->
            val rgba = ByteArray(4 * 4 * 4) { p -> ((index * 17 + p * 7) and 0xFF).toByte() }
            object : SourceLayer by baseLayer {
                override val id = LayerId("par-$index")
                override val name = "par-$index"
                override val bounds = io.github.psd2live.document.art.LayerBounds(index, 0, 4, 4)
                override val raster = io.github.psd2live.document.art.LayerRaster(4, 4, rgba)
            }
        }
        val psdBytes = PsdWriter.write(16, 4, layers)

        val decoded = PsdReader.read(psdBytes)
        assertEquals(12, decoded.layers.size)
        for (i in layers.indices) {
            assertEquals(layers[i].name, decoded.layers[i].name)
            assertEquals(layers[i].bounds, decoded.layers[i].bounds)
            assertContentEquals(layers[i].raster.rgba, decoded.layers[i].raster.rgba)
        }

        // Corrupt one layer in a >=8-layer PSD and verify parallel decode isolates the failure.
        val corrupted = psdBytes.copyOf()
        val badRecord = PsdLayerRecords.parse(corrupted).records.first { it.name == "par-7" }
        corrupted[badRecord.channelDataOffset] = 0
        corrupted[badRecord.channelDataOffset + 1] = 99
        val partial = PsdReader.read(corrupted)
        assertEquals(12, partial.layers.size)
        assertEquals(0, partial.layers.first { it.name == "par-7" }.raster.rgba.size)
        assertTrue(partial.warnings.any { "par-7" in it && "could not be decoded" in it })
        for (i in layers.indices) {
            if (i == 7) continue
            assertContentEquals(layers[i].raster.rgba, partial.layers.first { it.name == "par-$i" }.raster.rgba)
        }

        try {
            Thread.currentThread().interrupt()
            assertFailsWith<CancellationException> { PsdReader.read(psdBytes) }
        } finally {
            Thread.interrupted()
        }
    }
}
