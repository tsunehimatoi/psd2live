/** Separable cubic image resampling matching Pillow's border handling and rounding. */
package io.github.psd2live.application

import kotlin.math.*

/** Pillow's separable cubic reconstruction (a = -0.5), including its truncated, renormalized
 * border taps and its per-pass 8-bit rounding. Used for model RGB and native-reference probes. */
object HdBicubic {
    private const val BITS = 22
    private const val UNIT = 1 shl BITS
    private class Axis(input: Int, output: Int) {
        val first = IntArray(output)
        val weights = Array(output) { IntArray(0) }

        init {
            val scale = input.toDouble() / output
            val filter = max(1.0, scale)
            for (i in 0 until output) {
                val center = (i + .5) * scale
                val start = (center - 2 * filter + .5).toInt().coerceAtLeast(0)
                val end = (center + 2 * filter + .5).toInt().coerceAtMost(input)
                first[i] = start
                val taps = DoubleArray(end - start) { k ->
                    val x = abs((k + start+.5 - center) / filter)
                    when {
                        x < 1 -> ((1.5 * x - 2.5) * x) * x + 1
                        x < 2 -> ((-.5 * x + 2.5) * x - 4) * x + 2
                        else -> 0.0
                    }
                }
                val sum = taps.sum()
                weights[i] = IntArray(taps.size) { k ->
                    val value = taps[k] * UNIT / sum
                    (value + if (value < 0) -.5 else .5).toInt()
                }
            }
        }
    }

    private fun sample(pixels: IntArray, start: Int, stride: Int, weights: IntArray): Int {
        var red = UNIT / 2
        var green = UNIT / 2
        var blue = UNIT / 2
        var alpha = UNIT / 2
        var at = start
        for (weight in weights) {
            val value = pixels[at]
            red += (value ushr 16 and 255) * weight
            green += (value ushr 8 and 255) * weight
            blue += (value and 255) * weight
            alpha += (value ushr 24) * weight
            at += stride
        }
        fun byte(sum: Int) = (sum shr BITS).coerceIn(0, 255)
        return (byte(alpha) shl 24) or (byte(red) shl 16) or (byte(green) shl 8) or byte(blue)
    }

    fun resize(src: IntArray, width: Int, height: Int, outWidth: Int, outHeight: Int): IntArray {
        val horizontal = Axis(width, outWidth)
        val intermediate = if (width == outWidth) src else IntArray(outWidth * height) { p ->
            val x = p % outWidth
            sample(src, p / outWidth * width + horizontal.first[x], 1, horizontal.weights[x])
        }
        if (height == outHeight) return intermediate
        val vertical = Axis(height, outHeight)
        return IntArray(outWidth * outHeight) { p ->
            val y = p / outWidth
            sample(intermediate, vertical.first[y] * outWidth + p % outWidth, outWidth, vertical.weights[y])
        }
    }
}
