/** Measures ramp banding, gradient erasure, and high-resolution consistency. */
package io.github.psd2live.application


import io.github.psd2live.document.art.LayerRaster

import kotlin.math.*

/** Width is measured along a continuous signed source ramp. A sharpened two-pixel cel edge is not a band. */
object HdGradient {
    data class Result(val pairs: Int, val shortPairs: Int, val center: Int, val repeated: Int,
                      val corroborated: Int, val erased: Boolean, val sparseSupport: BooleanArray?) {
        val banded get() = repeated >= 3 || corroborated >= 3
    }

    private fun signal(raster: LayerRaster, p: Int, c: Int): Double {
        val alpha = raster.channel(p, 3)
        return if (c == 3) alpha.toDouble() else 127 + (raster.channel(p, c) - 127) * alpha / 255.0
    }

    fun measure(src: LayerRaster, dst: LayerRaster, core: BooleanArray, coreDamage: Boolean, nativeSupport: BooleanArray? = null): Result {
        val w = src.width
        val h = src.height
        val smooth = IntArray(core.size)
        val flat = IntArray(core.size)
        val jumps = IntArray(core.size)
        val short = IntArray(core.size)
        val repeated = BooleanArray(core.size)
        for (vertical in listOf(false, true)) {
            val lineLength = if (vertical) h else w
            val lines = if (vertical) w else h
            val stride = if (vertical) w else 1
            for (line in 0 until lines) {
                val start = if (vertical) line else line * w
                val strongest = IntArray(lineLength)
                for (i in 0 until lineLength - 1) {
                    val p = start + i * stride
                    val q = p + stride
                    val c = (0..3).maxBy { abs(signal(src, q, it) - signal(src, p, it)) }
                    strongest[i] = c
                    if (i > 0 && core[p - stride] && core[p] && core[q]) {
                        val slope = signal(src, q, c) - signal(src, p, c)
                        val past = signal(src, p, c) - signal(src, p - stride, c)
                        if (abs(slope) in .8..8.0 && abs(past) <= 9 && slope * past >= 0) short[p]++
                    }
                }
                for (c in 0..3) {
                    var begin = 0
                    var previous = 0
                    for (i in 0 until lineLength) {
                        val p = start + i * stride
                        val slope = if (i + 1<lineLength && core[p] && core[p + stride]) signal(src, p + stride, c) - signal(src, p, c) else 0.0
                        val sign = if (abs(slope) in .8..8.0) slope.sign.toInt() else 0
                        if (sign == previous) continue
                        if (previous != 0 && i - begin >= 5) {
                            var lastJump = -100
                            var beforeFlat = -100
                            var previousFlat = false
                            for (j in begin until i) {
                                val k = start + j * stride
                                val change = signal(dst, k + stride, c) - signal(dst, k, c)
                                val isFlat = abs(change) < .65
                                val jump = previous * change >= 12
                                if (previous * change <= -3) { lastJump = -100; beforeFlat = -100 }
                                if (isFlat && previousFlat) beforeFlat = lastJump
                                if (strongest[j] == c) {
                                    smooth[k]++
                                    if (isFlat) flat[k]++
                                    if (jump) {
                                        jumps[k]++
                                        if (j - beforeFlat <= 24) repeated[k] = true
                                    }
                                }
                                if (jump) lastJump = j
                                previousFlat = isFlat
                            }
                        }
                        begin = i
                        previous = sign
                    }
                }
            }
        }
        val total = smooth.sum()
        val shortTotal = short.sum()
        var paired = 0
        var corroborated = 0
        var center = 0
        if (total > 0 || shortTotal > 0) {
            val windows = listOf(smooth, flat, jumps, short).map { field ->
                val sums = IntArray((w + 1) * (h + 1))
                for (y in 0 until h) {
                    var row = 0
                    for (x in 0 until w) {
                        row += field[y * w + x]
                        sums[(y + 1) * (w + 1) + x + 1] = sums[y * (w + 1) + x + 1] + row
                    }
                }
                sums
            }
            var best = 0
            for (p in core.indices) {
                val x = p % w
                val y = p / w
                val x0 = max(0, x - 12)
                val y0 = max(0, y - 12)
                val x1 = min(w, x + 13)
                val y1 = min(h, y + 13)
                fun count(k: Int): Int { val a = windows[k]; return a[y1 * (w + 1) + x1] - a[y0 * (w + 1) + x1] - a[y1 * (w + 1) + x0] + a[y0 * (w + 1) + x0] }
                if (count(3)>best) { best = count(3); center = p }
                if (!core[p] || jumps[p] == 0 || nativeSupport?.get(p) == false) continue
                val n = count(0)
                if (n < 28 || count(1) < .6 * n || count(2)<max(3.0, .035 * n)) continue
                if (repeated[p]) paired++
                if (coreDamage && (0..2).any { c ->
                    val alpha = dst.channel(p, 3) - src.channel(p, 3)
                    val black = (dst.channel(p, c) * dst.channel(p, 3) - src.channel(p, c) * src.channel(p, 3)) / 255.0
                    max(abs(black), abs(black - alpha)) > 12
                }) corroborated++
            }
        }
        fun span(image: LayerRaster, c: Int): Double {
            val histogram = IntArray(256)
            for (p in core.indices) if (core[p]) histogram[signal(image, p, c).roundToInt()]++
            val count = histogram.sum()
            fun quantile(f: Double): Int {
                var n = 0
                for (i in histogram.indices) { n += histogram[i]; if (n >= (count - 1) * f + 1) return i }
                return 255
            }
            return (quantile(.95) - quantile(.05)).toDouble()
        }
        val erased = total >= 32 && flat.sum() > .90 * total && (0..3).any { c -> val s = span(src, c); s >= 18 && span(dst, c) < .25 * s }
        return Result(total, shortTotal, center, paired, corroborated, erased,
            if (shortTotal in 1..27 && total > 0) BooleanArray(core.size) { smooth[it] > 0 } else null)
    }

    fun bicubicAlpha(src: LayerRaster, level: Int): BooleanArray {
        val alpha = IntArray(src.width * src.height) { src.channel(it, 3) shl 24 }
        val high = HdBicubic.resize(alpha, src.width, src.height, 4 * src.width, 4 * src.height)
        return BooleanArray(high.size) { (high[it] ushr 24) >= level }
    }

    fun probe(src: LayerRaster, hi: LayerRaster, core: BooleanArray, native: BooleanArray, center: Int): Boolean {
        val x0 = max(0, center % src.width - 48)
        val y0 = max(0, center / src.width - 48)
        val w = min(src.width, center % src.width + 48) - x0
        val h = min(src.height, center / src.width + 48) - y0
        val premultiplied = IntArray(w * h) { i ->
            val p = (y0 + i / w) * src.width + x0 + i % w
            val alpha = src.channel(p, 3)
            fun premultiply(c: Int) = (src.channel(p, c) * alpha + 127) / 255
            (alpha shl 24) or (premultiply(0) shl 16) or (premultiply(1) shl 8) or premultiply(2)
        }
        val resized = HdBicubic.resize(premultiplied, w, h, 4 * w, 4 * h)
        val ref = ByteArray(4 * w * 4 * h * 4)
        val candidate = ByteArray(ref.size)
        val inside = BooleanArray(ref.size / 4)
        for (p in inside.indices) {
            val x = p % (4 * w)
            val y = p / (4 * w)
            val argb = resized[p]
            val alpha = argb ushr 24
            for (c in 0..2) {
                val pigment = argb ushr ((2 - c) * 8) and 255
                ref[p * 4 + c] = (if (alpha == 0) 0 else min(255, 255 * pigment / alpha)).toByte()
            }
            ref[p * 4 + 3] = alpha.toByte()
            val q = ((y0 * 4 + y) * hi.width + x0 * 4 + x) * 4
            hi.rgba.copyInto(candidate, p * 4, q, q + 4)
            inside[p] = core[(y0 + y / 4) * src.width + x0 + x / 4]
        }
        val support = BooleanArray(inside.size) { p -> native[(y0 + p / (4 * w) / 4) * src.width + x0 + p % (4 * w) / 4] }
        return measure(LayerRaster(4 * w, 4 * h, ref), LayerRaster(4 * w, 4 * h, candidate), inside, true, support).banded
    }
}
