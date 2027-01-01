/**
 * Hessian dark-valley material crease extraction and collinear chain bridging for StreamlineMesher.
 */
package io.github.psd2live.core.mesh

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Extracts true single-centerline material creases directly from the unified field via 2D Hessian
 * luminance-valley detection (zero double-wall echoes!). Boundary-parallel outer ink outlines
 * (whose entire span stays near the silhouette) are filtered out, while interior creases (finger
 * dividers, iris rings, plaid/cloth folds) are thinned and traced by the exact same `traceSkeletonChains`.
 */
internal fun extractMaterialCreases(
	field: UnifiedField,
	domain: List<List<Point>>,
	lBase: Double,
	unit: Double,
	sensitivity: Double = 1.0,
): List<SkeletonChain> {
	val gw = field.gw; val gh = field.gh
	val opaque = field.opaque; val dist = field.dist
	// Map luminance through Weber-law log perceptual response `ln(L + 0.10)` normalized to [0, 1]:
	// this simultaneously boosts real dark cloth pleats/folds on dark fabric (where linear ΔL is tiny
	// even though perceptual contrast ΔL/L is huge) AND suppresses faint light-grey shadows on white cloth!
	val logLo = ln(0.10)
	val logInvSpan = (1.0 / (ln(1.10) - logLo)).toFloat()
	val smoothL = FloatArray(gw * gh)
	for (i in smoothL.indices) {
		if (opaque[i]) {
			smoothL[i] = ((ln(field.creaseLuma[i].coerceIn(0f, 1f) + 0.10) - logLo) * logInvSpan).toFloat()
		}
	}
	// Scale-aware blur strictly inside opaque pixels: 2 passes at near-1:1 scale collapses 3-5px lines into a
	// single unimodal valley, while 1 pass on downsampled large grids keeps the same physical blur radius in
	// source pixels so thin 1-2px dark fabric pleats & hair partings stay crisp instead of smearing out!
	val creaseBlurPasses = if (field.scale < 0.72) 1 else 2
	boxBlurInside(smoothL, opaque, gw, gh, passes = creaseBlurPasses)
	// 1-pass blur preserves ~1.35x sharper Hessian curvature than 2-pass blur; scale thresholds identically
	// so faint light-grey stitching/shading stays rejected while crisp dark pleats & 1px hair partings survive!
	// Dividing thresholds by `sensitivity` (default 1.0) lets users dial crease detection smoothly from sparse to ultra-sensitive.
	val blurGain = if (creaseBlurPasses == 1) 1.35f else 1.0f
	val thrScale = blurGain / sensitivity.coerceIn(0.15, 2.5).toFloat()

	val valley = FloatArray(gw * gh)
	val minRimWorld = max(2.0 * unit, min(lBase * 0.22, field.maxDist * 0.10))
	var peakV = 0f
	val minEig1 = 0.0105f * thrScale
	for (y in 2 until gh - 2) {
		val row = y * gw
		for (x in 2 until gw - 2) {
			val i = row + x
			if (!opaque[i] || dist[i] < minRimWorld) continue
			// Require full 3x3 neighborhood inside opaque artwork so silhouette AA never creates false valleys.
			if (!opaque[i - 1] || !opaque[i + 1] || !opaque[i - gw] || !opaque[i + gw] ||
				!opaque[i - gw - 1] || !opaque[i - gw + 1] || !opaque[i + gw - 1] || !opaque[i + gw + 1]
			) continue
			val lxx = smoothL[i + 1] - 2f * smoothL[i] + smoothL[i - 1]
			val lyy = smoothL[i + gw] - 2f * smoothL[i] + smoothL[i - gw]
			val lxy = (smoothL[i + gw + 1] - smoothL[i + gw - 1] - smoothL[i - gw + 1] + smoothL[i - gw - 1]) * 0.25f
			val tr = lxx + lyy
			val hd = (lxx - lyy) * 0.5f
			val disc = sqrt(max(0f, hd * hd + lxy * lxy))
			val eig1 = tr * 0.5f + disc
			val eig2 = tr * 0.5f - disc
			// Dark ink line / crease valley (eig1 > 0, eig2 ~ 0) AND sharp dark corners/junctions
			// (eig1 > 0, eig2 > 0): allowing positive eig2 preserves exact 90-degree corners instead of chamfering them!
			// Thresholds are calibrated to the Weber-law log perceptual response `ln(L + 0.10)` normalized to [0, 1].
			if (eig1 > minEig1 && eig2 >= -eig1 * 0.62f) {
				val resp = eig1 + max(0f, eig2) * 0.35f - max(0f, -eig2) * 0.35f
				valley[i] = resp
				if (resp > peakV) peakV = resp
			}
		}
	}
	if (peakV < 0.017f * thrScale) return emptyList()

	// Hysteresis thresholding + homotopic thinning into clean 1px centerlines.
	// Cap the adaptive peak reference so one jet-black region never drowns out thin 1px dark-grey hair partings!
	val refPeak = min(peakV, 0.075f * thrScale)
	val hiThr = max(0.0185f * thrScale, refPeak * 0.28f)
	val loThr = max(0.009f * thrScale, refPeak * 0.135f)
	val mask = BooleanArray(gw * gh)
	val queue = IntArray(gw * gh)
	var head = 0; var tail = 0
	for (i in valley.indices) {
		if (valley[i] >= hiThr) {
			mask[i] = true
			queue[tail++] = i
		}
	}
	val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
	val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
	while (head < tail) {
		val u = queue[head++]
		val ux = u % gw; val uy = u / gw
		for (d in 0 until 8) {
			val nx = ux + dx[d]; val ny = uy + dy[d]
			if (nx in 1 until gw - 1 && ny in 1 until gh - 1) {
				val v = ny * gw + nx
				if (!mask[v] && valley[v] >= loThr) {
					mask[v] = true
					queue[tail++] = v
				}
			}
		}
	}

	thinSkeleton(mask, gw, gh, maxIters = 24)
	removeRedundantLCorners(mask, gw, gh)
	val rawChains = traceSkeletonChains(mask, field, lBase, isMedialSkeleton = false, valley = valley, weakCreaseFloor = hiThr * 0.90)
	if (rawChains.isEmpty()) return emptyList()

	// Reconnect collinear open crease chains split by a brief mid-stroke fade, specular crossing, or AA dip
	// (e.g. a continuous dark cloth pleat whose center dips momentarily below hysteresis loThr).
	val deepFloor = max(4.5 * unit, min(lBase * 0.42, field.maxDist * 0.20))
	val bridgedChains = bridgeCollinearCreaseChains(
		chains = rawChains,
		field = field,
		domain = domain,
		lBase = lBase,
		valley = valley,
		loThr = loThr,
		minRimWorld = minRimWorld,
		deepFloor = deepFloor,
	)

	// Filter out outer-silhouette ink echoes and weak floating interior shadow dust:
	// a real structural crease either reaches near the boundary, forms a closed loop, or is long & strong.
	val minLen = max(lBase * 1.15, field.maxDist * 0.34)
	data class Scored(val chain: SkeletonChain, val score: Double)
	val kept = ArrayList<Scored>()
	for (ch in bridgedChains) {
		val len = polylineLength(ch.points, ch.closed)
		val endD0 = if (ch.points.isNotEmpty()) field.sampleDist(ch.points.first().x, ch.points.first().y) else Double.POSITIVE_INFINITY
		val endD1 = if (ch.points.isNotEmpty()) field.sampleDist(ch.points.last().x, ch.points.last().y) else Double.POSITIVE_INFINITY
		val touchesBoundary = !ch.closed && min(endD0, endD1) < lBase * 1.05
		val isJunctionBranchToBoundary = !ch.closed && (ch.startPinned || ch.endPinned) && touchesBoundary
		val chainMinLen = if (isJunctionBranchToBoundary) lBase * 0.55 else minLen
		if (len < chainMinLen) continue
		var maxD = 0.0
		var avgV = 0.0
		var deepCnt = 0
		for (p in ch.points) {
			val d = field.sampleDist(p.x, p.y)
			if (d > maxD) maxD = d
			if (d >= deepFloor * 0.75) deepCnt++
			val gx = ((p.x - field.ox) * field.scale - 0.5).roundToInt().coerceIn(0, gw - 1)
			val gy = ((p.y - field.oy) * field.scale - 0.5).roundToInt().coerceIn(0, gh - 1)
			avgV += valley[gy * gw + gx]
		}
		// Reject boundary-parallel outer ink outlines!
		if (maxD < deepFloor) continue
		if (deepCnt * 4 < ch.points.size) continue
		avgV /= ch.points.size.coerceAtLeast(1)
		// Reject short, weak floating shadow fragments that neither close into a loop nor touch the boundary.
		if (!ch.closed && ch.points.size >= 2) {
			if (!touchesBoundary && len < lBase * 2.6 && avgV < hiThr * 1.45) continue
		}
		kept += Scored(ch, avgV * len)
	}
	kept.sortByDescending { it.score }
	return kept.map { it.chain }
}

/**
 * Greedily bridges pairs of open material crease chains whose facing endpoints are strongly collinear
 * across a short mid-stroke interruption (e.g. a soft fade, anti-aliasing dip, or highlight crossing
 * a straight cloth pleat). Lateral-offset and photometric/valley guards prevent parallel adjacent
 * creases from ever bridging sideways.
 */
private fun bridgeCollinearCreaseChains(
	chains: List<SkeletonChain>,
	field: UnifiedField,
	domain: List<List<Point>>,
	lBase: Double,
	valley: FloatArray,
	loThr: Float,
	minRimWorld: Double,
	deepFloor: Double,
): List<SkeletonChain> {
	if (chains.size < 2) return chains
	val gw = field.gw; val gh = field.gh
	val active = chains.toMutableList()
	val maxGap = max(lBase * 1.65, field.maxDist * 0.28)
	val minCandLen = lBase * 0.45
	val tanWin = max(4.0 / field.scale, lBase * 0.75)

	fun outwardUnitTangent(pts: List<Point>, atStart: Boolean): Point? {
		if (pts.size < 2) return null
		val tip = if (atStart) pts.first() else pts.last()
		var acc = 0.0
		var ref = if (atStart) pts[1] else pts[pts.lastIndex - 1]
		if (atStart) {
			for (k in 0 until pts.lastIndex) {
				acc += distance(pts[k], pts[k + 1])
				ref = pts[k + 1]
				if (acc >= tanWin) break
			}
		} else {
			for (k in pts.lastIndex downTo 1) {
				acc += distance(pts[k], pts[k - 1])
				ref = pts[k - 1]
				if (acc >= tanWin) break
			}
		}
		val dx = tip.x - ref.x
		val dy = tip.y - ref.y
		val len = hypot(dx, dy)
		return if (len > 1e-6) Point(dx / len, dy / len) else null
	}

	fun eligible(ch: SkeletonChain): Boolean {
		if (ch.closed || ch.points.size < 2) return false
		if (polylineLength(ch.points, closed = false) < minCandLen) return false
		var maxD = 0.0
		for (p in ch.points) {
			val d = field.sampleDist(p.x, p.y)
			if (d > maxD) maxD = d
		}
		return maxD >= deepFloor * 0.80
	}

	fun valleySupportAlong(pA: Point, pB: Point, ux: Double, uy: Double): Pair<Float, Double> {
		val d = distance(pA, pB)
		val steps = max(4, (d * field.scale).roundToInt().coerceAtMost(48))
		val nx = -uy; val ny = ux
		var sumV = 0f
		var posCount = 0
		for (s in 1 until steps) {
			val t = 0.15 + 0.70 * (s.toDouble() / steps)
			val wx = pA.x + (pB.x - pA.x) * t
			val wy = pA.y + (pB.y - pA.y) * t
			val gx0 = (wx - field.ox) * field.scale - 0.5
			val gy0 = (wy - field.oy) * field.scale - 0.5
			var best = 0f
			for (off in -2..2) {
				val gx = (gx0 + nx * off).roundToInt().coerceIn(0, gw - 1)
				val gy = (gy0 + ny * off).roundToInt().coerceIn(0, gh - 1)
				val v = valley[gy * gw + gx]
				if (v > best) best = v
			}
			sumV += best
			if (best >= loThr * 0.18f) posCount++
		}
		val count = (steps - 1).coerceAtLeast(1)
		return (sumV / count) to (posCount.toDouble() / count)
	}

	fun crossesAnotherChain(pA: Point, pB: Point, skipA: Int, skipB: Int): Boolean {
		val tol = 2.0 / field.scale
		for (idx in active.indices) {
			if (idx == skipA || idx == skipB) continue
			val pts = active[idx].points
			val segs = if (active[idx].closed) pts.size else pts.size - 1
			for (k in 0 until segs) {
				val q0 = pts[k]; val q1 = pts[(k + 1) % pts.size]
				if (distance(pA, q0) <= tol || distance(pA, q1) <= tol || distance(pB, q0) <= tol || distance(pB, q1) <= tol) continue
				if (segmentsProperlyIntersect(pA, pB, q0, q1)) return true
			}
		}
		return false
	}

	while (true) {
		var bestI = -1; var bestEndI = false
		var bestJ = -1; var bestEndJ = false
		var bestScore = Double.NEGATIVE_INFINITY

		for (i in active.indices) {
			val ci = active[i]
			if (!eligible(ci)) continue
			for (endI in 0..1) {
				val atStartI = endI == 0
				val pA = if (atStartI) ci.points.first() else ci.points.last()
				val dirA = outwardUnitTangent(ci.points, atStartI) ?: continue
				for (j in i + 1 until active.size) {
					val cj = active[j]
					if (!eligible(cj)) continue
					for (endJ in 0..1) {
						val atStartJ = endJ == 0
						val pB = if (atStartJ) cj.points.first() else cj.points.last()
						val dx = pB.x - pA.x; val dy = pB.y - pA.y
						val d = hypot(dx, dy)
						if (d <= 1e-3 || d > maxGap) continue
						val ux = dx / d; val uy = dy / d
						val cosA = dirA.x * ux + dirA.y * uy
						if (cosA < 0.86) continue
						val dirB = outwardUnitTangent(cj.points, atStartJ) ?: continue
						val cosB = dirB.x * (-ux) + dirB.y * (-uy)
						if (cosB < 0.86) continue
						val cosAB = dirA.x * (-dirB.x) + dirA.y * (-dirB.y)
						if (cosAB < 0.88) continue

						val perpA = abs(dx * (-dirA.y) + dy * dirA.x)
						val perpB = abs((-dx) * (-dirB.y) + (-dy) * dirB.x)
						val maxLateral = min(lBase * 0.42, d * 0.34)
						if (perpA > maxLateral || perpB > maxLateral) continue

						val mid = Point(0.5 * (pA.x + pB.x), 0.5 * (pA.y + pB.y))
						if (!inDomain(mid, domain) || field.sampleDist(mid.x, mid.y) < minRimWorld) continue
						if (segmentCrossesDomain(pA, pB, domain)) continue

						val (avgV, posFrac) = valleySupportAlong(pA, pB, ux, uy)
						val hasValleyEvidence = avgV >= loThr * 0.25f && posFrac >= 0.45
						val ultraCollinearShort = d <= lBase * 1.15 && cosA >= 0.94 && cosB >= 0.94 &&
							cosAB >= 0.94 && max(perpA, perpB) <= lBase * 0.22
						if (!hasValleyEvidence && !ultraCollinearShort) continue
						if (crossesAnotherChain(pA, pB, i, j)) continue

						val score = (cosA * cosB * cosAB) / (d / lBase + 0.35)
						if (score > bestScore + 1e-9) {
							bestScore = score
							bestI = i; bestEndI = atStartI
							bestJ = j; bestEndJ = atStartJ
						}
					}
				}
			}
		}
		if (bestI < 0) break

		val ci = active[bestI]
		val cj = active[bestJ]
		// Orient ci so the bridging end is at the back, and cj so its bridging end is at the front.
		val ptsI = if (bestEndI) ci.points.asReversed() else ci.points
		val pinStart = if (bestEndI) ci.endPinned else ci.startPinned
		val ptsJ = if (bestEndJ) cj.points else cj.points.asReversed()
		val pinEnd = if (bestEndJ) cj.endPinned else cj.startPinned

		val pA = ptsI.last(); val pB = ptsJ.first()
		val gap = distance(pA, pB)
		val bridgeSteps = (gap * field.scale * 0.5).roundToInt().coerceIn(1, 24)
		val merged = ArrayList<Point>(ptsI.size + ptsJ.size + bridgeSteps)
		merged.addAll(ptsI)
		for (s in 1 until bridgeSteps) {
			val t = s.toDouble() / bridgeSteps
			merged += Point(pA.x + (pB.x - pA.x) * t, pA.y + (pB.y - pA.y) * t)
		}
		merged.addAll(ptsJ)

		active[bestI] = SkeletonChain(merged, closed = false, startPinned = pinStart, endPinned = pinEnd)
		active.removeAt(bestJ)
	}
	return active
}
