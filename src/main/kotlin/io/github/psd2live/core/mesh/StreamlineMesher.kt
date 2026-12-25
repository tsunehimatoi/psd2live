package io.github.psd2live.core.mesh

import io.github.psd2live.core.AdaptiveMeshGenerator
import io.github.psd2live.core.MeshWrap
import io.github.psd2live.core.RasterMeshCoverage
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshFillParameters
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Unified EDT + Material Field 2D ArtMesh generator.
 *
 * Single general algorithm with no shape-type branching:
 * 1. Dimensionless character + part proportion ruler `L` (unit-scaled, independent of layer names).
 * 2. Unified Euclidean Distance Transform `D(x, y)` + macro Material Activity + Luminance field.
 * 3. Stage 1 — 2D Hessian dark-crease centerlines (rejecting boundary-parallel outer ink echoes,
 *    snapping tips into boundary valleys, locked during relaxation).
 * 4. Stage 2 — Homotopic EDT Medial Skeleton with Union-Find junction clustering and symmetric
 *    thin-hub collapse (closed rings around holes, unbroken center spines on ribbons/limbs,
 *    0D center peaks on narrow-armed radial shapes).
 * 5. Stage 3 — Material-adaptive concentric `D(x, y)` shells on textured wide surfaces, or
 *    symmetric principal-axis sparse lattice on uniform flat 2D interiors.
 * 6. Constrained Delaunay triangulation + crease-locked Laplacian relaxation.
 */
internal object StreamlineMesher {
	private const val SQRT3_2 = 0.8660254037844386
	private const val MAX_INTERIOR_VERTICES = 2000
	private const val MAX_FIELD_GRID = 256.0

	private class BuiltIsland(
		val points: List<Point>,
		val triangles: List<Triangle>,
		val boundary: List<IntArray>,
		val middle: List<IntArray>,
		val inner: List<IntArray>,
		val exposed: List<List<Point>>,
		val structureEdges: IntArray = IntArray(0),
		val edgeBandEdges: IntArray = IntArray(0),
	)

	fun mesh(
		width: Int,
		height: Int,
		rgba: ByteArray,
		alphaThreshold: Int,
		coverAllAlpha: Boolean,
		spacing: Double,
		interiorSpacing: Double,
		outerMargin: Double,
		edgeMode: MeshEdgeMode,
		edgeWidth: Double,
		fillAlgorithm: MeshFillAlgorithm,
		suppressBoundaryDiagonals: Boolean,
		fillParameters: MeshFillParameters,
		unit: Double,
		wrapRadius: Double,
		pslg: PslgParameters = PslgParameters(),
	): AdaptiveMeshGenerator.Result? {
		if (coverAllAlpha) {
			return PslgMesher.mesh(
				width, height, rgba, alphaThreshold, coverAllAlpha = true, spacing, interiorSpacing, outerMargin,
				edgeMode, edgeWidth, fillAlgorithm, suppressBoundaryDiagonals, fillParameters, unit, wrapRadius, pslg,
			)
		}
		val extraction = PslgExtraction.extract(width, height, rgba, alphaThreshold, false, wrapRadius, pslg) ?: return null
		val edgeSpacing = max(2.4 * unit, spacing)
		val effectiveOuterGamma = (pslg.outerFidelity * (6.0 * unit / edgeSpacing).pow(0.45)).coerceIn(0.45, 1.5)
		val rawSilhouette = extraction.decimateBoundaryLoops(pslg, gamma = effectiveOuterGamma, exactTolerance = max(1.0, unit))
		if (rawSilhouette.none { it.kind == PslgLoopKind.OuterIsland }) return null

		val islands = rawSilhouette.map { it.island }.distinct().sorted()
		val byIsland = islands.associateWith { id -> rawSilhouette.filter { it.island == id } }

		val globalPoints = ArrayList<Point>()
		val globalTriangles = ArrayList<Triangle>()
		val globalBoundary = ArrayList<IntArray>()
		val globalMiddle = ArrayList<IntArray>()
		val globalInner = ArrayList<IntArray>()
		val globalStructureEdges = ArrayList<Int>()
		val globalEdgeBandEdges = ArrayList<Int>()
		val completedDomains = ArrayList<List<List<Point>>>()

		for (island in islands) {
			val loops = byIsland.getValue(island)
			val otherDomains = islands.filter { it != island }.map { byIsland.getValue(it).map { l -> l.points } }
			val built = buildIsland(
				rawLoops = loops,
				otherDomains = otherDomains,
				completedDomains = completedDomains,
				pslg = pslg,
				width = width,
				height = height,
				rgba = rgba,
				spacing = edgeSpacing,
				interiorSpacing = max(edgeSpacing, interiorSpacing),
				outerMargin = outerMargin,
				edgeMode = edgeMode,
				edgeWidth = edgeWidth,
				suppressBoundaryDiagonals = suppressBoundaryDiagonals,
				fillParameters = fillParameters,
				unit = unit,
			) ?: buildMinimalFallback(loops) ?: continue

			val shift = globalPoints.size
			globalPoints += built.points
			for (t in built.triangles) globalTriangles += Triangle(t.a + shift, t.b + shift, t.c + shift)
			globalBoundary += built.boundary.map { lp -> IntArray(lp.size) { lp[it] + shift } }
			globalMiddle += built.middle.map { lp -> IntArray(lp.size) { lp[it] + shift } }
			globalInner += built.inner.map { lp -> IntArray(lp.size) { lp[it] + shift } }
			for (v in built.structureEdges) globalStructureEdges += v + shift
			for (v in built.edgeBandEdges) globalEdgeBandEdges += v + shift
			completedDomains += built.exposed
		}
		if (globalTriangles.isEmpty() || globalPoints.size >= 65_535) return null
		return assemble(
			globalPoints, globalTriangles, globalBoundary, globalMiddle, globalInner,
			globalStructureEdges.toIntArray(),
			globalEdgeBandEdges.toIntArray(),
		)
	}

	private fun buildIsland(
		rawLoops: List<PslgLoopGeometry>,
		otherDomains: List<List<List<Point>>>,
		completedDomains: List<List<List<Point>>>,
		pslg: PslgParameters,
		width: Int,
		height: Int,
		rgba: ByteArray,
		spacing: Double,
		interiorSpacing: Double,
		outerMargin: Double,
		edgeMode: MeshEdgeMode,
		edgeWidth: Double,
		suppressBoundaryDiagonals: Boolean,
		fillParameters: MeshFillParameters,
		unit: Double,
	): BuiltIsland? {
		val collisionDomains = otherDomains + completedDomains
		val otherLoops = otherDomains.flatten()

		// 1) Dimensionless character+part proportion ruler L (no raw px, no layer-name semantics).
		val outerPts = rawLoops.first().points
		val area = abs(signedAreaTwice(outerPts)) * 0.5
		val partScale = sqrt(area.coerceAtLeast(1.0))
		val perimeter = polylineLength(outerPts, closed = true)
		val bounds = loopBounds(outerPts)
		val maxSpan = max(bounds.w, bounds.h)

		val densityMul = (spacing / max(6.0 * unit, 1e-6)).coerceIn(0.22, 5.5)
		val interiorMul = (interiorSpacing / max(40.0 * unit, 1e-6)).coerceIn(0.20, 5.5)
		val charFloor = 6.0 * unit
		val meanThickness = (2.0 * area / max(perimeter, 1.0)).coerceAtLeast(charFloor)
		// Dimensionless scale driven by intrinsic area and local cross-section thickness (NEVER perimeter/36,
		// which starved complex jagged/multi-branch silhouettes of vertices!).
		val partGeom = max(partScale * 0.105, maxSpan * 0.042)
		val thicknessCap = meanThickness * 1.30
		val baseGeom = max(charFloor, min(partGeom, thicknessCap))
		val lBase = max(2.2 * unit, baseGeom * densityMul)
		val lInt = max(2.4 * unit, baseGeom * 1.22 * interiorMul)
		val propMargin = when {
			outerMargin <= 1e-4 -> 0.0
			outerMargin <= 1.5 * unit -> min(outerMargin, max(0.85 * unit, min(baseGeom * 0.20, partScale * 0.032)))
			else -> outerMargin
		}

		val sharpAngleDeg = fillParameters.streamline.sharpAngle.toDouble().coerceIn(15.0, 120.0)
		val preparedLoops = rawLoops.map { loop ->
			val clean = resampleLoopClean(
				loop.points,
				step = lBase,
				sharpAngleDeg = sharpAngleDeg,
				unit = unit,
				isOuter = loop.kind == PslgLoopKind.OuterIsland,
				outwardMargin = propMargin,
			)
			PslgLoopGeometry(loop.kind, loop.island, clean)
		}

		// 2) Multi-layer staggered edge bands (DOUBLE / TRIPLE).
		if (edgeMode != MeshEdgeMode.SINGLE && preparedLoops.none { it.points.size < 3 }) {
			val bandRatio = fillParameters.streamline.edgeBandStepRatio.toDouble().coerceIn(0.5, 3.5)
			val stationSpacing = min(lBase, max(4.0 * unit, edgeWidth * bandRatio))
			val interleaved = preparedLoops.map { loop ->
				EdgeBandBuilder.orientInterleaved(
					resampleInterleavedPreservingCorners(loop.points, stationSpacing, sharpAngleDeg),
					loop.kind == PslgLoopKind.OuterIsland,
				)
			}
			val neighborLoops = otherLoops.mapNotNull { if (it.size >= 3) it else null }
			val staggered = EdgeBandBuilder.rowStaggered(edgeMode)
			for (scale in doubleArrayOf(1.0, 0.6, 0.35)) {
				val rows = EdgeBandBuilder.build(interleaved, edgeMode, edgeWidth * scale, neighborLoops) ?: continue
				val exposed = rows.map { it.first() }
				if (!domainsIsolated(exposed, collisionDomains)) continue
				val fillLoops = preparedLoops.mapIndexed { i, lp -> PslgLoopGeometry(lp.kind, lp.island, rows[i].last()) }
				val core = buildUnifiedCore(
					fillLoops, width, height, rgba, baseGeom, lBase, lInt, interiorMul,
					suppressBoundaryDiagonals, fillParameters, unit,
				) ?: continue
				val points = core.mesh.points.toMutableList()
				val triangles = core.mesh.triangles.toMutableList()
				val innerIds = core.loopIds.map { it.copyOf() }
				val rowIds = rows.mapIndexed { idx, loopRows ->
					loopRows.mapIndexed { r, row ->
						if (r == loopRows.lastIndex) innerIds[idx]
						else IntArray(row.size) { k -> points.add(row[k]); points.lastIndex }
					}
				}
				val bandTriangles = ArrayList<Triangle>()
				for (loopRows in rowIds) bandTriangles += EdgeBandBuilder.stripTriangles(loopRows, staggered)
				triangles += bandTriangles
				if (triangles.any { abs(cross(points[it.a], points[it.b], points[it.c])) <= GEOMETRY_EPSILON }) continue
				if (!isManifold(triangles, rowIds.map { it.first() })) continue
				val bandEdgeSet = LinkedHashSet<Edge>(bandTriangles.size * 2)
				for (bt in bandTriangles) {
					bandEdgeSet += edgeOf(bt.a, bt.b)
					bandEdgeSet += edgeOf(bt.b, bt.c)
					bandEdgeSet += edgeOf(bt.c, bt.a)
				}
				val bandEdgePairs = IntArray(bandEdgeSet.size * 2)
				var bp = 0
				for (be in bandEdgeSet) {
					bandEdgePairs[bp++] = be.low
					bandEdgePairs[bp++] = be.high
				}
				return BuiltIsland(
					points = points,
					triangles = triangles,
					boundary = rowIds.map { it.first() },
					middle = if (edgeMode == MeshEdgeMode.TRIPLE) rowIds.map { it[1] } else emptyList(),
					inner = rowIds.map { it.last() },
					exposed = exposed,
					structureEdges = core.structureEdges,
					edgeBandEdges = bandEdgePairs,
				)
			}
		}

		// 3) Single outer envelope with smooth proportional outerMargin inflation.
		val barriers = preparedLoops.map { it.points } + otherLoops
		for (scale in doubleArrayOf(1.0, 0.5, 0.25, 0.1, 0.0)) {
			val outerOff = propMargin * scale
			val holeOff = min(outerOff, outerMargin * scale)
			val translated = preparedLoops.map { loop ->
				val off = if (loop.kind == PslgLoopKind.InnerLake) holeOff else outerOff
				val pts = if (off > 1e-4) offsetLoop(loop.points, -off, barriers) else loop.points
				PslgLoopGeometry(loop.kind, loop.island, pts)
			}
			val exposed = translated.map { it.points }
			if (!domainsIsolated(exposed, collisionDomains)) continue
			if (!validDomain(exposed)) continue
			val core = buildUnifiedCore(
				translated, width, height, rgba, baseGeom, lBase, lInt, interiorMul,
				suppressBoundaryDiagonals, fillParameters, unit,
			) ?: continue
			return BuiltIsland(
				points = core.mesh.points,
				triangles = core.mesh.triangles,
				boundary = core.loopIds.map { it.copyOf() },
				middle = emptyList(),
				inner = emptyList(),
				exposed = exposed,
				structureEdges = core.structureEdges,
			)
		}
		return null
	}

	private class CoreMesh(val mesh: LocalMesh, val loopIds: List<IntArray>, val structureEdges: IntArray = IntArray(0))

	/**
	 * Single unified interior generator for EVERY shape:
	 *   (a) Generalized Medial Skeleton (EDT 0D peaks + 1D thinned ridges, gently attracted to macro material lines)
	 *   (b) Macro Material Protection Streamlines (for large textured surfaces with folds/creases)
	 *   (c) Staggered Concentric EDT Level-Set Shells (dense in textured regions, ultra-sparse in flat regions)
	 *   (d) Adaptive Priority Merge -> Constrained Delaunay -> Gentle Laplacian Relaxation.
	 */
	private fun buildUnifiedCore(
		fillLoops: List<PslgLoopGeometry>,
		width: Int,
		height: Int,
		rgba: ByteArray,
		baseGeom: Double,
		lBase: Double,
		lInt: Double,
		interiorMul: Double,
		suppressBoundaryDiagonals: Boolean,
		fillParameters: MeshFillParameters,
		unit: Double,
	): CoreMesh? {
		val domain = fillLoops.map { it.points }
		val points = ArrayList<Point>()
		val pointIndex = HashMap<Point, Int>()
		fun addPoint(p: Point): Int {
			val s = snap(p)
			return pointIndex.getOrPut(s) { points += s; points.size - 1 }
		}
		val loopIds = fillLoops.map { lp -> IntArray(lp.points.size) { addPoint(lp.points[it]) } }
		val boundaryCount = points.size
		if (loopIds.any { it.size < 3 }) return null

		// Build unified EDT + macro Material field on a bounded grid using intrinsic part scale `baseGeom`
		// so dialing the Backbone/Fill budget up or down scales vertex density cleanly without flipping topology regimes.
		val field = buildUnifiedField(domain, width, height, rgba, baseGeom, unit)
		val constraints = LinkedHashSet<Edge>()

		val outerPts = domain.first()
		val outerArea = abs(signedAreaTwice(outerPts)) * 0.5
		val outerPerim = polylineLength(outerPts, closed = true)
		val majorHoleArea = domain.drop(1).sumOf { abs(signedAreaTwice(it)) * 0.5 }
		val hasMajorHole = domain.size > 1 && majorHoleArea >= outerArea * 0.06
		val isoperimetricRatio = (outerPerim * outerPerim) / (4.0 * Math.PI * outerArea.coerceAtLeast(1.0))
		val hasInteriorShading = field.activityFraction >= 0.055 || field.lumaSpan >= 0.16
		val isComplexWideSheet = isoperimetricRatio >= 1.65 && field.maxDist > baseGeom * 2.4
		val isFlatInterior = !hasInteriorShading && !isComplexWideSheet
		val edgeRatio = fillParameters.poisson.edgeRatio.toDouble().coerceIn(0.5, 4.0)
		val edgeRatioFactor = (2.0 / edgeRatio).coerceIn(0.50, 2.2)
		val maxInteriorVerts = fillParameters.streamline.maxInteriorVertices.coerceIn(100, 4000)
		val creaseSensitivity = fillParameters.streamline.creaseSensitivity.toDouble().coerceIn(0.0, 2.5)
		val effLInt = max(max(2.4 * unit, baseGeom * 0.22), lInt * sqrt(edgeRatioFactor))
		val wideThreshold = baseGeom * 2.35
		// A genuinely wide 2D interior must have both sufficient depth AND a substantial deep interior fraction
		// (slender limbs, ribbons, and pointy star hubs keep their continuous medial skeleton instead).
		val deepFrac = field.countDeepPixels(baseGeom * 1.25).toDouble() / field.insideCount.coerceAtLeast(1)
		val hasWideInterior = field.maxDist > wideThreshold && deepFrac >= 0.34

		// --- Stage 1: Material Crease & Color-Boundary Centerlines FIRST (Hessian dark valleys!) ---
		// Structure extraction runs at intrinsic scale `baseGeom` so creases stay stable across budget changes;
		// vertex sampling & local snapping follow the user's Backbone spacing `lBase`.
		val lockedVerts = HashSet<Int>()
		var addedMaterialStrokes = 0
		if (creaseSensitivity > 0.01 && field.maxDist > baseGeom * 1.15 &&
			(field.activityFraction >= 0.004 || field.lumaSpan >= 0.12) && !hasMajorHole
		) {
			val creases = extractMaterialCreases(field, domain, baseGeom, unit, creaseSensitivity)
			val snapBndR2 = (lBase * 0.72).let { it * it }
			val snapIntR2 = (lBase * 0.42).let { it * it }
			val step = max(lBase * 0.92, 2.5 * unit)
			val crossSnapTol = max(2.0 * unit, step * 0.25)
			for (chain in creases) {
				if (addedMaterialStrokes >= 24) break
				val res = resampleStructurePolyline(chain.points, step, chain.closed, unit)
				if (res.size < 2) continue
				val ids = ArrayList<Int>(res.size)
				for (idx in res.indices) {
					val p = res[idx]
					val isEnd = !chain.closed && (idx == 0 || idx == res.lastIndex)
					val dBnd = distanceToDomain(p, domain)
					// Snap crease tips cleanly onto the nearest boundary vertex when already very close;
					// slightly farther tips (0.50..0.90 * lBase) use forward-tangent boundary anchoring below.
					val nearBnd = findNearestInRange(points, p, snapBndR2, 0, boundaryCount)
					if (nearBnd >= 0 && (isEnd && dBnd < lBase * 0.50 || dBnd < lBase * 0.34)) {
						if (ids.isEmpty() || ids.last() != nearBnd) ids += nearBnd
						continue
					}
					if (!inDomain(p, domain)) continue
					val prevOnChain = if (ids.isNotEmpty()) ids.last() else -1
					val nearInt = findNearestExcluding(points, p, snapIntR2, startIdx = boundaryCount, excludeIdx = prevOnChain)
					val parallelSnap = if (nearInt < 0 && constraints.isNotEmpty() && res.size >= 2) {
						val pA = res[(idx - 1).coerceAtLeast(0)]
						val pB = res[(idx + 1).coerceAtMost(res.lastIndex)]
						val tx = pB.x - pA.x; val ty = pB.y - pA.y
						val tLen = hypot(tx, ty)
						if (tLen > 1e-6) {
							findParallelCreaseVertex(
								points, p, tx / tLen, ty / tLen,
								constraints.toList(),
								maxDist2 = (lBase * 0.34).let { it * it },
								minCos = 0.82,
							)
						} else -1
					} else -1
					val snapped = if (nearInt >= 0) nearInt else parallelSnap
					if (snapped >= 0) {
						if (ids.isEmpty() || ids.last() != snapped) ids += snapped
					} else {
						val id = addPoint(p)
						ids += id
						lockedVerts += id
					}
				}
				// If an open crease endpoint stopped close to a boundary (within 0.85 * lBase), extend it straight ahead into the boundary.
				if (!chain.closed && ids.size >= 2) {
					val firstId = ids.first()
					if (firstId >= boundaryCount && distanceToDomain(points[firstId], domain) < lBase * 0.85) {
						val nb = findBoundaryAnchorAlongDir(points, boundaryCount, firstId, ids[1], lBase * 0.95)
						if (nb >= 0 && !segmentCrossesDomain(points[nb], points[firstId], domain)) {
							ids.add(0, nb)
						}
					}
					val lastId = ids.last()
					if (lastId >= boundaryCount && distanceToDomain(points[lastId], domain) < lBase * 0.85) {
						val nb = findBoundaryAnchorAlongDir(points, boundaryCount, lastId, ids[ids.lastIndex - 1], lBase * 0.95)
						if (nb >= 0 && !segmentCrossesDomain(points[lastId], points[nb], domain)) {
							ids.add(nb)
						}
					}
				}
				var segsAdded = 0
				val segCount = if (chain.closed) ids.size else ids.size - 1
				for (i in 0 until segCount) {
					val a = ids[i]; val b = ids[(i + 1) % ids.size]
					if (a != b && addConstraintWithIntersections(points, ::addPoint, a, b, domain, constraints, crossSnapTol, lockedVerts)) {
						segsAdded++
					}
				}
				if (segsAdded > 0) addedMaterialStrokes++
			}
		}
		val materialFixedCount = points.size
		val materialEdgesSnapshot = constraints.toList()

		// --- Stage 2: Clean Homotopic EDT Medial Skeleton (0D peaks + 1D unbroken rings/spines) ---
		// Runs on ribbons, arches, hollow rings (major holes), and multi-branch shapes (!hasWideInterior or hasMajorHole).
		// Wide 2D surfaces (hasWideInterior && !hasMajorHole, e.g. back hair even with tiny fringe pinholes, skirts, faces)
		// NEVER run spiky full-perimeter medial thinning; they use smooth concentric EDT iso-shells + a clean deep core instead!
		val runSkeleton = !hasWideInterior || hasMajorHole
		if (runSkeleton) {
			val skeleton = extractHomotopicMedialSkeleton(field, domain, baseGeom, unit)
			var addedSkelVerts = 0
			for (chain in skeleton.chains) {
				val step = max(lBase * 0.92, 2.5 * unit)
				val resampled = resampleStructurePolyline(chain.points, step, chain.closed, unit, minTurnDeg = 58.0)
				val smoothed = smoothResampledMedialChain(
					resampled,
					closed = chain.closed,
					pinStart = chain.startPinned,
					pinEnd = chain.endPinned,
					field = field,
					domain = domain,
					iterations = 2,
				)
				val validPts = smoothed.map { attractToMaterial(it, field, domain) }
				// Width-aware 2D minimalism: closed rings and inter-junction bridges are NEVER trimmed;
				// open leaf spines trim narrow serrated tips where boundary edges already form a clean 2-row truss.
				val keptPts = if (chain.closed || chain.isBridge) {
					validPts.filter { inDomain(it, domain) }
				} else {
					val minTipD = max(2.2 * unit, lBase * 0.48)
					var lo = 0; var hi = validPts.lastIndex
					if (!chain.startPinned) {
						while (lo <= hi && (!inDomain(validPts[lo], domain) || field.sampleDist(validPts[lo].x, validPts[lo].y) < minTipD)) lo++
					}
					if (!chain.endPinned) {
						while (hi >= lo && (!inDomain(validPts[hi], domain) || field.sampleDist(validPts[hi].x, validPts[hi].y) < minTipD)) hi--
					}
					if (lo <= hi) validPts.subList(lo, hi + 1).filter { inDomain(it, domain) } else emptyList()
				}
				val ids = ArrayList<Int>(keptPts.size)
				val parallelSnapR2 = (lBase * 1.05).let { it * it }
				for (idx in keptPts.indices) {
					val p = keptPts[idx]
					val prevOnThisChain = if (ids.isNotEmpty()) ids.last() else -1
					// If this medial spine segment runs nearly parallel alongside an existing Stage 1 material crease
					// (within ~0.92*lBase), merge directly onto the material crease instead of detouring beside it in a D-loop!
					// Transverse crossings (e.g. horizontal crown arch crossing vertical hair partings) are NOT merged;
					// they cross cleanly via planar intersection nodes below.
					if (materialEdgesSnapshot.isNotEmpty() && keptPts.size >= 2) {
						val pPrev = keptPts[(idx - 1).coerceAtLeast(0)]
						val pNext = keptPts[(idx + 1).coerceAtMost(keptPts.lastIndex)]
						val tx = pNext.x - pPrev.x; val ty = pNext.y - pPrev.y
						val tLen = hypot(tx, ty)
						if (tLen > 1e-6) {
							val ux = tx / tLen; val uy = ty / tLen
							val parallelTarget = findParallelCreaseVertex(
								points, p, ux, uy, materialEdgesSnapshot, parallelSnapR2, minCos = 0.68,
							)
							if (parallelTarget >= 0) {
								if (ids.isEmpty() || ids.last() != parallelTarget) ids += parallelTarget
								continue
							}
						}
					}
					val mergeR = if (chain.closed) step * 0.30 else step * 0.50
					val nearIdx = findNearestExcluding(points, p, mergeR * mergeR, startIdx = boundaryCount, excludeIdx = prevOnThisChain)
					if (nearIdx >= 0) {
						if (ids.isEmpty() || ids.last() != nearIdx) ids += nearIdx
					} else {
						ids += addPoint(p)
						addedSkelVerts++
					}
				}
				// Trim 1-segment dangling micro-stubs sticking off an already-placed material crease (e.g. when a medial
				// spine merges onto a vertical lock divider and leaves 1 stray vertex poking sideways past the divider).
				if (!chain.closed && ids.size >= 2) {
					if (ids.last() >= materialFixedCount && ids[ids.lastIndex - 1] < materialFixedCount &&
						distance(points[ids.last()], points[ids[ids.lastIndex - 1]]) < lBase * 1.25
					) {
						ids.removeAt(ids.lastIndex)
					}
					if (ids.size >= 2 && ids.first() >= materialFixedCount && ids[1] < materialFixedCount &&
						distance(points[ids.first()], points[ids[1]]) < lBase * 1.25
					) {
						ids.removeAt(0)
					}
				}
				val segCount = if (chain.closed) ids.size else ids.size - 1
				val crossSnapTol = max(2.0 * unit, step * 0.25)
				for (i in 0 until segCount) {
					val a = ids[i]; val b = ids[(i + 1) % ids.size]
					if (a != b) {
						addConstraintWithIntersections(points, ::addPoint, a, b, domain, constraints, crossSnapTol, lockedVerts)
					}
				}
			}
			// 0D EDT peaks (exact center of a star/flower/circle) when no 1D skeleton vertices were placed!
			if (!hasWideInterior && addedSkelVerts == 0) {
				for (peak in skeleton.peaks) {
					val localMerge = min(lBase * 0.55, max(2.5 * unit, field.sampleDist(peak.x, peak.y) * 0.55))
					if (findNearest(points, peak, localMerge * localMerge) < 0 && inDomain(peak, domain)) {
						addPoint(peak)
					}
				}
			}
			// Remove any residual 1-segment dangling Stage 2 micro-stub attached directly to a Stage 1 crease vertex.
			if (materialFixedCount > boundaryCount && constraints.size > materialEdgesSnapshot.size) {
				val degMap = HashMap<Int, MutableList<Edge>>()
				for (e in constraints) {
					degMap.getOrPut(e.low) { ArrayList(2) }.add(e)
					degMap.getOrPut(e.high) { ArrayList(2) }.add(e)
				}
				val stubEdges = ArrayList<Edge>()
				for ((v, inc) in degMap) {
					if (v < materialFixedCount || inc.size != 1) continue
					val e = inc[0]
					val other = if (e.low == v) e.high else e.low
					if (other in boundaryCount until materialFixedCount &&
						distance(points[v], points[other]) < lBase * 1.25
					) {
						stubEdges += e
					}
				}
				for (e in stubEdges) constraints.remove(e)
			}
		}
		val skeletonFixedCount = points.size

		// --- Stage 3: Smooth Concentric EDT Shells + Core Spine (or Symmetric Flat Lattice) ---
		// - Wide flat uniform interiors (flat skin face): minimal principal-axis symmetric honeycomb lattice.
		// - Wide textured/shaded surfaces (back hair, skirts, clothes): smooth concentric EDT shells constrained
		//   as clean nested structural loops (when not already structured by >=2 material creases) + deep core ridge.
		// - Multi-width arches/branches (e.g. front hair with a wide crown + slender sidebangs): flanking EDT flow
		//   shells strictly inside regions much wider than lBase, tapering seamlessly into the 1D sidebang spines!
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
				val ca = cos(angle); val sa = kotlin.math.sin(angle)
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
									val ca = cos(ang); val sa = kotlin.math.sin(ang)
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
											addConstraintWithIntersections(points, ::addPoint, a, bId, domain, constraints, shellCrossSnap, lockedVerts)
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
								val ca = cos(ang); val sa = kotlin.math.sin(ang)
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
									addPoint(c)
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
							addConstraintWithIntersections(points, ::addPoint, a, b, domain, constraints, crossSnapTol, lockedVerts)
						}
					}
				}
			}
		}
		val fixedCount = points.size

		// Merge free shell candidates against fixed points.
		val freeMinDist2 = (lBase * 0.58).let { it * it }
		for (cand in freeCandidates) {
			if (points.size - fixedCount >= maxInteriorVerts) break
			if (findNearest(points, cand, freeMinDist2) >= 0) continue
			addPoint(cand)
		}

		// --- Layer D: Constrained Delaunay + Gentle Relaxation ---
		// NEVER silently drop all constraints on a single bad edge: filter/retry constraints safely!
		var activeConstraints = constraints.toList()
		var mesh = ConstrainedTriangulator.attempt(points, loopIds, activeConstraints).mesh
		if (mesh == null && activeConstraints.isNotEmpty()) {
			// Fall back to skeleton constraints only (keeping red rings & spines 100% topologically continuous).
			val skelOnly = activeConstraints.filter { it.low < skeletonFixedCount && it.high < skeletonFixedCount }
			mesh = ConstrainedTriangulator.attempt(points, loopIds, skelOnly).mesh
			if (mesh != null) activeConstraints = skelOnly
			else {
				mesh = ConstrainedTriangulator.attempt(points, loopIds, emptyList()).mesh
				activeConstraints = emptyList()
			}
		}
		if (mesh == null) return null

		if (points.size > boundaryCount) {
			val relaxIters = if (isFlatInterior && hasWideInterior) 6 else 3
			val relaxed = relaxInteriorVertices(
				LocalMesh(mesh.points.toList(), mesh.triangles),
				boundaryCount = boundaryCount,
				lockedVerts = lockedVerts,
				fixedCount = fixedCount,
				domain = domain,
				field = field,
				lBase = lBase,
				iterations = relaxIters,
			)
			val retri = ConstrainedTriangulator.attempt(relaxed, loopIds, activeConstraints).mesh
			if (retri != null && retri.triangles.none { abs(cross(retri.points[it.a], retri.points[it.b], retri.points[it.c])) <= GEOMETRY_EPSILON }) {
				mesh = retri
			}
		}

		// Prune tiny sliver-causing FREE interior vertices only (NEVER delete boundary or skeleton/ring vertices!).
		val cleanPoints = pruneSliverVertices(LocalMesh(mesh.points.toList(), mesh.triangles), fixedCount, domain, lBase)
		if (cleanPoints.size < mesh.points.size) {
			val retri = ConstrainedTriangulator.attempt(cleanPoints, loopIds, activeConstraints).mesh
			if (retri != null && retri.triangles.none { abs(cross(retri.points[it.a], retri.points[it.b], retri.points[it.c])) <= GEOMETRY_EPSILON }) {
				mesh = retri
			}
		}

		var local = LocalMesh(mesh.points.toList(), mesh.triangles)
		if (local.triangles.any { abs(cross(local.points[it.a], local.points[it.b], local.points[it.c])) <= GEOMETRY_EPSILON }) return null
		if (suppressBoundaryDiagonals) {
			local = splitBoundaryChords(local, loopIds, constraints, loopIds.flatMap { it.toList() }.toSet()) ?: return null
		}
		val structPairs = IntArray(activeConstraints.size * 2)
		var sp = 0
		for (e in activeConstraints) {
			if (e.low in local.points.indices && e.high in local.points.indices) {
				structPairs[sp++] = e.low
				structPairs[sp++] = e.high
			}
		}
		return CoreMesh(local, loopIds, if (sp == structPairs.size) structPairs else structPairs.copyOf(sp))
	}

	private class UnifiedField(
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

	private fun buildUnifiedField(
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
	 * Extracts true single-centerline material creases directly from the unified field via 2D Hessian
	 * luminance-valley detection (zero double-wall echoes!). Boundary-parallel outer ink outlines
	 * (whose entire span stays near the silhouette) are filtered out, while interior creases (finger
	 * dividers, iris rings, plaid/cloth folds) are thinned and traced by the exact same `traceSkeletonChains`.
	 */
	private fun extractMaterialCreases(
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

	private class SkeletonChain(
		val points: List<Point>,
		val closed: Boolean,
		val startPinned: Boolean = false,
		val endPinned: Boolean = false,
	) {
		val isBridge: Boolean get() = startPinned && endPinned
	}
	private class MedialSkeleton(val chains: List<SkeletonChain>, val peaks: List<Point>)

	/**
	 * Extracts the generalized medial skeleton via topology-preserving homotopic thinning directly on the
	 * connected solid mask `field.inside`:
	 * - Mathematically guaranteed 100% unbroken closed mid-rings around holes (mouths/collars),
	 * - Mathematically guaranteed 100% unbroken center spines on fingers/eyebrows/hair strands/ribbons,
	 * - Prominent 0D local distance maxima (centers of stars, flowers, circles).
	 */
	private fun extractHomotopicMedialSkeleton(
		field: UnifiedField,
		domain: List<List<Point>>,
		lBase: Double,
		unit: Double,
	): MedialSkeleton {
		val gw = field.gw; val gh = field.gh
		val dist = field.dist; val inside = field.inside
		if (field.maxDist < max(2.6 * unit, lBase * 0.30)) return MedialSkeleton(emptyList(), emptyList())

		// 1) Detect prominent 0D local maxima (centers of stars, circles, palms).
		val peaks = ArrayList<Point>()
		val peakFloor = max(3.0 * unit, field.maxDist * 0.58)
		val rad = max(2, (lBase * 0.32 * field.scale).roundToInt().coerceIn(2, 8))
		data class PeakCand(val p: Point, val d: Double)
		val peakCands = ArrayList<PeakCand>()
		for (y in rad until gh - rad) {
			val row = y * gw
			for (x in rad until gw - rad) {
				val i = row + x
				if (!inside[i] || dist[i] < peakFloor) continue
				val v = dist[i]
				var isMax = true
				outer@ for (dy in -rad..rad) {
					val r2 = (y + dy) * gw
					for (dx in -rad..rad) {
						if (dx == 0 && dy == 0) continue
						if (dist[r2 + x + dx] > v + 1e-4f) { isMax = false; break@outer }
					}
				}
				if (isMax) {
					val p = Point(field.ox + (x + 0.5) / field.scale, field.oy + (y + 0.5) / field.scale)
					peakCands += PeakCand(p, v.toDouble())
				}
			}
		}
		peakCands.sortByDescending { it.d }
		val peakSep2 = (lBase * 0.85).let { it * it }
		for (pc in peakCands) {
			if (findNearest(peaks, pc.p, peakSep2) < 0 && inDomain(pc.p, domain)) peaks += pc.p
			if (peaks.size >= 6) break
		}

		// 2) Topology-preserving homotopic thinning directly on the connected solid mask -> ZERO breaks!
		val skel = inside.copyOf()
		thinSkeleton(skel, gw, gh, maxIters = 128)
		removeRedundantLCorners(skel, gw, gh)

		val chains = traceSkeletonChains(skel, field, lBase, isMedialSkeleton = true)
		return MedialSkeleton(chains, peaks)
	}

	/**
	 * Removes redundant 3-pixel cliques (L-corners AND 8-adjacent triangles where a pixel's two neighbors
	 * are already 8-adjacent to each other), converting thinned curves/loops into pure deg-2 chains & cycles
	 * with ZERO false deg>=3 junctions!
	 */
	private fun removeRedundantLCorners(mask: BooleanArray, gw: Int, gh: Int) {
		val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
		val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
		fun isSimple(i: Int): Boolean {
			val x = i % gw; val y = i / gw
			val n = BooleanArray(8)
			n[0] = mask[(y - 1) * gw + x]
			n[1] = mask[(y - 1) * gw + x + 1]
			n[2] = mask[y * gw + x + 1]
			n[3] = mask[(y + 1) * gw + x + 1]
			n[4] = mask[(y + 1) * gw + x]
			n[5] = mask[(y + 1) * gw + x - 1]
			n[6] = mask[y * gw + x - 1]
			n[7] = mask[(y - 1) * gw + x - 1]
			var transitions = 0
			for (k in 0 until 8) if (!n[k] && n[(k + 1) % 8]) transitions++
			return transitions == 1
		}
		repeat(3) {
			var changed = false
			for (y in 1 until gh - 1) {
				val row = y * gw
				for (x in 1 until gw - 1) {
					val i = row + x
					if (!mask[i]) continue
					val n = mask[i - gw]; val s = mask[i + gw]; val w = mask[i - 1]; val e = mask[i + 1]
					val isL = (n && e) || (e && s) || (s && w) || (w && n)
					// Also catch any deg==2 pixel whose two neighbors are already 8-adjacent (1px triangle bump on a ring/spine!)
					var isTriBump = false
					if (!isL) {
						var nb1 = -1; var nb2 = -1; var cnt = 0
						for (d in 0 until 8) {
							val v = (y + dy[d]) * gw + (x + dx[d])
							if (mask[v]) {
								if (cnt == 0) nb1 = v else if (cnt == 1) nb2 = v
								cnt++
							}
						}
						if (cnt == 2) {
							val ax = nb1 % gw; val ay = nb1 / gw
							val bx = nb2 % gw; val by = nb2 / gw
							if (abs(ax - bx) <= 1 && abs(ay - by) <= 1) isTriBump = true
						}
					}
					if ((isL || isTriBump) && isSimple(i)) {
						mask[i] = false
						changed = true
					}
				}
			}
			if (!changed) return
		}
	}

	/**
	 * Traces the thinned skeleton as a clean topological graph:
	 *   1. Extracts maximal deg==2 chains + pure cycles.
	 *   2. Uses Union-Find to cluster adjacent/nearby junction pixels (deg >= 3 connected by bridges <= tinyContract)
	 *      into single logical junction nodes at their centroid (eliminating 2-pixel bridge webs & red-dot clumps).
	 *   3. Iteratively drops micro-loops/parallel micro-diamonds, contracts deg==2 nodes into single unbroken chains
	 *      or pure closed cycles, and prunes short leaf spurs (deg==1 -> deg>=3) while NEVER dropping real bridges.
	 */
	private fun traceSkeletonChains(
		ridge: BooleanArray,
		field: UnifiedField,
		lBase: Double,
		isMedialSkeleton: Boolean = true,
		valley: FloatArray? = null,
		weakCreaseFloor: Double = 0.0,
	): List<SkeletonChain> {
		val gw = field.gw; val gh = field.gh
		val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
		val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
		val dOff = intArrayOf(-gw - 1, -gw, -gw + 1, -1, 1, gw - 1, gw, gw + 1)
		val deg = IntArray(ridge.size)
		var ridgeCap = 256
		var ridgePixels = IntArray(ridgeCap)
		var ridgeCount = 0
		for (y in 1 until gh - 1) {
			val row = y * gw
			for (x in 1 until gw - 1) {
				val i = row + x
				if (!ridge[i]) continue
				var c = 0
				for (d in 0 until 8) if (ridge[i + dOff[d]]) c++
				deg[i] = c
				if (c > 0) {
					if (ridgeCount >= ridgeCap) {
						ridgeCap = ridgeCap shl 1
						ridgePixels = ridgePixels.copyOf(ridgeCap)
					}
					ridgePixels[ridgeCount++] = i
				}
			}
		}

		fun edgeKey(a: Int, b: Int): Long = if (a < b) (a.toLong() shl 32) or b.toLong() else (b.toLong() shl 32) or a.toLong()
		// 8-bit per-pixel directed-edge visited mask (direction d has opposite 7 - d). Zero Long/ArrayList boxing.
		val visitedDir = ByteArray(ridge.size)
		val ox = field.ox; val oy = field.oy; val invScale = 1.0 / field.scale
		fun toPoint(id: Int) = Point(ox + (id % gw + 0.5) * invScale, oy + (id / gw + 0.5) * invScale)
		fun tryMarkEdge(u: Int, d: Int, v: Int): Boolean {
			val bit = 1 shl d
			val vu = visitedDir[u].toInt()
			if ((vu and bit) != 0) return false
			visitedDir[u] = (vu or bit).toByte()
			visitedDir[v] = (visitedDir[v].toInt() or (1 shl (7 - d))).toByte()
			return true
		}
		fun findNextDeg2(cur: Int, prev: Int): Int {
			val cx = cur % gw; val cy = cur / gw
			for (d in 0 until 8) {
				val nx = cx + dx[d]; val ny = cy + dy[d]
				if (nx in 0 until gw && ny in 0 until gh) {
					val v = cur + dOff[d]
					if (ridge[v] && v != prev) return d
				}
			}
			return -1
		}

		class GraphEdge(
			var u: Int,
			var v: Int,
			var path: MutableList<Point>,
			var closed: Boolean = false,
			var alive: Boolean = true,
		) {
			private var cachedLen: Double = -1.0
			fun invalidateLength() { cachedLen = -1.0 }
			fun length(): Double {
				val c = cachedLen
				if (c >= 0.0) return c
				val computed = polylineLength(path, closed)
				cachedLen = computed
				return computed
			}
		}

		val gEdges = ArrayList<GraphEdge>()
		var seqBuf = IntArray(64)
		// 1) Extract all maximal chains starting from non-deg-2 pixels (endpoints & junctions).
		for (ri in 0 until ridgeCount) {
			val start = ridgePixels[ri]
			if (deg[start] == 2) continue
			val sx = start % gw; val sy = start / gw
			for (d in 0 until 8) {
				val nx = sx + dx[d]; val ny = sy + dy[d]
				if (nx !in 0 until gw || ny !in 0 until gh) continue
				val nb = start + dOff[d]
				if (!ridge[nb]) continue
				if (!tryMarkEdge(start, d, nb)) continue
				var seqLen = 0
				seqBuf[seqLen++] = start
				var prev = start; var cur = nb
				seqBuf[seqLen++] = cur
				while (deg[cur] == 2) {
					val nd = findNextDeg2(cur, prev)
					if (nd < 0) break
					val next = cur + dOff[nd]
					if (!tryMarkEdge(cur, nd, next)) break
					prev = cur; cur = next
					if (seqLen >= seqBuf.size) seqBuf = seqBuf.copyOf(seqBuf.size shl 1)
					seqBuf[seqLen++] = cur
				}
				val pts = ArrayList<Point>(seqLen)
				for (i in 0 until seqLen) pts.add(toPoint(seqBuf[i]))
				gEdges += GraphEdge(start, cur, pts, closed = false)
			}
		}
		// 2) Extract pure closed cycles (every pixel has deg == 2).
		//    ONLY mark `closed = true` when the walk actually returns to `start` (never connect open dead ends with a chord!).
		for (ri in 0 until ridgeCount) {
			val start = ridgePixels[ri]
			if (deg[start] != 2) continue
			val sx = start % gw; val sy = start / gw
			var firstDir = -1
			var firstNb = -1
			for (d in 0 until 8) {
				val nx = sx + dx[d]; val ny = sy + dy[d]
				if (nx in 0 until gw && ny in 0 until gh) {
					val v = start + dOff[d]
					if (ridge[v]) { firstDir = d; firstNb = v; break }
				}
			}
			if (firstDir < 0 || !tryMarkEdge(start, firstDir, firstNb)) continue
			var seqLen = 0
			seqBuf[seqLen++] = start
			var prev = start; var cur = firstNb
			while (cur != start) {
				if (seqLen >= seqBuf.size) seqBuf = seqBuf.copyOf(seqBuf.size shl 1)
				seqBuf[seqLen++] = cur
				val nd = findNextDeg2(cur, prev)
				if (nd < 0) break
				val next = cur + dOff[nd]
				if (!tryMarkEdge(cur, nd, next)) break
				prev = cur; cur = next
			}
			if (cur == start && seqLen >= 4) {
				val pts = ArrayList<Point>(seqLen)
				for (i in 0 until seqLen) pts.add(toPoint(seqBuf[i]))
				gEdges += GraphEdge(-1, -1, pts, closed = true)
			} else if (seqLen >= 3) {
				val pts = ArrayList<Point>(seqLen)
				for (i in 0 until seqLen) pts.add(toPoint(seqBuf[i]))
				gEdges += GraphEdge(seqBuf[0], seqBuf[seqLen - 1], pts, closed = false)
			}
		}

		// 3) Union-Find clustering of adjacent/nearby junction pixels (deg >= 3) connected by short bridges.
		//    On medial skeletons this merges nearby trunk Y-junctions; on material creases it stays strictly
		//    at pixel-staircase scale (~4 grid px) so real parallel seams (e.g. top & bottom of a hem stripe)
		//    and the perpendicular creases crossing between them are NEVER collapsed together!
		val tinyContract = if (isMedialSkeleton) {
			max(3.5 / field.scale, lBase * 0.60)
		} else {
			min(lBase * 0.25, 4.0 / field.scale)
		}
		val minLoopPerim = lBase * 1.55
		val spurMaxLen = max(lBase * 1.15, min(field.maxDist * 0.72, lBase * 1.85))
		val ufParent = HashMap<Int, Int>()
		fun find(x: Int): Int {
			var r = x
			while (ufParent.getOrDefault(r, r) != r) r = ufParent.getValue(r)
			var c = x
			while (c != r) {
				val next = ufParent.getOrDefault(c, c)
				ufParent[c] = r
				c = next
			}
			return r
		}
		fun union(a: Int, b: Int) {
			val ra = find(a); val rb = find(b)
			if (ra != rb) ufParent[rb] = ra
		}
		for (e in gEdges) {
			if (!e.alive || e.closed || e.u == e.v) continue
			if (deg[e.u] >= 3 && deg[e.v] >= 3 && e.length() <= tinyContract) {
				union(e.u, e.v)
			}
		}
		// Compute centroid for each merged junction cluster and remap endpoints cleanly.
		val clusterPts = HashMap<Int, MutableList<Point>>()
		for (k in ufParent.keys) {
			clusterPts.getOrPut(find(k)) { ArrayList() }.add(toPoint(k))
		}
		val clusterCenter = HashMap<Int, Point>(clusterPts.size)
		for ((root, pts) in clusterPts) {
			clusterCenter[root] = Point(pts.sumOf { it.x } / pts.size, pts.sumOf { it.y } / pts.size)
		}
		for (e in gEdges) {
			if (!e.alive || e.closed) continue
			val ru = find(e.u); val rv = find(e.v)
			if (ru == rv && e.length() < minLoopPerim) {
				e.alive = false
				continue
			}
			e.u = ru; e.v = rv
			var endpointsChanged = false
			clusterCenter[ru]?.let { if (e.path.isNotEmpty()) { e.path[0] = it; endpointsChanged = true } }
			clusterCenter[rv]?.let { if (e.path.isNotEmpty()) { e.path[e.path.lastIndex] = it; endpointsChanged = true } }
			if (endpointsChanged) e.invalidateLength()
		}

		// 4) Clean fixed-point simplification on the clustered graph:
		//    (a) Drop tiny self-loops & deduplicate short parallel multi-edges (2-edge micro-diamonds).
		//    (b) Contract any node of topological degree 2 into one continuous chain or pure closed cycle.
		//    (c) Prune the shortest leaf spur (deg-1 -> deg>=3) below spurMaxLen.
		fun incidentMap(): HashMap<Int, MutableList<GraphEdge>> {
			val map = HashMap<Int, MutableList<GraphEdge>>()
			for (e in gEdges) {
				if (!e.alive || e.closed) continue
				map.getOrPut(e.u) { ArrayList(3) }.add(e)
				if (e.v != e.u) map.getOrPut(e.v) { ArrayList(3) }.add(e)
				else map.getOrPut(e.u) { ArrayList(3) }.add(e)
			}
			return map
		}

		var changed = true
		while (changed) {
			changed = false
			val inc = incidentMap()

			// (a) Drop tiny self-loops AND collapse short parallel multi-edges (micro-diamonds between same u,v).
			for (e in gEdges) {
				if (e.alive && !e.closed && e.u == e.v && e.length() < minLoopPerim) {
					e.alive = false
					changed = true
				}
			}
			if (changed) continue

			val pairMap = HashMap<Long, GraphEdge>()
			for (e in gEdges) {
				if (!e.alive || e.closed || e.u == e.v) continue
				val pk = edgeKey(e.u, e.v)
				val prev = pairMap[pk]
				if (prev != null && e.length() + prev.length() < minLoopPerim) {
					// Tiny 2-edge diamond cycle: keep only the shorter direct edge.
					if (e.length() < prev.length()) { prev.alive = false; pairMap[pk] = e }
					else e.alive = false
					changed = true
					break
				}
				pairMap[pk] = e
			}
			if (changed) continue

			// (b) Contract any node of topological degree 2 into one continuous chain or pure closed cycle.
			var contractedAny = false
			for ((node, list) in inc) {
				if (list.size != 2) continue
				val e1 = list[0]; val e2 = list[1]
				if (!e1.alive || !e2.alive) continue
				if (e1 === e2) {
					if (e1.path.size > 1 && distance(e1.path.first(), e1.path.last()) < 1e-6) {
						e1.path.removeAt(e1.path.lastIndex)
					}
					e1.u = -1; e1.v = -1; e1.closed = true
					e1.invalidateLength()
					changed = true
					contractedAny = true
					break
				}
				val e1Forward = e1.v == node
				val o1 = if (e1Forward) e1.u else e1.v
				val e2Forward = e2.u == node
				val o2 = if (e2Forward) e2.v else e2.u
				val p1: MutableList<Point> = if (e1Forward) e1.path else {
					e1.path.reverse()
					e1.path
				}
				val p2Size = e2.path.size
				if (p2Size > 1) {
					if (e2Forward) {
						for (k in 1 until p2Size) p1.add(e2.path[k])
					} else {
						for (k in p2Size - 2 downTo 0) p1.add(e2.path[k])
					}
				}
				e1.u = o1; e1.v = o2; e1.path = p1
				e1.invalidateLength()
				e2.alive = false
				changed = true
				contractedAny = true
				// Update incident list at o2 in-place so chained degree-2 nodes contract in one pass.
				val listO2 = inc[o2]
				if (listO2 != null) {
					for (k in listO2.indices) {
						if (listO2[k] === e2) { listO2[k] = e1; break }
					}
				}
				if (o1 == o2) break
			}
			if (contractedAny) continue

			// (c) Symmetric radial star-hub check BEFORE single-spur pruning:
			//     If a single compact radial hub has 3..6 symmetric, straight, thin tapered spikes (e.g. a 4-point star),
			//     collapse it symmetrically so the 0D EDT center peak represents the hub cleanly (never half-pruning into an L!).
			//     Curved locks, asymmetric forked bodies/tails, and multi-junction trees ALWAYS keep their full spines!
			var collapsedStar = false
			run {
				val visitedNodes = HashSet<Int>()
				for (startNode in inc.keys) {
					if (!visitedNodes.add(startNode)) continue
					val compNodes = ArrayList<Int>()
					val compEdges = LinkedHashSet<GraphEdge>()
					val q = ArrayDeque<Int>()
					q += startNode
					while (q.isNotEmpty()) {
						val cur = q.removeFirst()
						compNodes += cur
						for (e in inc[cur].orEmpty()) {
							if (!e.alive || e.closed) continue
							compEdges += e
							val nxt = if (e.u == cur) e.v else e.u
							if (visitedNodes.add(nxt)) q += nxt
						}
					}
					if (compEdges.size < 3 || compEdges.size != compNodes.size - 1) continue
					var leafCount = 0
					var bridgeCount = 0
					var allArmsRadialThin = true
					var allBridgesShort = true
					var minArmLen = Double.POSITIVE_INFINITY
					var maxArmLen = 0.0
					val thinCap = max(lBase * 0.85, field.maxDist * 0.58)
					val bridgeCap = max(lBase * 0.90, field.maxDist * 1.10)
					for (e in compEdges) {
						val du = inc[e.u]?.size ?: 0
						val dv = inc[e.v]?.size ?: 0
						val len = e.length()
						if (du == 1 || dv == 1) {
							leafCount++
							if (len < minArmLen) minArmLen = len
							if (len > maxArmLen) maxArmLen = len
							val avgD = if (e.path.isNotEmpty()) e.path.sumOf { field.sampleDist(it.x, it.y) } / e.path.size else 0.0
							val chord = if (e.path.size >= 2) distance(e.path.first(), e.path.last()) else 0.0
							val straightness = if (len > 1e-6) chord / len else 1.0
							if (avgD >= thinCap || straightness < 0.88) allArmsRadialThin = false
						} else {
							bridgeCount++
							if (len > bridgeCap) allBridgesShort = false
						}
					}
					val symmetricArms = minArmLen > 1e-6 && maxArmLen <= minArmLen * 2.1
					if (leafCount in 3..6 && bridgeCount <= 2 && allArmsRadialThin && allBridgesShort && symmetricArms) {
						for (e in compEdges) e.alive = false
						collapsedStar = true
						changed = true
						break
					}
				}
			}
			if (collapsedStar) continue

			fun edgeStrength(e: GraphEdge): Double {
				val vArr = valley ?: return 1.0
				if (e.path.isEmpty()) return 0.0
				var s = 0.0
				for (p in e.path) {
					val gx = ((p.x - field.ox) * field.scale - 0.5).roundToInt().coerceIn(0, gw - 1)
					val gy = ((p.y - field.oy) * field.scale - 0.5).roundToInt().coerceIn(0, gh - 1)
					s += vArr[gy * gw + gx]
				}
				return s / e.path.size
			}

			val tanWindow = max(5.0 / field.scale, lBase * 0.35)
			fun outgoingUnitTangent(e: GraphEdge, node: Int): Point? {
				val pts = if (e.u == node) e.path else e.path.asReversed()
				if (pts.size < 2) return null
				val origin = pts.first()
				var acc = 0.0
				var target = pts.last()
				for (k in 1 until pts.size) {
					acc += distance(pts[k - 1], pts[k])
					if (acc >= tanWindow) { target = pts[k]; break }
				}
				val dx = target.x - origin.x; val dy = target.y - origin.y
				val len = hypot(dx, dy)
				return if (len > 1e-6) Point(dx / len, dy / len) else null
			}

			var bestSpur: GraphEdge? = null
			var bestLen = Double.POSITIVE_INFINITY
			for (e in gEdges) {
				if (!e.alive || e.closed || e.u == e.v) continue
				val du = inc[e.u]?.size ?: 0
				val dv = inc[e.v]?.size ?: 0
				val junc = when {
					du == 1 && dv >= 3 -> e.v
					dv == 1 && du >= 3 -> e.u
					else -> -1
				}
				if (junc < 0) continue
				val juncPt = clusterCenter[junc] ?: toPoint(junc)
				val juncR = field.sampleDist(juncPt.x, juncPt.y)
				val incList = inc[junc].orEmpty()
				val maxIncLen = incList.maxOfOrNull { it.length() } ?: 0.0
				val len = e.length()
				val chord = if (e.path.size >= 2) distance(e.path.first(), e.path.last()) else len
				val shouldPrune = if (isMedialSkeleton) {
					// Blum medial-axis stability: real anatomical branches extend well past the junction's inscribed ball;
					// boundary-corner / sawtooth spurs stay within ~1.35..1.85 * R_junction.
					val localSpurLimit = min(spurMaxLen * 1.35, max(lBase * 1.10, juncR * 1.35))
					val isSawtoothTwig = chord < juncR * 1.85 && len < lBase * 2.15
					(len < localSpurLimit || isSawtoothTwig) && len < maxIncLen * 0.65
				} else {
					// On material creases, boundary-reaching arms & collinear crossing continuations are REAL seams
					// (e.g. a hem stripe reaching the outer edge or a pleat crossing the hem to the bottom contour).
					// Only dead-end weak shadow whiskers poking into open interior are pruned!
					val te = outgoingUnitTangent(e, junc)
					val hasCollinearPartner = te != null && incList.any { other ->
						if (other === e || !other.alive || other.closed) false
						else {
							val to = outgoingUnitTangent(other, junc)
							to != null && (te.x * to.x + te.y * to.y) <= -0.78
						}
					}
					val tipPt = if (e.u == junc) e.path.last() else e.path.first()
					val tipD = field.sampleDist(tipPt.x, tipPt.y)
					val reachesBoundary = tipD <= lBase * 0.95
					when {
						hasCollinearPartner -> len < lBase * 0.30
						reachesBoundary -> len < lBase * 0.45
						else -> {
							// Compare dead-end interior whiskers against the intrinsic crease floor (never against an unrelated
							// high-contrast crossing seam, which would wrongly prune a real dark-fabric pleat hitting a white hem!).
							(len < lBase * 1.45 || (len < lBase * 2.5 && valley != null && weakCreaseFloor > 0.0 && edgeStrength(e) < weakCreaseFloor)) &&
								len < maxIncLen * 0.65
						}
					}
				}
				if (shouldPrune && len < bestLen) {
					bestLen = len
					bestSpur = e
				}
			}
			if (bestSpur != null) {
				bestSpur.alive = false
				changed = true
			}
		}

		// Record junction nodes (deg >= 3) BEFORE collinear crossing pairing so T-branches remain anchored
		// to their crossing streamline even after the two collinear arms merge straight through the junction.
		val prePairingJunctions = HashSet<Int>()
		for ((node, list) in incidentMap()) {
			if (list.size >= 3) prePairingJunctions += node
		}

		// 5) On material creases, perform collinear tangent-continuous streamline pairing at crossings (+ / T junctions):
		//    orthogonal material lines (e.g. horizontal hem stripe crossing a vertical skirt pleat) continue smoothly
		//    straight through the junction as long unbroken streamlines instead of kinking or getting pulled off course!
		if (!isMedialSkeleton) {
			val tanWindow = max(5.0 / field.scale, lBase * 0.35)
			fun outgoingUnitTangent(e: GraphEdge, node: Int): Point? {
				val pts = if (e.u == node) e.path else e.path.asReversed()
				if (pts.size < 2) return null
				val origin = pts.first()
				var acc = 0.0
				var target = pts.last()
				for (k in 1 until pts.size) {
					acc += distance(pts[k - 1], pts[k])
					if (acc >= tanWindow) { target = pts[k]; break }
				}
				val dx = target.x - origin.x; val dy = target.y - origin.y
				val len = hypot(dx, dy)
				return if (len > 1e-6) Point(dx / len, dy / len) else null
			}
			var paired = true
			while (paired) {
				paired = false
				val inc = incidentMap()
				for ((node, list) in inc) {
					if (list.size < 3) continue
					val live = list.filter { it.alive && !it.closed && it.u != it.v }
					if (live.size < 2) continue
					var bestA: GraphEdge? = null
					var bestB: GraphEdge? = null
					var bestDot = -0.78 // requires collinear continuation (deflection <= ~38 deg)
					for (i in live.indices) {
						val ta = outgoingUnitTangent(live[i], node) ?: continue
						for (j in i + 1 until live.size) {
							val tb = outgoingUnitTangent(live[j], node) ?: continue
							val dot = ta.x * tb.x + ta.y * tb.y
							if (dot < bestDot) {
								bestDot = dot
								bestA = live[i]
								bestB = live[j]
							}
						}
					}
					if (bestA != null && bestB != null) {
						val p1 = if (bestA.v == node) bestA.path else bestA.path.asReversed().toMutableList()
						val o1 = if (bestA.v == node) bestA.u else bestA.v
						val p2 = if (bestB.u == node) bestB.path else bestB.path.asReversed().toMutableList()
						val o2 = if (bestB.u == node) bestB.v else bestB.u
						val merged = ArrayList<Point>(p1.size + p2.size)
						merged.addAll(p1)
						if (p2.size > 1) merged.addAll(p2.subList(1, p2.size))
						bestA.u = o1; bestA.v = o2; bestA.path = merged
						bestA.invalidateLength()
						bestB.alive = false
						paired = true
						break
					}
				}
				// Contract any degree-2 junction left behind after pairing a 4-way crossing into its second long streamline!
				if (paired) {
					val inc2 = incidentMap()
					for ((node, list) in inc2) {
						if (list.size != 2) continue
						val e1 = list[0]; val e2 = list[1]
						if (!e1.alive || !e2.alive || e1 === e2) continue
						val p1 = if (e1.v == node) e1.path else e1.path.asReversed().toMutableList()
						val o1 = if (e1.v == node) e1.u else e1.v
						val p2 = if (e2.u == node) e2.path else e2.path.asReversed().toMutableList()
						val o2 = if (e2.u == node) e2.v else e2.u
						val merged = ArrayList<Point>(p1.size + p2.size)
						merged.addAll(p1)
						if (p2.size > 1) merged.addAll(p2.subList(1, p2.size))
						e1.u = o1; e1.v = o2; e1.path = merged
						e1.invalidateLength()
						e2.alive = false
						break
					}
				}
			}
		}

		// 6) Convert surviving edges & cycles into corner-preserving smoothed SkeletonChains.
		val finalInc = incidentMap()
		val rawChains = ArrayList<SkeletonChain>()
		val smoothChordWindow = max(3.0 / field.scale, lBase * 0.28)
		val smoothCornerGap = max(3.0 / field.scale, lBase * 0.30)
		val smoothIters = if (isMedialSkeleton) {
			(lBase * field.scale * 0.55).roundToInt().coerceIn(8, 28)
		} else 3
		for (e in gEdges) {
			if (!e.alive) continue
			if (e.closed) {
				if (e.path.size >= 4) {
					val pts = smoothPolylinePreservingCorners(e.path, iterations = smoothIters, closed = true, smoothChordWindow, smoothCornerGap)
					if (polylineLength(pts, closed = true) >= lBase * 1.6) {
						rawChains += SkeletonChain(pts, closed = true)
					}
				}
			} else {
				val isSelfLoop = e.u == e.v && e.path.size >= 5
				val cleanPath = if (isSelfLoop && distance(e.path.first(), e.path.last()) < 1e-6) {
					e.path.dropLast(1)
				} else e.path
				val pts = smoothPolylinePreservingCorners(cleanPath, iterations = smoothIters, closed = isSelfLoop, smoothChordWindow, smoothCornerGap)
				val len = polylineLength(pts, closed = isSelfLoop)
				val startPinned = (finalInc[e.u]?.size ?: 0) >= 2 || e.u in prePairingJunctions
				val endPinned = (finalInc[e.v]?.size ?: 0) >= 2 || e.v in prePairingJunctions
				val isBridge = startPinned && endPinned
				val minEmitLen = if (!isMedialSkeleton && (startPinned || endPinned)) lBase * 0.50 else lBase * 0.85
				if (isBridge || len >= minEmitLen) {
					rawChains += SkeletonChain(pts, closed = isSelfLoop, startPinned = startPinned, endPinned = endPinned)
				}
			}
		}
		return rawChains
	}

	/** Gently nudges a medial skeleton point toward any strong local macro material ridge (e.g. lip line, hair highlight). */
	private fun attractToMaterial(p: Point, field: UnifiedField, domain: List<List<Point>>): Point {
		val d = field.sampleDist(p.x, p.y)
		val step = min(d * 0.28, 1.5 / field.scale).coerceAtLeast(1.0)
		var bestP = p
		var bestM = field.sampleActivity(p.x, p.y)
		if (bestM >= 0.095) return p
		for (k in 0 until 8) {
			val ang = k * Math.PI / 4.0
			val cand = Point(p.x + cos(ang) * step, p.y + kotlin.math.sin(ang) * step)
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
	private fun extractIsoContours(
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

	private fun relaxInteriorVertices(
		mesh: LocalMesh,
		boundaryCount: Int,
		lockedVerts: Set<Int>,
		fixedCount: Int,
		domain: List<List<Point>>,
		field: UnifiedField,
		lBase: Double,
		iterations: Int,
	): List<Point> {
		val pts = mesh.points.toMutableList()
		val adj = Array(pts.size) { ArrayList<Int>(6) }
		for (t in mesh.triangles) {
			if (t.a >= boundaryCount) { adj[t.a] += t.b; adj[t.a] += t.c }
			if (t.b >= boundaryCount) { adj[t.b] += t.c; adj[t.b] += t.a }
			if (t.c >= boundaryCount) { adj[t.c] += t.a; adj[t.c] += t.b }
		}
		val uniqueAdj = Array(pts.size) { i -> if (i >= boundaryCount) adj[i].distinct() else emptyList() }
		repeat(iterations) {
			val next = pts.toMutableList()
			for (i in boundaryCount until pts.size) {
				if (i in lockedVerts) continue
				val nbs = uniqueAdj[i]
				if (nbs.isEmpty()) continue
				var sx = 0.0; var sy = 0.0
				for (nb in nbs) { sx += pts[nb].x; sy += pts[nb].y }
				val tx = sx / nbs.size; val ty = sy / nbs.size
				// Locked material crease vertices (including planar intersections on creases) stay 100% locked on artist ink;
				// skeleton vertices relax gently (0.16); free shell vertices relax smoothly (0.55).
				val alpha = if (i >= fixedCount) 0.55 else 0.16
				val cand = snap(Point(pts[i].x + (tx - pts[i].x) * alpha, pts[i].y + (ty - pts[i].y) * alpha))
				val minD = if (i >= fixedCount) lBase * 0.34 else field.sampleDist(pts[i].x, pts[i].y) * 0.55
				if (inDomain(cand, domain) && distanceToDomain(cand, domain) >= minD) {
					next[i] = cand
				}
			}
			for (i in boundaryCount until pts.size) pts[i] = next[i]
		}
		return pts
	}

	/** Drops interior vertices that belong to an extreme sliver triangle (compactness < 0.04) near a boundary. */
	private fun pruneSliverVertices(mesh: LocalMesh, boundaryCount: Int, domain: List<List<Point>>, lBase: Double): List<Point> {
		val bad = HashSet<Int>()
		for (t in mesh.triangles) {
			val pa = mesh.points[t.a]; val pb = mesh.points[t.b]; val pc = mesh.points[t.c]
			val area2 = abs(cross(pa, pb, pc))
			val perim = distance(pa, pb) + distance(pb, pc) + distance(pc, pa)
			val comp = if (perim > 1e-6) (2.0 * sqrt(3.0) * area2) / (perim * perim) else 0.0
			if (comp < 0.055) {
				// Mark any interior vertex of this sliver that sits too close to the boundary.
				for (v in intArrayOf(t.a, t.b, t.c)) {
					if (v >= boundaryCount && distanceToDomain(mesh.points[v], domain) < lBase * 0.42) {
						bad += v
					}
				}
			}
		}
		if (bad.isEmpty()) return mesh.points
		return mesh.points.filterIndexed { idx, _ -> idx !in bad }
	}

	private fun crossesExistingConstraints(points: List<Point>, a: Int, b: Int, constraints: Set<Edge>): Boolean {
		val pa = points[a]; val pb = points[b]
		for (e in constraints) {
			if (e.low == a || e.low == b || e.high == a || e.high == b) continue
			if (segmentsProperlyIntersect(pa, pb, points[e.low], points[e.high])) return true
		}
		return false
	}

	/**
	 * Inserts constrained segment `(a, b)` into the planar graph `constraints`, splitting any crossing
	 * existing constraint edge at a shared planar intersection vertex (or snapping to a nearby endpoint)
	 * so orthogonal structure lines (e.g. horizontal crown arch + vertical hair parting creases) form a
	 * clean connected lattice with zero dropped segments and zero crossings.
	 */
	private fun addConstraintWithIntersections(
		points: MutableList<Point>,
		addPoint: (Point) -> Int,
		a: Int,
		b: Int,
		domain: List<List<Point>>,
		constraints: MutableSet<Edge>,
		snapTol: Double,
		lockedVerts: MutableSet<Int>,
		depth: Int = 0,
	): Boolean {
		if (a == b || depth > 5) return false
		val direct = edgeOf(a, b)
		if (direct in constraints) return true
		val pa = points[a]; val pb = points[b]
		if (segmentCrossesDomain(pa, pb, domain)) return false

		var bestEdge: Edge? = null
		var bestT = Double.POSITIVE_INFINITY
		var bestPt: Point? = null
		for (e in constraints) {
			if (e.low == a || e.low == b || e.high == a || e.high == b) continue
			val pc = points[e.low]; val pd = points[e.high]
			if (!segmentsProperlyIntersect(pa, pb, pc, pd)) continue
			val ix = segmentIntersectionPoint(pa, pb, pc, pd) ?: continue
			val abLen = distance(pa, pb).coerceAtLeast(1e-9)
			val t = distance(pa, ix) / abLen
			if (t < bestT) {
				bestT = t
				bestEdge = e
				bestPt = ix
			}
		}
		if (bestEdge == null || bestPt == null) {
			constraints += direct
			return true
		}
		val c = bestEdge.low; val d = bestEdge.high
		val pc = points[c]; val pd = points[d]
		val ix = snap(bestPt)
		val dc = distance(ix, pc); val dd = distance(ix, pd)
		val da = distance(ix, pa); val db = distance(ix, pb)
		// If intersection is very close to an endpoint of the existing edge, route through that endpoint!
		if (min(dc, dd) <= snapTol) {
			val k = if (dc <= dd) c else d
			if (k != a && k != b) {
				val l = addConstraintWithIntersections(points, addPoint, a, k, domain, constraints, snapTol, lockedVerts, depth + 1)
				val r = addConstraintWithIntersections(points, addPoint, k, b, domain, constraints, snapTol, lockedVerts, depth + 1)
				return l || r
			}
		}
		// If intersection is very close to an endpoint of the new segment, split the existing edge through it!
		if (min(da, db) <= snapTol) {
			val k = if (da <= db) a else b
			if (k != c && k != d && !segmentCrossesDomain(pc, points[k], domain) && !segmentCrossesDomain(points[k], pd, domain)) {
				constraints.remove(bestEdge)
				constraints += edgeOf(c, k)
				constraints += edgeOf(k, d)
				if (c in lockedVerts || d in lockedVerts) lockedVerts += k
				return addConstraintWithIntersections(points, addPoint, a, b, domain, constraints, snapTol, lockedVerts, depth + 1)
			}
		}
		if (!inDomain(ix, domain)) return false
		val mid = addPoint(ix)
		if (mid == a || mid == b || mid == c || mid == d) return false
		if (segmentCrossesDomain(pc, points[mid], domain) || segmentCrossesDomain(points[mid], pd, domain)) return false
		if (c in lockedVerts || d in lockedVerts || a in lockedVerts || b in lockedVerts) lockedVerts += mid
		constraints.remove(bestEdge)
		constraints += edgeOf(c, mid)
		constraints += edgeOf(mid, d)
		val l = addConstraintWithIntersections(points, addPoint, a, mid, domain, constraints, snapTol, lockedVerts, depth + 1)
		val r = addConstraintWithIntersections(points, addPoint, mid, b, domain, constraints, snapTol, lockedVerts, depth + 1)
		return l || r
	}

	/**
	 * Finds the nearest vertex on a Stage 1 material crease edge running nearly parallel to unit tangent `(ux, uy)`
	 * within squared distance `maxDist2`. Used so Stage 2 medial spines running parallel alongside a dark ink seam
	 * snap cleanly onto the seam instead of bulging beside it in a D-loop, while transverse crossings stay untouched.
	 */
	private fun findParallelCreaseVertex(
		points: List<Point>,
		p: Point,
		ux: Double,
		uy: Double,
		materialEdges: List<Edge>,
		maxDist2: Double,
		minCos: Double,
	): Int {
		var bestDist2 = maxDist2
		var bestVert = -1
		for (e in materialEdges) {
			val a = points[e.low]; val b = points[e.high]
			val ex = b.x - a.x; val ey = b.y - a.y
			val eLen = hypot(ex, ey)
			if (eLen <= 1e-6) continue
			val cosAng = abs(ux * (ex / eLen) + uy * (ey / eLen))
			if (cosAng < minCos) continue
			val d2 = distanceSquaredToSegment(p, a, b)
			if (d2 < bestDist2) {
				bestDist2 = d2
				val da2 = distanceSquared(p, a)
				val db2 = distanceSquared(p, b)
				bestVert = if (da2 <= db2) e.low else e.high
			}
		}
		return bestVert
	}

	/**
	 * Finds the cleanest boundary vertex to anchor an open material crease tip `endId` extending away from `prevId`,
	 * preferring boundary vertices aligned with the crease's forward tangent rather than kinking sideways.
	 */
	private fun findBoundaryAnchorAlongDir(
		points: List<Point>,
		boundaryCount: Int,
		endId: Int,
		prevId: Int,
		maxDist: Double,
	): Int {
		val pe = points[endId]; val pp = points[prevId]
		val dx = pe.x - pp.x; val dy = pe.y - pp.y
		val len = hypot(dx, dy)
		val hasDir = len > 1e-6
		val ux = if (hasDir) dx / len else 0.0
		val uy = if (hasDir) dy / len else 0.0
		val maxDist2 = maxDist * maxDist
		var bestScore = Double.POSITIVE_INFINITY
		var bestIdx = -1
		for (i in 0 until boundaryCount) {
			val q = points[i]
			val vx = q.x - pe.x; val vy = q.y - pe.y
			val d2 = vx * vx + vy * vy
			if (d2 > maxDist2 || d2 < 1e-9) continue
			val d = sqrt(d2)
			val align = if (hasDir) (vx * ux + vy * uy) / d else 1.0
			if (hasDir && align < 0.35) continue
			val score = d * (1.35 - 0.55 * align)
			if (score < bestScore) {
				bestScore = score
				bestIdx = i
			}
		}
		return bestIdx
	}

	private fun segmentIntersectionPoint(a: Point, b: Point, c: Point, d: Point): Point? {
		val rX = b.x - a.x; val rY = b.y - a.y
		val sX = d.x - c.x; val sY = d.y - c.y
		val denom = rX * sY - rY * sX
		if (abs(denom) <= 1e-9) return null
		val t = ((c.x - a.x) * sY - (c.y - a.y) * sX) / denom
		if (t <= 1e-4 || t >= 1.0 - 1e-4) return null
		return Point(a.x + t * rX, a.y + t * rY)
	}

	private fun smoothResampledMedialChain(
		pts: List<Point>,
		closed: Boolean,
		pinStart: Boolean,
		pinEnd: Boolean,
		field: UnifiedField,
		domain: List<List<Point>>,
		iterations: Int,
	): List<Point> {
		if (pts.size < 3 || iterations <= 0) return pts
		var cur = pts.toMutableList()
		repeat(iterations) {
			val next = cur.toMutableList()
			val n = cur.size
			for (i in 0 until n) {
				if (!closed && ((i == 0 && (pinStart || true)) || (i == n - 1 && (pinEnd || true)))) continue
				val prev = cur[(i - 1 + n) % n]
				val p = cur[i]
				val nxt = cur[(i + 1) % n]
				val cand = snap(Point(0.25 * prev.x + 0.5 * p.x + 0.25 * nxt.x, 0.25 * prev.y + 0.5 * p.y + 0.25 * nxt.y))
				val oldD = field.sampleDist(p.x, p.y)
				if (inDomain(cand, domain) && field.sampleDist(cand.x, cand.y) >= oldD * 0.65) {
					next[i] = cand
				}
			}
			cur = next
		}
		return cur
	}

	/**
	 * Detects sharp corners on a closed or open polyline using a chord window + non-maximum suppression,
	 * matching the outer contour's corner preservation so interior material seams (pockets, collars, L-seams)
	 * keep crisp vertices right on their corners instead of cutting across them.
	 */
	private fun detectPolylineCorners(
		pts: List<Point>,
		closed: Boolean,
		chordWindow: Double,
		minCornerGap: Double,
		minTurnDeg: Double = 42.0,
	): List<Int> {
		val n = pts.size
		if (n < 4) return emptyList()
		val segCount = if (closed) n else n - 1
		val cumArc = DoubleArray(segCount + 1)
		for (i in 0 until segCount) cumArc[i + 1] = cumArc[i] + distance(pts[i], pts[(i + 1) % n])
		val totalLen = cumArc[segCount]
		if (totalLen < chordWindow * 1.5) return emptyList()

		val cosLimit = cos(Math.toRadians(minTurnDeg))
		val raw = ArrayList<Pair<Int, Double>>()
		val startI = if (closed) 0 else 1
		val endI = if (closed) n - 1 else n - 2
		for (i in startI..endI) {
			val curr = pts[i]
			var prevIdx = i
			var accBack = 0.0
			while (accBack < chordWindow) {
				val nxt = if (closed) (prevIdx - 1 + n) % n else prevIdx - 1
				if (!closed && nxt < 0) break
				if (nxt == i) break
				accBack += distance(pts[nxt], pts[prevIdx])
				prevIdx = nxt
			}
			var nextIdx = i
			var accFwd = 0.0
			while (accFwd < chordWindow) {
				val nxt = if (closed) (nextIdx + 1) % n else nextIdx + 1
				if (!closed && nxt >= n) break
				if (nxt == i) break
				accFwd += distance(pts[nextIdx], pts[nxt])
				nextIdx = nxt
			}
			if (accBack < chordWindow * 0.45 || accFwd < chordWindow * 0.45) continue
			val prev = pts[prevIdx]; val next = pts[nextIdx]
			val ax = curr.x - prev.x; val ay = curr.y - prev.y
			val bx = next.x - curr.x; val by = next.y - curr.y
			val la = hypot(ax, ay); val lb = hypot(bx, by)
			if (la > 1e-6 && lb > 1e-6) {
				val dot = (ax * bx + ay * by) / (la * lb)
				if (dot < cosLimit) raw += i to dot
			}
		}
		if (raw.isEmpty()) return emptyList()
		val picked = ArrayList<Int>()
		for ((idx, _) in raw.sortedBy { it.second }) {
			if (!closed && (cumArc[idx] < minCornerGap * 0.7 || totalLen - cumArc[idx] < minCornerGap * 0.7)) continue
			val tooClose = picked.any { p ->
				val dArc = abs(cumArc[idx] - cumArc[p])
				val distArc = if (closed) min(dArc, totalLen - dArc) else dArc
				distArc < minCornerGap
			}
			if (!tooClose) picked += idx
		}
		picked.sort()
		return picked
	}

	/** Smooths spans between sharp corners while keeping detected corners pinned in place. */
	private fun smoothPolylinePreservingCorners(
		pts: List<Point>,
		iterations: Int,
		closed: Boolean,
		chordWindow: Double,
		minCornerGap: Double,
	): List<Point> {
		if (pts.size <= 3) return pts
		val pinned = detectPolylineCorners(pts, closed, chordWindow, minCornerGap, minTurnDeg = 42.0).toHashSet()
		if (pinned.isEmpty()) return smoothPolyline(pts, iterations, closed)
		var cur = pts
		repeat(iterations) {
			val n = cur.size
			cur = List(n) { i ->
				if ((!closed && (i == 0 || i == n - 1)) || i in pinned) cur[i]
				else {
					val p = cur[(i - 1 + n) % n]; val c = cur[i]; val q = cur[(i + 1) % n]
					Point(0.25 * p.x + 0.5 * c.x + 0.25 * q.x, 0.25 * p.y + 0.5 * c.y + 0.25 * q.y)
				}
			}
		}
		return cur
	}

	/**
	 * Resamples a material-crease or skeleton polyline while strictly preserving sharp corners (e.g. 90-degree
	 * pocket corners, collar V-tips) and subdividing curved spans whose chord sag exceeds tolerance.
	 */
	private fun resampleStructurePolyline(
		pts: List<Point>,
		step: Double,
		closed: Boolean,
		unit: Double,
		minTurnDeg: Double = 40.0,
	): List<Point> {
		if (closed) {
			if (pts.size < 3) return pts.map(::snap)
		} else {
			if (pts.size < 2) return pts.map(::snap)
		}
		val chordWindow = max(2.6 * unit, step * 0.28)
		val minCornerGap = max(2.4 * unit, step * 0.30)
		val corners = detectPolylineCorners(pts, closed, chordWindow, minCornerGap, minTurnDeg = minTurnDeg)
		val sagTol = max(1.2 * unit, step * 0.065)
		val minEmit = max(2.0 * unit, step * 0.26)

		val anchors: List<Int> = if (closed) {
			if (corners.isEmpty()) listOf(0) else corners
		} else {
			buildList {
				add(0)
				corners.forEach { if (it in 1 until pts.lastIndex) add(it) }
				add(pts.lastIndex)
			}
		}

		val out = ArrayList<Point>()
		fun emitSpan(chain: List<Point>, startArc: Double, endArc: Double, depth: Int) {
			val a = snap(pointAtArcLength(chain, startArc))
			val b = snap(pointAtArcLength(chain, endArc))
			if (depth < 2 && endArc - startArc > minEmit * 1.8) {
				val midArc = 0.5 * (startArc + endArc)
				val mp = pointAtArcLength(chain, midArc)
				if (sqrt(distanceSquaredToSegment(mp, a, b)) > sagTol) {
					emitSpan(chain, startArc, midArc, depth + 1)
					emitSpan(chain, midArc, endArc, depth + 1)
					return
				}
			}
			if (out.isEmpty() || distance(out.last(), a) > minEmit) out += a
		}

		val spanCount = if (closed) anchors.size else anchors.size - 1
		for (k in 0 until spanCount) {
			val start = anchors[k]
			val end = anchors[(k + 1) % anchors.size]
			val chain = ArrayList<Point>()
			var idx = start
			chain += pts[idx]
			if (closed) {
				do {
					idx = (idx + 1) % pts.size
					chain += pts[idx]
				} while (idx != end)
			} else {
				while (idx < end) {
					idx++
					chain += pts[idx]
				}
			}
			// Always pin the exact anchor corner itself (never dropped by minEmit unless virtually identical).
			val anchorPt = snap(chain.first())
			if (out.isEmpty() || distance(out.last(), anchorPt) > 0.5 * unit) out += anchorPt
			val len = polylineLength(chain, closed = false)
			val segs = max(1, (len / step).roundToInt())
			for (s in 0 until segs) {
				val s0 = len * s / segs
				val s1 = len * (s + 1) / segs
				if (s == 0) {
					// Anchor already emitted; only check sag on first segment.
					if (s1 - s0 > minEmit * 1.8) {
						val a = anchorPt
						val b = snap(pointAtArcLength(chain, s1))
						val mid = pointAtArcLength(chain, 0.5 * (s0 + s1))
						if (sqrt(distanceSquaredToSegment(mid, a, b)) > sagTol) {
							val mp = snap(mid)
							if (distance(out.last(), mp) > minEmit) out += mp
						}
					}
				} else {
					emitSpan(chain, s0, s1, depth = 0)
				}
			}
		}
		if (!closed) {
			val lastPt = snap(pts.last())
			if (out.isEmpty() || distance(out.last(), lastPt) > 0.5 * unit) out += lastPt
		} else if (out.size >= 3 && distance(out.first(), out.last()) < 0.5 * unit) {
			out.removeAt(out.lastIndex)
		}
		return out
	}

	private fun smoothPolyline(pts: List<Point>, iterations: Int, closed: Boolean): List<Point> {
		if (pts.size <= 2) return pts
		var cur = pts
		repeat(iterations) {
			val n = cur.size
			cur = List(n) { i ->
				if (!closed && (i == 0 || i == n - 1)) cur[i]
				else {
					val p = cur[(i - 1 + n) % n]; val c = cur[i]; val q = cur[(i + 1) % n]
					Point(0.25 * p.x + 0.5 * c.x + 0.25 * q.x, 0.25 * p.y + 0.5 * c.y + 0.25 * q.y)
				}
			}
		}
		return cur
	}

	private fun thinSkeleton(mask: BooleanArray, gw: Int, gh: Int, maxIters: Int = 64) {
		val remove = IntArray(mask.size)
		for (iter in 0 until maxIters) {
			var removedAny = false
			for (step in 0 until 2) {
				var rCount = 0
				for (y in 1 until gh - 1) {
					val row = y * gw
					for (x in 1 until gw - 1) {
						val i = row + x
						if (!mask[i]) continue
						val p2 = if (mask[i - gw]) 1 else 0
						val p3 = if (mask[i - gw + 1]) 1 else 0
						val p4 = if (mask[i + 1]) 1 else 0
						val p5 = if (mask[i + gw + 1]) 1 else 0
						val p6 = if (mask[i + gw]) 1 else 0
						val p7 = if (mask[i + gw - 1]) 1 else 0
						val p8 = if (mask[i - 1]) 1 else 0
						val p9 = if (mask[i - gw - 1]) 1 else 0
						val b = p2 + p3 + p4 + p5 + p6 + p7 + p8 + p9
						if (b !in 2..6) continue
						val a = (if (p2 == 0 && p3 == 1) 1 else 0) + (if (p3 == 0 && p4 == 1) 1 else 0) +
							(if (p4 == 0 && p5 == 1) 1 else 0) + (if (p5 == 0 && p6 == 1) 1 else 0) +
							(if (p6 == 0 && p7 == 1) 1 else 0) + (if (p7 == 0 && p8 == 1) 1 else 0) +
							(if (p8 == 0 && p9 == 1) 1 else 0) + (if (p9 == 0 && p2 == 1) 1 else 0)
						if (a != 1) continue
						val c1 = if (step == 0) (p2 * p4 * p6 == 0 && p4 * p6 * p8 == 0) else (p2 * p4 * p8 == 0 && p2 * p6 * p8 == 0)
						if (c1) remove[rCount++] = i
					}
				}
				if (rCount > 0) {
					removedAny = true
					for (k in 0 until rCount) mask[remove[k]] = false
				}
			}
			if (!removedAny) break
		}
	}

	private fun boxBlurInside(buf: FloatArray, inside: BooleanArray, gw: Int, gh: Int, passes: Int, scratch: FloatArray? = null) {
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

	private fun rasterizeDomain(domain: List<List<Point>>, ox: Double, oy: Double, scale: Double, gw: Int, gh: Int): BooleanArray {
		val out = rasterizeLoop(domain.first(), ox, oy, scale, gw, gh)
		for (h in 1 until domain.size) {
			val hole = rasterizeLoop(domain[h], ox, oy, scale, gw, gh)
			for (i in out.indices) if (hole[i]) out[i] = false
		}
		return out
	}

	private fun rasterizeLoop(loop: List<Point>, ox: Double, oy: Double, scale: Double, gw: Int, gh: Int): BooleanArray {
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

	private fun resampleLoopClean(
		loop: List<Point>,
		step: Double,
		sharpAngleDeg: Double,
		unit: Double,
		isOuter: Boolean = true,
		outwardMargin: Double = 0.0,
	): List<Point> {
		if (loop.size < 4) return loop.map(::snap)
		val n = loop.size
		val cumArc = DoubleArray(n + 1)
		for (i in 0 until n) cumArc[i + 1] = cumArc[i] + distance(loop[i], loop[(i + 1) % n])
		val totalPerim = cumArc[n]
		if (totalPerim < 1e-6) return loop.map(::snap)

		// Detect genuine macro corners over a chord window (prevents 1-2px staircase noise from locking hundreds of micro-vertices!),
		// capped by the loop's minor span so genuinely thin ribbons (e.g. 2px brows/lashes) keep their real corners.
		var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
		var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
		for (p in loop) {
			if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
			if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
		}
		val minorSpan = min(maxX - minX, maxY - minY)
		val spanCap = max(0.5, minorSpan * 0.45)
		val chordWindow = min(max(2.8 * unit, step * 0.24), spanCap)
		val cosFeature = cos(Math.toRadians(sharpAngleDeg.coerceIn(15.0, 120.0)))
		val rawCorners = ArrayList<Pair<Int, Double>>()
		for (i in 0 until n) {
			val curr = loop[i]
			var prevIdx = (i - 1 + n) % n
			var accBack = distance(loop[prevIdx], curr)
			while (accBack < chordWindow && prevIdx != i) {
				val nxt = (prevIdx - 1 + n) % n
				if (nxt == i) break
				accBack += distance(loop[nxt], loop[prevIdx])
				prevIdx = nxt
			}
			var nextIdx = (i + 1) % n
			var accFwd = distance(curr, loop[nextIdx])
			while (accFwd < chordWindow && nextIdx != i) {
				val nxt = (nextIdx + 1) % n
				if (nxt == i) break
				accFwd += distance(loop[nextIdx], loop[nxt])
				nextIdx = nxt
			}
			val prev = loop[prevIdx]; val next = loop[nextIdx]
			val ax = curr.x - prev.x; val ay = curr.y - prev.y
			val bx = next.x - curr.x; val by = next.y - curr.y
			val la = hypot(ax, ay); val lb = hypot(bx, by)
			if (la > 1e-6 && lb > 1e-6) {
				val dot = (ax * bx + ay * by) / (la * lb)
				if (dot < cosFeature) rawCorners += i to dot
			}
		}
		// Non-maximum suppression on corners within chordWindow so each real hair tip / valley gets ONE crisp anchor.
		val corners = ArrayList<Int>()
		if (rawCorners.isNotEmpty()) {
			val sortedBySharp = rawCorners.sortedBy { it.second }
			val minCornerGap = min(max(2.6 * unit, step * 0.30), spanCap)
			val picked = ArrayList<Int>()
			for ((idx, _) in sortedBySharp) {
				val tooClose = picked.any { p ->
					val dArc = abs(cumArc[idx] - cumArc[p])
					min(dArc, totalPerim - dArc) < minCornerGap
				}
				if (!tooClose) picked += idx
			}
			picked.sort()
			corners.addAll(picked)
		}
		val anchors = if (corners.isEmpty()) listOf(0) else corners
		val areaSign = if (signedAreaTwice(loop) >= 0.0) 1.0 else -1.0
		// Outward tolerance scaled to outerMargin + local step so genuine tips never clip while curves stay clean and even.
		val outwardClipTol = max(1.1 * unit, min(step * 0.085, max(outwardMargin * 0.90, 1.5 * unit)))
		val sagTol = max(1.4 * unit, step * 0.075)
		val minEmitEdge = min(max(2.2 * unit, step * 0.28), spanCap)
		val out = ArrayList<Point>()
		fun emitSafeSpan(chain: List<Point>, startArc: Double, endArc: Double, depth: Int) {
			val a = snap(pointAtArcLength(chain, startArc))
			val b = snap(pointAtArcLength(chain, endArc))
			if (depth < 3 && endArc - startArc > minEmitEdge * 1.45) {
				val nrm = edgeNormal(a, b, areaSign) // points inward for outer loop
				val outDir = if (isOuter) -1.0 else 1.0
				var acc = 0.0
				var worstArc = -1.0
				var worstOut = outwardClipTol
				for (i in 0 until chain.size - 1) {
					val p0 = chain[i]; val p1 = chain[i + 1]
					val segLen = distance(p0, p1)
					val vArc = acc
					if (vArc > startArc + minEmitEdge * 0.5 && vArc < endArc - minEmitEdge * 0.5) {
						val signedOut = ((p0.x - a.x) * nrm.x + (p0.y - a.y) * nrm.y) * outDir
						if (signedOut > worstOut) {
							worstOut = signedOut
							worstArc = vArc
						}
					}
					acc += segLen
				}
				if (worstArc > startArc && worstArc < endArc) {
					emitSafeSpan(chain, startArc, worstArc, depth + 1)
					emitSafeSpan(chain, worstArc, endArc, depth + 1)
					return
				}
			}
			if (out.isEmpty() || distance(out.last(), a) > minEmitEdge) out += a
			val midArc = pointAtArcLength(chain, 0.5 * (startArc + endArc))
			if (endArc - startArc > minEmitEdge * 1.8 && sqrt(distanceSquaredToSegment(midArc, a, b)) > sagTol) {
				val mp = snap(midArc)
				if (distance(out.last(), mp) > minEmitEdge) out += mp
			}
		}
		for (k in anchors.indices) {
			val start = anchors[k]; val end = anchors[(k + 1) % anchors.size]
			val chain = ArrayList<Point>()
			var idx = start; chain += loop[idx]
			do { idx = (idx + 1) % loop.size; chain += loop[idx] } while (idx != end)
			val len = polylineLength(chain, closed = false)
			val segs = max(1, (len / step).roundToInt())
			for (s in 0 until segs) {
				emitSafeSpan(chain, len * s / segs, len * (s + 1) / segs, depth = 0)
			}
		}
		if (out.size >= 3 && distance(out.first(), out.last()) < minEmitEdge) out.removeAt(out.lastIndex)
		return if (out.size >= 3 && !hasSelfIntersection(out) && abs(signedAreaTwice(out)) > 1e-4) out else subdivideEdges(loop, step * 1.35)
	}

	private fun pointAtArcLength(chain: List<Point>, target: Double): Point {
		var acc = 0.0
		for (i in 0 until chain.size - 1) {
			val a = chain[i]; val b = chain[i + 1]
			val d = distance(a, b)
			if (d < 1e-9) continue
			if (acc + d >= target || i == chain.size - 2) {
				val t = ((target - acc) / d).coerceIn(0.0, 1.0)
				return Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
			}
			acc += d
		}
		return chain.last()
	}

	private fun polylineLength(pts: List<Point>, closed: Boolean): Double {
		var s = 0.0
		val count = if (closed) pts.size else pts.size - 1
		for (i in 0 until count) s += distance(pts[i], pts[(i + 1) % pts.size])
		return s
	}

	private fun distanceToDomain(p: Point, domain: List<List<Point>>): Double {
		var best2 = Double.POSITIVE_INFINITY
		for (lp in domain) { val d2 = distanceSquaredToLoop(p, lp); if (d2 < best2) best2 = d2 }
		return sqrt(best2)
	}

	private fun segmentCrossesDomain(a: Point, b: Point, domain: List<List<Point>>): Boolean {
		val mid = Point(0.5 * (a.x + b.x), 0.5 * (a.y + b.y))
		if (!inDomain(mid, domain)) return true
		for (lp in domain) for (i in lp.indices) {
			if (segmentsProperlyIntersect(a, b, lp[i], lp[(i + 1) % lp.size])) return true
		}
		return false
	}

	private fun principalAxisAngle(loop: List<Point>): Double {
		var cx = 0.0; var cy = 0.0
		for (p in loop) { cx += p.x; cy += p.y }
		cx /= loop.size; cy /= loop.size
		var sxx = 0.0; var sxy = 0.0; var syy = 0.0
		for (p in loop) {
			val dx = p.x - cx; val dy = p.y - cy
			sxx += dx * dx; sxy += dx * dy; syy += dy * dy
		}
		return 0.5 * kotlin.math.atan2(2.0 * sxy, sxx - syy)
	}

	private fun findNearestExcluding(points: List<Point>, p: Point, maxDist2: Double, startIdx: Int = 0, excludeIdx: Int = -1): Int {
		var best = -1; var best2 = maxDist2
		for (i in startIdx until points.size) {
			if (i == excludeIdx) continue
			val dx = points[i].x - p.x; val dy = points[i].y - p.y
			val d2 = dx * dx + dy * dy
			if (d2 < best2) { best2 = d2; best = i }
		}
		return best
	}

	private fun findNearest(points: List<Point>, p: Point, maxDist2: Double, startIdx: Int = 0): Int {
		var best = -1; var best2 = maxDist2
		for (i in startIdx until points.size) {
			val dx = points[i].x - p.x; val dy = points[i].y - p.y
			val d2 = dx * dx + dy * dy
			if (d2 < best2) { best2 = d2; best = i }
		}
		return best
	}

	private data class Bounds(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double) {
		val w: Double get() = maxX - minX
		val h: Double get() = maxY - minY
	}

	private fun loopBounds(loop: List<Point>): Bounds {
		var minX = Double.POSITIVE_INFINITY; var minY = Double.POSITIVE_INFINITY
		var maxX = Double.NEGATIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
		for (p in loop) {
			if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
			if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
		}
		return Bounds(minX, minY, maxX, maxY)
	}

	private fun subdivideEdges(loop: List<Point>, maxEdge: Double): List<Point> {
		if (loop.size < 3 || maxEdge <= 0.0) return loop.map(::snap)
		val out = ArrayList<Point>(loop.size)
		for (i in loop.indices) {
			val a = loop[i]; val b = loop[(i + 1) % loop.size]
			out += snap(a)
			val d = distance(a, b)
			if (d > maxEdge) {
				val parts = ceil(d / maxEdge).toInt()
				for (k in 1 until parts) {
					val t = k.toDouble() / parts
					out += snap(Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
				}
			}
		}
		return out
	}

	private fun resampleInterleavedPreservingCorners(loop: List<Point>, spacing: Double, sharpAngleDeg: Double): List<Point> {
		val clean = resampleLoopClean(loop, spacing, sharpAngleDeg, 1.0)
		val out = ArrayList<Point>(clean.size * 2)
		for (i in clean.indices) {
			val a = clean[i]; val b = clean[(i + 1) % clean.size]
			out += a
			out += snap(Point(0.5 * (a.x + b.x), 0.5 * (a.y + b.y)))
		}
		return out
	}

	private fun offsetLoop(loop: List<Point>, distance: Double, barriers: List<List<Point>>): List<Point> {
		val n = loop.size
		if (n < 3) return loop
		val areaSign = if (signedAreaTwice(loop) >= 0.0) 1.0 else -1.0
		val out = ArrayList<Point>(n)
		for (i in 0 until n) {
			val prev = loop[(i - 1 + n) % n]; val curr = loop[i]; val next = loop[(i + 1) % n]
			val n1 = edgeNormal(prev, curr, areaSign); val n2 = edgeNormal(curr, next, areaSign)
			var bx = n1.x + n2.x; var by = n1.y + n2.y
			val blen = hypot(bx, by)
			val miter = if (blen > 1e-6) {
				bx /= blen; by /= blen
				min(2.0, 1.0 / (bx * n1.x + by * n1.y).coerceAtLeast(0.45))
			} else { bx = n1.x; by = n1.y; 1.0 }
			out += snap(Point(curr.x + bx * distance * miter, curr.y + by * distance * miter))
		}
		return if (!hasSelfIntersection(out) && abs(signedAreaTwice(out)) > 1e-4) out else loop
	}

	private fun edgeNormal(a: Point, b: Point, areaSign: Double): Point {
		val dx = b.x - a.x; val dy = b.y - a.y
		val len = hypot(dx, dy).coerceAtLeast(1e-9)
		return Point(-dy / len * areaSign, dx / len * areaSign)
	}

	private fun domainsIsolated(exposed: List<List<Point>>, others: List<List<List<Point>>>): Boolean {
		for (other in others) {
			for (a in exposed) for (b in other) if (loopsTouch(a, b)) return false
			if (exposed.isNotEmpty() && other.isNotEmpty()) {
				if (inDomain(exposed.first()[0], other) || inDomain(other.first()[0], exposed)) return false
			}
		}
		return true
	}

	private fun isManifold(triangles: List<Triangle>, boundaries: List<IntArray>): Boolean {
		val uses = HashMap<Edge, Int>(triangles.size * 2)
		for (t in triangles) for (e in triangleEdges(t)) uses.merge(e, 1, Int::plus)
		val bEdges = HashSet<Edge>()
		for (ids in boundaries) for (k in ids.indices) bEdges += edgeOf(ids[k], ids[(k + 1) % ids.size])
		return uses.none { (edge, count) -> count != if (edge in bEdges) 1 else 2 }
	}

	private fun splitBoundaryChords(mesh: LocalMesh, loopIds: List<IntArray>, constraints: Set<Edge>, boundarySet: Set<Int>): LocalMesh? {
		val bEdges = HashSet<Edge>()
		for (ids in loopIds) for (k in ids.indices) bEdges += edgeOf(ids[k], ids[(k + 1) % ids.size])
		val points = mesh.points.toMutableList()
		val added = ArrayList<Point>()
		val seen = HashSet<Edge>()
		for (t in mesh.triangles) for (e in triangleEdges(t)) {
			if (e in bEdges || e in constraints || !seen.add(e)) continue
			if (e.low in boundarySet && e.high in boundarySet) {
				val a = points[e.low]; val b = points[e.high]
				added += snap(Point(0.5 * (a.x + b.x), 0.5 * (a.y + b.y)))
			}
		}
		if (added.isEmpty()) return mesh
		points += added
		val retri = ConstrainedTriangulator.attempt(points, loopIds, constraints.toList()).mesh
		return if (retri != null) LocalMesh(retri.points.toList(), retri.triangles) else mesh
	}

	private fun buildMinimalFallback(loops: List<PslgLoopGeometry>): BuiltIsland? {
		val exposed = loops.map { it.points }
		if (exposed.isEmpty() || !validDomain(exposed)) return null
		val points = ArrayList<Point>()
		val ids = ArrayList<IntArray>(exposed.size)
		for (lp in exposed) ids += IntArray(lp.size) { points.add(snap(lp[it])); points.lastIndex }
		val mesh = ConstrainedTriangulator.attempt(points, ids, emptyList()).mesh ?: return null
		return BuiltIsland(mesh.points.toList(), mesh.triangles, ids, emptyList(), emptyList(), exposed)
	}

	private fun findNearestInRange(points: List<Point>, target: Point, maxDist2: Double, startIdx: Int, endIdx: Int): Int {
		var best = -1
		var bestD2 = maxDist2
		val hi = min(endIdx, points.size)
		for (i in startIdx until hi) {
			val d2 = distanceSquared(points[i], target)
			if (d2 < bestD2) { bestD2 = d2; best = i }
		}
		return best
	}

	private fun assemble(
		points: List<Point>,
		triangles: List<Triangle>,
		boundary: List<IntArray>,
		middle: List<IntArray>,
		inner: List<IntArray>,
		structureEdges: IntArray = IntArray(0),
		edgeBandEdges: IntArray = IntArray(0),
	): AdaptiveMeshGenerator.Result? {
		val pos = FloatArray(points.size * 2)
		for (i in points.indices) { pos[i * 2] = points[i].x.toFloat(); pos[i * 2 + 1] = points[i].y.toFloat() }
		val idx = IntArray(triangles.size * 3)
		for (i in triangles.indices) { val t = triangles[i]; idx[i * 3] = t.a; idx[i * 3 + 1] = t.b; idx[i * 3 + 2] = t.c }
		return AdaptiveMeshGenerator.Result(
			positions = pos, indices = idx,
			boundaryLoops = boundary, middleLoops = middle, innerLoops = inner,
			structureEdges = structureEdges,
			edgeBandEdges = edgeBandEdges,
		)
	}
}
