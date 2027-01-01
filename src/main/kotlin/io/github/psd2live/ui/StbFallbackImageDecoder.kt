/** Desktop LWJGL STB fallback image decoder registered via ServiceLoader. */
package io.github.psd2live.ui

import io.github.psd2live.application.FallbackImageDecoder
import io.github.psd2live.document.art.LayerRaster
import org.lwjgl.stb.STBImage
import org.lwjgl.system.MemoryUtil

/** Desktop LWJGL STB fallback decoder registered via ServiceLoader so headless `:app-core` has zero LWJGL dependency. */
class StbFallbackImageDecoder : FallbackImageDecoder {
    override fun decode(bytes: ByteArray, name: String, validateSize: (Int, Int, String) -> Unit): LayerRaster? {
        if (bytes.isEmpty()) return null
        val input = MemoryUtil.memAlloc(bytes.size)
        try {
            input.put(bytes)
            input.flip()
            val w = IntArray(1)
            val h = IntArray(1)
            val comp = IntArray(1)
            if (!STBImage.stbi_info_from_memory(input, w, h, comp)) return null
            validateSize(w[0], h[0], name)
            input.rewind()
            val pixels = STBImage.stbi_load_from_memory(input, w, h, comp, STBImage.STBI_rgb_alpha) ?: return null
            try {
                val width = w[0]
                val height = h[0]
                val rgba = ByteArray(width * height * 4)
                pixels.get(rgba)
                return LayerRaster(width, height, rgba)
            } finally {
                // stbi_image_free reads buffer.position(); rewind so it frees the base pointer.
                pixels.clear()
                STBImage.stbi_image_free(pixels)
            }
        } finally {
            input.clear()
            MemoryUtil.memFree(input)
        }
    }
}
