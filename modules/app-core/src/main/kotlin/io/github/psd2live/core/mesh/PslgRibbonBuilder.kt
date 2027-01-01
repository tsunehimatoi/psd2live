/** Medial-axis transform (MAT) structured ribbon mesher for slender strips and bottleneck hinges. */
package io.github.psd2live.core.mesh

import io.github.psd2live.core.MeshWrap
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Medial-Axis Transform (MAT) structured ribbon mesher (Features #5 Paired Strip & #8 Bottleneck Hinges).
 *
 * Detects single-component slender/curved strips (eyelashes, eyebrows, lips, slim hair locks, arms/sleeves,
 * ribbons) purely from dimensionless geometry and builds regular paired 3-row or 4/5-row cross-sectional strips
 * with automatic hinge-ring clustering at width bottlenecks (elbows, wrists, waists).
 */
object PslgRibbonBuilder {
	private const val MAX_GRID_SIDE = 224.0
	private const val MIN_SLENDERNESS = 2.35
	private const val MIN_SPINE_COVERAGE = 0.80

	class RibbonResult(
		val points: List<Point>,
		val triangles: List<Triangle>,
		val boundaryLoop: IntArray,
		val boundaryPoints: List<Point>,
	)

	fun tryBuild(
		outerLoop: List<Point>,
		otherDomains: List<List<List<Point>>>,
		spacing: Double,
		interiorSpacing: Double,
		outerMargin: Double,
		unit: Double,
	): RibbonResult? {
		if (outerLoop.size < 4) return null
		var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
		var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
		for (p in outerLoop) {
			if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
			if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
		}
		val spanW = maxX - minX; val spanH = maxY - minY
		val maxSpan = max(spanW, spanH)
		if (maxSpan < 8.0 * unit) return null

		// Quick PCA elongation pre-check: compact shapes (circles, squares, triangles) are never ribbons.
		var pcx = 0.0; var pcy = 0.0
		for (p in outerLoop) { pcx += p.x; pcy += p.y }
		pcx /= outerLoop.size; pcy /= outerLoop.size
		var sxx = 0.0; var sxy = 0.0; var syy = 0.0
		for (p in outerLoop) {
			val dx = p.x - pcx; val dy = p.y - pcy
			sxx += dx * dx; sxy += dx * dy; syy += dy * dy
		}
		val pTrace = sxx + syy
		val pDisc = sqrt(max(0.0, ((sxx - syy) * 0.5).let { it * it } + sxy * sxy))
		val pcaAspect = sqrt(max(1e-9, pTrace * 0.5 + pDisc) / max(1e-9, pTrace * 0.5 - pDisc))
		if (pcaAspect < 2.0) return null

		// 1) Rasterize outerLoop on a fast bounded grid and compute exact Euclidean Distance Transform (EDT).
		val field = computeDistanceField(
			domain = listOf(outerLoop),
			minX = minX, maxX = maxX, minY = minY, maxY = maxY,
			maxGridSide = MAX_GRID_SIDE, pad = 3, minSide = 8,
		)
		val gw = field.gw; val gh = field.gh
		val gridScale = field.gridScale; val ox = field.ox; val oy = field.oy
		val inside = field.inside; val dist = field.dist; val maxR = field.maxR
		if (field.insideCount < 16 || maxR < 1.8f) return null

		// 2) Extract Medial Axis ridge pixels & thin to a 1-pixel skeleton.
		val ridge = extractThinnedRidge(inside, dist, gw, gh, max(1.0f, maxR * 0.16f)) ?: return null

		// 3) Longest geodesic path in the thinned MAT skeleton (2-pass BFS diameter on largest component).
		val spinePixels = longestSkeletonPath(ridge, gw, gh)
		if (spinePixels.size < 4) return null

		val rawSpine = spinePixels.map { id ->
			Point(ox + (id % gw + 0.5) / gridScale, oy + (id / gw + 0.5) / gridScale)
		}
		val rawLen = arcLength(rawSpine)
		if (rawLen < 6.0 * unit) return null

		// Check spine coverage of the interior mask (rejects branched T/star shapes cleanly).
		val maxHalfWidthPx = maxR / gridScale
		val spineResampledCheck = resampleOpen(rawSpine, max(2.0, rawLen / 48.0))
		var covered = 0
		val coverLimit = (maxHalfWidthPx * 1.45).let { it * it }
		for (y in 0 until gh) {
			val row = y * gw
			val py = oy + (y + 0.5) / gridScale
			for (x in 0 until gw) {
				if (!inside[row + x]) continue
				val px = ox + (x + 0.5) / gridScale
				val p = Point(px, py)
				var bestD2 = Double.POSITIVE_INFINITY
				for (k in 0 until spineResampledCheck.size - 1) {
					val d2 = distanceSquaredToSegment(p, spineResampledCheck[k], spineResampledCheck[k + 1])
					if (d2 < bestD2) bestD2 = d2
				}
				if (bestD2 <= coverLimit) covered++
			}
		}
		if (covered.toDouble() / field.insideCount < MIN_SPINE_COVERAGE) return null

		// Smooth centerline and extend to exact outerLoop tips along end tangents.
		val loopIndex = SegmentIndex(listOf(outerLoop), max(4.0 * unit, maxHalfWidthPx))
		var denseSpine = smoothOpen(resampleOpen(rawSpine, max(1.5, rawLen / 64.0)), passes = 4)
		if (denseSpine.size < 4) return null

		fun rayToTip(origin: Point, toward: Point): Point {
			val dx = origin.x - toward.x; val dy = origin.y - toward.y
			val len = hypot(dx, dy).coerceAtLeast(1e-9)
			val ux = dx / len; val uy = dy / len
			val hit = loopIndex.rayDistance(origin, ux, uy, maxHalfWidthPx * 3.0)
			val reach = if (hit.isFinite()) hit else maxHalfWidthPx
			return Point(origin.x + ux * reach, origin.y + uy * reach)
		}
		val startTipRaw = rayToTip(denseSpine.first(), denseSpine[min(3, denseSpine.lastIndex)])
		val endTipRaw = rayToTip(denseSpine.last(), denseSpine[max(0, denseSpine.lastIndex - 3)])
		val fullSpine = smoothOpen(
			resampleOpen(listOf(startTipRaw) + denseSpine + listOf(endTipRaw), max(1.5, rawLen / 80.0)),
			passes = 3,
		)
		val fullLen = arcLength(fullSpine)
		if (fullLen < 8.0 * unit) return null

		// 4) Measure exact left & right half-widths along fullSpine via normal raycasts to outerLoop.
		val m = fullSpine.size
		val cumArc = DoubleArray(m)
		for (i in 1 until m) cumArc[i] = cumArc[i - 1] + distance(fullSpine[i - 1], fullSpine[i])
		val tx = DoubleArray(m); val ty = DoubleArray(m)
		for (i in 0 until m) {
			val a = fullSpine[max(0, i - 1)]; val b = fullSpine[min(m - 1, i + 1)]
			val len = hypot(b.x - a.x, b.y - a.y).coerceAtLeast(1e-9)
			tx[i] = (b.x - a.x) / len; ty[i] = (b.y - a.y) / len
		}
		val wL = DoubleArray(m)
		val wR = DoubleArray(m)
		val rayLimit = maxHalfWidthPx * 2.5
		for (i in 0 until m) {
			val p = fullSpine[i]
			val nx = -ty[i]; val ny = tx[i]
			val dL = loopIndex.rayDistance(p, nx, ny, rayLimit)
			val dR = loopIndex.rayDistance(p, -nx, -ny, rayLimit)
			wL[i] = if (dL.isFinite()) dL else 0.0
			wR[i] = if (dR.isFinite()) dR else 0.0
		}
		// Compute median total width over middle 60% of the spine for slenderness check.
		val midWidths = ArrayList<Double>()
		for (i in (m * 2 / 10)..(m * 8 / 10)) {
			val w = wL[i] + wR[i]
			if (w > 1e-3) midWidths += w
		}
		if (midWidths.size < 3) return null
		midWidths.sort()
		val medianW = midWidths[midWidths.size / 2]
		if (medianW <= 1e-3 || fullLen / medianW < MIN_SLENDERNESS) return null

		// Check width uniformity / sanity: allow gradual tapers (e.g. broomsticks / wedge lashes) while rejecting side lobes.
		val maxW = midWidths.last()
		if (maxW > medianW * 3.4) return null

		// Smooth half-widths slightly while never shrinking below raw width (zero-clipping envelope) + outerMargin.
		val padMargin = outerMargin.coerceIn(0.0, medianW * 0.25)
		val rawWL = wL.copyOf(); val rawWR = wR.copyOf()
		repeat(2) {
			val sL = wL.copyOf(); val sR = wR.copyOf()
			for (i in 1 until m - 1) {
				sL[i] = max(rawWL[i], 0.25 * wL[i - 1] + 0.5 * wL[i] + 0.25 * wL[i + 1])
				sR[i] = max(rawWR[i], 0.25 * wR[i - 1] + 0.5 * wR[i] + 0.25 * wR[i + 1])
			}
			sL.copyInto(wL); sR.copyInto(wR)
		}
		for (i in 0 until m) {
			wL[i] += padMargin
			wR[i] += padMargin
		}

		// 5) Feature #8: Detect width bottlenecks along interior [0.18L .. 0.82L] for hinge ring clustering.
		val totalW = DoubleArray(m) { wL[it] + wR[it] }
		val hinges = ArrayList<Double>()
		val win = max(2, m / 6)
		val iLo = max(2, (m * 0.18).toInt())
		val iHi = min(m - 3, (m * 0.82).toInt())
		for (i in iLo..iHi) {
			val wi = totalW[i]
			if (wi <= totalW[i - 1] && wi <= totalW[i + 1] && (wi < totalW[i - 1] || wi < totalW[i + 1])) {
				var leftPeak = wi; var rightPeak = wi
				for (k in max(0, i - win) until i) if (totalW[k] > leftPeak) leftPeak = totalW[k]
				for (k in i + 1..min(m - 1, i + win)) if (totalW[k] > rightPeak) rightPeak = totalW[k]
				if (wi < 0.84 * min(leftPeak, rightPeak)) {
					val arc = cumArc[i]
					if (hinges.none { abs(it - arc) < medianW * 1.2 }) hinges += arc
				}
			}
		}

		// 6) Place curvature-adaptive stations along [startCap .. endCap] + mandatory bottleneck hinge clusters.
		// Detect blunt vs pointed ends: blunt ends (e.g. wedge eyelash base, flat sleeve cuff) start right at the end
		// with a flat cross-section instead of forcing a pointed triangle cap that clips the end corners.
		val nearStartW = rawWL[min(2, m - 1)] + rawWR[min(2, m - 1)]
		val nearEndW = rawWL[max(0, m - 3)] + rawWR[max(0, m - 3)]
		val bluntStart = nearStartW > medianW * 0.78
		val bluntEnd = nearEndW > medianW * 0.78
		val startCap = if (bluntStart) 0.0 else min(fullLen * 0.10, max(1.5 * unit, nearStartW * 0.30))
		val endCap = if (bluntEnd) fullLen else max(startCap + 2.0 * unit, fullLen - min(fullLen * 0.10, max(1.5 * unit, nearEndW * 0.30)))
		val bodyLen = endCap - startCap
		if (bodyLen < 4.0 * unit) return null

		fun sampleAtArc(arc: Double): StationSample {
			val clamped = arc.coerceIn(0.0, fullLen)
			var lo = 0; var hi = m - 1
			while (lo + 1 < hi) {
				val mid = (lo + hi) ushr 1
				if (cumArc[mid] <= clamped) lo = mid else hi = mid
			}
			val span = (cumArc[hi] - cumArc[lo]).coerceAtLeast(1e-12)
			val t = ((clamped - cumArc[lo]) / span).coerceIn(0.0, 1.0)
			val cx = fullSpine[lo].x + (fullSpine[hi].x - fullSpine[lo].x) * t
			val cy = fullSpine[lo].y + (fullSpine[hi].y - fullSpine[lo].y) * t
			var dtx = tx[lo] + (tx[hi] - tx[lo]) * t
			var dty = ty[lo] + (ty[hi] - ty[lo]) * t
			val tn = hypot(dtx, dty).coerceAtLeast(1e-9)
			dtx /= tn; dty /= tn
			val curWL = wL[lo] + (wL[hi] - wL[lo]) * t
			val curWR = wR[lo] + (wR[hi] - wR[lo]) * t
			// Estimate local curvature over a window of +-1 sample.
			val iPrev = max(0, lo - 1); val iNext = min(m - 1, hi + 1)
			val dot = (tx[iPrev] * tx[iNext] + ty[iPrev] * ty[iNext]).coerceIn(-1.0, 1.0)
			val dArc = (cumArc[iNext] - cumArc[iPrev]).coerceAtLeast(1e-6)
			val kappa = acos(dot) / dArc
			return StationSample(Point(cx, cy), dtx, dty, curWL, curWR, kappa)
		}

		// Collect mandatory arc positions (startCap, hinge clusters, endCap) and fill intervals adaptively.
		val mandatory = ArrayList<Double>()
		mandatory += startCap
		for (hb in hinges) {
			val hw = sampleAtArc(hb).let { (it.wL + it.wR) * 0.32 }
			for (pos in doubleArrayOf(hb - hw, hb, hb + hw)) {
				if (pos > startCap + 2.0 * unit && pos < endCap - 2.0 * unit) mandatory += pos
			}
		}
		mandatory += endCap
		mandatory.sort()
		val uniqueMandatory = ArrayList<Double>()
		for (pos in mandatory) {
			if (uniqueMandatory.isEmpty() || pos - uniqueMandatory.last() > max(2.0 * unit, medianW * 0.15)) {
				uniqueMandatory += pos
			}
		}
		if (uniqueMandatory.size < 2) return null

		val stationsArc = ArrayList<Double>()
		for (seg in 0 until uniqueMandatory.lastIndex) {
			val a0 = uniqueMandatory[seg]; val a1 = uniqueMandatory[seg + 1]
			val segLen = a1 - a0
			val midSample = sampleAtArc((a0 + a1) * 0.5)
			val localW = midSample.wL + midSample.wR
			val baseStep = min(max(spacing, localW * 0.72), max(spacing * 2.5, interiorSpacing * 0.9))
			val curvStep = if (midSample.kappa > 1e-4) 0.28 / midSample.kappa else Double.POSITIVE_INFINITY
			val maxStep = max(4.0 * unit, max(spacing * 3.0, interiorSpacing))
			val minStep = min(maxStep, max(4.0 * unit, localW * 0.38))
			val targetStep = min(baseStep, curvStep).coerceIn(minStep, maxStep)
			val steps = max(1, (segLen / targetStep).roundToInt())
			for (k in 0 until steps) stationsArc += a0 + segLen * k / steps
		}
		stationsArc += uniqueMandatory.last()
		if (stationsArc.size < 3 || stationsArc.size > 160) return null

		// 7) Choose column count: 3-row center-spine strip (eyelash/brow/lip/slim hair) vs 4/5-row wide limb/lock.
		val cols = when {
			medianW < max(spacing * 2.4, interiorSpacing * 0.75) -> 3
			medianW < max(spacing * 4.5, interiorSpacing * 1.45) -> 4
			else -> 5
		}

		// Build vertex grid: optional startTip + stationsArc.size * cols + optional endTip.
		val points = ArrayList<Point>(stationsArc.size * cols + 2)
		val s0 = sampleAtArc(0.0)
		val sEnd = sampleAtArc(fullLen)
		val startTipId = if (!bluntStart) {
			points += snap(Point(s0.center.x - s0.tx * padMargin, s0.center.y - s0.ty * padMargin))
			0
		} else -1

		val gridIds = Array(stationsArc.size) { IntArray(cols) }
		val prevLeft = arrayOfNulls<Point>(1); val prevRight = arrayOfNulls<Point>(1)
		for ((si, arc) in stationsArc.withIndex()) {
			val st = sampleAtArc(arc)
			val nx = -st.ty; val ny = st.tx
			// For blunt ends, use the nearby interior half-width if the exact tip ray grazed the end edge.
			var effWL = st.wL; var effWR = st.wR
			if (si == 0 && bluntStart) {
				val sNear = sampleAtArc(min(fullLen * 0.08, max(2.0 * unit, medianW * 0.25)))
				effWL = max(effWL, sNear.wL); effWR = max(effWR, sNear.wR)
			} else if (si == stationsArc.lastIndex && bluntEnd) {
				val sNear = sampleAtArc(max(fullLen * 0.92, fullLen - max(2.0 * unit, medianW * 0.25)))
				effWL = max(effWL, sNear.wL); effWR = max(effWR, sNear.wR)
			}
			val endShift = when {
				si == 0 && bluntStart -> -padMargin
				si == stationsArc.lastIndex && bluntEnd -> padMargin
				else -> 0.0
			}
			val cx = st.center.x + st.tx * endShift; val cy = st.center.y + st.ty * endShift
			val minHalf = 0.65 * unit
			effWL = max(effWL, minHalf); effWR = max(effWR, minHalf)
			val pLeft = Point(cx + nx * effWL, cy + ny * effWL)
			val pRight = Point(cx - nx * effWR, cy - ny * effWR)
			// Guard against cross-section inversion on sharp inner bends.
			if (si > 0) {
				val pl = prevLeft[0]!!; val pr = prevRight[0]!!
				val fwdL = (pLeft.x - pl.x) * st.tx + (pLeft.y - pl.y) * st.ty
				val fwdR = (pRight.x - pr.x) * st.tx + (pRight.y - pr.y) * st.ty
				if (fwdL <= 0.25 * unit || fwdR <= 0.25 * unit) return null
			}
			prevLeft[0] = pLeft; prevRight[0] = pRight
			for (c in 0 until cols) {
				val frac = c.toDouble() / (cols - 1)
				val pt = if (cols == 3 && c == 1) {
					Point((pRight.x + pLeft.x) * 0.5, (pRight.y + pLeft.y) * 0.5)
				} else {
					Point(pRight.x + (pLeft.x - pRight.x) * frac, pRight.y + (pLeft.y - pRight.y) * frac)
				}
				gridIds[si][c] = points.size
				points += snap(pt)
			}
		}
		val endTipId = if (!bluntEnd) {
			val id = points.size
			points += snap(Point(sEnd.center.x + sEnd.tx * padMargin, sEnd.center.y + sEnd.ty * padMargin))
			id
		} else -1

		// 8) Build clean paired triangles: optional start cap + symmetric quad-diagonals + optional end cap.
		val triangles = ArrayList<Triangle>((stationsArc.size - 1) * (cols - 1) * 2 + (cols - 1) * 2)
		if (startTipId >= 0) {
			for (c in 0 until cols - 1) triangles += Triangle(startTipId, gridIds[0][c], gridIds[0][c + 1])
		}
		for (si in 0 until stationsArc.size - 1) {
			for (c in 0 until cols - 1) {
				val a = gridIds[si][c]
				val b = gridIds[si + 1][c]
				val d = gridIds[si + 1][c + 1]
				val e = gridIds[si][c + 1]
				val mirror = c >= (cols - 1) / 2
				if (mirror) {
					triangles += Triangle(a, b, d)
					triangles += Triangle(a, d, e)
				} else {
					triangles += Triangle(a, b, e)
					triangles += Triangle(b, d, e)
				}
			}
		}
		val lastRow = stationsArc.size - 1
		if (endTipId >= 0) {
			for (c in 0 until cols - 1) triangles += Triangle(gridIds[lastRow][c], endTipId, gridIds[lastRow][c + 1])
		}

		// 9) Assemble ordered CCW outer boundary loop and run strict geometric & zero-clipping safety gates.
		val boundaryList = ArrayList<Int>(stationsArc.size * 2 + cols * 2)
		if (startTipId >= 0) {
			boundaryList += startTipId
		} else {
			for (c in cols - 2 downTo 1) boundaryList += gridIds[0][c]
		}
		for (si in stationsArc.indices) boundaryList += gridIds[si][0]
		if (endTipId >= 0) {
			boundaryList += endTipId
		} else {
			for (c in 1 until cols - 1) boundaryList += gridIds[lastRow][c]
		}
		for (si in stationsArc.lastIndex downTo 0) boundaryList += gridIds[si][cols - 1]
		var boundaryPts = boundaryList.map { points[it] }
		var boundaryIds = boundaryList.toIntArray()
		if (signedAreaTwice(boundaryPts) < 0.0) {
			boundaryIds = boundaryIds.reversedArray()
			boundaryPts = boundaryPts.asReversed()
		}
		if (hasSelfIntersection(boundaryPts)) return null

		// Verify EVERY triangle has consistent non-degenerate orientation.
		var signRef = 0.0
		for (t in triangles) {
			val cr = cross(points[t.a], points[t.b], points[t.c])
			if (abs(cr) <= 1e-4) return null
			if (signRef == 0.0) signRef = cr else if (cr * signRef <= 0.0) return null
		}

		// Verify isolation against other island domains (if any).
		if (otherDomains.isNotEmpty() && !domainsIsolated(listOf(boundaryPts), otherDomains)) return null

		// Zero-clipping verification: ensure virtually all of the original outerLoop vertices stay covered.
		var outsideCount = 0
		val tol2 = max(2.25 * unit * unit, (medianW * 0.12).let { it * it })
		for (p in outerLoop) {
			if (!pointInPolygon(p, boundaryPts) && distanceSquaredToLoop(p, boundaryPts) > tol2) {
				outsideCount++
			}
		}
		if (outsideCount * 20 > outerLoop.size) return null

		return RibbonResult(points, triangles, boundaryIds, boundaryPts)
	}

	/**
	 * Computes the exact Chebyshev radius (max inscribed disk radius) of a domain and, when the shape is
	 * narrow/branched (e.g. forked eyelashes, crossed ribbons, multi-lobe cloth flaps), samples clean
	 * evenly-spaced keel points directly along every branch of its Medial Axis Transform (MAT) skeleton.
	 */
	class MedialAnalysis(
		val chebyshevRadius: Double,
		val chebyshevCenter: Point,
		val keelPoints: List<Point>,
	)

	fun analyzeMedialKeel(
		domain: List<List<Point>>,
		spacing: Double,
		interiorSpacing: Double,
		unit: Double,
	): MedialAnalysis {
		val outer = domain.first()
		var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
		var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
		for (p in outer) {
			if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
			if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
		}
		val spanW = maxX - minX; val spanH = maxY - minY
		val maxSpan = max(spanW, spanH)
		if (maxSpan < 4.0 * unit) {
			return MedialAnalysis(0.0, Point((minX + maxX) * 0.5, (minY + maxY) * 0.5), emptyList())
		}
		val field = computeDistanceField(
			domain = domain,
			minX = minX, maxX = maxX, minY = minY, maxY = maxY,
			maxGridSide = 160.0, pad = 2, minSide = 6,
		)
		val gw = field.gw; val gh = field.gh
		val gridScale = field.gridScale; val ox = field.ox; val oy = field.oy
		val dist = field.dist; val maxR = field.maxR; val bestIdx = field.bestIdx
		val chebRadius = maxR / gridScale
		val chebCenter = if (bestIdx >= 0) {
			Point(ox + (bestIdx % gw + 0.5) / gridScale, oy + (bestIdx / gw + 0.5) / gridScale)
		} else Point((minX + maxX) * 0.5, (minY + maxY) * 0.5)

		if (maxR < 1.5f) return MedialAnalysis(chebRadius, chebCenter, emptyList())

		// Extract thinned MAT ridge across all branches.
		val ridge = extractThinnedRidge(field.inside, dist, gw, gh, max(1.2f, maxR * 0.22f))
			?: return MedialAnalysis(chebRadius, chebCenter, listOf(chebCenter))

		// Collect ridge pixels sorted by local distance descending (deep junctions & spine cores first)
		// and greedily place well-spaced keel vertices along every branch.
		val ridgeIds = ArrayList<Int>()
		for (i in ridge.indices) if (ridge[i]) ridgeIds += i
		ridgeIds.sortByDescending { dist[it] }

		val keel = ArrayList<Point>()
		val keelRadii = ArrayList<Double>()
		val minClearance = max(1.8 * unit, spacing * 0.25)
		val maxKeelStep = max(spacing * 1.2, min(interiorSpacing, chebRadius * 1.45))
		for (id in ridgeIds) {
			val localR = dist[id] / gridScale
			if (localR < minClearance) continue
			val pt = snap(Point(ox + (id % gw + 0.5) / gridScale, oy + (id / gw + 0.5) / gridScale))
			val desiredStep = (localR * 1.35).coerceIn(max(3.5 * unit, spacing * 0.75), maxKeelStep)
			var clear = true
			for (k in keel.indices) {
				val sep = (desiredStep + keelRadii[k]) * 0.5
				if (distanceSquared(pt, keel[k]) < sep * sep) { clear = false; break }
			}
			if (clear) {
				keel += pt
				keelRadii += desiredStep
			}
		}
		return MedialAnalysis(chebRadius, chebCenter, keel)
	}

	private class StationSample(
		val center: Point,
		val tx: Double,
		val ty: Double,
		val wL: Double,
		val wR: Double,
		val kappa: Double,
	)

	private class DistanceField(
		val gw: Int,
		val gh: Int,
		val gridScale: Double,
		val ox: Double,
		val oy: Double,
		val inside: BooleanArray,
		val insideCount: Int,
		val dist: FloatArray,
		val maxR: Float,
		val bestIdx: Int,
	)

	private fun computeDistanceField(
		domain: List<List<Point>>,
		minX: Double,
		maxX: Double,
		minY: Double,
		maxY: Double,
		maxGridSide: Double,
		pad: Int,
		minSide: Int,
	): DistanceField {
		val spanW = maxX - minX
		val spanH = maxY - minY
		val maxSpan = max(spanW, spanH)
		val gridScale = min(1.0, maxGridSide / maxSpan)
		val gw = max(minSide, ceil(spanW * gridScale).toInt() + pad * 2 + 1)
		val gh = max(minSide, ceil(spanH * gridScale).toInt() + pad * 2 + 1)
		val ox = minX - pad / gridScale
		val oy = minY - pad / gridScale
		val inside = rasterizePolygon(domain.first(), ox, oy, gridScale, gw, gh)
		for (hIdx in 1 until domain.size) {
			val holeMask = rasterizePolygon(domain[hIdx], ox, oy, gridScale, gw, gh)
			for (i in inside.indices) if (holeMask[i]) inside[i] = false
		}
		var insideCount = 0
		for (v in inside) if (v) insideCount++
		val outside = BooleanArray(inside.size) { !inside[it] }
		val dist2 = MeshWrap.squaredDistance(gw, gh, outside)
		val dist = FloatArray(inside.size) { if (inside[it]) sqrt(dist2[it].toDouble()).toFloat() else 0f }
		var maxR = 0f
		var bestIdx = -1
		for (i in dist.indices) if (dist[i] > maxR) { maxR = dist[i]; bestIdx = i }
		return DistanceField(gw, gh, gridScale, ox, oy, inside, insideCount, dist, maxR, bestIdx)
	}

	private fun extractThinnedRidge(
		inside: BooleanArray,
		dist: FloatArray,
		gw: Int,
		gh: Int,
		ridgeFloor: Float,
	): BooleanArray? {
		val ridge = BooleanArray(inside.size)
		var anyRidge = false
		for (y in 1 until gh - 1) {
			val row = y * gw
			for (x in 1 until gw - 1) {
				val i = row + x
				if (!inside[i]) continue
				val d = dist[i]
				if (d < ridgeFloor) continue
				val maxH = d >= dist[i - 1] && d >= dist[i + 1] && (d > dist[i - 1] || d > dist[i + 1])
				val maxV = d >= dist[i - gw] && d >= dist[i + gw] && (d > dist[i - gw] || d > dist[i + gw])
				val maxD1 = d >= dist[i - gw - 1] && d >= dist[i + gw + 1] && (d > dist[i - gw - 1] || d > dist[i + gw + 1])
				val maxD2 = d >= dist[i - gw + 1] && d >= dist[i + gw - 1] && (d > dist[i - gw + 1] || d > dist[i + gw - 1])
				if (maxH || maxV || maxD1 || maxD2) {
					ridge[i] = true
					anyRidge = true
				}
			}
		}
		if (!anyRidge) return null
		thinSkeleton(ridge, gw, gh)
		return ridge
	}

	/** Checks domain-vs-domain isolation using hole-aware [inDomain] so nested islands inside lakes stay valid. */
	internal fun domainsIsolated(candidate: List<List<Point>>, otherDomains: List<List<List<Point>>>): Boolean {
		if (candidate.isEmpty()) return false
		fun strictlyInside(p: Point, domain: List<List<Point>>) =
			inDomain(p, domain) && domain.all { distanceSquaredToLoop(p, it) > 1e-12 }
		for (other in otherDomains) {
			if (other.isEmpty() || other.first().size < 3) continue
			for (ol in other) {
				if (ol.size < 3) continue
				val grid = SegmentGrid(ol)
				for (loop in candidate) {
					for (i in loop.indices) {
						val a = loop[i]; val b = loop[(i + 1) % loop.size]
						if (grid.any(a, b) { j -> segmentsProperlyIntersect(a, b, ol[j], ol[(j + 1) % ol.size]) }) return false
					}
				}
			}
			for (loop in candidate) for (p in loop) if (strictlyInside(p, other)) return false
			for (ol in other) for (p in ol) if (strictlyInside(p, candidate)) return false
		}
		return true
	}

	private fun rasterizePolygon(poly: List<Point>, ox: Double, oy: Double, scale: Double, w: Int, h: Int): BooleanArray {
		val mask = BooleanArray(w * h)
		val n = poly.size
		val xs = DoubleArray(n + 2)
		for (y in 0 until h) {
			val py = oy + (y + 0.5) / scale
			var count = 0
			var j = n - 1
			for (i in 0 until n) {
				val a = poly[j]; val b = poly[i]
				if ((a.y > py) != (b.y > py)) {
					val x = a.x + (py - a.y) * (b.x - a.x) / (b.y - a.y)
					xs[count++] = (x - ox) * scale - 0.5
				}
				j = i
			}
			if (count < 2) continue
			xs.sort(0, count)
			val row = y * w
			var k = 0
			while (k + 1 < count) {
				val x0 = max(0, ceil(xs[k]).toInt())
				val x1 = min(w - 1, floor(xs[k + 1]).toInt())
				for (x in x0..x1) mask[row + x] = true
				k += 2
			}
		}
		return mask
	}

	private fun thinSkeleton(set: BooleanArray, w: Int, h: Int) {
		val p = BooleanArray(8)
		val remove = ArrayList<Int>()
		var changed = true
		while (changed) {
			changed = false
			for (pass in 0..1) {
				remove.clear()
				for (y in 1 until h - 1) {
					val row = y * w
					for (x in 1 until w - 1) {
						val i = row + x
						if (!set[i]) continue
						p[0] = set[i - w]; p[1] = set[i - w + 1]; p[2] = set[i + 1]; p[3] = set[i + w + 1]
						p[4] = set[i + w]; p[5] = set[i + w - 1]; p[6] = set[i - 1]; p[7] = set[i - w - 1]
						var cnt = 0
						for (k in 0 until 8) if (p[k]) cnt++
						if (cnt < 2 || cnt > 6) continue
						var trans = 0
						for (k in 0 until 8) if (!p[k] && p[(k + 1) and 7]) trans++
						if (trans != 1) continue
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

	/** Finds the longest geodesic path (diameter) in the largest 8-connected component of [set]. */
	private fun longestSkeletonPath(set: BooleanArray, w: Int, h: Int): List<Int> {
		val n = w * h
		val seen = BooleanArray(n)
		val queue = IntArray(n)
		val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
		val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)

		var bestStart = -1; var bestSize = 0
		for (i in 0 until n) {
			if (!set[i] || seen[i]) continue
			var head = 0; var tail = 0
			queue[tail++] = i; seen[i] = true
			while (head < tail) {
				val p = queue[head++]
				val px = p % w; val py = p / w
				for (k in 0 until 8) {
					val nx = px + dx[k]; val ny = py + dy[k]
					if (nx !in 0 until w || ny !in 0 until h) continue
					val q = ny * w + nx
					if (set[q] && !seen[q]) { seen[q] = true; queue[tail++] = q }
				}
			}
			if (tail > bestSize) { bestSize = tail; bestStart = i }
		}
		if (bestStart < 0 || bestSize < 4) return emptyList()

		fun bfsFarthest(start: Int): Pair<Int, IntArray> {
			val parent = IntArray(n) { -1 }
			val dist = IntArray(n) { -1 }
			var head = 0; var tail = 0
			queue[tail++] = start; dist[start] = 0
			var far = start; var farD = 0
			while (head < tail) {
				val p = queue[head++]
				val dp = dist[p]
				if (dp > farD) { farD = dp; far = p }
				val px = p % w; val py = p / w
				for (k in 0 until 8) {
					val nx = px + dx[k]; val ny = py + dy[k]
					if (nx !in 0 until w || ny !in 0 until h) continue
					val q = ny * w + nx
					if (set[q] && dist[q] < 0) {
						dist[q] = dp + 1
						parent[q] = p
						queue[tail++] = q
					}
				}
			}
			return far to parent
		}

		val (endA, _) = bfsFarthest(bestStart)
		val (endB, parent) = bfsFarthest(endA)
		val path = ArrayList<Int>()
		var cur = endB
		while (cur >= 0) {
			path += cur
			if (cur == endA) break
			cur = parent[cur]
		}
		path.reverse()
		return path
	}

	private fun arcLength(pts: List<Point>): Double {
		var s = 0.0
		for (i in 0 until pts.size - 1) s += distance(pts[i], pts[i + 1])
		return s
	}

	private fun resampleOpen(pts: List<Point>, step: Double): List<Point> {
		if (pts.size < 2) return pts
		val total = arcLength(pts)
		if (total <= 1e-9) return pts
		val count = max(2, (total / step.coerceAtLeast(1e-6)).roundToInt())
		val out = ArrayList<Point>(count + 1)
		var seg = 0; var cum = 0.0
		for (k in 0..count) {
			val target = total * k / count
			while (seg < pts.size - 2) {
				val sl = distance(pts[seg], pts[seg + 1])
				if (cum + sl >= target) break
				cum += sl; seg++
			}
			val a = pts[seg]; val b = pts[seg + 1]
			val sl = distance(a, b).coerceAtLeast(1e-12)
			out += lerp(a, b, ((target - cum) / sl).coerceIn(0.0, 1.0))
		}
		return out
	}

	private fun smoothOpen(pts: List<Point>, passes: Int): List<Point> {
		if (pts.size < 3) return pts
		var cur = pts
		repeat(passes) {
			cur = List(cur.size) { i ->
				if (i == 0 || i == cur.lastIndex) cur[i]
				else Point(
					cur[i].x * 0.5 + (cur[i - 1].x + cur[i + 1].x) * 0.25,
					cur[i].y * 0.5 + (cur[i - 1].y + cur[i + 1].y) * 0.25,
				)
			}
		}
		return cur
	}
}
