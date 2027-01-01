/** Converts RGBA byte buffers into ARGB BufferedImages with parallel striping for large rasters. */
package io.github.psd2live.document

import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.util.stream.IntStream

/** Neutral RGBA byte-buffer to [BufferedImage] helper shared by document, project, and core layers. */
object RasterImages {
    private const val PARALLEL_THRESHOLD = 262_144
    private const val STRIPE_PIXELS = 65_536

    fun rasterImage(width: Int, height: Int, rgba: ByteArray): BufferedImage {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val argb = (image.raster.dataBuffer as DataBufferInt).data
        val pixelCount = width * height
        if (pixelCount >= PARALLEL_THRESHOLD) {
            val stripes = (pixelCount + STRIPE_PIXELS - 1) / STRIPE_PIXELS
            IntStream.range(0, stripes).parallel().forEach { s ->
                val start = s * STRIPE_PIXELS
                val end = minOf(start + STRIPE_PIXELS, pixelCount)
                var offset = start * 4
                for (index in start until end) {
                    val red = rgba[offset].toInt() and 0xff
                    val green = rgba[offset + 1].toInt() and 0xff
                    val blue = rgba[offset + 2].toInt() and 0xff
                    val alpha = rgba[offset + 3].toInt() and 0xff
                    argb[index] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                    offset += 4
                }
            }
        } else {
            var offset = 0
            for (index in 0 until pixelCount) {
                val red = rgba[offset].toInt() and 0xff
                val green = rgba[offset + 1].toInt() and 0xff
                val blue = rgba[offset + 2].toInt() and 0xff
                val alpha = rgba[offset + 3].toInt() and 0xff
                argb[index] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                offset += 4
            }
        }
        return image
    }
}
