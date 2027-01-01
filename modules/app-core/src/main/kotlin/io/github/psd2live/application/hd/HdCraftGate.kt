/** Quality gate inspecting raster structure and validating vector upscale fidelity. */
package io.github.psd2live.application

import io.github.psd2live.document.art.LayerRaster
import kotlin.math.*

object HdCraftGate {
    data class Inspection(val route: String, val peak: Int)
    data class Comparison(val reasons: List<String>, val metrics: Map<String, Double>) {
        val pass get() = reasons.isEmpty()
    }

    fun inspect(src: LayerRaster): Inspection = HdFusion.inspect(src)

    fun inspectStructure(src: LayerRaster): Inspection {
        val grid = HdMask(src.width, src.height)
        val a = IntArray(grid.size) { src.channel(it, 3) }
        val peak = a.maxOrNull() ?: 0
        if (peak == 0) return Inspection("empty", 0)
        val seedFloor = if (peak >= 24) 24 else ceil(.1 * peak).toInt()
        val raw = grid.islands(BooleanArray(grid.size) { a[it] > 0 })
        val seed = grid.islands(BooleanArray(grid.size) { a[it] >= seedFloor })
        val owner = seed.labels.copyOf()
        val rawSeed = IntArray(raw.areas.size)
        for (i in owner.indices) if (owner[i] > 0) rawSeed[raw.labels[i]] = owner[i]
        val nearestSeed = grid.nearest(BooleanArray(grid.size) { owner[it] > 0 })
        val peaks = IntArray(seed.areas.size)
        for (i in owner.indices) {
            if (owner[i] == 0 && a[i] > 0 && nearestSeed[i] >= 0) {
                val n = nearestSeed[i]
                owner[i] = if (raw.labels[n] == raw.labels[i]) owner[n] else rawSeed[raw.labels[i]]
            }
            if (owner[i] > 0) peaks[owner[i]] = max(peaks[owner[i]], a[i])
        }
        val outer = BooleanArray(grid.size) { owner[it] > 0 && a[it] >= .1 * peaks[owner[it]] }
        val core = BooleanArray(grid.size) { owner[it] > 0 && a[it] >= .9 * peaks[owner[it]] }
        val nearestCore = grid.nearest(core)
        val rim = grid.edge(outer)
        val widths = ArrayList<Double>()
        for (p in rim.indices) if (rim[p]) {
            val q = nearestCore[p]
            if (q >= 0 && owner[q] == owner[p]) widths += grid.distance(p, q)
            else {
                // Only the range through six pixels changes the route. Ignore neighbouring islands' cores.
                var distance = 8.0
                for (y in max(0, p / grid.w - 7)..min(grid.h - 1, p / grid.w + 7)) for (x in max(0, p % grid.w - 7)..min(grid.w - 1, p % grid.w + 7)) {
                    val j = y * grid.w + x
                    if (core[j] && owner[p] == owner[j]) distance = min(distance, grid.distance(p, j))
                }
                widths += distance
            }
        }
        widths.sort()
        fun quantile(f: Double): Double {
            val pos = widths.lastIndex * f
            val lo = floor(pos).toInt()
            val hi = ceil(pos).toInt()
            return widths[lo] + (widths[hi] - widths[lo]) * (pos - lo)
        }
        val p50 = quantile(.5)
        val p90 = quantile(.9)
        val partial = 1.0 - core.count { it }.toDouble() / outer.count { it }
        if (p50 >= 4.5 || p50 >= 3 && partial >= .15 || p90 >= 6 && partial >= .18) return Inspection("raster_soft_alpha", peak)
        val support = BooleanArray(grid.size) { a[it] >= peak * .1 }
        val components = grid.islands(support)
        val holes = grid.islands(BooleanArray(grid.size) { !support[it] }, diagonal = false)
        val hard = BooleanArray(grid.size) { a[it] >= peak * .9 }
        val edge = grid.edge(hard)
        var interior = 0
        var spikes = 0
        for (p in hard.indices) if (hard[p] && !edge[p]) {
            interior++
            if ((0..2).any { c -> abs(src.channel(p - 1, c) + src.channel(p + 1, c) + src.channel(p - grid.w, c) + src.channel(p + grid.w, c) - 4 * src.channel(p, c)) >= 48 }) spikes++
        }
        val route = when {
            interior >= 64 && spikes >= .16 * interior || holes.areas.indices.count { it > 0 && !holes.touches[it] && holes.areas[it] >= 4 } >= 24 ||
                components.count - components.specks >= 24 && components.share < .8 -> "raster_texture"
            p90 > 5 || p90 > 3 && partial > .12 || partial > .35 -> "review_mixed"
            else -> "vector_candidate"
        }
        return Inspection(route, peak)
    }

    private data class Domain(val iou: Double, val f1: Double, val offset: Double, val mass: Double, val excess: Double,
                              val core: BooleanArray, val ring: BooleanArray)
    private fun domain(grid: HdMask, a: IntArray, b: IntArray, level: Int): Domain {
        val inside = BooleanArray(grid.size) { a[it] >= level }; val shape = BooleanArray(grid.size) { b[it] >= level }
        val edge = grid.edge(inside)
        val other = grid.edge(shape)
        val srcNear = grid.nearest(edge)
        val dstNear = grid.nearest(other)
        val core = BooleanArray(grid.size)
        val ring = BooleanArray(grid.size)
        var precision = 0
        var recall = 0
        var excess = 0L
        var overlap = 0L
        var union = 0L
        var sumA = 0L
        var sumB = 0L
        var ax = 0.0
        var ay = 0.0
        var bx = 0.0
        var by = 0.0
        for (p in a.indices) {
            val d = grid.distance(p, srcNear[p])
            if (other[p] && d <= 1.5) precision++
            if (edge[p] && grid.distance(p, dstNear[p]) <= 1.5) recall++
            core[p] = inside[p] && d > 2
            ring[p] = d <= 2 && (a[p] > 0 || b[p] > 0)
            if (!inside[p] && d > 2) excess += max(0, b[p] - a[p])
            overlap += min(a[p], b[p])
            union += max(a[p], b[p])
            sumA += a[p]
            sumB += b[p]
            ax += a[p].toDouble() * (p % grid.w)
            ay += a[p].toDouble() * (p / grid.w)
            bx += b[p].toDouble() * (p % grid.w)
            by += b[p].toDouble() * (p / grid.w)
        }
        val prec = precision.toDouble() / max(1, other.count { it }); val rec = recall.toDouble() / max(1, edge.count { it })
        return Domain(overlap.toDouble() / max(1L, union), if (prec + rec == 0.0) 0.0 else 2 * prec * rec / (prec + rec),
            hypot(ax / max(1L, sumA) - bx / max(1L, sumB), ay / max(1L, sumA) - by / max(1L, sumB)), sumB.toDouble() / max(1L, sumA),
            excess.toDouble() / max(1L, sumA), core, ring)
    }

    fun compareVectorUpscale(src: LayerRaster, dst: LayerRaster, high: LayerRaster, matte: Int): Comparison {
        require(src.width == dst.width && src.height == dst.height && high.width == 4 * src.width && high.height == 4 * src.height)
        val grid = HdMask(src.width, src.height)
        val a = IntArray(grid.size) { src.channel(it, 3) }; val b = IntArray(grid.size) { dst.channel(it, 3) }
        val peak = a.max()
        val level = max(1, (peak + 1) / 2)
        if (peak == 0 || b.max() == 0) return Comparison(listOf("empty_support"), emptyMap())
        val d = domain(grid, a, b, level)
        val reasons = mutableListOf<String>()
        val metrics = linkedMapOf("soft_iou" to d.iou, "boundary_f1" to d.f1, "centroid_px" to d.offset, "alpha_mass_ratio" to d.mass, "excess_distant_alpha" to d.excess)
        if (d.iou < .90 || d.f1 < .92 || d.offset > 1.25 || d.excess > .008) reasons += "contour_changed"
        val (before, contour) = grid.shape(BooleanArray(grid.size) { a[it] >= .1 * peak })
        val predPeak = b.max()
        val (after, newContour) = grid.shape(BooleanArray(grid.size) { b[it] >= .1 * predPeak })
        if (after.specks - before.specks >= 8 || after.count - before.count >= 4 && before.share - after.share > .1) reasons += "new_fragments"
        if (newContour.roughness > 1.20 && newContour.roughness - contour.roughness > .10 ||
            newContour.turns > .12 && newContour.turns - contour.turns > .08) reasons += "new_jagged_contour"
        comparePigments(src, dst, grid, a, b, d, matte, peak, reasons, metrics)
        val coreDamage = "core_color_changed" in reasons
        val gradient = HdGradient.measure(src, dst, d.core, coreDamage)
        metrics["repeated_step_sites"] = gradient.repeated.toDouble()
        metrics["damaged_step_sites"] = gradient.corroborated.toDouble()
        metrics["wide_ramp_pairs"] = gradient.pairs.toDouble()
        if (gradient.erased) reasons += "gradient_erased"
        if (gradient.banded || (coreDamage && gradient.sparseSupport != null &&
                HdGradient.probe(src, high, d.core, gradient.sparseSupport, gradient.center))) reasons += "posterized_gradient"
        compareHighResolution(src, dst, high, grid, b, d, level, predPeak, reasons, metrics)
        return Comparison(reasons, metrics)
    }

    private fun comparePigments(src: LayerRaster, dst: LayerRaster, grid: HdMask, a: IntArray, b: IntArray,
                                d: Domain, matte: Int, peak: Int, reasons: MutableList<String>,
                                metrics: MutableMap<String, Double>) {
        val pigments = intArrayOf(matte shr 16, matte shr 8 and 255, matte and 255)
        val anchors = grid.nearest(BooleanArray(grid.size) { a[it] >= .9 * peak })
        var eligible = 0
        var hits = 0
        var core = 0
        var bad = 0
        var total = 0.0
        var whites = 0
        var kept = 0
        for (p in a.indices) {
            if (d.core[p]) {
                core++
                var error = 0.0
                for (c in 0..2) {
                    val delta = (dst.channel(p, c) * b[p] - src.channel(p, c) * a[p]) / 255.0
                    error = maxOf(error, abs(delta), abs(delta - (b[p] - a[p])))
                }
                total += error
                if (error > 24) bad++
                if (a[p] >= 224 && (0..2).all { src.channel(p, it) >= 245 }) {
                    whites++
                    if (b[p] >= 192 && (0..2).all { dst.channel(p, it) >= 235 }) kept++
                }
            }
            if (!d.ring[p] || a[p] !in 8..238 || b[p] < 12 || (b[p] > 246 && b[p] - a[p] < 24)) continue
            eligible++
            var dot = 0
            var length = 0
            for (c in 0..2) { val dir = pigments[c] - src.channel(p, c); dot += dir * (dst.channel(p, c) - src.channel(p, c)); length += dir * dir }
            val fraction = dot.toDouble() / max(1, length)
            if (fraction !in .20..1.08) continue
            val residual = (0..2).maxOf { c -> abs(dst.channel(p, c) - src.channel(p, c) - fraction * (pigments[c] - src.channel(p, c))) }
            val gain = (0..2).maxOf { c -> abs(src.channel(anchors[p], c) - pigments[c]) }-(0..2).maxOf { c -> abs(dst.channel(p, c) - pigments[c]) }
            val shift = (0..2).maxOf { c -> abs(dst.channel(p, c) - src.channel(p, c)) }*b[p] / 255.0
            if (residual <= 12 && gain >= 12 && shift >= 10) hits++
        }
        metrics["matte_eligible"] = eligible.toDouble()
        metrics["core_pixels"] = core.toDouble()
        metrics["white_core_pixels"] = whites.toDouble()
        metrics["matte_pixels"] = hits.toDouble()
        metrics["core_mean"] = total / max(1, core)
        metrics["core_bad_fraction"] = bad.toDouble() / max(1, core)
        if (hits >= max(4, ceil(.1 * eligible).toInt())) reasons += "matte_pull"
        if (core < 8) reasons += "insufficient_interior"
        else if (total / core > 12 || bad > .16 * core) reasons += "core_color_changed"
        if (whites > 0) metrics["white_core_recall"] = kept.toDouble() / whites
        if (whites >= max(6, ceil(.01 * core).toInt()) && kept < .9 * whites) reasons += "white_pigment_lost"
    }

    private fun compareHighResolution(src: LayerRaster, dst: LayerRaster, high: LayerRaster, grid: HdMask,
                                      b: IntArray, d: Domain, level: Int, predPeak: Int,
                                      reasons: MutableList<String>, metrics: MutableMap<String, Double>) {
        val down = IntArray(grid.size)
        val core = d.core.count { it }
        var highBad = 0
        val sums = IntArray(4)
        for (p in b.indices) {
            val x = (p % grid.w) * 4
            val y = (p / grid.w) * 4
            sums.fill(0)
            for (dy in 0..3) for (dx in 0..3) {
                val q = (y + dy) * high.width + x + dx
                val alpha = high.channel(q, 3)
                sums[3] += alpha
                for (c in 0..2) sums[c] += alpha * high.channel(q, c)
            }
            down[p] = round(sums[3] / 16.0).toInt()
            if (d.core[p] && (abs(down[p] - b[p]) > 32 || (0..2).any { c -> abs(sums[c] / 16.0 - b[p] * dst.channel(p, c)) > 32 * 255 })) highBad++
        }
        val cross = domain(grid, b, down, (predPeak + 1) / 2)
        metrics["cross_scale_boundary_f1"] = cross.f1
        metrics["cross_scale_centroid_px"] = cross.offset
        metrics["cross_scale_core_bad"] = highBad.toDouble() / max(1, core)
        if (cross.offset > 1 || cross.f1 < .90 || cross.mass !in .78..1.25 || core >= 8 && highBad > .12 * core) reasons += "inconsistent_high_resolution"
        val large = HdMask(high.width, high.height)
        val baseMask = HdGradient.bicubicAlpha(src, level)
        val highMask = BooleanArray(large.size) { high.channel(it, 3) >= level }
        val baseContour = large.shape(baseMask).second
        val hiContour = large.shape(highMask).second
        if (hiContour.roughness > 1.18 && hiContour.roughness - baseContour.roughness > .07 ||
            hiContour.turns > .12 && hiContour.turns - baseContour.turns > .08) reasons += "jagged_high_resolution"
    }
}
