/**
 * Unified EDT/material field rasterization, iso-contour extraction, and Stage 3 shell builders for StreamlineMesher.
 */
package io.github.psd2live.core.mesh

import io.github.psd2live.core.MeshWrap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private const val SQRT3_2 = 0.8660254037844386
private const val MAX_FIELD_GRID = 256.0

internal class UnifiedField(
	val ox: Double,
	val oy: Double,
	val scale: Double,
	val gw: Int,
	val gh: Int,
	val inside: BooleanArray,
	val opaque: BooleanArray,
	val insideCount: Int,
	val dist: FloatArray, // in world units
	val maxDist: Double,  // in world units
	val activity: FloatArray,
	val activityFraction: Double,
	val luma: FloatArray,
	val creaseLuma: FloatArray,
	val lumaSpan: Double,
) {
	fun sampleDist(wx: Double, wy: Double): Double {
		val gx = ((wx - ox) * scale - 0.5).roundToInt().coerceIn(0, gw - 1)
		val gy = ((wy - oy) * scale - 0.5).roundToInt().coerceIn(0, gh - 1)
		return dist[gy * gw + gx].toDouble()
	}

	fun sampleActivity(wx: Double, wy: Double): Double {
		val gx = ((wx - ox) * scale - 0.5).roundToInt().coerceIn(0, gw - 1)
		val gy = ((wy - oy) * scale - 0.5).roundToInt().coerceIn(0, gh - 1)
		return activity[gy * gw + gx].toDouble()
	}

	fun countDeepPixels(minWorldDist: Double): Int {
		val thresh = minWorldDist.toFloat()
		var cnt = 0
		for (i in inside.indices) if (inside[i] && dist[i] >= thresh) cnt++
		return cnt
	}
}

internal fun buildUnifiedField(
	domain: List<List<Point>>,
	width: Int,
	height: Int,
	rgba: ByteArray,
	lBase: Double,
	unit: Double,
): UnifiedField {
	val b = loopBounds(domain.first())
	val maxSpan = max(b.w, b.h).coerceAtLeast(1.0)
	val scale = min(1.0, MAX_FIELD_GRID / maxSpan)
	val pad = 3
	val gw = max(8, ceil(b.w * scale).toInt() + pad * 2 + 1)
	val gh = max(8, ceil(b.h * scale).toInt() + pad * 2 + 1)
	val ox = b.minX - pad / scale
	val oy = b.minY - pad / scale

	val inside = rasterizeDomain(domain, ox, oy, scale, gw, gh)
	val outside = BooleanArray(inside.size) { !inside[it] }
	val dist2 = MeshWrap.squaredDistance(gw, gh, outside)
	val dist = FloatArray(inside.size)
	var maxD = 0.0
	var insideCnt = 0
	for (i in inside.indices) {
		if (inside[i]) {
			insideCnt++
			val d = sqrt(dist2[i].toDouble()) / scale
			dist[i] = d.toFloat()
			if (d > maxD) maxD = d
		}
	}

	// Area-averaged RGB + ink-preserving minimum luminance strictly inside opaque artwork pixels
	// (excluding transparent outer-margin inflation and semi-transparent AA fringe so margin black never bleeds,
	// while area-min downsampling preserves 1px dark hair partings and pocket ink lines at any scale!).
	val opaque = BooleanArray(gw * gh)
	val rBuf = FloatArray(gw * gh); val gBuf = FloatArray(gw * gh); val bBuf = FloatArray(gw * gh)
	val creaseLuma = FloatArray(gw * gh)
	for (gy in 0 until gh) {
		val y0 = floor(oy + gy / scale).toInt().coerceIn(0, height - 1)
		val y1 = max(y0, ceil(oy + (gy + 1) / scale).toInt() - 1).coerceIn(0, height - 1)
		val row = gy * gw
		for (gx in 0 until gw) {
			val i = row + gx
			if (!inside[i]) continue
			val x0 = floor(ox + gx / scale).toInt().coerceIn(0, width - 1)
			val x1 = max(x0, ceil(ox + (gx + 1) / scale).toInt() - 1).coerceIn(0, width - 1)
			var sr = 0f; var sg = 0f; var sb = 0f
			var minL = 1f; var cnt = 0
			for (py in y0..y1) {
				val pRow = py * width
				for (px in x0..x1) {
					val o = (pRow + px) * 4
					val a = rgba[o + 3].toInt() and 0xff
					if (a < 180) continue
					val rf = (rgba[o].toInt() and 0xff) / 255f
					val gf = (rgba[o + 1].toInt() and 0xff) / 255f
					val bf = (rgba[o + 2].toInt() and 0xff) / 255f
					sr += rf; sg += gf; sb += bf
					val lv = 0.299f * rf + 0.587f * gf + 0.114f * bf
					if (lv < minL) minL = lv
					cnt++
				}
			}
			if (cnt == 0) continue
			opaque[i] = true
			val inv = 1f / cnt
			rBuf[i] = sr * inv
			gBuf[i] = sg * inv
			bBuf[i] = sb * inv
			val meanL = 0.299f * rBuf[i] + 0.587f * gBuf[i] + 0.114f * bBuf[i]
			// Only blend min-luma when downsampling significantly (scale < 0.65) so 1px dark lines survive
			// heavy downsampling without dilating 3-5px ink lines into wide flat-bottomed trenches at ~1:1 scale!
			val minW = ((1.0 / scale - 1.55) * 0.28).coerceIn(0.0, 0.50).toFloat()
			creaseLuma[i] = (1f - minW) * meanL + minW * minL
		}
	}
	val blurTmp = FloatArray(gw * gh)
	boxBlurInside(rBuf, opaque, gw, gh, 1, blurTmp)
	boxBlurInside(gBuf, opaque, gw, gh, 1, blurTmp)
	boxBlurInside(bBuf, opaque, gw, gh, 1, blurTmp)
	boxBlurInside(creaseLuma, opaque, gw, gh, 1, blurTmp)

	val erodeWorld = max(2.5 * unit, min(maxD * 0.32, lBase * 0.30))
	val act = FloatArray(gw * gh)
	var intCnt = 0; var actCnt = 0
	for (gy in 1 until gh - 1) {
		val row = gy * gw
		for (gx in 1 until gw - 1) {
			val i = row + gx
			if (!opaque[i] || dist[i] < erodeWorld) continue
			if (!opaque[i - 1] || !opaque[i + 1] || !opaque[i - gw] || !opaque[i + gw]) continue
			intCnt++
			val drx = rBuf[i + 1] - rBuf[i - 1]; val dry = rBuf[i + gw] - rBuf[i - gw]
			val dgx = gBuf[i + 1] - gBuf[i - 1]; val dgy = gBuf[i + gw] - gBuf[i - gw]
			val dbx = bBuf[i + 1] - bBuf[i - 1]; val dby = bBuf[i + gw] - bBuf[i - gw]
			val g = sqrt(((drx * drx + dry * dry + dgx * dgx + dgy * dgy + dbx * dbx + dby * dby) / 3.0)).toFloat() * 0.5f
			act[i] = g
			if (g > 0.048f) actCnt++
		}
	}
	boxBlurInside(act, opaque, gw, gh, 2, blurTmp)
	val luma = FloatArray(gw * gh)
	val lumaHist = IntArray(256)
	var lumaSamples = 0
	for (i in inside.indices) {
		if (opaque[i]) {
			val lv = (0.299f * rBuf[i] + 0.587f * gBuf[i] + 0.114f * bBuf[i])
			luma[i] = lv
			if (dist[i] >= erodeWorld) {
				val bin = (lv * 255f).roundToInt().coerceIn(0, 255)
				lumaHist[bin]++
				lumaSamples++
			}
		}
	}
	var lumaSpan = 0.0
	if (lumaSamples >= 16) {
		val p05Target = (lumaSamples * 0.05).toInt()
		val p95Target = (lumaSamples * 0.95).toInt()
		var acc = 0; var loBin = 0; var hiBin = 255
		for (b in 0..255) {
			acc += lumaHist[b]
			if (acc >= p05Target) { loBin = b; break }
		}
		acc = 0
		for (b in 0..255) {
			acc += lumaHist[b]
			if (acc >= p95Target) { hiBin = b; break }
		}
		lumaSpan = (hiBin - loBin) / 255.0
	}
	val frac = if (intCnt > 0) actCnt.toDouble() / intCnt else 0.0
	return UnifiedField(ox, oy, scale, gw, gh, inside, opaque, insideCnt, dist, maxD, act, frac, luma, creaseLuma, lumaSpan)
}

/**
 * Stage 3: populates smooth concentric EDT iso-shells with core spines (or symmetric flat lattice)
 * on wide interiors, and flanking flow arcs on multi-width arches and branched shapes.
 */
internal fun populateStage3ShellsAndFlanks(
	domain: List<List<Point>>,
	field: UnifiedField,
	points: MutableList<Point>,
	addPoint: (Point) -> Int,
	constraints: MutableSet<Edge>,
	lockedVerts: MutableSet<Int>,
	boundaryCount: Int,
	materialFixedCount: Int,
	skeletonFixedCount: Int,
	materialEdgesSnapshot: List<Edge>,
	addedMaterialStrokes: Int,
	hasWideInterior: Boolean,
	hasMajorHole: Boolean,
	isFlatInterior: Boolean,
	baseGeom: Double,
	lBase: Double,
	effLInt: Double,
	interiorMul: Double,
	edgeRatioFactor: Double,
	maxInteriorVerts: Int,
	unit: Double,
): List<Point> {
	val freeCandidates = ArrayList<Point>()
	if (hasWideInterior) {
		val outerLoopPts = domain.first()
		val bndLens = DoubleArray(outerLoopPts.size) { i -> distance(outerLoopPts[i], outerLoopPts[(i + 1) % outerLoopPts.size]) }
		bndLens.sort()
		val bndMedEdge = bndLens[bndLens.size / 2].coerceAtLeast(3.0 * unit)
		val rhythmBase = min(lBase, max(lBase * 0.60, bndMedEdge * 1.45))

		val sparseStep = max(effLInt * 2.10, field.maxDist * 0.65 * interiorMul * sqrt(edgeRatioFactor))
		val shellDenseStep = min(max(rhythmBase * 1.05, effLInt * 0.90), bndMedEdge * 2.1)
		val fillDenseStep = max(2.4 * unit, effLInt * 0.90)

		if (isFlatInterior && addedMaterialStrokes == 0) {
			// Symmetric principal-axis-aligned sparse honeycomb lattice -> intuitive, balanced left-right symmetry!
			val angle = principalAxisAngle(outerLoopPts)
			val ca = cos(angle); val sa = sin(angle)
			val b = loopBounds(outerLoopPts)
			val cx = 0.5 * (b.minX + b.maxX); val cy = 0.5 * (b.minY + b.maxY)
			val halfDiag = 0.5 * hypot(b.w, b.h) + sparseStep
			val rowH = sparseStep * SQRT3_2
			val rows = ceil(2.0 * halfDiag / rowH).toInt()
			val cols = ceil(2.0 * halfDiag / sparseStep).toInt()
			val minClear = sparseStep * 0.52
			for (r in -rows / 2..rows / 2) {
				val ly = r * rowH
				val xShift = if ((r and 1) != 0) sparseStep * 0.5 else 0.0
				for (c in -cols / 2..cols / 2) {
					val lx = c * sparseStep + xShift
					val wx = cx + lx * ca - ly * sa
					val wy = cy + lx * sa + ly * ca
					val p = Point(wx, wy)
					if (!inDomain(p, domain) || field.sampleDist(wx, wy) < minClear) continue
					freeCandidates += snap(p)
				}
			}
		} else {
			// Smooth the EDT proportionally to lBase so outer perimeter spikes (e.g. hair tips) melt smoothly
			// into clean nested arch/ring shells as we step inward from the silhouette!
			val smoothDist = field.dist.copyOf()
			val blurPasses = (lBase * field.scale * 0.36).roundToInt().coerceIn(5, 14)
			boxBlurInside(smoothDist, field.inside, field.gw, field.gh, passes = blurPasses)
			val smoothMaxDist = smoothDist.maxOrNull()?.toDouble() ?: field.maxDist

			val emitShellConstraints = (addedMaterialStrokes == 0 || materialEdgesSnapshot.size < 6) && !hasMajorHole
			val denseStep = if (emitShellConstraints) shellDenseStep else fillDenseStep
			val baseStep = denseStep
			val layerH = baseStep * SQRT3_2
			val shellCrossSnap = max(2.0 * unit, baseStep * 0.25)
			if (smoothMaxDist > layerH * 1.05) {
				var level = layerH
				var shellIdx = 1
				var lastLevel = 0.0
				while (level < smoothMaxDist - layerH * 0.35 && points.size + freeCandidates.size < boundaryCount + maxInteriorVerts) {
					val isoLoops = extractIsoContours(field, level, distValues = smoothDist, smoothIters = 4)
					for (iso in isoLoops) {
						val len = polylineLength(iso, closed = true)
						if (len < baseStep * 2.5) {
							// Innermost compact core: emit clean center point or short principal-axis core spine.
							val b = loopBounds(iso)
							val span = max(b.w, b.h)
							if (emitShellConstraints && span > baseStep * 1.15) {
								val ang = principalAxisAngle(iso)
								val ca = cos(ang); val sa = sin(ang)
								val cx = iso.sumOf { it.x } / iso.size
								val cy = iso.sumOf { it.y } / iso.size
								var loProj = Double.POSITIVE_INFINITY; var hiProj = Double.NEGATIVE_INFINITY
								for (q in iso) {
									val proj = (q.x - cx) * ca + (q.y - cy) * sa
									if (proj < loProj) loProj = proj
									if (proj > hiProj) hiProj = proj
								}
								val coreLen = (hiProj - loProj) * 0.72
								val segs = max(1, (coreLen / baseStep).roundToInt())
								val coreIds = ArrayList<Int>(segs + 1)
								for (s in 0..segs) {
									val t = -0.5 * coreLen + coreLen * s / segs
									val p = snap(Point(cx + t * ca, cy + t * sa))
									if (inDomain(p, domain) && findNearest(points, p, (baseStep * 0.50).let { it * it }) < 0) {
										coreIds += addPoint(p)
									}
								}
								for (k in 0 until coreIds.size - 1) {
									val a = coreIds[k]; val bId = coreIds[k + 1]
									if (a != bId && !segmentCrossesDomain(points[a], points[bId], domain) &&
										!crossesExistingConstraints(points, a, bId, constraints)
									) {
										constraints += edgeOf(a, bId)
									}
								}
							} else {
								val cx = iso.sumOf { it.x } / iso.size
								val cy = iso.sumOf { it.y } / iso.size
								val c = Point(cx, cy)
								if (inDomain(c, domain)) freeCandidates += c
							}
							continue
						}
						val segs = max(4, (len / baseStep).roundToInt())
						val stagger = if ((shellIdx and 1) == 1) 0.5 else 0.0
						val closed = iso + iso.first()
						if (emitShellConstraints) {
							val ringIds = ArrayList<Int>(segs)
							val clearR2 = (baseStep * 0.52).let { it * it }
							for (s in 0 until segs) {
								val target = ((s + stagger) / segs * len) % len
								val p = snap(pointAtArcLength(closed, target))
								if (!inDomain(p, domain)) continue
								if (findNearest(points, p, clearR2) >= 0) continue
								ringIds += addPoint(p)
							}
							if (ringIds.size >= 3) {
								for (k in ringIds.indices) {
									val a = ringIds[k]; val bId = ringIds[(k + 1) % ringIds.size]
									if (a != bId) {
										addConstraintWithIntersections(points, addPoint, a, bId, domain, constraints, shellCrossSnap, lockedVerts)
									}
								}
							}
						} else {
							for (s in 0 until segs) {
								val target = ((s + stagger) / segs * len) % len
								val p = pointAtArcLength(closed, target)
								if (!inDomain(p, domain)) continue
								val localM = field.sampleActivity(p.x, p.y)
								val localSpacing = when {
									localM >= 0.042 -> denseStep * 0.68
									localM >= 0.018 -> denseStep * 0.84
									else -> denseStep * 0.95
								}
								val fixedClear = if (addedMaterialStrokes >= 2) max(localSpacing, lBase * 1.05) else localSpacing
								if (findNearest(points, p, fixedClear * fixedClear) >= 0) continue
								if (findNearest(freeCandidates, p, localSpacing * localSpacing) >= 0) continue
								freeCandidates += snap(p)
								if (freeCandidates.size >= maxInteriorVerts) break
							}
						}
					}
					lastLevel = level
					level += layerH
					shellIdx++
				}
				// If the innermost shell still encloses a deep elongated core (e.g. back hair center),
				// add a clean central core spine along its deepest ridge!
				if (emitShellConstraints && lastLevel > 0.0 && smoothMaxDist > lastLevel + layerH * 0.30) {
					val coreLoops = extractIsoContours(field, lastLevel + layerH * 0.45, distValues = smoothDist)
					for (coreIso in coreLoops) {
						val b = loopBounds(coreIso)
						val span = max(b.w, b.h)
						val cx = coreIso.sumOf { it.x } / coreIso.size
						val cy = coreIso.sumOf { it.y } / coreIso.size
						if (span >= baseStep * 1.10) {
							val ang = principalAxisAngle(coreIso)
							val ca = cos(ang); val sa = sin(ang)
							var loProj = Double.POSITIVE_INFINITY; var hiProj = Double.NEGATIVE_INFINITY
							for (q in coreIso) {
								val proj = (q.x - cx) * ca + (q.y - cy) * sa
								if (proj < loProj) loProj = proj
								if (proj > hiProj) hiProj = proj
							}
							val coreLen = (hiProj - loProj) * 0.78
							val segs = max(1, (coreLen / baseStep).roundToInt())
							val coreIds = ArrayList<Int>(segs + 1)
							for (s in 0..segs) {
								val t = -0.5 * coreLen + coreLen * s / segs
								val p = snap(Point(cx + t * ca, cy + t * sa))
								if (inDomain(p, domain) && findNearest(points, p, (baseStep * 0.50).let { it * it }) < 0) {
									coreIds += addPoint(p)
								}
							}
							for (k in 0 until coreIds.size - 1) {
								val a = coreIds[k]; val bId = coreIds[k + 1]
								if (a != bId && !segmentCrossesDomain(points[a], points[bId], domain) &&
									!crossesExistingConstraints(points, a, bId, constraints)
								) {
									constraints += edgeOf(a, bId)
								}
							}
						} else {
							val c = snap(Point(cx, cy))
							if (inDomain(c, domain) && findNearest(points, c, (baseStep * 0.50).let { it * it }) < 0) {
								val _ = addPoint(c)
							}
						}
					}
				}
			}
		}
	} else if (field.maxDist > baseGeom * 2.30 && !hasMajorHole && skeletonFixedCount >= boundaryCount + 3 && constraints.isNotEmpty()) {
		// Multi-width arch / branched shape (e.g. front hair with a wide crown tapering into slender sidebangs):
		// extract contiguous flanking flow arcs ONLY where local half-width exceeds ~2.3*baseGeom (clear of both
		// boundary and medial spine), constraining them as clean flow chains in CDT so wide crowns form
		// neat parallel rows that taper naturally into the single 1D sidebang spines!
		val smoothDist = field.dist.copyOf()
		val blurPasses = (baseGeom * field.scale * 0.25).roundToInt().coerceIn(3, 8)
		boxBlurInside(smoothDist, field.inside, field.gw, field.gh, passes = blurPasses)
		val flankLevel = max(baseGeom * 0.86, field.maxDist * 0.42)
		val flankStep = max(lBase * 0.98, 2.5 * unit)
		val spineClear2 = (min(baseGeom, lBase) * 0.90).let { it * it }
		val bndClear = min(baseGeom, lBase) * 0.70
		val crossSnapTol = max(2.0 * unit, flankStep * 0.25)
		val isoLoops = extractIsoContours(field, flankLevel, distValues = smoothDist, smoothIters = 5)
		for (iso in isoLoops) {
			val len = polylineLength(iso, closed = true)
			if (len < flankStep * 3.0) continue
			val segs = max(6, (len / (flankStep * 0.5)).roundToInt())
			val closed = iso + iso.first()
			val samples = List(segs) { s -> pointAtArcLength(closed, (s.toDouble() / segs) * len) }
			val valid = BooleanArray(segs) { s ->
				val p = samples[s]
				inDomain(p, domain) &&
					field.sampleDist(p.x, p.y) >= bndClear &&
					findNearestInRange(points, p, spineClear2, materialFixedCount, skeletonFixedCount) < 0
			}
			// Extract contiguous valid flanking arcs along the iso-loop.
			val arcs = ArrayList<List<Point>>()
			if (valid.all { it }) {
				arcs += samples
			} else {
				var firstFalse = 0
				while (firstFalse < segs && valid[firstFalse]) firstFalse++
				var cur = ArrayList<Point>()
				for (k in 0 until segs) {
					val idx = (firstFalse + k) % segs
					if (valid[idx]) {
						cur += samples[idx]
					} else if (cur.size >= 3) {
						arcs += cur
						cur = ArrayList()
					} else {
						cur.clear()
					}
				}
				if (cur.size >= 3) arcs += cur
			}
			for (arc in arcs) {
				val arcLen = polylineLength(arc, closed = false)
				if (arcLen < flankStep * 2.15) continue
				val count = max(2, (arcLen / flankStep).roundToInt())
				val rawArcPts = List(count + 1) { s -> snap(pointAtArcLength(arc, arcLen * s / count)) }
				val smoothArcPts = smoothResampledMedialChain(rawArcPts, closed = false, pinStart = true, pinEnd = true, field, domain, iterations = 2)
				val arcIds = ArrayList<Int>(smoothArcPts.size)
				for (p in smoothArcPts) {
					if (!inDomain(p, domain)) continue
					val nearExist = findNearest(points, p, (flankStep * 0.36).let { it * it })
					if (nearExist >= 0) {
						if (arcIds.isEmpty() || arcIds.last() != nearExist) arcIds += nearExist
					} else {
						arcIds += addPoint(p)
					}
				}
				for (k in 0 until arcIds.size - 1) {
					val a = arcIds[k]; val b = arcIds[k + 1]
					if (a != b) {
						addConstraintWithIntersections(points, addPoint, a, b, domain, constraints, crossSnapTol, lockedVerts)
					}
				}
			}
		}
	}
	return freeCandidates
}

/** Gently nudges a medial skeleton point toward any strong local macro material ridge (e.g. lip line, hair highlight). */
internal fun attractToMaterial(p: Point, field: UnifiedField, domain: List<List<Point>>): Point {
	val d = field.sampleDist(p.x, p.y)
	val step = min(d * 0.28, 1.5 / field.scale).coerceAtLeast(1.0)
	var bestP = p
	var bestM = field.sampleActivity(p.x, p.y)
	if (bestM >= 0.095) return p
	for (k in 0 until 8) {
		val ang = k * Math.PI / 4.0
		val cand = Point(p.x + cos(ang) * step, p.y + sin(ang) * step)
		if (!inDomain(cand, domain)) continue
		if (field.sampleDist(cand.x, cand.y) < d * 0.58) continue
		val m = field.sampleActivity(cand.x, cand.y)
		if (m > bestM + 0.045 && m > 0.09) {
			bestM = m
			bestP = Point(p.x + (cand.x - p.x) * 0.45, p.y + (cand.y - p.y) * 0.45)
		}
	}
	return snap(bestP)
}

/**
 * Marching-Squares iso-contour extraction for `distValues == level` using canonical grid-edge IDs.
 * Shared edges between adjacent cells always hash to the exact same integer key -> zero broken/dropped shells!
 */
internal fun extractIsoContours(
	field: UnifiedField,
	level: Double,
	distValues: FloatArray = field.dist,
	smoothIters: Int = 2,
): List<List<Point>> {
	val gw = field.gw; val gh = field.gh
	val d = distValues
	val adj = HashMap<Long, MutableList<Long>>()
	val ptOf = HashMap<Long, Point>()
	fun hEdgeKey(x: Int, y: Int): Long = ((y.toLong() * gw + x) shl 1)
	fun vEdgeKey(x: Int, y: Int): Long = ((y.toLong() * gw + x) shl 1) or 1L
	fun hPoint(x: Int, y: Int, v0: Double, v1: Double): Long {
		val k = hEdgeKey(x, y)
		if (k !in ptOf) {
			val denom = v1 - v0
			val t = if (abs(denom) > 1e-9) ((level - v0) / denom).coerceIn(0.0, 1.0) else 0.5
			ptOf[k] = Point(field.ox + (x + t + 0.5) / field.scale, field.oy + (y + 0.5) / field.scale)
		}
		return k
	}
	fun vPoint(x: Int, y: Int, v0: Double, v1: Double): Long {
		val k = vEdgeKey(x, y)
		if (k !in ptOf) {
			val denom = v1 - v0
			val t = if (abs(denom) > 1e-9) ((level - v0) / denom).coerceIn(0.0, 1.0) else 0.5
			ptOf[k] = Point(field.ox + (x + 0.5) / field.scale, field.oy + (y + t + 0.5) / field.scale)
		}
		return k
	}
	fun link(a: Long, b: Long) {
		if (a == b) return
		adj.getOrPut(a) { ArrayList(2) }.add(b)
		adj.getOrPut(b) { ArrayList(2) }.add(a)
	}
	for (y in 0 until gh - 1) {
		val r0 = y * gw; val r1 = (y + 1) * gw
		for (x in 0 until gw - 1) {
			val v0 = d[r0 + x].toDouble()
			val v1 = d[r0 + x + 1].toDouble()
			val v2 = d[r1 + x + 1].toDouble()
			val v3 = d[r1 + x].toDouble()
			val mask = (if (v0 >= level) 1 else 0) or (if (v1 >= level) 2 else 0) or
				(if (v2 >= level) 4 else 0) or (if (v3 >= level) 8 else 0)
			if (mask == 0 || mask == 15) continue
			when (mask) {
				1, 14 -> link(vPoint(x, y, v0, v3), hPoint(x, y, v0, v1))
				2, 13 -> link(hPoint(x, y, v0, v1), vPoint(x + 1, y, v1, v2))
				3, 12 -> link(vPoint(x, y, v0, v3), vPoint(x + 1, y, v1, v2))
				4, 11 -> link(vPoint(x + 1, y, v1, v2), hPoint(x, y + 1, v3, v2))
				5 -> {
					link(vPoint(x, y, v0, v3), hPoint(x, y + 1, v3, v2))
					link(hPoint(x, y, v0, v1), vPoint(x + 1, y, v1, v2))
				}
				6, 9 -> link(hPoint(x, y, v0, v1), hPoint(x, y + 1, v3, v2))
				7, 8 -> link(vPoint(x, y, v0, v3), hPoint(x, y + 1, v3, v2))
				10 -> {
					link(vPoint(x, y, v0, v3), hPoint(x, y, v0, v1))
					link(vPoint(x + 1, y, v1, v2), hPoint(x, y + 1, v3, v2))
				}
			}
		}
	}
	if (adj.isEmpty()) return emptyList()
	val visited = HashSet<Long>(adj.size)
	val loops = ArrayList<List<Point>>()
	for (start in adj.keys) {
		if (!visited.add(start)) continue
		val loop = ArrayList<Point>()
		var cur = start; var prev = -1L
		while (true) {
			loop += ptOf.getValue(cur)
			val nbs = adj[cur] ?: break
			val next = nbs.firstOrNull { it != prev } ?: break
			if (next == start) {
				if (loop.size >= 4) loops += smoothPolyline(loop, iterations = smoothIters, closed = true)
				break
			}
			if (!visited.add(next)) break
			prev = cur; cur = next
		}
	}
	return loops
}

internal fun boxBlurInside(buf: FloatArray, inside: BooleanArray, gw: Int, gh: Int, passes: Int, scratch: FloatArray? = null) {
	val tmp = if (scratch != null && scratch.size >= buf.size) scratch else FloatArray(buf.size)
	repeat(passes) {
		for (y in 0 until gh) {
			val row = y * gw
			for (x in 0 until gw) {
				val i = row + x
				if (!inside[i]) continue
				var sum = buf[i]; var cnt = 1
				if (x > 0 && inside[i - 1]) { sum += buf[i - 1]; cnt++ }
				if (x + 1 < gw && inside[i + 1]) { sum += buf[i + 1]; cnt++ }
				tmp[i] = sum / cnt
			}
		}
		for (y in 0 until gh) {
			val row = y * gw
			for (x in 0 until gw) {
				val i = row + x
				if (!inside[i]) continue
				var sum = tmp[i]; var cnt = 1
				if (y > 0 && inside[i - gw]) { sum += tmp[i - gw]; cnt++ }
				if (y + 1 < gh && inside[i + gw]) { sum += tmp[i + gw]; cnt++ }
				buf[i] = sum / cnt
			}
		}
	}
}

internal fun rasterizeDomain(domain: List<List<Point>>, ox: Double, oy: Double, scale: Double, gw: Int, gh: Int): BooleanArray {
	val out = rasterizeLoop(domain.first(), ox, oy, scale, gw, gh)
	for (h in 1 until domain.size) {
		val hole = rasterizeLoop(domain[h], ox, oy, scale, gw, gh)
		for (i in out.indices) if (hole[i]) out[i] = false
	}
	return out
}

internal fun rasterizeLoop(loop: List<Point>, ox: Double, oy: Double, scale: Double, gw: Int, gh: Int): BooleanArray {
	val out = BooleanArray(gw * gh)
	val n = loop.size
	val xs = DoubleArray(n)
	for (y in 0 until gh) {
		val py = oy + (y + 0.5) / scale
		var count = 0
		for (i in 0 until n) {
			val a = loop[i]; val b = loop[(i + 1) % n]
			if ((a.y <= py && b.y > py) || (b.y <= py && a.y > py)) {
				val t = (py - a.y) / (b.y - a.y)
				xs[count++] = a.x + t * (b.x - a.x)
			}
		}
		if (count < 2) continue
		for (i in 1 until count) {
			val v = xs[i]; var j = i - 1
			while (j >= 0 && xs[j] > v) { xs[j + 1] = xs[j]; j-- }
			xs[j + 1] = v
		}
		val row = y * gw
		var k = 0
		while (k + 1 < count) {
			val x0 = max(0, ceil((xs[k] - ox) * scale - 0.5).toInt())
			val x1 = min(gw - 1, floor((xs[k + 1] - ox) * scale - 0.5).toInt())
			for (x in x0..x1) out[row + x] = true
			k += 2
		}
	}
	return out
}
