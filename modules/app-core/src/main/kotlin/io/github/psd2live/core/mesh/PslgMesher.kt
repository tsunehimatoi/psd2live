/** Constrained Delaunay ArtMesh generator turning PSLG silhouettes and internal lines into meshes. */
package io.github.psd2live.core.mesh

import io.github.psd2live.core.AdaptiveMeshGenerator
import io.github.psd2live.core.RasterMeshCoverage
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshFillParameters
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Turns a PSLG silhouette + internal structure into a constrained Delaunay ArtMesh. */
object PslgMesher {
	private const val MAX_INTERIOR_SAMPLES = 1200
	private const val SQRT3_2 = 0.8660254037844386

	private class BoundaryRow(val kind: PslgLoopKind, val island: Int, val points: List<Point>)

	private class Plan(
		val island: Int,
		val banded: Boolean,
		val fillLoops: List<BoundaryRow>,
		val exposedLoops: List<List<Point>>,
		val middleLoops: List<List<Point>>,
		val innerLoops: List<List<Point>>,
		val bandRows: List<List<List<Point>>>? = null,
		val staggered: BooleanArray? = null,
	)

	private class CoreMesh(
		val mesh: LocalMesh,
		val pointIndex: Map<Point, Int>,
		val loopIds: List<IntArray>,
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
		val extraction = PslgExtraction.extract(width, height, rgba, alphaThreshold, coverAllAlpha, wrapRadius, pslg) ?: return null
		val edgeSpacing = max(6.0 * unit, spacing)
		val effectiveOuterGamma = if (coverAllAlpha) {
			pslg.outerFidelity
		} else {
			// Default maxEdgeDistance = 6*unit maps to gamma = outerFidelity (1.0); larger values relax smoothly.
			(pslg.outerFidelity * (6.0 * unit / edgeSpacing).pow(0.45)).coerceIn(0.45, 1.5)
		}
		val silhouette = if (coverAllAlpha) {
			exactSilhouette(extraction, max(1.0, unit))
		} else {
			extraction.decimateBoundaryLoops(pslg, gamma = effectiveOuterGamma, exactTolerance = max(1.0, unit))
		}
		if (silhouette.none { it.kind == PslgLoopKind.OuterIsland }) return null

		// Exact coverage honours strict maxEdgeDistance; structural PSLG preserves minimal straight edges
		// and only subdivides spans far longer than the interior deformation spacing.
		val maxStructuralEdge = max(interiorSpacing * 1.35, edgeSpacing * 3.0)
		val prepared = if (coverAllAlpha) {
			silhouette.map { loop ->
				val base = if (loop.kind == PslgLoopKind.InnerLake) offsetLoop(loop.points, -0.001, emptyList()) else loop.points
				PslgLoopGeometry(loop.kind, loop.island, subdivideEdges(base, edgeSpacing * 0.995))
			}
		} else {
			silhouette.map { loop ->
				PslgLoopGeometry(loop.kind, loop.island, subdivideEdges(loop.points, maxStructuralEdge))
			}
		}

		val islands = prepared.map { it.island }.distinct().sorted()
		val byIsland = islands.associateWith { island -> prepared.filter { it.island == island } }

		val globalPoints = ArrayList<Point>()
		val globalTriangles = ArrayList<Triangle>()
		val globalBoundary = ArrayList<IntArray>()
		val globalMiddle = ArrayList<IntArray>()
		val globalInner = ArrayList<IntArray>()
		val completedDomains = ArrayList<List<List<Point>>>()

		for (island in islands) {
			val loops = byIsland.getValue(island)
			val otherDomains = islands.filter { it != island }.map { byIsland.getValue(it).map { l -> l.points } }
			val built = buildIsland(
				extraction, loops, otherDomains, completedDomains, pslg, width, height,
				spacing, interiorSpacing, outerMargin, edgeMode, edgeWidth, fillAlgorithm,
				suppressBoundaryDiagonals, fillParameters, unit,
			) ?: buildIslandMinimalFallback(loops) ?: continue
			val shift = globalPoints.size
			globalPoints += built.points
			for (t in built.triangles) globalTriangles += Triangle(t.a + shift, t.b + shift, t.c + shift)
			globalBoundary += built.boundary.map { loop -> IntArray(loop.size) { loop[it] + shift } }
			globalMiddle += built.middle.map { loop -> IntArray(loop.size) { loop[it] + shift } }
			globalInner += built.inner.map { loop -> IntArray(loop.size) { loop[it] + shift } }
			completedDomains += built.exposed
		}
		if (globalTriangles.isEmpty() || globalPoints.size >= 65_535) return null
		val result = assemble(globalPoints, globalTriangles, globalBoundary, globalMiddle, globalInner) ?: return null
		if (!coverAllAlpha) return result
		val coverage = RasterMeshCoverage.uncovered(
			width, height, rgba,
			listOf(io.github.psd2live.rig.model.DrawableMesh(result.positions, result.positions, result.indices)),
		)
		if (coverage == 0f) return result
		return exactFallback(extraction, spacing)
	}

	private class BuiltIsland(
		val points: List<Point>,
		val triangles: List<Triangle>,
		val boundary: List<IntArray>,
		val middle: List<IntArray>,
		val inner: List<IntArray>,
		val exposed: List<List<Point>>,
	)

	private fun exactSilhouette(extraction: PslgExtraction, tolerance: Double): List<PslgLoopGeometry> {
		val raw = extraction.rawLoops
		val islands = raw.map { it.island }.distinct().sorted()
		val completed = ArrayList<List<Point>>()
		val result = ArrayList<PslgLoopGeometry>()
		for (island in islands) {
			val loops = raw.filter { it.island == island }
			val outer = loops.firstOrNull { it.kind == PslgLoopKind.OuterIsland } ?: continue
			val neighbors = raw.filter { it.island != island }.map { it.points } + completed
			val simplified = enclosingContour(outer.points, tolerance, neighbors)
			if (simplified.size >= 3) result += PslgLoopGeometry(PslgLoopKind.OuterIsland, island, simplified)
			for (hole in loops.filter { it.kind == PslgLoopKind.InnerLake }) result += hole
			completed += loops.map { it.points }
		}
		return result
	}

	private fun enclosingContour(original: List<Point>, tolerance: Double, neighbors: List<List<Point>>): List<Point> {
		if (original.size <= 3 || hasSelfIntersection(original)) return original
		val kept = original.indices.toMutableList()
		val tol2 = tolerance * tolerance
		var changed: Boolean
		do {
			changed = false
			var i = 0
			while (i < kept.size && kept.size > 3) {
				val before = kept[(i - 1 + kept.size) % kept.size]
				val after = kept[(i + 1) % kept.size]
				val a = original[before]; val b = original[kept[i]]; val c = original[after]
				if (cross(a, b, c) > GEOMETRY_EPSILON) { i++; continue }
				var cursor = (before + 1) % original.size
				var near = true
				while (cursor != after) {
					if (distanceSquaredToSegment(original[cursor], a, c) > tol2) { near = false; break }
					cursor = (cursor + 1) % original.size
				}
				val crossing = near && kept.indices.any { j ->
					val u = kept[j]; val v = kept[(j + 1) % kept.size]
					u != before && u != after && v != before && v != after && u != kept[i] && v != kept[i] &&
						(segmentsProperlyIntersect(a, c, original[u], original[v]) ||
							pointOnSegment(original[u], a, c) || pointOnSegment(original[v], a, c))
				}
				val joinsNeighbor = near && !crossing && cross(a, b, c) < -GEOMETRY_EPSILON && neighbors.any { neighbor ->
					domainsOverlap(listOf(listOf(a, b, c)), listOf(neighbor), allowBoundaryContact = true)
				}
				if (near && !crossing && !joinsNeighbor) { kept.removeAt(i); changed = true } else i++
			}
		} while (changed)
		return kept.map { original[it] }
	}

	private fun domainsOverlap(a: List<List<Point>>, b: List<List<Point>>, allowBoundaryContact: Boolean = false): Boolean {
		fun inside(p: Point, domain: List<List<Point>>): Boolean =
			inDomain(p, domain) && domain.all { distanceSquaredToLoop(p, it) > 1e-12 }
		if (a.any { first -> b.any { second ->
			if (!allowBoundaryContact) loopsTouch(first, second)
			else first.indices.any { i -> second.indices.any { j -> segmentsProperlyIntersect(
				first[i], first[(i + 1) % first.size], second[j], second[(j + 1) % second.size]) } }
		} }) return true
		return a.first().any { inside(it, b) } || b.first().any { inside(it, a) }
	}

	private fun buildIsland(
		extraction: PslgExtraction,
		loops: List<PslgLoopGeometry>,
		otherDomains: List<List<List<Point>>>,
		completedDomains: List<List<List<Point>>>,
		pslg: PslgParameters,
		width: Int,
		height: Int,
		spacing: Double,
		interiorSpacing: Double,
		outerMargin: Double,
		edgeMode: MeshEdgeMode,
		edgeWidth: Double,
		fillAlgorithm: MeshFillAlgorithm,
		suppressBoundaryDiagonals: Boolean,
		fillParameters: MeshFillParameters,
		unit: Double,
	): BuiltIsland? {
		val island = loops.first().island
		val otherLoops = otherDomains.flatten()
		val collisionDomains = otherDomains + completedDomains

		// 0) Material-first decision: check whether this island carries significant internal texture/material structure
		// BEFORE considering a geometry-only MAT ribbon. Parts with real material seams/grooves/pleats/lip-lines stay
		// material-driven; uniform slender ribbons (eyelashes, brows, arms, plain strands) use the MAT paired strip.
		if (!extraction.coverAllAlpha && edgeMode == MeshEdgeMode.SINGLE && loops.size == 1 &&
			fillAlgorithm == MeshFillAlgorithm.GRADED_POISSON && !suppressBoundaryDiagonals
		) {
			val islandArea = abs(signedAreaTwice(loops.first().points)) * 0.5
			val islandScale = sqrt(islandArea.coerceAtLeast(1.0))
			val previewInternal = extraction.extractInternalLines(loops, pslg)
			val hasPatches = previewInternal.patches.any { it.island == island }
			val strokeLength = previewInternal.strokes
				.filter { it.island == island }
				.sumOf { st ->
					var s = 0.0
					for (i in 0 until st.points.size - 1) s += distance(st.points[i], st.points[i + 1])
					s
				}
			val materialDriven = hasPatches || strokeLength >= 0.30 * islandScale
			if (!materialDriven) {
				val ribbon = PslgRibbonBuilder.tryBuild(
					outerLoop = loops.first().points,
					otherDomains = collisionDomains,
					spacing = spacing,
					interiorSpacing = interiorSpacing,
					outerMargin = outerMargin,
					unit = unit,
				)
				if (ribbon != null) {
					return BuiltIsland(
						points = ribbon.points,
						triangles = ribbon.triangles,
						boundary = listOf(ribbon.boundaryLoop),
						middle = emptyList(),
						inner = emptyList(),
						exposed = listOf(ribbon.boundaryPoints),
					)
				}
			}
		}

		// 1) Multi-layer edge bands (DOUBLE / TRIPLE), preserving PSLG sharp corners on station placement.
		if (edgeMode != MeshEdgeMode.SINGLE && loops.none { it.points.size < 3 }) {
			val stationSpacing = max(max(6.0 * unit, spacing), min(interiorSpacing * 0.65, max(6.0 * unit, edgeWidth * 1.4)))
			val interleaved = loops.map { loop ->
				EdgeBandBuilder.orientInterleaved(
					resampleInterleavedPreservingCorners(loop.points, stationSpacing, pslg.sharpAngleDegrees),
					loop.kind == PslgLoopKind.OuterIsland,
				)
			}
			val neighborLoops = otherLoops.mapNotNull { pts -> if (pts.size >= 3) pts else null }
			val staggered = EdgeBandBuilder.rowStaggered(edgeMode)
			for (scale in doubleArrayOf(1.0, 0.6, 0.35)) {
				val rows = EdgeBandBuilder.build(interleaved, edgeMode, edgeWidth * scale, neighborLoops) ?: continue
				val exposed = rows.map { it.first() }
				if (!domainsIsolated(exposed, collisionDomains)) continue
				val plan = Plan(
					island = island,
					banded = true,
					fillLoops = loops.mapIndexed { i, loop -> BoundaryRow(loop.kind, loop.island, rows[i].last()) },
					exposedLoops = exposed,
					middleLoops = if (edgeMode == MeshEdgeMode.TRIPLE) rows.map { it[1] } else emptyList(),
					innerLoops = rows.map { it.last() },
					bandRows = rows,
					staggered = staggered,
				)
				val built = buildPlan(extraction, plan, pslg, width, height, spacing, interiorSpacing, fillAlgorithm, suppressBoundaryDiagonals, fillParameters, unit)
				if (built != null) return built
			}
		}

		// 2) Single contour row, offset material-outward by outerMargin (scaled down on crowding).
		val barriers = loops.map { it.points } + otherLoops
		for (scale in doubleArrayOf(1.0, 0.5, 0.25, 0.125, 0.0625, 0.0)) {
			val offset = outerMargin * scale
			val translated = loops.map { loop ->
				val points = if (offset > 1e-4) offsetLoop(loop.points, -offset, barriers) else loop.points
				BoundaryRow(loop.kind, loop.island, points)
			}
			val exposed = translated.map { it.points }
			if (!domainsIsolated(exposed, collisionDomains)) continue
			if (!validDomain(exposed)) continue
			val plan = Plan(
				island = island,
				banded = false,
				fillLoops = translated,
				exposedLoops = exposed,
				middleLoops = emptyList(),
				innerLoops = emptyList(),
			)
			val built = buildPlan(extraction, plan, pslg, width, height, spacing, interiorSpacing, fillAlgorithm, suppressBoundaryDiagonals, fillParameters, unit)
			if (built != null) return built
		}
		return null
	}

	/** Safety net: if offset/fill/band fails for a valid island, triangulate its silhouette loops directly so no island is dropped. */
	private fun buildIslandMinimalFallback(loops: List<PslgLoopGeometry>): BuiltIsland? {
		val exposed = loops.map { it.points }
		if (exposed.isEmpty() || !validDomain(exposed)) return null
		val points = ArrayList<Point>()
		val ids = ArrayList<IntArray>(exposed.size)
		for (lp in exposed) {
			ids += IntArray(lp.size) { points.add(lp[it]); points.lastIndex }
		}
		val mesh = ConstrainedTriangulator.attempt(points, ids, emptyList()).mesh ?: return null
		return BuiltIsland(
			points = mesh.points.toList(),
			triangles = mesh.triangles,
			boundary = ids,
			middle = emptyList(),
			inner = emptyList(),
			exposed = exposed,
		)
	}

	private fun buildPlan(
		extraction: PslgExtraction,
		plan: Plan,
		pslg: PslgParameters,
		width: Int,
		height: Int,
		spacing: Double,
		interiorSpacing: Double,
		fillAlgorithm: MeshFillAlgorithm,
		suppressBoundaryDiagonals: Boolean,
		fillParameters: MeshFillParameters,
		unit: Double,
	): BuiltIsland? {
		val boundaryForLines = plan.fillLoops.map { PslgLoopGeometry(it.kind, it.island, it.points) }
		val internal = extraction.extractInternalLines(boundaryForLines, pslg)
		val strokes = internal.strokes.filter { it.island == plan.island }
		val patches = internal.patches.filter { it.island == plan.island }
		val core = buildCore(
			plan.fillLoops, strokes, patches, fillAlgorithm, fillParameters, width, height,
			spacing, interiorSpacing, suppressBoundaryDiagonals, unit,
		) ?: return null
		if (!plan.banded) {
			val boundary = core.loopIds.map { it.copyOf() }
			return BuiltIsland(
				points = core.mesh.points,
				triangles = core.mesh.triangles,
				boundary = boundary,
				middle = emptyList(),
				inner = emptyList(),
				exposed = plan.exposedLoops,
			)
		}
		val rows = plan.bandRows ?: return null
		val points = core.mesh.points.toMutableList()
		val triangles = core.mesh.triangles.toMutableList()
		val innerIds = core.loopIds.map { it.copyOf() }
		val rowIds = rows.mapIndexed { loopIndex, loopRows ->
			loopRows.mapIndexed { r, row ->
				if (r == loopRows.lastIndex) innerIds[loopIndex]
				else IntArray(row.size) { i -> points.add(row[i]); points.lastIndex }
			}
		}
		val staggered = plan.staggered ?: return null
		for (loopRows in rowIds) triangles += EdgeBandBuilder.stripTriangles(loopRows, staggered)
		if (triangles.any { abs(cross(points[it.a], points[it.b], points[it.c])) <= GEOMETRY_EPSILON }) return null
		val uses = HashMap<Edge, Int>(triangles.size * 2)
		for (t in triangles) for (e in triangleEdges(t)) uses.merge(e, 1, Int::plus)
		val boundaryEdges = HashSet<Edge>()
		for (loopRows in rowIds) {
			val ids = loopRows.first()
			for (k in ids.indices) boundaryEdges += edgeOf(ids[k], ids[(k + 1) % ids.size])
		}
		if (uses.any { (edge, count) -> count != if (edge in boundaryEdges) 1 else 2 }) return null
		return BuiltIsland(
			points = points,
			triangles = triangles,
			boundary = rowIds.map { it.first() },
			middle = if (plan.middleLoops.isEmpty()) emptyList() else rowIds.map { it[1] },
			inner = rowIds.map { it.last() },
			exposed = plan.exposedLoops,
		)
	}

	private fun buildCore(
		fillLoops: List<BoundaryRow>,
		strokes: List<PslgStrokeGeometry>,
		patches: List<PslgStrokeGeometry>,
		fillAlgorithm: MeshFillAlgorithm,
		fillParameters: MeshFillParameters,
		width: Int,
		height: Int,
		spacing: Double,
		interiorSpacing: Double,
		suppressBoundaryDiagonals: Boolean,
		unit: Double,
	): CoreMesh? {
		val points = ArrayList<Point>()
		val pointIndex = HashMap<Point, Int>()
		fun addPoint(p: Point): Int = pointIndex.getOrPut(p) { points += p; points.size - 1 }
		val loopIds = fillLoops.map { loop -> IntArray(loop.points.size) { addPoint(loop.points[it]) } }
		val boundaryVertexCount = points.size
		if (loopIds.any { it.size < 3 }) return null
		val constraints = LinkedHashSet<Edge>()
		fun addPolyline(line: PslgStrokeGeometry, closed: Boolean) {
			val ids = IntArray(line.points.size) { addPoint(line.points[it]) }
			val count = if (closed) line.points.size else line.points.size - 1
			for (i in 0 until count) {
				val a = ids[i]; val b = ids[(i + 1) % ids.size]
				if (a == b) continue
				constraints += edgeOf(a, b)
			}
		}
		for (stroke in strokes) addPolyline(stroke, false)
		for (patch in patches) addPolyline(patch, true)

		val interior = sampleInterior(
			fillLoops, strokes, patches, fillAlgorithm, fillParameters, width, height,
			spacing, interiorSpacing, unit,
		)
		val attemptPoints = ArrayList<Point>(points.size + interior.size)
		attemptPoints.addAll(points)
		attemptPoints.addAll(interior)

		var mesh = ConstrainedTriangulator.attempt(attemptPoints, loopIds, constraints.toList()).mesh
		if (mesh == null && constraints.isNotEmpty()) {
			mesh = ConstrainedTriangulator.attempt(attemptPoints, loopIds, emptyList()).mesh
		}
		if (mesh == null) return null
		var local = LocalMesh(mesh.points.toList(), mesh.triangles)
		if (local.triangles.any { abs(cross(local.points[it.a], local.points[it.b], local.points[it.c])) <= GEOMETRY_EPSILON }) return null
		if (suppressBoundaryDiagonals) {
			local = splitBoundaryChords(local, loopIds, constraints, loopIds.flatMap { it.toList() }.toSet(), boundaryVertexCount) ?: return null
		}
		val finalIndex = HashMap<Point, Int>(points.size * 2)
		for (i in points.indices) finalIndex[points[i]] = i
		return CoreMesh(local, finalIndex, loopIds)
	}

	private class InteriorCandidate(val point: Point, val radius: Double, val priority: Double)

	private fun fillNoise(x: Int, y: Int, salt: Int): Double {
		var value = x * 0x1f123bb5 + y * 0x5f356495 + salt * 0x45d9f3b
		value = (value xor (value ushr 16)) * 0x45d9f3b
		value = (value xor (value ushr 16)) * 0x45d9f3b
		return ((value xor (value ushr 16)).toLong() and 0xffffffffL).toDouble() / 4294967296.0
	}

	private fun sampleInterior(
		fillLoops: List<BoundaryRow>,
		strokes: List<PslgStrokeGeometry>,
		patches: List<PslgStrokeGeometry>,
		fillAlgorithm: MeshFillAlgorithm,
		fillParameters: MeshFillParameters,
		width: Int,
		height: Int,
		spacing: Double,
		interiorSpacing: Double,
		unit: Double,
	): List<Point> {
		val domain = fillLoops.map { it.points }
		if (domain.isEmpty()) return emptyList()
		val budgetSpacing = sqrt(width.toDouble() * height / (1200.0 * SQRT3_2))
		val far = max(max(6.0 * unit, interiorSpacing), budgetSpacing)
		var edgeRatio = 1.0; var gradation = 0.0; var jitter = 0.0; var angle = 0.0
		var maxRows = 0; var simple = false
		when (fillAlgorithm) {
			MeshFillAlgorithm.GRADED_POISSON -> {
				edgeRatio = fillParameters.poisson.edgeRatio.coerceIn(1f, 4f).toDouble()
				gradation = fillParameters.poisson.gradation.coerceIn(0.25f, 4f).toDouble()
				jitter = fillParameters.poisson.jitter.coerceIn(0f, 1f).toDouble()
			}
			MeshFillAlgorithm.ADAPTIVE_QUADTREE -> {
				edgeRatio = fillParameters.quadtree.edgeRatio.coerceIn(1f, 4f).toDouble()
				gradation = fillParameters.quadtree.gradation.coerceIn(0.25f, 4f).toDouble()
				angle = Math.toRadians(fillParameters.quadtree.angle.coerceIn(0f, 90f).toDouble())
			}
			MeshFillAlgorithm.TRIANGLE_FRACTAL -> {
				edgeRatio = fillParameters.fractal.edgeRatio.coerceIn(1f, 4f).toDouble()
				gradation = fillParameters.fractal.gradation.coerceIn(0.25f, 4f).toDouble()
				angle = Math.toRadians(fillParameters.fractal.angle.coerceIn(0f, 90f).toDouble())
			}
			MeshFillAlgorithm.CONTOUR_PAVING -> {
				edgeRatio = fillParameters.paving.edgeRatio.coerceIn(1f, 4f).toDouble()
				gradation = fillParameters.paving.gradation.coerceIn(0.25f, 4f).toDouble()
				maxRows = fillParameters.paving.maxRows.coerceIn(0, 24)
			}
			MeshFillAlgorithm.SIMPLE_TRIANGLES -> simple = true
		}

		// Anchor near-boundary fill spacing to the contour's actual scale and configured spacing,
		// so sparse PSLG boundaries do not get crowded by a dense ring of rim interior vertices.
		val edgeLengths = ArrayList<Double>()
		for (loop in domain) for (i in loop.indices) edgeLengths += distance(loop[i], loop[(i + 1) % loop.size])
		edgeLengths.sort()
		val medianEdge = if (edgeLengths.isEmpty()) spacing else edgeLengths[edgeLengths.size / 2]
		val baseBoundarySpacing = max(max(6.0 * unit, spacing), min(medianEdge * 0.85, far * 0.6))
		val near = if (simple) far else (baseBoundarySpacing * edgeRatio).coerceIn(4.0 * unit, max(4.0 * unit, far))
		val step = max(4.0 * unit, near * 0.72)
		val rimDepth = near * SQRT3_2

		val segmentLists = ArrayList<List<Point>>(domain.size + strokes.size + patches.size)
		for (loop in domain) segmentLists += loop
		for (line in strokes) {
			val pts = line.points
			for (i in 0 until pts.size - 1) segmentLists += listOf(pts[i], pts[i + 1])
		}
		for (patch in patches) {
			val pts = patch.points
			for (i in pts.indices) segmentLists += listOf(pts[i], pts[(i + 1) % pts.size])
		}
		val index = SegmentIndex(segmentLists, max(4.0 * unit, near))

		var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
		var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
		for (loop in domain) for (p in loop) {
			if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
			if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
		}
		val centerX = (minX + maxX) * 0.5; val centerY = (minY + maxY) * 0.5
		fun radiusAt(depth: Double): Double = (near + gradation * max(0.0, depth - rimDepth)).coerceIn(near, far)

		val candidates = ArrayList<InteriorCandidate>()
		fun addCandidate(p: Point, priority: Double, rejectDepth: Double = rimDepth * 0.8) {
			if (p.x < minX || p.x > maxX || p.y < minY || p.y > maxY) return
			if (!inDomain(p, domain)) return
			val depth = index.distance(p)
			if (depth < rejectDepth) return
			candidates += InteriorCandidate(p, if (simple) far else radiusAt(depth), priority)
		}

		if (simple) {
			val cols = ceil((maxX - minX) / far).toInt()
			val rows = ceil((maxY - minY) / far).toInt()
			for (row in 0..rows) for (col in 0..cols) {
				addCandidate(Point(minX + (col + 0.5) * far, minY + (row + 0.5) * far), fillNoise(col, row, 3), rejectDepth = 1.0 * unit)
			}
		} else if (fillAlgorithm == MeshFillAlgorithm.GRADED_POISSON) {
			// Line-grown structured interior:
			//  1. Material-driven parts grow stroke-parallel & contour-parallel rows around texture seams.
			//  2. Compact rounded flat parts grow scale-adaptive concentric rings + Chebyshev center pole.
			//  3. Narrow/branched flat parts grow clean MAT medial-axis keel vertices along every branch.
			//  4. Wide flat sheets/cylinders grow a contour escort ring + PCA-axis-aligned regular triangular lattice.
			val outer = domain.first()
			val outerArea = abs(signedAreaTwice(outer)) * 0.5
			val outerScale = sqrt(outerArea.coerceAtLeast(1.0))
			var outerPerim = 0.0
			for (i in outer.indices) outerPerim += distance(outer[i], outer[(i + 1) % outer.size])
			val circularity = if (outerPerim > 1e-6) (4.0 * Math.PI * outerArea) / (outerPerim * outerPerim) else 0.0
			val (pcaAngle, pcaAspect, centroid) = principalAxis(outer)

			val medial = PslgRibbonBuilder.analyzeMedialKeel(domain, spacing, interiorSpacing, unit)
			val chebR = medial.chebyshevRadius
			val effFar = min(far, max(spacing * 1.4, chebR * 0.72))
			val baseLocal = min(baseBoundarySpacing, max(spacing, chebR * 0.22))
			val effNear = (baseLocal * edgeRatio).coerceIn(4.0 * unit, max(4.0 * unit, effFar))
			val effStep = max(4.0 * unit, effNear * 0.72)
			val effRimDepth = effNear * SQRT3_2
			fun effRadiusAt(depth: Double): Double = (effNear + gradation * max(0.0, depth - effRimDepth)).coerceIn(effNear, effFar)

			fun addStructured(p: Point, priority: Double, rejectDepth: Double) {
				if (p.x < minX || p.x > maxX || p.y < minY || p.y > maxY) return
				if (!inDomain(p, domain)) return
				val depth = index.distance(p)
				if (depth < rejectDepth) return
				candidates += InteriorCandidate(p, effRadiusAt(depth), priority)
			}

			val hasMaterialLines = strokes.isNotEmpty() || patches.isNotEmpty()
			val compactRound = !hasMaterialLines && fillLoops.size == 1 && pcaAspect <= 1.55 && circularity >= 0.58
			val narrowBranched = !hasMaterialLines && chebR > 0.0 && chebR < 0.22 * outerScale && medial.keelPoints.isNotEmpty()

			if (compactRound) {
				// Scale-adaptive concentric contour-parallel rings + Chebyshev center pole.
				val approxRadius = max(chebR, sqrt(outerArea / Math.PI))
				val pole = if (inDomain(medial.chebyshevCenter, domain)) medial.chebyshevCenter else centroid
				var depthCursor = effNear * 0.85
				var ringIndex = 0
				while (depthCursor < approxRadius - effNear * 0.42 && ringIndex < 10) {
					val ringSpacing = effRadiusAt(depthCursor)
					val scaleFactor = ((approxRadius - depthCursor) / approxRadius).coerceIn(0.14, 0.92)
					val shrunk = shrinkToward(outer, pole, scaleFactor)
					val ring = resampleRing(shrunk, ringSpacing)
					for ((i, p) in ring.withIndex()) {
						addStructured(p, ringIndex * 1000.0 + i, rejectDepth = effNear * 0.48)
					}
					depthCursor += ringSpacing * SQRT3_2
					ringIndex++
				}
				if (inDomain(pole, domain) && index.distance(pole) >= effNear * 0.35) {
					candidates += InteriorCandidate(pole, effRadiusAt(index.distance(pole)), -1.0)
				}
			} else if (narrowBranched) {
				// Branching MAT medial-axis keel: structured orange spine down every lash spike / ribbon arm.
				for ((i, kp) in medial.keelPoints.withIndex()) {
					if (!inDomain(kp, domain)) continue
					val d = index.distance(kp)
					if (d < max(1.8 * unit, spacing * 0.25)) continue
					val r = (d * 1.25).coerceIn(max(3.0 * unit, spacing * 0.65), effFar)
					candidates += InteriorCandidate(kp, r, i.toDouble())
				}
			} else {
				// Material-driven OR wide deformable sheet:
				// 1) If material strokes exist, grow clean stroke-parallel escort rows on open sides of major seams.
				if (hasMaterialLines) {
					val strokeOffset = effNear * 0.85
					for ((si, st) in strokes.withIndex()) {
						val pts = st.points
						if (pts.size < 2) continue
						val resampled = resampleOpenLine(pts, effNear)
						for (k in 1 until resampled.lastIndex) {
							val a = resampled[k - 1]; val b = resampled[k + 1]
							val len = hypot(b.x - a.x, b.y - a.y).coerceAtLeast(1e-9)
							val nx = -(b.y - a.y) / len; val ny = (b.x - a.x) / len
							val pL = snap(Point(resampled[k].x + nx * strokeOffset, resampled[k].y + ny * strokeOffset))
							val pR = snap(Point(resampled[k].x - nx * strokeOffset, resampled[k].y - ny * strokeOffset))
							addStructured(pL, si * 0.1 + k * 0.001, rejectDepth = effNear * 0.62)
							addStructured(pR, si * 0.1 + k * 0.001 + 0.0005, rejectDepth = effNear * 0.62)
						}
					}
				}
				// 2) Clean contour-parallel escort ring inside the silhouette.
				val escortDepth = effNear * 0.88
				for ((loopIndex, loop) in fillLoops.withIndex()) {
					val inset = offsetLoop(loop.points, escortDepth, domain)
					val ring = resampleRing(inset, effNear)
					for ((i, p) in ring.withIndex()) {
						addStructured(p, 10.0 + i * 0.001 + loopIndex, rejectDepth = effNear * 0.60)
					}
				}
				// 3) Deep interior: PCA-axis-aligned regular equilateral triangular lattice.
				val cosA = cos(pcaAngle); val sinA = sin(pcaAngle)
				val diagonal = hypot(maxX - minX, maxY - minY) * 0.5 + effStep
				val rowStep = effStep * SQRT3_2
				val columns = ceil(diagonal / effStep).toInt()
				val rows = ceil(diagonal / rowStep).toInt()
				val structuredJitter = jitter * 0.12
				val deepReject = effNear * 1.25
				for (row in -rows..rows) for (col in -columns..columns) {
					val u = (col + (if (row and 1 != 0) 0.5 else 0.0) + (fillNoise(col, row, 1) - 0.5) * structuredJitter) * effStep
					val v = (row + (fillNoise(col, row, 2) - 0.5) * structuredJitter) * rowStep
					val p = Point(centerX + u * cosA - v * sinA, centerY + u * sinA + v * cosA)
					addStructured(p, 100.0 + fillNoise(col, row, 3), rejectDepth = deepReject)
				}
				// 4) Chebyshev keel fallback so medium-wide flat bellies never stay empty.
				if (candidates.isEmpty() && chebR >= max(4.0 * unit, spacing * 0.65) && inDomain(medial.chebyshevCenter, domain)) {
					candidates += InteriorCandidate(medial.chebyshevCenter, effRadiusAt(chebR), 0.0)
				}
			}
		} else {
			val cosA = cos(angle); val sinA = sin(angle)
			val diagonal = hypot(maxX - minX, maxY - minY) * 0.5 + step
			fun latticePoint(u: Double, v: Double) = Point(centerX + u * cosA - v * sinA, centerY + u * sinA + v * cosA)
			val columns = ceil(diagonal / step).toInt()
			val rowStep = if (fillAlgorithm == MeshFillAlgorithm.TRIANGLE_FRACTAL) step * SQRT3_2 else step
			val rows = ceil(diagonal / rowStep).toInt()
			for (row in -rows..rows) for (col in -columns..columns) {
				val p = if (fillAlgorithm == MeshFillAlgorithm.TRIANGLE_FRACTAL) {
					latticePoint((col + (if (row and 1 != 0) 0.5 else 0.0) + 0.5) * step, (row + 0.5) * rowStep)
				} else {
					latticePoint((col + 0.5) * step, (row + 0.5) * rowStep)
				}
				if (fillAlgorithm == MeshFillAlgorithm.CONTOUR_PAVING && maxRows > 0) {
					if (index.distance(p) < maxRows * near) continue
				}
				addCandidate(p, fillNoise(col, row, 3))
			}
			if (fillAlgorithm == MeshFillAlgorithm.CONTOUR_PAVING && maxRows > 0) {
				for (row in 1..maxRows) {
					val amount = row * near
					for ((loopIndex, loop) in fillLoops.withIndex()) {
						val offset = offsetLoop(loop.points, amount, domain)
						val ring = resampleRing(offset, step)
						for ((i, p) in ring.withIndex()) addCandidate(p, fillNoise(i, row, 5 + loopIndex))
					}
				}
			}
		}

		if (candidates.isEmpty()) return emptyList()
		candidates.sortWith(compareBy<InteriorCandidate> { it.radius }.thenBy { it.priority })
		val acceptedPoints = ArrayList<Point>()
		val acceptedRadii = ArrayList<Double>()
		val cellSize = max(1.0, far / 1.4142135623730951)
		val invCell = 1.0 / cellSize
		val cells = HashMap<Long, ArrayList<Int>>()
		val reach = ceil(far * invCell).toInt() + 1
		for (candidate in candidates) {
			if (acceptedPoints.size >= MAX_INTERIOR_SAMPLES) break
			val cellX = floor((candidate.point.x - minX) * invCell).toInt()
			val cellY = floor((candidate.point.y - minY) * invCell).toInt()
			var clear = true
			search@ for (dy in -reach..reach) for (dx in -reach..reach) {
				val key = (cellX + dx).toLong() shl 32 or ((cellY + dy).toLong() and 0xffffffffL)
				val list = cells[key] ?: continue
				for (other in list) {
					val separation = (candidate.radius + acceptedRadii[other]) * 0.5
					if (distanceSquared(candidate.point, acceptedPoints[other]) < separation * separation) {
						clear = false; break@search
					}
				}
			}
			if (!clear) continue
			val key = cellX.toLong() shl 32 or (cellY.toLong() and 0xffffffffL)
			cells.getOrPut(key) { ArrayList(4) } += acceptedPoints.size
			acceptedPoints += candidate.point
			acceptedRadii += candidate.radius
		}
		return acceptedPoints
	}

	private fun principalAxis(poly: List<Point>): Triple<Double, Double, Point> {
		var cx = 0.0; var cy = 0.0
		for (p in poly) { cx += p.x; cy += p.y }
		val inv = 1.0 / poly.size.coerceAtLeast(1)
		cx *= inv; cy *= inv
		var sxx = 0.0; var sxy = 0.0; var syy = 0.0
		for (p in poly) {
			val dx = p.x - cx; val dy = p.y - cy
			sxx += dx * dx; sxy += dx * dy; syy += dy * dy
		}
		val angle = 0.5 * kotlin.math.atan2(2.0 * sxy, sxx - syy)
		val trace = sxx + syy
		val disc = sqrt(max(0.0, ((sxx - syy) * 0.5).let { it * it } + sxy * sxy))
		val l1 = max(1e-9, trace * 0.5 + disc)
		val l2 = max(1e-9, trace * 0.5 - disc)
		return Triple(angle, sqrt(l1 / l2), Point(cx, cy))
	}

	private fun shrinkToward(poly: List<Point>, center: Point, scale: Double): List<Point> =
		poly.map { p -> snap(Point(center.x + (p.x - center.x) * scale, center.y + (p.y - center.y) * scale)) }

	private fun resampleOpenLine(points: List<Point>, step: Double): List<Point> {
		if (points.size < 2) return points
		val cumulative = DoubleArray(points.size)
		for (i in 1 until points.size) cumulative[i] = cumulative[i - 1] + distance(points[i - 1], points[i])
		val total = cumulative.last()
		if (total <= 1e-9) return points
		val count = max(1, (total / step.coerceAtLeast(1e-6)).roundToInt())
		val out = ArrayList<Point>(count + 1)
		var seg = 0
		for (k in 0..count) {
			val target = total * k / count
			while (seg < points.size - 2 && cumulative[seg + 1] < target) seg++
			val span = (cumulative[seg + 1] - cumulative[seg]).coerceAtLeast(1e-12)
			out += snap(lerp(points[seg], points[seg + 1], ((target - cumulative[seg]) / span).coerceIn(0.0, 1.0)))
		}
		return out
	}

	private fun resampleRing(points: List<Point>, step: Double): List<Point> {
		if (points.size < 3) return emptyList()
		val cumulative = DoubleArray(points.size + 1)
		for (i in points.indices) cumulative[i + 1] = cumulative[i] + distance(points[i], points[(i + 1) % points.size])
		val perimeter = cumulative.last()
		if (perimeter <= 1e-9) return emptyList()
		val count = max(3, (perimeter / step).roundToInt())
		val out = ArrayList<Point>(count)
		var segment = 0
		for (i in 0 until count) {
			val target = perimeter * i / count
			while (segment + 1 < cumulative.size - 1 && cumulative[segment + 1] < target) segment++
			val a = points[segment]; val b = points[(segment + 1) % points.size]
			val span = (cumulative[segment + 1] - cumulative[segment]).coerceAtLeast(1e-12)
			out += snap(lerp(a, b, ((target - cumulative[segment]) / span).coerceIn(0.0, 1.0)))
		}
		return out
	}

	private fun splitBoundaryChords(
		source: LocalMesh,
		loops: List<IntArray>,
		constraints: Set<Edge>,
		boundaryVertices: Set<Int>,
		boundaryVertexCount: Int,
	): LocalMesh? {
		val protected = HashSet<Edge>(constraints)
		for (loop in loops) for (i in loop.indices) protected += edgeOf(loop[i], loop[(i + 1) % loop.size])
		val points = source.points.toMutableList()
		val triangles = source.triangles.toMutableList()
		var guard = 4 * boundaryVertexCount + 64
		while (guard-- > 0) {
			val diagonal = triangles.asSequence().flatMap { triangleEdges(it).asSequence() }
				.firstOrNull { it.low in boundaryVertices && it.high in boundaryVertices && it !in protected } ?: break
			val adjacent = triangles.indices.filter { diagonal in triangleEdges(triangles[it]) }
			if (adjacent.isEmpty() || adjacent.size > 2) return null
			val midpoint = snap(lerp(points[diagonal.low], points[diagonal.high], 0.5))
			if (points.any { distanceSquared(it, midpoint) < 1e-8 }) return null
			val replacements = adjacent.flatMap { index ->
				val opposite = oppositeVertex(triangles[index], diagonal)
				listOf(Triangle(diagonal.low, points.size, opposite), Triangle(points.size, diagonal.high, opposite))
			}
			points += midpoint
			if (replacements.any { abs(cross(points[it.a], points[it.b], points[it.c])) < 1e-5 }) return null
			for (index in adjacent.asReversed()) triangles.removeAt(index)
			triangles += replacements
		}
		return LocalMesh(points, triangles)
	}

	private fun assemble(
		points: List<Point>,
		triangles: List<Triangle>,
		boundary: List<IntArray>,
		middle: List<IntArray>,
		inner: List<IntArray>,
	): AdaptiveMeshGenerator.Result? {
		val positions = FloatArray(points.size * 2)
		for (i in points.indices) {
			positions[i * 2] = points[i].x.toFloat()
			positions[i * 2 + 1] = points[i].y.toFloat()
		}
		val indices = IntArray(triangles.size * 3)
		for (i in triangles.indices) {
			val t = triangles[i]
			val a = t.a; val b = t.b; val c = t.c
			val winding = cross(points[a], points[b], points[c])
			if (abs(winding) <= 1e-7) return null
			indices[i * 3] = a
			if (winding < 0) { indices[i * 3 + 1] = b; indices[i * 3 + 2] = c }
			else { indices[i * 3 + 1] = c; indices[i * 3 + 2] = b }
		}
		return AdaptiveMeshGenerator.Result(positions, indices, boundary, middle, inner, emptyList())
	}

	private fun subdivideEdges(points: List<Point>, maxLength: Double): List<Point> {
		if (points.size < 3 || maxLength <= 0.0) return points
		val out = ArrayList<Point>(points.size)
		for (i in points.indices) {
			val a = points[i]; val b = points[(i + 1) % points.size]
			val length = distance(a, b)
			val count = max(1, ceil(length / maxLength).toInt())
			for (k in 0 until count) out += snap(lerp(a, b, k.toDouble() / count))
		}
		return out
	}

	/**
	 * Resamples a closed loop into interleaved stations (even = stations, odd = midpoints) for [EdgeBandBuilder],
	 * locking C0 sharp corners as mandatory stations so tips and cusps stay crisp.
	 */
	private fun resampleInterleavedPreservingCorners(
		points: List<Point>,
		stationSpacing: Double,
		sharpAngleDegrees: Double,
	): List<Point> {
		val m = points.size
		if (m < 3) return emptyList()
		val cumulative = DoubleArray(m + 1)
		for (i in 0 until m) cumulative[i + 1] = cumulative[i] + distance(points[i], points[(i + 1) % m])
		val perimeter = cumulative.last()
		if (perimeter <= 1e-9) return emptyList()

		val cosSharp = cos(Math.toRadians(sharpAngleDegrees))
		val anchors = ArrayList<Int>()
		for (i in 0 until m) {
			val prev = points[(i + m - 1) % m]; val curr = points[i]; val next = points[(i + 1) % m]
			val v1x = curr.x - prev.x; val v1y = curr.y - prev.y
			val v2x = next.x - curr.x; val v2y = next.y - curr.y
			val len1 = hypot(v1x, v1y).coerceAtLeast(1e-12)
			val len2 = hypot(v2x, v2y).coerceAtLeast(1e-12)
			if ((v1x * v2x + v1y * v2y) / (len1 * len2) < cosSharp) anchors += i
		}
		if (anchors.isEmpty()) anchors += 0

		fun atArc(arc: Double): Point {
			val target = ((arc % perimeter) + perimeter) % perimeter
			var low = 0; var high = m - 1
			while (low < high) {
				val mid = (low + high + 1) ushr 1
				if (cumulative[mid] <= target) low = mid else high = mid - 1
			}
			val a = points[low]; val b = points[(low + 1) % m]
			val span = (cumulative[low + 1] - cumulative[low]).coerceAtLeast(1e-12)
			return snap(lerp(a, b, ((target - cumulative[low]) / span).coerceIn(0.0, 1.0)))
		}

		val out = ArrayList<Point>()
		for (aIdx in anchors.indices) {
			val sIdx = anchors[aIdx]
			val eIdx = anchors[(aIdx + 1) % anchors.size]
			val sArc = cumulative[sIdx]
			val eArc = if (eIdx > sIdx) cumulative[eIdx] else perimeter + cumulative[eIdx]
			val span = (eArc - sArc).coerceAtLeast(1e-9)
			val intervals = max(if (anchors.size == 1) 3 else 1, (span / stationSpacing).roundToInt())
			for (k in 0 until intervals) {
				val t0 = sArc + span * k / intervals
				val t1 = sArc + span * (k + 1) / intervals
				out += atArc(t0)
				out += atArc((t0 + t1) * 0.5)
			}
		}
		return out
	}

	/** Clamped miter offset along material-left normals (negative amount expands outer loops & shrinks lakes). */
	private fun offsetLoop(loop: List<Point>, amount: Double, barriers: List<List<Point>>): List<Point> {
		val m = loop.size
		val otherBarriers = if (barriers.size > 1) barriers.filter { it !== loop } else emptyList()
		return List(m) { i ->
			val p = loop[(i + m - 1) % m]
			val q = loop[i]
			val r = loop[(i + 1) % m]
			val incoming = distance(p, q).coerceAtLeast(1e-8)
			val outgoing = distance(q, r).coerceAtLeast(1e-8)
			val n1x = -(q.y - p.y) / incoming; val n1y = (q.x - p.x) / incoming
			val n2x = -(r.y - q.y) / outgoing; val n2y = (r.x - q.x) / outgoing
			val bx = n1x + n2x; val by = n1y + n2y
			val bLen = hypot(bx, by)
			val ux: Double; val uy: Double; val miter: Double
			if (bLen > 1e-8) {
				ux = bx / bLen; uy = by / bLen
				val dot = (n1x * n2x + n1y * n2y).coerceIn(-1.0, 1.0)
				val halfCos = sqrt(max(0.0, (1.0 + dot) * 0.5))
				miter = (1.0 / max(0.5, halfCos)).coerceAtMost(2.0)
			} else {
				ux = n1x; uy = n1y; miter = 1.0
			}
			val clearance = otherBarriers.minOfOrNull { sqrt(distanceSquaredToLoop(q, it)) } ?: Double.POSITIVE_INFINITY
			val limit = min(min(incoming, outgoing) * 0.45, clearance * 0.35)
			val localAmount = (amount * miter).coerceIn(-limit, limit)
			snap(Point(q.x + ux * localAmount, q.y + uy * localAmount))
		}
	}

	/** Checks domain-vs-domain isolation using hole-aware [inDomain] so nested islands inside lakes stay valid. */
	private fun domainsIsolated(candidate: List<List<Point>>, otherDomains: List<List<List<Point>>>): Boolean {
		if (candidate.isEmpty()) return false
		fun strictlyInsideDomain(p: Point, domain: List<List<Point>>): Boolean =
			inDomain(p, domain) && domain.all { distanceSquaredToLoop(p, it) > 1e-12 }
		for (otherDomain in otherDomains) {
			if (otherDomain.isEmpty() || otherDomain.first().size < 3) continue
			for (otherLoop in otherDomain) {
				if (otherLoop.size < 3) continue
				val grid = SegmentGrid(otherLoop)
				for (loop in candidate) {
					for (i in loop.indices) {
						val a = loop[i]; val b = loop[(i + 1) % loop.size]
						if (grid.any(a, b) { j ->
							segmentsProperlyIntersect(a, b, otherLoop[j], otherLoop[(j + 1) % otherLoop.size])
						}) return false
					}
				}
			}
			for (loop in candidate) for (p in loop) if (strictlyInsideDomain(p, otherDomain)) return false
			for (otherLoop in otherDomain) for (p in otherLoop) if (strictlyInsideDomain(p, candidate)) return false
		}
		return true
	}

	private fun exactFallback(extraction: PslgExtraction, spacing: Double): AdaptiveMeshGenerator.Result? {
		val islands = extraction.rawLoops.map { it.island }.distinct().sorted()
		val points = ArrayList<Point>()
		val triangles = ArrayList<Triangle>()
		val boundary = ArrayList<IntArray>()
		for (island in islands) {
			val loops = extraction.rawLoops.filter { it.island == island }
			val loopPoints = loops.mapIndexed { index, loop ->
				val pts = if (index == 0) loop.points else offsetLoop(loop.points, -0.001, emptyList())
				subdivideEdges(pts.map { snap(it) }, max(1.0, spacing) * 0.995)
			}
			if (loopPoints.isEmpty() || !validDomain(loopPoints)) continue
			val base = points.size
			val ids = ArrayList<IntArray>()
			for (lp in loopPoints) {
				val arr = IntArray(lp.size) { points.add(lp[it]); points.lastIndex }
				ids += arr
			}
			val localPoints = loopPoints.flatten()
			val mesh = ConstrainedTriangulator.attempt(localPoints, ids.map { arr -> IntArray(arr.size) { arr[it] - base } }, emptyList()).mesh ?: continue
			for (t in mesh.triangles) triangles += Triangle(t.a + base, t.b + base, t.c + base)
			for (arr in ids) boundary += arr
		}
		if (triangles.isEmpty()) return null
		return assemble(points, triangles, boundary, emptyList(), emptyList())
	}
}
