/**
 * Pure-JVM Straight RGBA8 alpha-safety pipeline for bleeding, resampling, chroma keying, and alignment checks.
 */
package io.github.psd2live.application.assetbridge

import io.github.psd2live.document.art.LayerRaster
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** High-quality non-hallucinating resampling filters for alpha channel and exact target sizing. */
enum class AlphaResampleFilter {
    BICUBIC,
    LANCZOS3,
}

/** Alignment comparison report between source and processed rasters. */
data class AlignmentCheckResult(
    val dxPx: Float,
    val dyPx: Float,
    val maxDriftPx: Float,
    val silhouetteIoU: Float,
    val nccScore: Float,
    val driftWarning: Boolean,
)

/** Prepared payload ready to send to an [ImageBridgeProvider], preserving original alpha for post-merge. */
data class PreparedAlphaInput(
    val providerRaster: LayerRaster,
    val originalAlpha: ByteArray,
    val originalWidth: Int,
    val originalHeight: Int,
    val mode: AlphaHandlingMode,
    val chromaKey: Triple<Int, Int, Int>? = null,
)

/** Finalized Live2D-safe Straight RGBA8 output with alignment metrics and warnings. */
data class FinalizedAlphaOutput(
    val raster: LayerRaster,
    val alignment: AlignmentCheckResult,
    val warnings: List<String>,
    val autoCorrectedShiftX: Int = 0,
    val autoCorrectedShiftY: Int = 0,
)

/**
 * Pure-JVM Live2D Straight RGBA8 alpha-safety pre/post-processing pipeline.
 *
 * Implements:
 * - Straight RGBA validation & zeroing RGB on `alpha == 0`
 * - Multi-pass 8-neighbor Alpha Bleeding into transparent pixels (eliminating dark/white halos)
 * - Mode-specific channel routing (`SPLIT_RGB_ALPHA_BLEED`, `NATIVE_RGBA`, `CHROMA_KEY_DESPILL`, `MASK_REAPPLY`)
 * - Separable Bicubic / Lanczos-3 alpha & straight-RGBA scaling
 * - Normalized Cross-Correlation (NCC) alignment drift detection with parabolic sub-pixel refinement
 *   and optional small-drift integer shift correction.
 */
object AlphaSafePipeline {
    private val CHROMA_KEY_CANDIDATES = listOf(
        Triple(255, 0, 255),   // Magenta
        Triple(0, 255, 0),     // Pure green
        Triple(0, 255, 255),   // Cyan
        Triple(255, 255, 0),   // Yellow
        Triple(0, 0, 255),     // Pure blue
        Triple(128, 128, 128), // Neutral mid-gray fallback
    )

    /** Validates Straight RGBA8 invariants and returns any non-fatal hygiene findings. */
    fun validateStraightRgba(raster: LayerRaster): List<String> {
        val issues = mutableListOf<String>()
        if (raster.width <= 0 || raster.height <= 0) {
            issues += "Raster dimensions must be positive (${raster.width}x${raster.height})"
            return issues
        }
        val expectedBytes = raster.width.toLong() * raster.height.toLong() * 4L
        if (raster.rgba.size.toLong() != expectedBytes) {
            issues += "RGBA buffer size ${raster.rgba.size} does not match ${raster.width}x${raster.height}x4"
            return issues
        }
        var dirtyTransparent = 0
        val data = raster.rgba
        var i = 0
        while (i < data.size) {
            if (data[i + 3].toInt() == 0 && (data[i].toInt() != 0 || data[i + 1].toInt() != 0 || data[i + 2].toInt() != 0)) {
                dirtyTransparent++
            }
            i += 4
        }
        if (dirtyTransparent > 0) {
            issues += "$dirtyTransparent transparent pixels have non-zero RGB channels"
        }
        return issues
    }

    /** Returns a copy of [raster] where every pixel with `alpha == 0` has `R = G = B = 0`. */
    fun zeroTransparentRgb(raster: LayerRaster): LayerRaster {
        val out = raster.rgba.copyOf()
        var i = 0
        while (i < out.size) {
            if (out[i + 3].toInt() == 0) {
                out[i] = 0
                out[i + 1] = 0
                out[i + 2] = 0
            }
            i += 4
        }
        return LayerRaster(raster.width, raster.height, out)
    }

    /**
     * Multi-pass 8-neighbor color dilation into transparent (`alpha <= alphaThreshold`) pixels.
     *
     * Preserves all pixels with `alpha > alphaThreshold` and preserves the original alpha channel verbatim.
     */
    fun bleedAlpha(
        raster: LayerRaster,
        radius: Int = 12,
        alphaThreshold: Int = 0,
        checkpoint: () -> Unit = {},
    ): LayerRaster {
        val w = raster.width
        val h = raster.height
        val count = w * h
        val out = raster.rgba.copyOf()
        if (radius <= 0 || count == 0) return LayerRaster(w, h, out)

        var valid = BooleanArray(count)
        var anyValid = false
        var anyEmpty = false
        for (p in 0 until count) {
            val a = out[p * 4 + 3].toInt() and 0xFF
            if (a > alphaThreshold) {
                valid[p] = true
                anyValid = true
            } else {
                anyEmpty = true
            }
        }
        if (!anyValid || !anyEmpty) return LayerRaster(w, h, out)

        var nextValid = valid.copyOf()
        var scratch = out.copyOf()

        for (step in 0 until radius) {
            checkpoint()
            var changed = false
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val idx = row + x
                    if (valid[idx]) continue

                    var sumR = 0
                    var sumG = 0
                    var sumB = 0
                    var sumW = 0

                    for (dy in -1..1) {
                        val ny = y + dy
                        if (ny < 0 || ny >= h) continue
                        val nRow = ny * w
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nx = x + dx
                            if (nx < 0 || nx >= w) continue
                            val nIdx = nRow + nx
                            if (!valid[nIdx]) continue
                            val weight = if (dx == 0 || dy == 0) 2 else 1
                            val no = nIdx * 4
                            sumR += (out[no].toInt() and 0xFF) * weight
                            sumG += (out[no + 1].toInt() and 0xFF) * weight
                            sumB += (out[no + 2].toInt() and 0xFF) * weight
                            sumW += weight
                        }
                    }

                    if (sumW > 0) {
                        val o = idx * 4
                        scratch[o] = ((sumR + sumW / 2) / sumW).coerceIn(0, 255).toByte()
                        scratch[o + 1] = ((sumG + sumW / 2) / sumW).coerceIn(0, 255).toByte()
                        scratch[o + 2] = ((sumB + sumW / 2) / sumW).coerceIn(0, 255).toByte()
                        // Preserve original alpha
                        scratch[o + 3] = out[o + 3]
                        nextValid[idx] = true
                        changed = true
                    }
                }
            }
            if (!changed) break
            // Copy newly filled pixels back into out / valid
            scratch.copyInto(out)
            nextValid.copyInto(valid)
        }
        return LayerRaster(w, h, out)
    }

    /** Produces an opaque (`alpha = 255`) RGB raster after running [bleedAlpha]. */
    fun extractOpaqueRgb(
        raster: LayerRaster,
        bleedRadius: Int = 12,
        checkpoint: () -> Unit = {},
    ): LayerRaster {
        val bled = bleedAlpha(raster, radius = bleedRadius, checkpoint = checkpoint)
        val rgba = bled.rgba.copyOf()
        var i = 3
        while (i < rgba.size) {
            rgba[i] = 0xFF.toByte()
            i += 4
        }
        return LayerRaster(bled.width, bled.height, rgba)
    }

    /** Extracts the 8-bit alpha channel as a flat row-major byte array (`width * height`). */
    fun extractAlphaChannel(raster: LayerRaster): ByteArray {
        val count = raster.width * raster.height
        val alpha = ByteArray(count)
        for (i in 0 until count) {
            alpha[i] = raster.rgba[i * 4 + 3]
        }
        return alpha
    }

    /** Resamples an 8-bit alpha channel using a separable 2-pass Bicubic or Lanczos-3 filter. */
    fun scaleAlpha(
        alpha: ByteArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        filter: AlphaResampleFilter = AlphaResampleFilter.LANCZOS3,
        checkpoint: () -> Unit = {},
    ): ByteArray {
        require(srcW > 0 && srcH > 0 && dstW > 0 && dstH > 0) { "Dimensions must be positive" }
        require(alpha.size == srcW * srcH) { "Alpha buffer size mismatch" }
        if (srcW == dstW && srcH == dstH) return alpha.copyOf()

        val radius = if (filter == AlphaResampleFilter.LANCZOS3) 3.0 else 2.0
        val temp = FloatArray(dstW * srcH)

        // Horizontal pass
        val scaleX = srcW.toDouble() / dstW.toDouble()
        val filterScaleX = maxOf(1.0, scaleX)
        val supportX = radius * filterScaleX
        for (dx in 0 until dstW) {
            if (dx % 128 == 0) checkpoint()
            val center = (dx + 0.5) * scaleX - 0.5
            val left = floor(center - supportX).toInt().coerceAtLeast(0)
            val right = ceil(center + supportX).toInt().coerceAtMost(srcW - 1)
            val weights = DoubleArray(right - left + 1)
            var wSum = 0.0
            for (sx in left..right) {
                val w = kernel((sx - center) / filterScaleX, filter)
                weights[sx - left] = w
                wSum += w
            }
            val invSum = if (wSum != 0.0) 1.0 / wSum else 1.0
            for (y in 0 until srcH) {
                var acc = 0.0
                val srcRow = y * srcW
                for (sx in left..right) {
                    acc += (alpha[srcRow + sx].toInt() and 0xFF) * weights[sx - left]
                }
                temp[y * dstW + dx] = (acc * invSum).toFloat()
            }
        }

        // Vertical pass
        val out = ByteArray(dstW * dstH)
        val scaleY = srcH.toDouble() / dstH.toDouble()
        val filterScaleY = maxOf(1.0, scaleY)
        val supportY = radius * filterScaleY
        for (dy in 0 until dstH) {
            if (dy % 64 == 0) checkpoint()
            val center = (dy + 0.5) * scaleY - 0.5
            val top = floor(center - supportY).toInt().coerceAtLeast(0)
            val bottom = ceil(center + supportY).toInt().coerceAtMost(srcH - 1)
            val weights = DoubleArray(bottom - top + 1)
            var wSum = 0.0
            for (sy in top..bottom) {
                val w = kernel((sy - center) / filterScaleY, filter)
                weights[sy - top] = w
                wSum += w
            }
            val invSum = if (wSum != 0.0) 1.0 / wSum else 1.0
            val dstRow = dy * dstW
            for (dx in 0 until dstW) {
                var acc = 0.0
                for (sy in top..bottom) {
                    acc += temp[sy * dstW + dx] * weights[sy - top]
                }
                out[dstRow + dx] = (acc * invSum).roundToInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    /**
     * Resamples a Straight RGBA8 [LayerRaster] cleanly without dark-fringe bleeding by
     * premultiplying RGB during separable Lanczos-3 / Bicubic filtering and un-premultiplying afterwards.
     */
    fun scaleRaster(
        raster: LayerRaster,
        dstW: Int,
        dstH: Int,
        filter: AlphaResampleFilter = AlphaResampleFilter.LANCZOS3,
        checkpoint: () -> Unit = {},
    ): LayerRaster {
        val srcW = raster.width
        val srcH = raster.height
        require(srcW > 0 && srcH > 0 && dstW > 0 && dstH > 0) { "Dimensions must be positive" }
        if (srcW == dstW && srcH == dstH) return zeroTransparentRgb(raster)

        val radius = if (filter == AlphaResampleFilter.LANCZOS3) 3.0 else 2.0
        val src = raster.rgba
        val temp = FloatArray(dstW * srcH * 4)

        val scaleX = srcW.toDouble() / dstW.toDouble()
        val filterScaleX = maxOf(1.0, scaleX)
        val supportX = radius * filterScaleX

        for (dx in 0 until dstW) {
            if (dx % 128 == 0) checkpoint()
            val center = (dx + 0.5) * scaleX - 0.5
            val left = floor(center - supportX).toInt().coerceAtLeast(0)
            val right = ceil(center + supportX).toInt().coerceAtMost(srcW - 1)
            val weights = DoubleArray(right - left + 1)
            var wSum = 0.0
            for (sx in left..right) {
                val w = kernel((sx - center) / filterScaleX, filter)
                weights[sx - left] = w
                wSum += w
            }
            val invSum = if (wSum != 0.0) 1.0 / wSum else 1.0
            for (y in 0 until srcH) {
                var rAcc = 0.0; var gAcc = 0.0; var bAcc = 0.0; var aAcc = 0.0
                val srcRow = y * srcW
                for (sx in left..right) {
                    val w = weights[sx - left]
                    val o = (srcRow + sx) * 4
                    val a = (src[o + 3].toInt() and 0xFF) / 255.0
                    rAcc += (src[o].toInt() and 0xFF) * a * w
                    gAcc += (src[o + 1].toInt() and 0xFF) * a * w
                    bAcc += (src[o + 2].toInt() and 0xFF) * a * w
                    aAcc += a * w
                }
                val to = (y * dstW + dx) * 4
                temp[to] = (rAcc * invSum).toFloat()
                temp[to + 1] = (gAcc * invSum).toFloat()
                temp[to + 2] = (bAcc * invSum).toFloat()
                temp[to + 3] = (aAcc * invSum).toFloat()
            }
        }

        val out = ByteArray(dstW * dstH * 4)
        val scaleY = srcH.toDouble() / dstH.toDouble()
        val filterScaleY = maxOf(1.0, scaleY)
        val supportY = radius * filterScaleY

        for (dy in 0 until dstH) {
            if (dy % 64 == 0) checkpoint()
            val center = (dy + 0.5) * scaleY - 0.5
            val top = floor(center - supportY).toInt().coerceAtLeast(0)
            val bottom = ceil(center + supportY).toInt().coerceAtMost(srcH - 1)
            val weights = DoubleArray(bottom - top + 1)
            var wSum = 0.0
            for (sy in top..bottom) {
                val w = kernel((sy - center) / filterScaleY, filter)
                weights[sy - top] = w
                wSum += w
            }
            val invSum = if (wSum != 0.0) 1.0 / wSum else 1.0
            val dstRow = dy * dstW
            for (dx in 0 until dstW) {
                var rAcc = 0.0; var gAcc = 0.0; var bAcc = 0.0; var aAcc = 0.0
                for (sy in top..bottom) {
                    val w = weights[sy - top]
                    val to = (sy * dstW + dx) * 4
                    rAcc += temp[to] * w
                    gAcc += temp[to + 1] * w
                    bAcc += temp[to + 2] * w
                    aAcc += temp[to + 3] * w
                }
                val aNorm = (aAcc * invSum).coerceIn(0.0, 1.0)
                val aByte = (aNorm * 255.0).roundToInt().coerceIn(0, 255)
                val oo = (dstRow + dx) * 4
                if (aByte == 0) {
                    out[oo] = 0; out[oo + 1] = 0; out[oo + 2] = 0; out[oo + 3] = 0
                } else {
                    val r = (rAcc * invSum) / aNorm
                    val g = (gAcc * invSum) / aNorm
                    val b = (bAcc * invSum) / aNorm
                    out[oo] = r.roundToInt().coerceIn(0, 255).toByte()
                    out[oo + 1] = g.roundToInt().coerceIn(0, 255).toByte()
                    out[oo + 2] = b.roundToInt().coerceIn(0, 255).toByte()
                    out[oo + 3] = aByte.toByte()
                }
            }
        }
        return LayerRaster(dstW, dstH, out)
    }

    /** Combines RGB from [rgbRaster] with [alpha] into a Straight RGBA8 [LayerRaster]. */
    fun mergeRgbAndAlpha(
        rgbRaster: LayerRaster,
        alpha: ByteArray,
        dstW: Int,
        dstH: Int,
        zeroTransparent: Boolean = true,
        filter: AlphaResampleFilter = AlphaResampleFilter.LANCZOS3,
        checkpoint: () -> Unit = {},
    ): LayerRaster {
        require(alpha.size == dstW * dstH) { "Alpha channel size must equal dstW * dstH" }
        val sizedRgb = if (rgbRaster.width == dstW && rgbRaster.height == dstH) {
            rgbRaster
        } else {
            scaleRaster(rgbRaster, dstW, dstH, filter, checkpoint)
        }
        val out = ByteArray(dstW * dstH * 4)
        val src = sizedRgb.rgba
        for (i in 0 until dstW * dstH) {
            val a = alpha[i].toInt() and 0xFF
            val o = i * 4
            if (zeroTransparent && a == 0) {
                out[o] = 0; out[o + 1] = 0; out[o + 2] = 0; out[o + 3] = 0
            } else {
                out[o] = src[o]
                out[o + 1] = src[o + 1]
                out[o + 2] = src[o + 2]
                out[o + 3] = a.toByte()
            }
        }
        return LayerRaster(dstW, dstH, out)
    }

    /** Picks a pure chroma-key RGB color maximally distant from the foreground colors of [raster]. */
    fun pickOptimalChromaKey(raster: LayerRaster): Triple<Int, Int, Int> {
        val data = raster.rgba
        val step = maxOf(1, (raster.width * raster.height) / 4096)
        val fgR = ArrayList<Int>(4096)
        val fgG = ArrayList<Int>(4096)
        val fgB = ArrayList<Int>(4096)
        var p = 0
        val count = raster.width * raster.height
        while (p < count) {
            val o = p * 4
            if ((data[o + 3].toInt() and 0xFF) > 16) {
                fgR.add(data[o].toInt() and 0xFF)
                fgG.add(data[o + 1].toInt() and 0xFF)
                fgB.add(data[o + 2].toInt() and 0xFF)
            }
            p += step
        }
        if (fgR.isEmpty()) return CHROMA_KEY_CANDIDATES.first()

        var bestKey = CHROMA_KEY_CANDIDATES.first()
        var bestScore = -1.0
        for (cand in CHROMA_KEY_CANDIDATES) {
            var minDistSq = Double.MAX_VALUE
            var avgDistSq = 0.0
            for (i in fgR.indices) {
                val dr = (fgR[i] - cand.first).toDouble()
                val dg = (fgG[i] - cand.second).toDouble()
                val db = (fgB[i] - cand.third).toDouble()
                val dSq = dr * dr + dg * dg + db * db
                if (dSq < minDistSq) minDistSq = dSq
                avgDistSq += dSq
            }
            val score = minDistSq * 0.7 + (avgDistSq / fgR.size) * 0.3
            if (score > bestScore) {
                bestScore = score
                bestKey = cand
            }
        }
        return bestKey
    }

    /** Alpha-composites straight RGBA [raster] onto a solid [keyRgb] background (`alpha = 255`). */
    fun compositeOnChromaKey(raster: LayerRaster, keyRgb: Triple<Int, Int, Int>): LayerRaster {
        val src = raster.rgba
        val out = ByteArray(src.size)
        val (kr, kg, kb) = keyRgb
        var i = 0
        while (i < src.size) {
            val a = (src[i + 3].toInt() and 0xFF) / 255.0
            val invA = 1.0 - a
            val r = (src[i].toInt() and 0xFF) * a + kr * invA
            val g = (src[i + 1].toInt() and 0xFF) * a + kg * invA
            val b = (src[i + 2].toInt() and 0xFF) * a + kb * invA
            out[i] = r.roundToInt().coerceIn(0, 255).toByte()
            out[i + 1] = g.roundToInt().coerceIn(0, 255).toByte()
            out[i + 2] = b.roundToInt().coerceIn(0, 255).toByte()
            out[i + 3] = 0xFF.toByte()
            i += 4
        }
        return LayerRaster(raster.width, raster.height, out)
    }

    /** Keys out [keyRgb] background and removes color spill on semi-transparent fringe pixels. */
    fun despillChromaKey(
        raster: LayerRaster,
        keyRgb: Triple<Int, Int, Int>,
        tolerance: Float = 0.22f,
        feather: Float = 0.14f,
    ): LayerRaster {
        val src = raster.rgba
        val out = ByteArray(src.size)
        val kr = keyRgb.first / 255f
        val kg = keyRgb.second / 255f
        val kb = keyRgb.third / 255f
        val maxDist = sqrt(3f)
        var i = 0
        while (i < src.size) {
            val r = (src[i].toInt() and 0xFF) / 255f
            val g = (src[i + 1].toInt() and 0xFF) / 255f
            val b = (src[i + 2].toInt() and 0xFF) / 255f
            val dist = sqrt((r - kr) * (r - kr) + (g - kg) * (g - kg) + (b - kb) * (b - kb)) / maxDist
            val alphaF = when {
                dist <= tolerance -> 0f
                dist >= tolerance + feather -> 1f
                else -> (dist - tolerance) / feather
            }
            val aByte = (alphaF * 255f).roundToInt().coerceIn(0, 255)
            if (aByte == 0) {
                out[i] = 0; out[i + 1] = 0; out[i + 2] = 0; out[i + 3] = 0
            } else if (alphaF < 1f) {
                // Unmix background color spill from semi-transparent edge: C_out = (C_obs - (1 - a) * K) / a
                val dr = ((r - (1f - alphaF) * kr) / alphaF).coerceIn(0f, 1f)
                val dg = ((g - (1f - alphaF) * kg) / alphaF).coerceIn(0f, 1f)
                val db = ((b - (1f - alphaF) * kb) / alphaF).coerceIn(0f, 1f)
                out[i] = (dr * 255f).roundToInt().coerceIn(0, 255).toByte()
                out[i + 1] = (dg * 255f).roundToInt().coerceIn(0, 255).toByte()
                out[i + 2] = (db * 255f).roundToInt().coerceIn(0, 255).toByte()
                out[i + 3] = aByte.toByte()
            } else {
                out[i] = src[i]; out[i + 1] = src[i + 1]; out[i + 2] = src[i + 2]; out[i + 3] = 0xFF.toByte()
            }
            i += 4
        }
        return LayerRaster(raster.width, raster.height, out)
    }

    /**
     * Translates [raster] by `(shiftX, shiftY)` pixels (positive shifts right/down),
     * filling vacated border pixels with `(0, 0, 0, 0)`.
     */
    fun shiftRaster(raster: LayerRaster, shiftX: Int, shiftY: Int): LayerRaster {
        if (shiftX == 0 && shiftY == 0) return zeroTransparentRgb(raster)
        val w = raster.width
        val h = raster.height
        val src = raster.rgba
        val out = ByteArray(w * h * 4)
        for (y in 0 until h) {
            val sy = y - shiftY
            if (sy < 0 || sy >= h) continue
            val dstRow = y * w
            val srcRow = sy * w
            for (x in 0 until w) {
                val sx = x - shiftX
                if (sx < 0 || sx >= w) continue
                val so = (srcRow + sx) * 4
                val doff = (dstRow + x) * 4
                out[doff] = src[so]
                out[doff + 1] = src[so + 1]
                out[doff + 2] = src[so + 2]
                out[doff + 3] = src[so + 3]
            }
        }
        return zeroTransparentRgb(LayerRaster(w, h, out))
    }

    /**
     * Estimates global translational alignment drift `(dxPx, dyPx)` of [candidate] relative to [source]
     * using Normalized Cross-Correlation (NCC) on downsampled edge+luminance thumbnails plus silhouette IoU.
     *
     * A positive `dxPx` means [candidate] is shifted to the RIGHT of [source], so correcting it requires
     * `shiftRaster(candidate, -dxPx.roundToInt(), -dyPx.roundToInt())`.
     */
    fun detectAlignmentDrift(
        source: LayerRaster,
        candidate: LayerRaster,
        maxThumbSide: Int = 128,
        maxSearchThumbPx: Int = 12,
        driftWarnThresholdPx: Float = 6f,
        minIoUThreshold: Float = 0.85f,
    ): AlignmentCheckResult {
        val longSide = maxOf(candidate.width, candidate.height).coerceAtLeast(1)
        val scaleToThumb = minOf(1.0, maxThumbSide.toDouble() / longSide.toDouble())
        val tw = (candidate.width * scaleToThumb).roundToInt().coerceAtLeast(8)
        val th = (candidate.height * scaleToThumb).roundToInt().coerceAtLeast(8)

        val srcThumb = downsampleGrayAndAlpha(source, tw, th)
        val dstThumb = downsampleGrayAndAlpha(candidate, tw, th)

        val srcFeature = computeCombinedEdgeFeature(srcThumb.first, srcThumb.second, tw, th)
        val dstFeature = computeCombinedEdgeFeature(dstThumb.first, dstThumb.second, tw, th)

        val searchRadiusX = minOf(maxSearchThumbPx, tw / 4).coerceAtLeast(1)
        val searchRadiusY = minOf(maxSearchThumbPx, th / 4).coerceAtLeast(1)

        val gridW = searchRadiusX * 2 + 1
        val gridH = searchRadiusY * 2 + 1
        val scores = FloatArray(gridW * gridH)

        var bestDx = 0
        var bestDy = 0
        var bestScore = Float.NEGATIVE_INFINITY

        for (dy in -searchRadiusY..searchRadiusY) {
            for (dx in -searchRadiusX..searchRadiusX) {
                val score = normalizedCrossCorrelation(srcFeature, dstFeature, tw, th, dx, dy)
                scores[(dy + searchRadiusY) * gridW + (dx + searchRadiusX)] = score
                if (score > bestScore) {
                    bestScore = score
                    bestDx = dx
                    bestDy = dy
                }
            }
        }

        // Parabolic sub-pixel refinement around the integer peak
        val subDx = refinePeak1D(
            scores,
            gridW,
            bestDx + searchRadiusX,
            bestDy + searchRadiusY,
            axisX = true,
            limit = gridW,
        )
        val subDy = refinePeak1D(
            scores,
            gridW,
            bestDx + searchRadiusX,
            bestDy + searchRadiusY,
            axisX = false,
            limit = gridH,
        )

        val dxPx = ((bestDx + subDx) * candidate.width.toDouble() / tw.toDouble()).toFloat()
        val dyPx = ((bestDy + subDy) * candidate.height.toDouble() / th.toDouble()).toFloat()
        val maxDriftPx = maxOf(abs(dxPx), abs(dyPx))
        val iou = computeSilhouetteIoU(srcThumb.second, dstThumb.second)
        val ncc = if (bestScore.isFinite()) bestScore.coerceIn(-1f, 1f) else 0f
        val warn = maxDriftPx > driftWarnThresholdPx || iou < minIoUThreshold

        return AlignmentCheckResult(
            dxPx = dxPx,
            dyPx = dyPx,
            maxDriftPx = maxDriftPx,
            silhouetteIoU = iou,
            nccScore = ncc,
            driftWarning = warn,
        )
    }

    /** Prepares [source] for a provider under [mode]. */
    fun prepareInput(
        source: LayerRaster,
        mode: AlphaHandlingMode,
        bleedRadius: Int = 12,
        checkpoint: () -> Unit = {},
    ): PreparedAlphaInput {
        val originalAlpha = extractAlphaChannel(source)
        return when (mode) {
            AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED, AlphaHandlingMode.MASK_REAPPLY -> {
                val opaqueRgb = extractOpaqueRgb(source, bleedRadius = bleedRadius, checkpoint = checkpoint)
                PreparedAlphaInput(opaqueRgb, originalAlpha, source.width, source.height, mode)
            }

            AlphaHandlingMode.NATIVE_RGBA -> {
                // Gentle alpha bleeding improves antialiasing on transparent fringes even for native-RGBA models.
                val bled = bleedAlpha(source, radius = minOf(bleedRadius, 8), checkpoint = checkpoint)
                PreparedAlphaInput(bled, originalAlpha, source.width, source.height, mode)
            }

            AlphaHandlingMode.CHROMA_KEY_DESPILL -> {
                val key = pickOptimalChromaKey(source)
                val composited = compositeOnChromaKey(source, key)
                PreparedAlphaInput(composited, originalAlpha, source.width, source.height, mode, chromaKey = key)
            }
        }
    }

    /**
     * Finalizes raw provider output into a Live2D-ready Straight RGBA8 [LayerRaster] of exact size
     * `targetWidth x targetHeight`, checking alignment drift and optionally correcting small shifts.
     */
    fun finalizeOutput(
        prepared: PreparedAlphaInput,
        sourceOriginal: LayerRaster,
        rawOutput: LayerRaster,
        targetWidth: Int,
        targetHeight: Int,
        autoCorrectSmallDrift: Boolean = true,
        maxAutoCorrectPx: Float = 6f,
        filter: AlphaResampleFilter = AlphaResampleFilter.LANCZOS3,
        checkpoint: () -> Unit = {},
    ): FinalizedAlphaOutput {
        val sized = if (rawOutput.width == targetWidth && rawOutput.height == targetHeight) {
            rawOutput
        } else {
            scaleRaster(rawOutput, targetWidth, targetHeight, filter, checkpoint)
        }

        val recombined = when (prepared.mode) {
            AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED, AlphaHandlingMode.MASK_REAPPLY -> {
                val scaledAlpha = scaleAlpha(
                    prepared.originalAlpha,
                    prepared.originalWidth,
                    prepared.originalHeight,
                    targetWidth,
                    targetHeight,
                    filter,
                    checkpoint,
                )
                mergeRgbAndAlpha(sized, scaledAlpha, targetWidth, targetHeight, zeroTransparent = true, filter = filter, checkpoint = checkpoint)
            }

            AlphaHandlingMode.NATIVE_RGBA -> zeroTransparentRgb(sized)

            AlphaHandlingMode.CHROMA_KEY_DESPILL -> {
                val key = prepared.chromaKey ?: Triple(255, 0, 255)
                despillChromaKey(sized, key)
            }
        }

        var current = recombined
        var alignment = detectAlignmentDrift(sourceOriginal, current)
        var shiftX = 0
        var shiftY = 0

        if (autoCorrectSmallDrift && alignment.maxDriftPx >= 0.75f && alignment.maxDriftPx <= maxAutoCorrectPx) {
            val corrX = -alignment.dxPx.roundToInt()
            val corrY = -alignment.dyPx.roundToInt()
            if (corrX != 0 || corrY != 0) {
                val shifted = shiftRaster(current, corrX, corrY)
                val recheck = detectAlignmentDrift(sourceOriginal, shifted)
                if (recheck.maxDriftPx < alignment.maxDriftPx && recheck.silhouetteIoU >= alignment.silhouetteIoU - 0.02f) {
                    current = shifted
                    alignment = recheck
                    shiftX = corrX
                    shiftY = corrY
                }
            }
        }

        val warnings = mutableListOf<String>()
        if (alignment.driftWarning) {
            warnings += AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT
        }
        return FinalizedAlphaOutput(
            raster = zeroTransparentRgb(current),
            alignment = alignment,
            warnings = warnings,
            autoCorrectedShiftX = shiftX,
            autoCorrectedShiftY = shiftY,
        )
    }

    private fun kernel(x: Double, filter: AlphaResampleFilter): Double {
        val ax = abs(x)
        return when (filter) {
            AlphaResampleFilter.LANCZOS3 -> {
                if (ax >= 3.0) 0.0
                else if (ax < 1e-8) 1.0
                else sinc(ax) * sinc(ax / 3.0)
            }

            AlphaResampleFilter.BICUBIC -> {
                // Catmull-Rom cubic (a = -0.5)
                when {
                    ax < 1.0 -> (1.5 * ax - 2.5) * ax * ax + 1.0
                    ax < 2.0 -> ((-0.5 * ax + 2.5) * ax - 4.0) * ax + 2.0
                    else -> 0.0
                }
            }
        }
    }

    private fun sinc(x: Double): Double {
        val px = PI * x
        return sin(px) / px
    }

    private fun downsampleGrayAndAlpha(raster: LayerRaster, tw: Int, th: Int): Pair<FloatArray, FloatArray> {
        val gray = FloatArray(tw * th)
        val alpha = FloatArray(tw * th)
        val sw = raster.width
        val sh = raster.height
        val src = raster.rgba
        val scaleX = sw.toDouble() / tw.toDouble()
        val scaleY = sh.toDouble() / th.toDouble()

        for (ty in 0 until th) {
            val y0 = floor(ty * scaleY).toInt().coerceIn(0, sh - 1)
            val y1 = ceil((ty + 1) * scaleY).toInt().coerceIn(y0 + 1, sh)
            for (tx in 0 until tw) {
                val x0 = floor(tx * scaleX).toInt().coerceIn(0, sw - 1)
                val x1 = ceil((tx + 1) * scaleX).toInt().coerceIn(x0 + 1, sw)
                var sumL = 0.0
                var sumA = 0.0
                var n = 0
                for (sy in y0 until y1) {
                    val row = sy * sw
                    for (sx in x0 until x1) {
                        val o = (row + sx) * 4
                        val a = (src[o + 3].toInt() and 0xFF) / 255.0
                        val lum = (0.299 * (src[o].toInt() and 0xFF) +
                            0.587 * (src[o + 1].toInt() and 0xFF) +
                            0.114 * (src[o + 2].toInt() and 0xFF)) / 255.0
                        sumL += lum * a
                        sumA += a
                        n++
                    }
                }
                val idx = ty * tw + tx
                gray[idx] = (sumL / n.coerceAtLeast(1)).toFloat()
                alpha[idx] = (sumA / n.coerceAtLeast(1)).toFloat()
            }
        }
        return gray to alpha
    }

    private fun computeCombinedEdgeFeature(gray: FloatArray, alpha: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val ym = (y - 1).coerceAtLeast(0) * w
            val y0 = y * w
            val yp = (y + 1).coerceAtMost(h - 1) * w
            for (x in 0 until w) {
                val xm = (x - 1).coerceAtLeast(0)
                val xp = (x + 1).coerceAtMost(w - 1)
                val gx = -gray[ym + xm] + gray[ym + xp] - 2f * gray[y0 + xm] + 2f * gray[y0 + xp] - gray[yp + xm] + gray[yp + xp]
                val gy = -gray[ym + xm] - 2f * gray[ym + x] - gray[ym + xp] + gray[yp + xm] + 2f * gray[yp + x] + gray[yp + xp]
                val agx = -alpha[ym + xm] + alpha[ym + xp] - 2f * alpha[y0 + xm] + 2f * alpha[y0 + xp] - alpha[yp + xm] + alpha[yp + xp]
                val agy = -alpha[ym + xm] - 2f * alpha[ym + x] - alpha[ym + xp] + alpha[yp + xm] + 2f * alpha[yp + x] + alpha[yp + xp]
                val edge = sqrt(gx * gx + gy * gy) + sqrt(agx * agx + agy * agy)
                out[y0 + x] = edge * 0.65f + gray[y0 + x] * 0.2f + alpha[y0 + x] * 0.15f
            }
        }
        return out
    }

    private fun normalizedCrossCorrelation(
        src: FloatArray,
        dst: FloatArray,
        w: Int,
        h: Int,
        dx: Int,
        dy: Int,
    ): Float {
        val xStart = maxOf(0, -dx)
        val xEnd = minOf(w, w - dx)
        val yStart = maxOf(0, -dy)
        val yEnd = minOf(h, h - dy)
        val count = (xEnd - xStart) * (yEnd - yStart)
        if (count <= 4) return -1f

        var sumA = 0.0
        var sumB = 0.0
        for (y in yStart until yEnd) {
            val sRow = y * w
            val dRow = (y + dy) * w
            for (x in xStart until xEnd) {
                sumA += src[sRow + x]
                sumB += dst[dRow + x + dx]
            }
        }
        val meanA = sumA / count
        val meanB = sumB / count

        var num = 0.0
        var denA = 0.0
        var denB = 0.0
        for (y in yStart until yEnd) {
            val sRow = y * w
            val dRow = (y + dy) * w
            for (x in xStart until xEnd) {
                val a = src[sRow + x] - meanA
                val b = dst[dRow + x + dx] - meanB
                num += a * b
                denA += a * a
                denB += b * b
            }
        }
        val denom = sqrt(denA * denB)
        return if (denom < 1e-9) 0f else (num / denom).toFloat()
    }

    private fun refinePeak1D(
        scores: FloatArray,
        gridW: Int,
        ix: Int,
        iy: Int,
        axisX: Boolean,
        limit: Int,
    ): Float {
        val pos = if (axisX) ix else iy
        if (pos <= 0 || pos >= limit - 1) return 0f
        val left = if (axisX) scores[iy * gridW + (ix - 1)] else scores[(iy - 1) * gridW + ix]
        val center = scores[iy * gridW + ix]
        val right = if (axisX) scores[iy * gridW + (ix + 1)] else scores[(iy + 1) * gridW + ix]
        val denom = left - 2f * center + right
        if (abs(denom) < 1e-6f) return 0f
        return ((0.5f * (left - right)) / denom).coerceIn(-0.5f, 0.5f)
    }

    private fun computeSilhouetteIoU(alphaA: FloatArray, alphaB: FloatArray, threshold: Float = 0.1f): Float {
        var inter = 0
        var union = 0
        for (i in alphaA.indices) {
            val a = alphaA[i] >= threshold
            val b = alphaB[i] >= threshold
            if (a && b) inter++
            if (a || b) union++
        }
        return if (union == 0) 1f else inter.toFloat() / union.toFloat()
    }
}
