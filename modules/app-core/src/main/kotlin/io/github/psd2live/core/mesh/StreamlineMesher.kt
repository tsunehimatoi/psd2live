/**
 * Unified EDT, Hessian dark-crease, and homotopic medial-skeleton 2D ArtMesh generator.
 */
package io.github.psd2live.core.mesh

import io.github.psd2live.core.AdaptiveMeshGenerator
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshFillParameters
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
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
object StreamlineMesher {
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
		val freeCandidates = populateStage3ShellsAndFlanks(
			domain = domain,
			field = field,
			points = points,
			addPoint = ::addPoint,
			constraints = constraints,
			lockedVerts = lockedVerts,
			boundaryCount = boundaryCount,
			materialFixedCount = materialFixedCount,
			skeletonFixedCount = skeletonFixedCount,
			materialEdgesSnapshot = materialEdgesSnapshot,
			addedMaterialStrokes = addedMaterialStrokes,
			hasWideInterior = hasWideInterior,
			hasMajorHole = hasMajorHole,
			isFlatInterior = isFlatInterior,
			baseGeom = baseGeom,
			lBase = lBase,
			effLInt = effLInt,
			interiorMul = interiorMul,
			edgeRatioFactor = edgeRatioFactor,
			maxInteriorVerts = maxInteriorVerts,
			unit = unit,
		)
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

	private fun buildMinimalFallback(loops: List<PslgLoopGeometry>): BuiltIsland? {
		val exposed = loops.map { it.points }
		if (exposed.isEmpty() || !validDomain(exposed)) return null
		val points = ArrayList<Point>()
		val ids = ArrayList<IntArray>(exposed.size)
		for (lp in exposed) ids += IntArray(lp.size) { points.add(snap(lp[it])); points.lastIndex }
		val mesh = ConstrainedTriangulator.attempt(points, ids, emptyList()).mesh ?: return null
		return BuiltIsland(mesh.points.toList(), mesh.triangles, ids, emptyList(), emptyList(), exposed)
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
