/** Computes alpha Hessian groove and Oklab color ridge fields and extracts pruned skeleton chains for PSLG meshing. */
package io.github.psd2live.core.mesh

import io.github.psd2live.core.MeshWrap
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Stage 2 scalar fields: alpha Hessian grooves and Oklab colour ridges, computed in the tight solid ROI. */
object PslgFields {
	private const val MAX_FIELD_SIDE = 512.0
	private const val MIN_DOWNSAMPLED_ROI = 160.0
	private const val EXP_LUT_MAX = 12.0
	private const val EXP_LUT_SIZE = 512

	private val SRGB_TO_LINEAR = FloatArray(256) { i ->
		val c = i / 255.0
		(if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)).toFloat()
	}

	private val EXP_NEG_LUT = FloatArray(EXP_LUT_SIZE + 1) { i ->
		exp(-EXP_LUT_MAX * i / EXP_LUT_SIZE).toFloat()
	}

	private fun fastExpNeg(x: Double): Double {
		if (x <= 0.0) return 1.0
		if (x >= EXP_LUT_MAX) return 0.0
		val scaled = x * (EXP_LUT_SIZE / EXP_LUT_MAX)
		val idx = scaled.toInt()
		val frac = scaled - idx
		return EXP_NEG_LUT[idx] + (EXP_NEG_LUT[idx + 1] - EXP_NEG_LUT[idx]) * frac
	}

	class Field(
		val kind: PslgStrokeKind,
		val values: FloatArray,
		val solid: BooleanArray,
		val width: Int,
		val height: Int,
		val originX: Double,
		val originY: Double,
		val step: Double,
		val meanOverDomain: Double,
		val peakValue: Double,
	) {
		fun toPoint(pixelId: Int): Point {
			val fx = pixelId % width
			val fy = pixelId / width
			return Point(originX + (fx + 0.5) * step, originY + (fy + 0.5) * step)
		}
	}

	class Result(val groove: Field?, val color: Field?)

	fun compute(extraction: PslgExtraction, params: PslgParameters): Result {
		val roiW = extraction.roiW
		val roiH = extraction.roiH
		val roiSolid = extraction.solidDomain
		var solidMinX = roiW; var solidMaxX = -1; var solidMinY = roiH; var solidMaxY = -1
		for (y in 0 until roiH) {
			val row = y * roiW
			for (x in 0 until roiW) {
				if (roiSolid[row + x]) {
					if (x < solidMinX) solidMinX = x
					if (x > solidMaxX) solidMaxX = x
					if (y < solidMinY) solidMinY = y
					if (y > solidMaxY) solidMaxY = y
				}
			}
		}
		if (solidMaxX < solidMinX) return Result(null, null)

		val solidSpanW = solidMaxX - solidMinX + 1
		val solidSpanH = solidMaxY - solidMinY + 1
		// Adaptive downsampling keeps Stage 2 O(1) bounded at high resolutions while preserving fine small parts.
		val step = max(1, floor(min(extraction.scale / MAX_FIELD_SIDE, min(solidSpanW, solidSpanH) / MIN_DOWNSAMPLED_ROI)).toInt())
		val pad = max(4, ceil(max(params.grooveSigma, params.bilateralSpatial) * extraction.scale * 2.2).toInt())
		val subMinX = max(0, solidMinX - pad)
		val subMinY = max(0, solidMinY - pad)
		val subMaxX = min(roiW - 1, solidMaxX + pad)
		val subMaxY = min(roiH - 1, solidMaxY + pad)
		val subW = subMaxX - subMinX + 1
		val subH = subMaxY - subMinY + 1

		val fw = max(1, (subW + step - 1) / step)
		val fh = max(1, (subH + step - 1) / step)
		val fn = fw * fh
		val originX = (extraction.roiX + subMinX).toDouble()
		val originY = (extraction.roiY + subMinY).toDouble()
		val scaleF = extraction.scale / step

		val alphaF = DoubleArray(fn)
		val solidF = BooleanArray(fn)
		val linR = FloatArray(fn)
		val linG = FloatArray(fn)
		val linB = FloatArray(fn)
		val fullW = extraction.width
		val rgba = extraction.rgba
		val roiAlpha8 = extraction.alpha8
		val alphaLut = PslgExtraction.ALPHA_LUT

		if (step == 1) {
			for (fy in 0 until fh) {
				val ry = subMinY + fy
				val gy = extraction.roiY + ry
				val fRow = fy * fw
				val rRow = ry * roiW
				val gRow = gy * fullW
				for (fx in 0 until fw) {
					val rx = subMinX + fx
					val gx = extraction.roiX + rx
					val fi = fRow + fx
					val ri = rRow + rx
					val gi = (gRow + gx) * 4
					alphaF[fi] = alphaLut[roiAlpha8[ri].toInt() and 0xff]
					solidF[fi] = roiSolid[ri]
					linR[fi] = SRGB_TO_LINEAR[rgba[gi].toInt() and 0xff]
					linG[fi] = SRGB_TO_LINEAR[rgba[gi + 1].toInt() and 0xff]
					linB[fi] = SRGB_TO_LINEAR[rgba[gi + 2].toInt() and 0xff]
				}
			}
		} else {
			for (fy in 0 until fh) {
				val y0 = subMinY + fy * step
				val y1 = min(subMaxY + 1, y0 + step)
				val fRow = fy * fw
				for (fx in 0 until fw) {
					val x0 = subMinX + fx * step
					val x1 = min(subMaxX + 1, x0 + step)
					var sumA = 0.0; var sumR = 0.0; var sumG = 0.0; var sumB = 0.0
					var weightSum = 0.0; var count = 0; var solidCount = 0
					for (ry in y0 until y1) {
						val rRow = ry * roiW
						val gRow = (extraction.roiY + ry) * fullW
						for (rx in x0 until x1) {
							val ri = rRow + rx
							val a = alphaLut[roiAlpha8[ri].toInt() and 0xff]
							sumA += a
							count++
							if (roiSolid[ri]) solidCount++
							if (a > 1e-6) {
								val gi = (gRow + extraction.roiX + rx) * 4
								sumR += SRGB_TO_LINEAR[rgba[gi].toInt() and 0xff] * a
								sumG += SRGB_TO_LINEAR[rgba[gi + 1].toInt() and 0xff] * a
								sumB += SRGB_TO_LINEAR[rgba[gi + 2].toInt() and 0xff] * a
								weightSum += a
							}
						}
					}
					val fi = fRow + fx
					alphaF[fi] = if (count > 0) sumA / count else 0.0
					solidF[fi] = solidCount * 2 >= count && solidCount > 0
					if (weightSum > 1e-6) {
						val inv = (1.0 / weightSum).toFloat()
						linR[fi] = (sumR * inv).toFloat()
						linG[fi] = (sumG * inv).toFloat()
						linB[fi] = (sumB * inv).toFloat()
					}
				}
			}
		}

		var boxMinX = fw; var boxMaxX = -1; var boxMinY = fh; var boxMaxY = -1
		for (y in 0 until fh) {
			val row = y * fw
			for (x in 0 until fw) {
				if (solidF[row + x]) {
					if (x < boxMinX) boxMinX = x
					if (x > boxMaxX) boxMaxX = x
					if (y < boxMinY) boxMinY = y
					if (y > boxMaxY) boxMaxY = y
				}
			}
		}
		if (boxMaxX < boxMinX) return Result(null, null)

		val outside = BooleanArray(fn) { !solidF[it] }
		val dist2 = MeshWrap.squaredDistance(fw, fh, outside)
		val depth = FloatArray(fn) { sqrt(dist2[it].toDouble()).toFloat() }

		// ---- Channel A: Alpha Hessian grooves --------------------------------------------------
		val sigmaG = max(0.7, params.grooveSigma * scaleF)
		val smoothAlpha = gaussian(alphaF, fw, fh, sigmaG)
		val groove = FloatArray(fn)
		val grooveDepthGuard = max(1.5, 1.35 * sigmaG)
		val sampleStep = max(1.0, sigmaG * 1.2)
		for (y in max(1, boxMinY)..min(fh - 2, boxMaxY)) {
			val row = y * fw
			for (x in max(1, boxMinX)..min(fw - 2, boxMaxX)) {
				val i = row + x
				if (!solidF[i]) continue
				val a = alphaF[i]
				if (a <= 0.05 || a >= 0.92) continue
				if (depth[i] < grooveDepthGuard) continue
				val hxx = smoothAlpha[i + 1] - 2.0 * smoothAlpha[i] + smoothAlpha[i - 1]
				val hyy = smoothAlpha[i + fw] - 2.0 * smoothAlpha[i] + smoothAlpha[i - fw]
				val hxy = (smoothAlpha[i + fw + 1] - smoothAlpha[i + fw - 1] -
					smoothAlpha[i - fw + 1] + smoothAlpha[i - fw - 1]) * 0.25
				val trace = hxx + hyy
				val halfDiff = (hxx - hyy) * 0.5
				val disc = sqrt(max(0.0, halfDiff * halfDiff + hxy * hxy))
				val eigA = trace * 0.5 + disc
				val eigB = trace * 0.5 - disc
				// Order by magnitude |l1| >= |l2| per spec Section 4.1.1; a valley requires l1 > 0.
				val l1: Double; val l2: Double
				if (abs(eigA) >= abs(eigB)) { l1 = eigA; l2 = eigB } else { l1 = eigB; l2 = eigA }
				if (l1 <= 0.0) continue
				val vx: Double; val vy: Double
				if (abs(hxy) > 1e-12) { vx = l1 - hyy; vy = hxy } else if (hxx >= hyy) { vx = 1.0; vy = 0.0 } else { vx = 0.0; vy = 1.0 }
				val vlen = hypot(vx, vy).coerceAtLeast(1e-12)
				val ndx = vx / vlen * sampleStep; val ndy = vy / vlen * sampleStep
				val center = smoothAlpha[i]
				val plus = bilinear(smoothAlpha, fw, fh, x + ndx, y + ndy)
				val minus = bilinear(smoothAlpha, fw, fh, x - ndx, y - ndy)
				if (!(center <= plus && center <= minus && center < max(plus, minus))) continue
				val denom = 2.0 * (0.5 * l1 + 1e-12) * (0.5 * l1 + 1e-12)
				val response = l1 * exp(-(l2 * l2) / denom)
				if (response.isFinite()) groove[i] = response.toFloat()
			}
		}
		val grooveField = fieldOrNull(PslgStrokeKind.AlphaGroove, groove, solidF, fw, fh, originX, originY, step.toDouble(), minPeak = 1e-4)

		// ---- Channel B: Oklab bilateral colour ridges ------------------------------------------
		val colour = colorField(
			linR, linG, linB, alphaF, solidF, depth, fw, fh,
			boxMinX, boxMaxX, boxMinY, boxMaxY, originX, originY, step.toDouble(), scaleF,
			extraction.fgAreaPixels, params,
		)
		return Result(grooveField, colour)
	}

	private fun fieldOrNull(
		kind: PslgStrokeKind,
		values: FloatArray,
		solid: BooleanArray,
		w: Int,
		h: Int,
		originX: Double,
		originY: Double,
		step: Double,
		minPeak: Double,
	): Field? {
		var sum = 0.0; var count = 0; var maxV = 0.0
		for (i in values.indices) {
			if (!solid[i]) continue
			val v = values[i].toDouble()
			sum += v; count++
			if (v > maxV) maxV = v
		}
		if (count == 0 || maxV < minPeak) return null
		return Field(kind, values, solid, w, h, originX, originY, step, sum / count, maxV)
	}

	private fun colorField(
		linR: FloatArray,
		linG: FloatArray,
		linB: FloatArray,
		alpha: DoubleArray,
		solid: BooleanArray,
		depth: FloatArray,
		w: Int,
		h: Int,
		minX: Int,
		maxX: Int,
		minY: Int,
		maxY: Int,
		originX: Double,
		originY: Double,
		step: Double,
		scaleF: Double,
		fgAreaPixels: Double,
		params: PslgParameters,
	): Field? {
		val n = w * h
		val sigmaS = max(0.7, params.bilateralSpatial * scaleF)
		val sigmaR = params.bilateralRange
		val radius = min(16, max(1, ceil(2.0 * sigmaS).toInt()))
		val hx0 = max(0, minX - 1 - radius); val hx1 = min(w - 1, maxX + 1 + radius)
		val hy0 = max(0, minY - 1 - radius); val hy1 = min(h - 1, maxY + 1 + radius)

		// Foreground colour extrapolation via bounded-distance BFS (prevents feather black-edge bleed).
		val r = linR.copyOf(); val g = linG.copyOf(); val b = linB.copyOf()
		val dist = IntArray(n) { -1 }
		val queue = IntArray(n)
		var head = 0; var tail = 0
		for (y in hy0..hy1) {
			val row = y * w
			for (x in hx0..hx1) {
				val i = row + x
				if (alpha[i] >= 0.35) {
					dist[i] = 0
					queue[tail++] = i
				}
			}
		}
		if (tail == 0) return null
		val maxBfsDist = radius + 4
		while (head < tail) {
			val i = queue[head++]
			val d = dist[i]
			if (d >= maxBfsDist) continue
			val nd = d + 1
			val x = i % w; val y = i / w
			val cr = r[i]; val cg = g[i]; val cb = b[i]
			if (x > hx0 && dist[i - 1] < 0) { dist[i - 1] = nd; r[i - 1] = cr; g[i - 1] = cg; b[i - 1] = cb; queue[tail++] = i - 1 }
			if (x < hx1 && dist[i + 1] < 0) { dist[i + 1] = nd; r[i + 1] = cr; g[i + 1] = cg; b[i + 1] = cb; queue[tail++] = i + 1 }
			if (y > hy0 && dist[i - w] < 0) { dist[i - w] = nd; r[i - w] = cr; g[i - w] = cg; b[i - w] = cb; queue[tail++] = i - w }
			if (y < hy1 && dist[i + w] < 0) { dist[i + w] = nd; r[i + w] = cr; g[i + w] = cg; b[i + w] = cb; queue[tail++] = i + w }
		}

		// Linear sRGB -> Oklab only inside the padded ROI.
		val lPlane = FloatArray(n); val aPlane = FloatArray(n); val bPlane = FloatArray(n)
		for (y in hy0..hy1) {
			val row = y * w
			for (x in hx0..hx1) {
				val i = row + x
				val rv = r[i].toDouble(); val gv = g[i].toDouble(); val bv = b[i].toDouble()
				val l = 0.4122214708 * rv + 0.5363325363 * gv + 0.0514459929 * bv
				val m = 0.2119034982 * rv + 0.6806995451 * gv + 0.1073969566 * bv
				val s = 0.0883024619 * rv + 0.2817188376 * gv + 0.6299787005 * bv
				val l_ = cbrt(l); val m_ = cbrt(m); val s_ = cbrt(s)
				lPlane[i] = (0.2104542553 * l_ + 0.7936177850 * m_ - 0.0040720468 * s_).toFloat()
				aPlane[i] = (1.9779984951 * l_ - 2.4285922050 * m_ + 0.4505937099 * s_).toFloat()
				bPlane[i] = (0.0259040371 * l_ + 0.7827717662 * m_ - 0.8086757660 * s_).toFloat()
			}
		}

		// Fast separable joint bilateral filter in Oklab.
		val spatial = DoubleArray(radius * 2 + 1) { k ->
			val d = (k - radius).toDouble()
			exp(-(d * d) / (2.0 * sigmaS * sigmaS))
		}
		val invRange2 = 1.0 / (2.0 * sigmaR * sigmaR)
		val lr = FloatArray(n); val ar = FloatArray(n); val br = FloatArray(n)
		val vy0 = max(0, minY - 1); val vy1 = min(h - 1, maxY + 1)
		val vx0 = max(0, minX - 1); val vx1 = min(w - 1, maxX + 1)
		for (y in hy0..hy1) {
			val row = y * w
			for (x in vx0..vx1) {
				val i = row + x
				val cl = lPlane[i].toDouble(); val ca = aPlane[i].toDouble(); val cb = bPlane[i].toDouble()
				var wl = 0.0; var sl = 0.0; var sa = 0.0; var sb = 0.0
				val x0 = max(hx0, x - radius); val x1 = min(hx1, x + radius)
				for (xx in x0..x1) {
					val j = row + xx
					val jl = lPlane[j].toDouble(); val ja = aPlane[j].toDouble(); val jb = bPlane[j].toDouble()
					val dl = jl - cl; val da = ja - ca; val db = jb - cb
					val wgt = spatial[xx - x + radius] * fastExpNeg((dl * dl + da * da + db * db) * invRange2)
					wl += wgt; sl += wgt * jl; sa += wgt * ja; sb += wgt * jb
				}
				val inv = if (wl > 1e-12) 1.0 / wl else 0.0
				lr[i] = (sl * inv).toFloat(); ar[i] = (sa * inv).toFloat(); br[i] = (sb * inv).toFloat()
			}
		}
		val lf = FloatArray(n); val af = FloatArray(n); val bf = FloatArray(n)
		for (y in vy0..vy1) {
			val row = y * w
			for (x in vx0..vx1) {
				val i = row + x
				val cl = lr[i].toDouble(); val ca = ar[i].toDouble(); val cb = br[i].toDouble()
				var wl = 0.0; var sl = 0.0; var sa = 0.0; var sb = 0.0
				val y0 = max(hy0, y - radius); val y1 = min(hy1, y + radius)
				for (yy in y0..y1) {
					val j = yy * w + x
					val jl = lr[j].toDouble(); val ja = ar[j].toDouble(); val jb = br[j].toDouble()
					val dl = jl - cl; val da = ja - ca; val db = jb - cb
					val wgt = spatial[yy - y + radius] * fastExpNeg((dl * dl + da * da + db * db) * invRange2)
					wl += wgt; sl += wgt * jl; sa += wgt * ja; sb += wgt * jb
				}
				val inv = if (wl > 1e-12) 1.0 / wl else 0.0
				lf[i] = (sl * inv).toFloat(); af[i] = (sa * inv).toFloat(); bf[i] = (sb * inv).toFloat()
			}
		}

		// 3-channel Sobel gradient norm; suppress outer anime lineart wall echoes via dimensionless rim guard.
		val response = FloatArray(n)
		val wL = params.lightnessWeight
		val lengthScaleF = sqrt(fgAreaPixels) / step
		val rimGuard = max(2.5, 0.038 * lengthScaleF)
		for (y in max(1, minY)..min(h - 2, maxY)) {
			val row = y * w
			for (x in max(1, minX)..min(w - 2, maxX)) {
				val i = row + x
				if (!solid[i] || depth[i] < rimGuard) continue
				val iA = i - w - 1; val iB = i - w; val iC = i - w + 1
				val iD = i - 1; val iF = i + 1
				val iG = i + w - 1; val iH = i + w; val iI = i + w + 1
				val glx = ((lf[iC] + 2f * lf[iF] + lf[iI]) - (lf[iA] + 2f * lf[iD] + lf[iG])) * 0.125
				val gly = ((lf[iG] + 2f * lf[iH] + lf[iI]) - (lf[iA] + 2f * lf[iB] + lf[iC])) * 0.125
				val gax = ((af[iC] + 2f * af[iF] + af[iI]) - (af[iA] + 2f * af[iD] + af[iG])) * 0.125
				val gay = ((af[iG] + 2f * af[iH] + af[iI]) - (af[iA] + 2f * af[iB] + af[iC])) * 0.125
				val gbx = ((bf[iC] + 2f * bf[iF] + bf[iI]) - (bf[iA] + 2f * bf[iD] + bf[iG])) * 0.125
				val gby = ((bf[iG] + 2f * bf[iH] + bf[iI]) - (bf[iA] + 2f * bf[iB] + bf[iC])) * 0.125
				val value = sqrt(wL * (glx * glx + gly * gly) + (gax * gax + gay * gay) + (gbx * gbx + gby * gby))
				if (value.isFinite()) response[i] = value.toFloat()
			}
		}
		return fieldOrNull(PslgStrokeKind.ColorRidge, response, solid, w, h, originX, originY, step, minPeak = params.colorNoiseFloor)
	}

	private fun bilinear(values: DoubleArray, w: Int, h: Int, x: Double, y: Double): Double {
		val xf = x.coerceIn(0.0, w - 1.0); val yf = y.coerceIn(0.0, h - 1.0)
		val x0 = xf.toInt(); val y0 = yf.toInt()
		val x1 = min(w - 1, x0 + 1); val y1 = min(h - 1, y0 + 1)
		val fx = xf - x0; val fy = yf - y0
		val a = values[y0 * w + x0]; val b = values[y0 * w + x1]
		val c = values[y1 * w + x0]; val d = values[y1 * w + x1]
		return (a * (1.0 - fx) + b * fx) * (1.0 - fy) + (c * (1.0 - fx) + d * fx) * fy
	}

	fun gaussian(source: DoubleArray, w: Int, h: Int, sigma: Double): DoubleArray {
		if (sigma <= 1e-6) return source.copyOf()
		val radius = max(1, ceil(3.0 * sigma).toInt())
		val kernel = DoubleArray(radius * 2 + 1)
		var sum = 0.0
		for (k in -radius..radius) {
			val v = exp(-(k * k) / (2.0 * sigma * sigma))
			kernel[k + radius] = v; sum += v
		}
		for (k in kernel.indices) kernel[k] /= sum
		val temp = DoubleArray(source.size)
		for (y in 0 until h) {
			val row = y * w
			for (x in 0 until w) {
				var acc = 0.0
				for (k in -radius..radius) {
					val xx = (x + k).coerceIn(0, w - 1)
					acc += source[row + xx] * kernel[k + radius]
				}
				temp[row + x] = acc
			}
		}
		val out = DoubleArray(source.size)
		for (y in 0 until h) {
			val row = y * w
			for (x in 0 until w) {
				var acc = 0.0
				for (k in -radius..radius) {
					val yy = (y + k).coerceIn(0, h - 1)
					acc += temp[yy * w + x] * kernel[k + radius]
				}
				out[row + x] = acc
			}
		}
		return out
	}
}

/**
 * Hessian-ridge NMS, Zhang-Suen thinning, m-adjacent skeleton graph extraction,
 * and iterative persistence-based leaf-branch pruning with chain merging (Spec Section 4.2).
 */
object PslgSkeleton {
	class Chain(val points: List<Point>, val energy: Double, val closed: Boolean)

	private class RawEdge(
		var pixels: ArrayList<Int>,
		var startNode: Int,
		var endNode: Int,
		var rawEnergy: Double,
		var length: Double,
		val closed: Boolean,
		var alive: Boolean = true,
	)

	fun extractChains(
		field: PslgFields.Field,
		fgAreaPixels: Double,
		params: PslgParameters,
	): List<Chain> {
		val w = field.width; val h = field.height
		val values = field.values; val solid = field.solid
		if (field.peakValue <= 1e-12 || field.meanOverDomain <= 1e-12) return emptyList()

		val floor = if (field.kind == PslgStrokeKind.ColorRidge) {
			max(max(field.meanOverDomain * 0.30, field.peakValue * 0.10), params.colorRidgeFloor)
		} else {
			max(field.meanOverDomain * 0.20, field.peakValue * 0.08)
		}

		val candidates = BooleanArray(w * h)
		var anyCandidate = false
		for (y in 1 until h - 1) {
			val row = y * w
			for (x in 1 until w - 1) {
				val i = row + x
				if (!solid[i]) continue
				val value = values[i].toDouble()
				if (value <= floor) continue
				val fxx = values[i + 1] - 2.0 * value + values[i - 1]
				val fyy = values[i + w] - 2.0 * value + values[i - w]
				val fxy = (values[i + w + 1] - values[i + w - 1] - values[i - w + 1] + values[i - w - 1]) * 0.25
				val trace = fxx + fyy
				val halfDiff = (fxx - fyy) * 0.5
				val disc = sqrt(max(0.0, halfDiff * halfDiff + fxy * fxy))
				val l2 = trace * 0.5 - disc
				if (l2 >= -1e-12) continue
				val vx: Double; val vy: Double
				if (abs(fxy) > 1e-12) { vx = fxy; vy = l2 - fxx } else if (fxx <= fyy) { vx = 1.0; vy = 0.0 } else { vx = 0.0; vy = 1.0 }
				val norm = hypot(vx, vy).coerceAtLeast(1e-12)
				val dx = vx / norm; val dy = vy / norm
				val plus = sample(values, w, h, x + dx * 0.65, y + dy * 0.65)
				val minus = sample(values, w, h, x - dx * 0.65, y - dy * 0.65)
				if (value >= plus && value >= minus && (value > plus || value > minus)) {
					candidates[i] = true
					anyCandidate = true
				}
			}
		}
		if (!anyCandidate) return emptyList()
		thin(candidates, w, h)

		// Build m-adjacent skeleton graph, then iteratively prune low-energy leaf spurs and merge degree-2 junctions.
		val edges = buildGraph(candidates, values, w, h)
		if (edges.isEmpty()) return emptyList()

		val lengthScaleF = (sqrt(fgAreaPixels) / field.step).coerceAtLeast(1e-9)
		val normF = if (field.kind == PslgStrokeKind.ColorRidge) {
			max(max(field.meanOverDomain, field.peakValue * 0.06), params.colorNormFloor)
		} else {
			max(field.meanOverDomain, field.peakValue * 0.04)
		}
		val denom = normF * lengthScaleF
		val minLengthF = (if (field.kind == PslgStrokeKind.ColorRidge) 0.10 else 0.06) * lengthScaleF

		val incident = HashMap<Int, ArrayList<Int>>()
		for ((eid, edge) in edges.withIndex()) {
			if (edge.closed) continue
			incident.getOrPut(edge.startNode) { ArrayList(3) } += eid
			if (edge.endNode != edge.startNode) {
				incident.getOrPut(edge.endNode) { ArrayList(3) } += eid
			}
		}

		fun degreeOf(node: Int): Int {
			val list = incident[node] ?: return 0
			var deg = 0
			for (eid in list) {
				val e = edges[eid]
				if (!e.alive) continue
				if (e.startNode == node) deg++
				if (e.endNode == node) deg++
			}
			return deg
		}

		fun mergeAtNode(node: Int) {
			val list = incident[node] ?: return
			var first = -1; var second = -1
			for (eid in list) {
				if (!edges[eid].alive) continue
				if (first < 0) first = eid else if (second < 0) second = eid else return
			}
			if (first < 0 || second < 0 || first == second) return
			val e1 = edges[first]; val e2 = edges[second]
			if (e1.startNode == e1.endNode || e2.startNode == e2.endNode) return
			// Orient e1 so it ends at node, and e2 so it starts at node.
			val p1 = if (e1.endNode == node) e1.pixels else ArrayList(e1.pixels.asReversed())
			val p2 = if (e2.startNode == node) e2.pixels else ArrayList(e2.pixels.asReversed())
			val newStart = if (e1.endNode == node) e1.startNode else e1.endNode
			val newEnd = if (e2.startNode == node) e2.endNode else e2.startNode
			val mergedPixels = ArrayList<Int>(p1.size + p2.size - 1)
			mergedPixels.addAll(p1)
			for (k in 1 until p2.size) mergedPixels += p2[k]
			val mergedClosed = newStart == newEnd && mergedPixels.size >= 4
			if (mergedClosed) mergedPixels.removeAt(mergedPixels.lastIndex)
			e1.alive = false; e2.alive = false
			val mergedId = edges.size
			edges += RawEdge(
				pixels = mergedPixels,
				startNode = newStart,
				endNode = newEnd,
				rawEnergy = e1.rawEnergy + e2.rawEnergy,
				length = e1.length + e2.length,
				closed = mergedClosed,
			)
			if (!mergedClosed) {
				incident.getOrPut(newStart) { ArrayList(3) } += mergedId
				if (newEnd != newStart) incident.getOrPut(newEnd) { ArrayList(3) } += mergedId
			}
		}

		var changed = true
		while (changed) {
			changed = false
			var eid = 0
			while (eid < edges.size) {
				val edge = edges[eid++]
				if (!edge.alive || edge.closed) continue
				val dStart = degreeOf(edge.startNode)
				val dEnd = degreeOf(edge.endNode)
				if (dStart > 1 && dEnd > 1) continue
				val energy = edge.rawEnergy / denom
				if (energy < params.strokeThreshold || edge.length < minLengthF) {
					edge.alive = false
					changed = true
					if (degreeOf(edge.startNode) == 2) mergeAtNode(edge.startNode)
					if (edge.endNode != edge.startNode && degreeOf(edge.endNode) == 2) mergeAtNode(edge.endNode)
				}
			}
		}

		val result = ArrayList<Chain>()
		for (edge in edges) {
			if (!edge.alive) continue
			val energy = edge.rawEnergy / denom
			if (energy < params.strokeThreshold || edge.length < minLengthF) continue
			if (edge.closed && edge.pixels.size < 3) continue
			if (!edge.closed && edge.pixels.size < 2) continue
			result += Chain(edge.pixels.map { field.toPoint(it) }, energy, edge.closed)
		}
		return result
	}

	private fun sample(values: FloatArray, w: Int, h: Int, x: Double, y: Double): Double {
		val x0 = x.toInt().coerceIn(0, w - 1); val y0 = y.toInt().coerceIn(0, h - 1)
		val x1 = (x0 + 1).coerceAtMost(w - 1); val y1 = (y0 + 1).coerceAtMost(h - 1)
		val fx = (x - x0).coerceIn(0.0, 1.0); val fy = (y - y0).coerceIn(0.0, 1.0)
		val a = values[y0 * w + x0].toDouble(); val b = values[y0 * w + x1].toDouble()
		val c = values[y1 * w + x0].toDouble(); val d = values[y1 * w + x1].toDouble()
		return (a * (1.0 - fx) + b * fx) * (1.0 - fy) + (c * (1.0 - fx) + d * fx) * fy
	}

	private fun thin(set: BooleanArray, w: Int, h: Int) {
		var minX = w; var maxX = -1; var minY = h; var maxY = -1
		for (y in 0 until h) {
			val row = y * w
			for (x in 0 until w) if (set[row + x]) {
				if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y
			}
		}
		if (maxX < minX) return
		minX = max(1, minX); maxX = min(w - 2, maxX); minY = max(1, minY); maxY = min(h - 2, maxY)
		val p = BooleanArray(8)
		val remove = ArrayList<Int>()
		var changed = true
		while (changed) {
			changed = false
			for (pass in 0..1) {
				remove.clear()
				for (y in minY..maxY) {
					val row = y * w
					for (x in minX..maxX) {
						val i = row + x
						if (!set[i]) continue
						p[0] = set[i - w]; p[1] = set[i - w + 1]; p[2] = set[i + 1]; p[3] = set[i + w + 1]
						p[4] = set[i + w]; p[5] = set[i + w - 1]; p[6] = set[i - 1]; p[7] = set[i - w - 1]
						var count = 0
						for (k in 0 until 8) if (p[k]) count++
						if (count < 2 || count > 6) continue
						var transitions = 0
						for (k in 0 until 8) if (!p[k] && p[(k + 1) and 7]) transitions++
						if (transitions != 1) continue
						if (pass == 0 && (p[0] && p[2] && p[4] || p[2] && p[4] && p[6])) continue
						if (pass == 1 && (p[0] && p[2] && p[6] || p[0] && p[4] && p[6])) continue
						remove += i
					}
				}
				if (remove.isNotEmpty()) {
					changed = true
					for (i in remove) set[i] = false
				}
			}
		}
	}

	private fun buildGraph(set: BooleanArray, values: FloatArray, w: Int, h: Int): ArrayList<RawEdge> {
		fun on(x: Int, y: Int) = x in 0 until w && y in 0 until h && set[y * w + x]
		val dx = intArrayOf(1, 1, 0, -1, -1, -1, 0, 1)
		val dy = intArrayOf(0, 1, 1, 1, 0, -1, -1, -1)
		fun neighbours(i: Int): IntArray {
			val x = i % w; val y = i / w
			val buf = IntArray(8)
			var count = 0
			for (k in 0 until 8) {
				val ox = dx[k]; val oy = dy[k]
				if (!on(x + ox, y + oy)) continue
				if (ox != 0 && oy != 0 && (on(x + ox, y) || on(x, y + oy))) continue
				buf[count++] = (y + oy) * w + (x + ox)
			}
			return buf.copyOf(count)
		}
		val pixels = ArrayList<Int>()
		for (i in set.indices) if (set[i]) pixels += i
		if (pixels.isEmpty()) return ArrayList()

		val adj = HashMap<Int, IntArray>(pixels.size * 2)
		for (i in pixels) adj[i] = neighbours(i)

		val visited = HashSet<Long>(pixels.size * 2)
		fun link(a: Int, b: Int): Long = if (a < b) (a.toLong() shl 32) or (b.toLong() and 0xffffffffL) else (b.toLong() shl 32) or (a.toLong() and 0xffffffffL)

		fun edgeMetrics(run: List<Int>, closed: Boolean): Pair<Double, Double> {
			var energy = 0.0; var len = 0.0
			val limit = if (closed) run.size else run.size - 1
			for (k in 0 until limit) {
				val a = run[k]; val b = run[(k + 1) % run.size]
				val segLen = hypot((b % w - a % w).toDouble(), (b / w - a / w).toDouble())
				len += segLen
				energy += segLen * (values[a] + values[b]) * 0.5
			}
			return energy to len
		}

		val edges = ArrayList<RawEdge>()
		for (node in pixels) {
			val nbrs = adj.getValue(node)
			if (nbrs.size == 2) continue
			for (next in nbrs) {
				if (!visited.add(link(node, next))) continue
				val run = ArrayList<Int>()
				run += node; run += next
				var previous = node; var current = next
				while (adj.getValue(current).size == 2) {
					var step = -1
					for (cand in adj.getValue(current)) {
						if (cand != previous && link(current, cand) !in visited) { step = cand; break }
					}
					if (step < 0) break
					visited += link(current, step)
					previous = current; current = step; run += current
				}
				if (run.size >= 2) {
					val (e, l) = edgeMetrics(run, false)
					edges += RawEdge(run, node, current, e, l, false)
				}
			}
		}
		// Pure degree-2 closed cycles -> MaterialPatch candidates.
		for (start in pixels) {
			val nbrs = adj.getValue(start)
			if (nbrs.size != 2) continue
			if (nbrs.any { link(start, it) in visited }) continue
			val run = ArrayList<Int>()
			run += start
			var previous = -1; var current = start
			while (true) {
				var step = -1
				for (cand in adj.getValue(current)) {
					if (cand != previous && link(current, cand) !in visited) { step = cand; break }
				}
				if (step < 0) break
				visited += link(current, step)
				if (step == start) break
				previous = current; current = step; run += current
			}
			if (run.size >= 3) {
				val (e, l) = edgeMetrics(run, true)
				edges += RawEdge(run, start, start, e, l, true)
			}
		}
		return edges
	}
}
