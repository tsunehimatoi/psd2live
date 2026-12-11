package io.github.psd2live.document

import java.awt.image.BufferedImage

/** Neutral RGBA byte-buffer to [BufferedImage] helper shared by document, project, and core layers. */
internal object RasterImages {
    fun rasterImage(width: Int, height: Int, rgba: ByteArray): BufferedImage {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val argb = IntArray(width * height)
        for (index in argb.indices) {
            val offset = index * 4
            val red = rgba[offset].toInt() and 0xff
            val green = rgba[offset + 1].toInt() and 0xff
            val blue = rgba[offset + 2].toInt() and 0xff
            val alpha = rgba[offset + 3].toInt() and 0xff
            argb[index] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
        }
        image.setRGB(0, 0, width, height, argb, 0, width)
        return image
    }
}
