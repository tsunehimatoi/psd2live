/** Selects and renders HD reconstruction recipes combining SVG coverage with source paint. */
package io.github.psd2live.application

import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import kotlin.math.*

/** Reconstruction stays inside this original layer. The SVG supplies its continuous coverage. */
object HdFusion {
    const val PURE = "pure_vector"
    const val AUTHORED_EYE = "iris_detail_vector"
    fun isVector(track: String) = track == PURE || track == AUTHORED_EYE
    const val HYBRID = "vector_guided_hybrid"
    const val SOFT = "vector_guided_soft_ink"
    const val EYE = "iris_detail"
    fun density(place: LayerCanvasRect): Float {
        val side = max(place.width, place.height)
        return if (side < 96) (240f / side).coerceIn(4f, 8f) else 4f
    }

    /** Keep the source alpha geometry; remove only unsupported, near-transparent isolated dust. */
    fun clean(src: LayerRaster): LayerRaster {
        val w = src.width
        val mask = HdMask(w, src.height)
        val alpha = IntArray(mask.size) { src.channel(it, 3) }
        val peak = alpha.max()
        if (peak == 0) return src
        val floor = if (peak < 180) ceil(.7 * peak).toInt() else 180
        val near = mask.nearest(BooleanArray(mask.size) { alpha[it] >= floor })
        val out = src.rgba.copyOf()
        for (p in alpha.indices) {
            val a = alpha[p]
            if (a == 0 || a >= floor) continue
            val x = p % w
            val y = p / w
            if (a < 8 && (max(0, y-1)..min(src.height-1, y+1)).all { yy ->
                (max(0, x-1)..min(w-1, x+1)).all { xx -> alpha[yy*w+xx] < 8 }
            }) {
                out.fill(0, p*4, p*4+4)
            } else {
                val anchor = near[p]*4
                src.rgba.copyInto(out, p*4, anchor, anchor+3)
            }
        }
        return LayerRaster(w, src.height, out)
    }

    /** Only an extended falloff with no substantial dense paint is a purely translucent effect. */
    fun inspect(src: LayerRaster): HdCraftGate.Inspection {
        val legacy = HdCraftGate.inspectStructure(src)
        if (legacy.route == "empty") return legacy
        if (legacy.route == "raster_soft_alpha") {
            var dense = 0
            var visible = 0
            for (p in 0 until src.width*src.height) {
                val a = src.channel(p, 3)
                if (a >= 235) dense++
                if (a >= max(8, legacy.peak / 10)) visible++
            }
            if (dense < max(4, ceil(.025 * visible).toInt())) return legacy
        }
        return HdCraftGate.Inspection("vector_candidate", legacy.peak)
    }

    data class Selection(val track: String?, val reasons: List<String>)
    fun select(src: LayerRaster, test: HdCraftGate.Comparison, tag: SemanticTag?, filtered: Boolean, refinement: String? = null): Selection {
        val m = test.metrics
        val iou = m["soft_iou"] ?: 0.0
        val problems = test.reasons.toSet()
        if (refinement in setOf("silhouette","soft_silhouette")) return if (iou >= .85 && "new_fragments" !in problems)
            Selection(if (refinement == "soft_silhouette") SOFT else HYBRID, emptyList()) else Selection(null,listOf("unsupported_refined_contour"))
        if (problems.any { it in setOf("new_fragments", "inconsistent_high_resolution", "jagged_high_resolution", "new_jagged_contour") })
            return Selection(null, listOf("unstable_contour"))
        val fine = max(src.width,src.height) < 96
        val ink = tag in setOf(SemanticTag.EYEBROW, SemanticTag.EYELASH, SemanticTag.MOUTH, SemanticTag.NOSE, SemanticTag.EARWEAR)
        val boundary = m["boundary_f1"] ?: 0.0
        val offset = m["centroid_px"] ?: Double.MAX_VALUE
        val mass = m["alpha_mass_ratio"] ?: 0.0
        val spill = m["excess_distant_alpha"] ?: 1.0
        // Two antialiased rows can be the entire width of an ink stroke at native scale.
        // Test the traced edge location, mass and distant coverage on those fine details.
        val inkFits = fine && ink && iou >= .48 && boundary >= .78 && offset <= max(1.5,.085*max(src.width,src.height)) &&
            mass in .60..1.75 && spill <= .12
        val eyeFits = fine && tag == SemanticTag.IRIDES && iou >= .78 && boundary >= .92 && offset <= 1.25 && mass in .80..1.22
        if (tag == SemanticTag.IRIDES && (eyeFits || iou >= .85)) return Selection(if (refinement == "iris") AUTHORED_EYE else EYE, emptyList())
        val narrowRegisteredInk = fine && ink && min(src.width,src.height)<=10 && iou>=.4 && boundary>=.90 &&
            offset<=1.0 && mass in .5..1.5 && spill<=.015
        if (refinement == "ink" && (inkFits || narrowRegisteredInk || iou >= .85) && "new_fragments" !in problems) return Selection(PURE,emptyList())
        if (iou < .85) {
            val paintSafe = problems.none { it in setOf("matte_pull", "posterized_gradient", "white_pigment_lost") }
            return if (inkFits && paintSafe) Selection(PURE, emptyList()) else Selection(null, listOf("contour_iou_below_0.85"))
        }
        val shaded = tag in setOf(SemanticTag.FACE, SemanticTag.BACK_HAIR, SemanticTag.FRONT_HAIR,
            SemanticTag.EARS, SemanticTag.TOPWEAR, SemanticTag.BOTTOMWEAR, SemanticTag.LEGWEAR, SemanticTag.TAIL)
        val useSourceShading = filtered || problems.any { it in setOf("matte_pull","posterized_gradient","gradient_erased","white_pigment_lost") } ||
            shaded && ((m["wide_ramp_pairs"] ?: 0.0) >= 12 || (m["core_bad_fraction"] ?: 0.0) > .22)
        val softInk = useSourceShading && tag in setOf(SemanticTag.FRONT_HAIR, SemanticTag.BACK_HAIR, SemanticTag.FACE, SemanticTag.HEADWEAR)
        return Selection(if (softInk) SOFT else if (useSourceShading) HYBRID else PURE, emptyList())
    }

    fun render(track: String, src: LayerRaster, vector: LayerRaster): LayerRaster {
        if (isVector(track)) return vector
        if (track == EYE) return HdIris.paint(src,vector)
        require(track == HYBRID || track == SOFT) { "Unknown HD recipe: " + track }
        val cleaned = clean(src)
        val n = src.width * src.height
        val mask = HdMask(src.width, src.height)
        val nearest = mask.nearest(BooleanArray(n) { cleaned.channel(it,3) > 0 })
        val color = IntArray(n) { i ->
            val p = if (cleaned.channel(i,3)>0) i else nearest[i]
            if (p < 0) 0 else (cleaned.channel(p,0) shl 16) or (cleaned.channel(p,1) shl 8) or cleaned.channel(p,2)
        }
        // A bilateral pass suppresses native chroma noise without averaging across an ink edge.
        val spatial = intArrayOf(1,2,1)
        val range = DoubleArray(256) { exp(-it*it/(2.0*14*14)) }
        val smooth = IntArray(n)
        for (i in color.indices) {
            val center = color[i]
            val x = i % src.width
            val y = i / src.width
            var total = 0.0
            var r = 0.0
            var g = 0.0
            var b = 0.0
            for (dy in -1..1) for (dx in -1..1) {
                val xx = (x+dx).coerceIn(0,src.width-1)
                val yy = (y+dy).coerceIn(0,src.height-1)
                val sample = color[yy*src.width+xx]
                val red = sample ushr 16
                val green = sample ushr 8 and 255
                val blue = sample and 255
                val delta = maxOf(abs(red-(center ushr 16)), abs(green-(center ushr 8 and 255)), abs(blue-(center and 255)))
                val weight = range[delta]*spatial[dx+1]*spatial[dy+1]
                total += weight
                r += red*weight
                g += green*weight
                b += blue*weight
            }
            smooth[i] = ((r/total).roundToInt() shl 16) or ((g/total).roundToInt() shl 8) or (b/total).roundToInt()
        }
        val sourceAlpha = IntArray(n) { cleaned.channel(it,3) }
        val envelope = IntArray(n)
        val rimPaint = IntArray(n)
        for (p in 0 until n) {
            val x = p % src.width
            val y = p / src.width
            var low = 255
            var high = 0
            var weight = 0.0
            var red = 0.0
            var green = 0.0
            var blue = 0.0
            for (dy in -3..3) for (dx in -3..3) {
                val xx = x + dx
                val yy = y + dy
                val inside = xx in 0 until src.width && yy in 0 until src.height
                val j = if (inside) yy*src.width+xx else p
                val alpha = if (inside) sourceAlpha[j] else 0
                if (abs(dx)+abs(dy) <= 1) {
                    low = min(low, alpha)
                    high = max(high, alpha)
                }
                if (!inside || alpha < 24) continue
                val edge = 1.0 - abs(alpha-160)/160.0
                val w = edge.pow(5) / (1 + dx*dx+dy*dy)
                weight += w
                red += src.channel(j,0)*w
                green += src.channel(j,1)*w
                blue += src.channel(j,2)*w
            }
            envelope[p] = (low shl 16) or (high shl 8) or sourceAlpha[p]
            rimPaint[p] = if (weight < .06) smooth[p] else
                ((red/weight).roundToInt() shl 16) or ((green/weight).roundToInt() shl 8) or (blue/weight).roundToInt()
        }
        // Interpolate associated colour for thin, partly translucent brushwork so a fringe
        // cannot acquire the dark RGB of a remote nearest opaque sample.
        val associated = if (track == SOFT) HdBicubic.resize(IntArray(n) { i ->
            val alpha = src.channel(i,3)
            fun channel(c: Int) = (src.channel(i,c)*alpha+127)/255
            (alpha shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
        },src.width,src.height,vector.width,vector.height) else null
        val fill = HdBicubic.resize(smooth,src.width,src.height,vector.width,vector.height)
        val rim = HdBicubic.resize(rimPaint,src.width,src.height,vector.width,vector.height)
        val limits = HdBicubic.resize(envelope,src.width,src.height,vector.width,vector.height)
        val stepX = max(1,(vector.width.toDouble()/src.width).roundToInt())
        val stepY = max(1,(vector.height.toDouble()/src.height).roundToInt())
        val out = vector.rgba.copyOf()
        for (i in fill.indices) {
            val c = fill[i]
            val bounds = limits[i]
            val floor = bounds ushr 16 and 255
            val ceiling = max(floor, bounds ushr 8 and 255)
            val guide = vector.channel(i,3)
            val sourceCoverage = bounds and 255
            val alpha = if (associated == null) guide.coerceIn(floor,ceiling) else {
                // The model may introduce an interior cut through semitransparent hair. A
                // disagreement this large keeps the source antialiasing in that short segment.
                val blend = .72 / (1.0 + (abs(guide-sourceCoverage)/54.0).pow(2))
                (sourceCoverage+(guide-sourceCoverage)*blend).roundToInt().coerceIn(floor,ceiling)
            }
            out[i*4+3] = alpha.toByte()
            if (alpha == 0) continue
            val y = i / vector.width
            val x = i % vector.width
            fun sample(dx: Int, dy: Int): Int {
                val xx = x + dx
                val yy = y + dy
                return if (xx in 0 until vector.width && yy in 0 until vector.height)
                    vector.channel(yy*vector.width+xx,3) else 0
            }
            val around = (sample(-stepX,0)+sample(stepX,0)+sample(0,-stepY)+sample(0,stepY))/1020.0
            val edgeWeight = ((1.0-around)*2.2).coerceIn(0.0,1.0)
            for (k in 0..2) {
                val shift = 16-8*k
                val original = c ushr shift and 255
                val edge = rim[i] ushr shift and 255
                val paint = if (associated == null) original + (edge-original)*edgeWeight else {
                    val pixel=associated[i]
                    val coverage=pixel ushr 24
                    val artist=if (coverage < 12) original.toDouble() else
                        ((pixel ushr shift and 255)*255.0/coverage).coerceIn(0.0,255.0)
                    val support=(coverage/72.0).coerceIn(0.0,1.0)
                    original + (artist-original)*support
                }
                out[4*i+k] = paint.roundToInt().toByte()
            }
        }
        return LayerRaster(vector.width, vector.height, out)
    }
}
