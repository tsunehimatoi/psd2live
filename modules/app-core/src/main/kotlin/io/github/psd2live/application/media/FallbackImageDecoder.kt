/** ServiceLoader interface for optional fallback raster image decoders outside built-in codecs. */
package io.github.psd2live.application

import io.github.psd2live.document.art.LayerRaster

/**
 * Optional raster image decoder loaded via [java.util.ServiceLoader] for formats outside the pure-JVM
 * built-in codecs and ImageIO WebP (for example, LWJGL STB in desktop builds).
 */
interface FallbackImageDecoder {
    fun decode(bytes: ByteArray, name: String, validateSize: (width: Int, height: Int, name: String) -> Unit): LayerRaster?
}
